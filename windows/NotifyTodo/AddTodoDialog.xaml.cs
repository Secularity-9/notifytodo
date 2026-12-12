using System.Windows;
using NotifyTodo.Models;
using NotifyTodo.Services;

namespace NotifyTodo;

public partial class AddTodoDialog : Window
{
    public TodoItem? Result { get; private set; }

    public AddTodoDialog() => InitializeComponent();

    private void Cancel_Click(object sender, RoutedEventArgs e)
    {
        DialogResult = false;
        Close();
    }

    private void Save_Click(object sender, RoutedEventArgs e)
    {
        string title = TitleBox.Text.Trim();
        if (string.IsNullOrEmpty(title))
        {
            MessageBox.Show("请填写标题", "提示", MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }

        // 用 TimeParser 解析用户输入的自然语言时间（也支持标准格式）
        string due = ParseDueInput(DueBox.Text.Trim());
        string priority = PriorityBox.SelectedIndex switch { 2 => "high", 1 => "mid", _ => "low" };

        Result = new TodoItem
        {
            Title = title,
            DueAt = due,
            Priority = priority,
            Location = LocationBox.Text.Trim(),
            Description = DescBox.Text.Trim(),
            TaskType = string.IsNullOrEmpty(due) ? "general" : "general",
            Source = "manual",
            Status = "pending"
        };
        DialogResult = true;
        Close();
    }

    private static string ParseDueInput(string input)
    {
        if (string.IsNullOrEmpty(input)) return "";
        // 标准格式 yyyy-MM-dd HH:mm / yyyy-MM-ddTHH:mm
        if (DateTime.TryParse(input, out var dt))
            return dt.ToString("yyyy-MM-ddTHH:mm:ss");
        // 自然语言：明天 / 下周三 19:00 等
        return TimeParser.Parse(input);
    }
}
