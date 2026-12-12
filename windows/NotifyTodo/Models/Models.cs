namespace NotifyTodo.Models;

/// <summary>待办 / 日程统一模型，字段与 Android 版 todos 表对齐</summary>
public class TodoItem
{
    public long Id { get; set; }
    public string Title { get; set; } = "";
    public string Priority { get; set; } = "low";      // high / mid / low
    public string DueAt { get; set; } = "";            // ISO8601 yyyy-MM-ddTHH:mm:ss
    public string Location { get; set; } = "";
    public string Description { get; set; } = "";
    public string TaskType { get; set; } = "general";  // checkin/homework/exam/reply/general
    public string Source { get; set; } = "manual";     // manual / notification
    public string SourceApp { get; set; } = "other";
    public string Status { get; set; } = "pending";    // pending / done
    public string CreatedAt { get; set; } = "";
    public string CompletedAt { get; set; } = "";
    public bool RemindEnabled { get; set; } = true;
    public bool IsSchedule => !string.IsNullOrEmpty(DueAt);

    public string StatusIcon => Status == "done" ? "✓" : (Priority == "high" ? "!" : "·");
    public string DueDisplay => string.IsNullOrEmpty(DueAt) ? "无截止时间" :
        (DateTime.TryParse(DueAt, out var d) ? d.ToString("MM-dd HH:mm") : DueAt);
}

/// <summary>从 Windows 通知数据库解析出的原始通知</summary>
public class RawNotification
{
    public long Id { get; set; }
    public string SourceApp { get; set; } = "";
    public string Title { get; set; } = "";
    public string Content { get; set; } = "";
    public DateTime ArrivalTime { get; set; }
    public string Fingerprint => $"{SourceApp}|{Title}|{Content}";
}

/// <summary>AI 识别结果，对应 Android 版 AiTodoResult</summary>
public class AiTodoResult
{
    public bool HasTodo { get; set; }
    public string Title { get; set; } = "";
    public string TaskType { get; set; } = "general";
    public string Priority { get; set; } = "low";
    public string DueAt { get; set; } = "";
    public string Location { get; set; } = "";
    public string Description { get; set; } = "";
    public bool IsSchedule => !string.IsNullOrEmpty(DueAt);
}
