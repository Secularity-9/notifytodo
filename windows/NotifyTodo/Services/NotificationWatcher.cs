using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Xml.Linq;
using Microsoft.Data.Sqlite;
using NotifyTodo.Models;

namespace NotifyTodo.Services;

/// <summary>
/// Windows 通知监听 —— 读取系统通知数据库 %LOCALAPPDATA%\Microsoft\Windows\Notifications\wpndatabase.db
/// 解析 toast XML payload，轮询检测新通知。
/// 与 Android 版 NotificationListenerService 对应。
/// </summary>
public partial class NotificationWatcher : IDisposable
{
    private readonly string _dbPath;
    private readonly HashSet<string> _seen = new();
    private Timer? _timer;
    private bool _firstPoll = true;
    private long _lastId;

    public event EventHandler<RawNotification>? NotificationReceived;

    public bool IsEnabled { get; private set; }

    public NotificationWatcher()
    {
        var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        _dbPath = Path.Combine(local, "Microsoft", "Windows", "Notifications", "wpndatabase.db");
    }

    public void Start(int intervalMs = 3000)
    {
        if (!File.Exists(_dbPath)) return;
        IsEnabled = true;
        _timer = new Timer(_ => Poll(), null, 0, intervalMs);
    }

    public void Stop()
    {
        IsEnabled = false;
        _timer?.Dispose();
        _timer = null;
    }

    /// <summary>手动测试：读取最近 N 条通知（用于首次验证，不触发事件）</summary>
    public List<Models.RawNotification> ReadRecent(int limit = 20)
    {
        var result = new List<Models.RawNotification>();
        if (!File.Exists(_dbPath)) return result;
        try
        {
            using var conn = OpenReadOnly();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                SELECT n.Id, n.HandlerId, n.Payload, n.ArrivalTime, h.PrimaryId
                FROM Notification n
                LEFT JOIN NotificationHandler h ON n.HandlerId = h.RecordId
                WHERE n.Type = 'toast' AND n.PayloadType = 'Xml'
                ORDER BY n.ArrivalTime DESC LIMIT @limit";
            cmd.Parameters.AddWithValue("@limit", limit);
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
                result.Add(ParseRow(reader));
        }
        catch { /* 数据库被锁或格式变化，静默跳过 */ }
        return result;
    }

    private void Poll()
    {
        if (!File.Exists(_dbPath)) return;
        try
        {
            using var conn = OpenReadOnly();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = @"
                SELECT n.Id, n.HandlerId, n.Payload, n.ArrivalTime, h.PrimaryId
                FROM Notification n
                LEFT JOIN NotificationHandler h ON n.HandlerId = h.RecordId
                WHERE n.Type = 'toast' AND n.PayloadType = 'Xml' AND n.Id > @lastId
                ORDER BY n.Id ASC";
            cmd.Parameters.AddWithValue("@lastId", _lastId);
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                var note = ParseRow(reader);
                if (_firstPoll) { _seen.Add(note.Fingerprint); _lastId = note.Id; continue; }
                if (_seen.Add(note.Fingerprint))
                    NotificationReceived?.Invoke(this, note);
                if (note.Id > _lastId) _lastId = note.Id;
            }
            _firstPoll = false;
        }
        catch { /* 忽略瞬时读取失败 */ }
    }

    private SqliteConnection OpenReadOnly()
    {
        var cs = new SqliteConnectionStringBuilder
        {
            DataSource = _dbPath,
            Mode = SqliteOpenMode.ReadOnly,
            Cache = SqliteCacheMode.Shared,
            Pooling = true
        };
        var conn = new SqliteConnection(cs.ToString());
        conn.Open();
        return conn;
    }

    private static Models.RawNotification ParseRow(SqliteDataReader reader)
    {
        long id = reader.GetInt64(0);
        string app = reader.IsDBNull(4) ? "unknown" : reader.GetString(4);
        string payload = reader.IsDBNull(2) ? "" :
            (reader.GetValue(2) is byte[] b ? Encoding.UTF8.GetString(b) : reader.GetString(2));
        long arrivalFileTime = reader.IsDBNull(3) ? 0 : reader.GetInt64(3);

        var (title, content) = ParseToastXml(payload);
        DateTime arrival;
        try { arrival = DateTime.FromFileTime(arrivalFileTime); }
        catch { arrival = DateTime.Now; }

        return new Models.RawNotification
        {
            Id = id,
            SourceApp = app,
            Title = title,
            Content = content,
            ArrivalTime = arrival
        };
    }

    /// <summary>解析 toast XML：按 &lt;text&gt; 标签顺序，第一个为标题，其余合并为内容。</summary>
    private static (string title, string content) ParseToastXml(string xml)
    {
        if (string.IsNullOrWhiteSpace(xml)) return ("", "");
        try
        {
            var doc = XDocument.Parse(xml);
            var texts = doc.Descendants().Where(e => e.Name.LocalName == "text")
                           .Select(e => e.Value.Trim()).Where(v => !string.IsNullOrEmpty(v)).ToList();
            if (texts.Count == 0) return ("(无标题)", "");
            var title = texts[0];
            var content = string.Join(" / ", texts.Skip(1));
            return (title, content);
        }
        catch
        {
            // XML 解析失败，退化为纯文本
            var plain = System.Net.WebUtility.HtmlDecode(
                RegexStripTags.Replace(xml, " ")).Trim();
            return (plain.Length > 40 ? plain[..40] : plain, "");
        }
    }

    [GeneratedRegex(@"<[^>]+>")]
    private static partial Regex RegexStripTags { get; }

    public void Dispose() => Stop();
}
