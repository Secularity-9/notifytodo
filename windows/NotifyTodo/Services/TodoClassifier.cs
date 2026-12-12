using System.Text.RegularExpressions;
using NotifyTodo.Models;

namespace NotifyTodo.Services;

/// <summary>
/// 通知事务分类器 —— 从 Android 版 NotificationParser + NbClassifier 移植的本地规则层。
/// 默认纯本地、零联网。关键词匹配 + 强规则（设备反馈/查分不算待办）。
/// </summary>
public static partial class TodoClassifier
{
    // 强制待办关键词
    private static readonly string[] ForceTodoWords =
    {
        "考试","测验","期末","期中","作业","签到","打卡","见面课","复习","预习",
        "会议","讲座","报名","截止","提交","上交","交作业","归还","领取","取件",
        "答辩","面试","宣讲","培训","活动","值日","卫生检查","体测","选课"
    };

    // 设备/系统反馈 —— 强制非待办
    private static readonly string[] ForceIgnoreWords =
    {
        "充电完成","电量充满","请及时拔电源","蓝牙已连接","WiFi已连接","下载完成",
        "骚扰拦截","连接成功","已连接","充电中","电量低","网络已连接"
    };

    // 查分通知不算考试
    private static readonly string[] ScoreWords = { "成绩已公布","查分","分数已出","成绩查询" };

    public static (bool isTodo, AiTodoResult result) Classify(RawNotification note)
    {
        string text = $"{note.Title} {note.Content}";

        // 强忽略规则
        foreach (var w in ForceIgnoreWords)
            if (text.Contains(w)) return (false, new AiTodoResult());
        foreach (var w in ScoreWords)
            if (text.Contains(w)) return (false, new AiTodoResult());

        // 找关键词
        string? matched = ForceTodoWords.FirstOrDefault(w => text.Contains(w));
        if (matched is null)
            return (false, new AiTodoResult());

        // 判定类型
        string taskType = matched switch
        {
            "签到" or "打卡" or "见面课" or "卫生检查" or "值日" => "checkin",
            "考试" or "测验" or "期末" or "期中" or "体测" => "exam",
            "作业" or "复习" or "预习" or "提交" or "上交" or "交作业" or "答辩" => "homework",
            "会议" or "讲座" or "报名" or "宣讲" or "培训" or "面试" => "reply",
            _ => "general"
        };

        // 优先级：考试/紧急/今天截止 → high
        string priority = "low";
        if (taskType == "exam" || text.Contains("紧急") || text.Contains("今天") || text.Contains("今天截止"))
            priority = "high";
        else if (text.Contains("明天") || text.Contains("截止") || taskType == "homework")
            priority = "mid";

        // 解析时间
        string dueAt = TimeParser.Parse(text);

        // 提取地点（教室/会议室/图书馆/线上会议号）
        string location = ExtractLocation(text);

        // 生成标题：取通知标题，过长截断
        string title = note.Title.Length > 20 ? note.Title[..20] : note.Title;
        if (string.IsNullOrWhiteSpace(title)) title = matched;

        return (true, new AiTodoResult
        {
            HasTodo = true,
            Title = title,
            TaskType = taskType,
            Priority = priority,
            DueAt = dueAt,
            Location = location,
            Description = note.Content.Length > 60 ? note.Content[..60] + "…" : note.Content
        });
    }

    private static string ExtractLocation(string text)
    {
        var m = LocationRe().Match(text);
        if (!m.Success) return "";
        var loc = m.Value.Trim();
        return loc.Length > 30 ? loc[..30] : loc;
    }

    [GeneratedRegex(@"[\u4e00-\u9fa5A-Za-z0-9]{0,8}(?:教学楼|教|楼|教室|会议室|图书馆|报告厅|礼堂|操场|线上会议|腾讯会议|钉钉|Zoom)[\u4e00-\u9fa5A-Za-z0-9\-]{0,10}")]
    private static partial Regex LocationRe();
}
