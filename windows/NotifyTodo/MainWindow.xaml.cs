using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Threading;
using Microsoft.Win32;
using NotifyTodo.Models;
using NotifyTodo.Services;

namespace NotifyTodo;

public partial class MainWindow : Window
{
    private readonly TodoStore _store = new();
    private NotificationWatcher? _watcher;
    private bool _showDone;
    private DispatcherTimer? _reminderTimer;

    public MainWindow()
    {
        InitializeComponent();
        RegisterConverters();
        LoadList();
        InitReminder();
        VersionText.Text = $"v1.0 Windows · {_store.CountPending()} 项待办";
    }

    private void RegisterConverters()
    {
        Resources["StatusToBool"] = new StatusToBoolConverter();
        Resources["HighToVisible"] = new HighToVisibleConverter();
        Resources["DoneToVisible"] = new DoneToVisibleConverter();
        Resources["NotifToVisible"] = new NotifToVisibleConverter();
        Resources["EmptyToCollapsed"] = new EmptyToCollapsedConverter();
    }

    private void LoadList()
    {
        var items = _store.ListAll(_showDone);
        TodoList.ItemsSource = items;
        CountText.Text = $"{items.Count(i => i.Status == "pending")} 项待办" +
                         (_showDone ? $" · 共 {items.Count} 项" : "");
    }

    // ---------- 通知监听 ----------
    private void WatchToggle_Click(object sender, RoutedEventArgs e)
    {
        if (_watcher is null)
        {
            _watcher = new NotificationWatcher();
            _watcher.NotificationReceived += OnNotification;
            _watcher.Start();
            WatchToggleBtn.Content = "关闭通知监听";
            StatusText.Text = "● 监听中";
            StatusText.Foreground = new System.Windows.Media.SolidColorBrush(
                System.Windows.Media.Color.FromRgb(16, 185, 129));
            ScanBtn_Click(sender, e); // 首次扫描已有通知
        }
        else
        {
            _watcher.Dispose();
            _watcher = null;
            WatchToggleBtn.Content = "开启通知监听";
            StatusText.Text = "● 监听关闭";
            StatusText.Foreground = new System.Windows.Media.SolidColorBrush(
                System.Windows.Media.Color.FromRgb(156, 163, 175));
        }
    }

    private void OnNotification(object? sender, RawNotification note)
    {
        Dispatcher.Invoke(() =>
        {
            var (isTodo, result) = TodoClassifier.Classify(note);
            if (!isTodo) return;
            _store.Add(new TodoItem
            {
                Title = result.Title,
                Priority = result.Priority,
                DueAt = result.DueAt,
                Location = result.Location,
                Description = result.Description,
                TaskType = result.TaskType,
                Source = "notification",
                SourceApp = note.SourceApp
            });
            LoadList();
        });
    }

    private void ScanBtn_Click(object sender, RoutedEventArgs e)
    {
        var watcher = new NotificationWatcher();
        var recent = watcher.ReadRecent(30);
        int added = 0;
        foreach (var note in recent)
        {
            var (isTodo, result) = TodoClassifier.Classify(note);
            if (!isTodo) continue;
            // 简单去重：同标题已有则跳过
            if (_store.ListAll(true).Any(x => x.Title == result.Title)) continue;
            _store.Add(new TodoItem
            {
                Title = result.Title,
                Priority = result.Priority,
                DueAt = result.DueAt,
                Location = result.Location,
                Description = result.Description,
                TaskType = result.TaskType,
                Source = "notification",
                SourceApp = note.SourceApp,
                CreatedAt = note.ArrivalTime.ToString("yyyy-MM-ddTHH:mm:ss")
            });
            added++;
        }
        MessageBox.Show($"扫描完成，新增 {added} 项待办。", "扫描通知", MessageBoxButton.OK, MessageBoxImage.Information);
        LoadList();
    }

    // ---------- 手动添加 ----------
    private void AddBtn_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new AddTodoDialog { Owner = this };
        if (dlg.ShowDialog() == true && dlg.Result is not null)
        {
            _store.Add(dlg.Result);
            LoadList();
        }
    }

    // ---------- 列表操作 ----------
    private void TodoCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (sender is CheckBox cb && cb.Tag is long id)
        {
            if (cb.IsChecked == true) _store.MarkDone(id);
            else _store.MarkUndone(id);
            LoadList();
        }
    }

    private void UndoBtn_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button btn && btn.Tag is long id)
        {
            _store.MarkUndone(id);
            LoadList();
        }
    }

    private void DeleteBtn_Click(object sender, RoutedEventArgs e)
    {
        if (sender is Button btn && btn.Tag is long id)
        {
            _store.Delete(id);
            LoadList();
        }
    }

    private void ShowDoneBtn_Click(object sender, RoutedEventArgs e)
    {
        _showDone = !_showDone;
        ShowDoneBtn.Content = _showDone ? "隐藏已完成" : "显示已完成";
        LoadList();
    }

    private void ClearBtn_Click(object sender, RoutedEventArgs e)
    {
        if (MessageBox.Show("确定清空全部待办？此操作不可撤销。", "确认", MessageBoxButton.YesNo, MessageBoxImage.Warning) == MessageBoxResult.Yes)
        {
            _store.ClearAll();
            LoadList();
        }
    }

    // ---------- 提醒 ----------
    private void InitReminder()
    {
        _reminderTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(1) };
        _reminderTimer.Tick += (_, _) => CheckReminders();
        _reminderTimer.Start();
    }

    private void CheckReminders()
    {
        var now = DateTime.Now;
        foreach (var item in _store.ListAll().Where(i => i.RemindEnabled && !string.IsNullOrEmpty(i.DueAt)))
        {
            if (!DateTime.TryParse(item.DueAt, out var due)) continue;
            // 截止前 10 分钟或到点，且未提醒过（用 last_reminded 简化：这里只提醒整点附近）
            var diff = (due - now).TotalMinutes;
            if (diff <= 10 && diff >= 9)
                MessageBox.Show($"即将截止：{item.Title}\n{item.DueDisplay}", "待办提醒", MessageBoxButton.OK, MessageBoxImage.Information);
        }
    }

    protected override void OnClosing(System.ComponentModel.CancelEventArgs e)
    {
        _watcher?.Dispose();
        _store.Dispose();
        base.OnClosing(e);
    }
}

// ---------- Converters ----------
public class StatusToBoolConverter : IValueConverter
{
    public object Convert(object value, Type t, object p, CultureInfo c) => value as string == "done";
    public object ConvertBack(object value, Type t, object p, CultureInfo c) => Binding.DoNothing;
}
public class HighToVisibleConverter : IValueConverter
{
    public object Convert(object value, Type t, object p, CultureInfo c) =>
        value as string == "high" ? Visibility.Visible : Visibility.Collapsed;
    public object ConvertBack(object value, Type t, object p, CultureInfo c) => Binding.DoNothing;
}
public class DoneToVisibleConverter : IValueConverter
{
    public object Convert(object value, Type t, object p, CultureInfo c) =>
        value as string == "done" ? Visibility.Visible : Visibility.Collapsed;
    public object ConvertBack(object value, Type t, object p, CultureInfo c) => Binding.DoNothing;
}
public class NotifToVisibleConverter : IValueConverter
{
    public object Convert(object value, Type t, object p, CultureInfo c) =>
        value as string == "notification" ? Visibility.Visible : Visibility.Collapsed;
    public object ConvertBack(object value, Type t, object p, CultureInfo c) => Binding.DoNothing;
}
public class EmptyToCollapsedConverter : IValueConverter
{
    public object Convert(object value, Type t, object p, CultureInfo c) =>
        string.IsNullOrEmpty(value as string) ? Visibility.Collapsed : Visibility.Visible;
    public object ConvertBack(object value, Type t, object p, CultureInfo c) => Binding.DoNothing;
}
