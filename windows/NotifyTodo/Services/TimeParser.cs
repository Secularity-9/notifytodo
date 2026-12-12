using System.Globalization;
using System.Text.RegularExpressions;

namespace NotifyTodo.Services;

/// <summary>
/// 时间解析器 —— 从 Android 版 TimeParser.kt 移植。
/// 支持：绝对年月日 / 月日 / 相对日 / 周几 / 下周X / X号 / 钟点 / 中文钟点 / 第几节课。
/// 优先级：绝对年月日 > 月日 > 周几 > 相对日 > 下周 > X号 > 仅钟点。
/// </summary>
public static partial class TimeParser
{
    public static bool HasTimeHint(string text)
    {
        if (string.IsNullOrEmpty(text)) return false;
        return RelativeDayRe().IsMatch(text) || WeekdayRe().IsMatch(text)
            || MonthDayRe().IsMatch(text) || YearMonthDayRe().IsMatch(text)
            || ClockRe().IsMatch(text) || ChineseClockRe().IsMatch(text)
            || DayOnlyRe().IsMatch(text) || PeriodRe().IsMatch(text);
    }

    /// <summary>解析文本里的时间，返回 ISO8601；找不到返回空串。</summary>
    public static string Parse(string text, DateTime? baseTime = null)
    {
        var b = baseTime ?? DateTime.Now;
        if (string.IsNullOrEmpty(text)) return "";

        // 1) 绝对年月日 2026年12月25日 / 2026-12-25
        var ymd = YearMonthDayRe().Match(text);
        if (ymd.Success)
        {
            int y = int.Parse(ymd.Groups[1].Value);
            int mo = int.Parse(ymd.Groups[2].Value);
            int d = int.Parse(ymd.Groups[3].Value);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            return ToIso(SafeDate(y, mo, d, hasClock ? hh : 9, hasClock ? mm : 0));
        }

        // 2) 月日 12月25日 / 12-25
        var md = MonthDayRe().Match(text);
        if (md.Success)
        {
            int mo = int.Parse(md.Groups[1].Value);
            int d = int.Parse(md.Groups[2].Value);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            int year = b.Year;
            if (mo < b.Month) year++; // 已过月份算明年
            return ToIso(SafeDate(year, mo, d, hasClock ? hh : 9, hasClock ? mm : 0));
        }

        // 3) 第几节课优先（当含节次时，节次决定小时，周几决定日期）
        //    "下周三第5-6节" → 14:00，不能被后面的周几规则抢先用 09:00
        var periodFirst = PeriodRe().Match(text);
        if (periodFirst.Success)
        {
            int start = ChineseNumber(periodFirst.Groups[1].Value);
            int hour = start switch { <= 2 => 8, <= 4 => 10, <= 6 => 14, <= 8 => 16, _ => 19 };
            var date = b.Date;
            var wk2 = WeekdayRe().Match(text);
            if (wk2.Success)
            {
                bool nextWeek = !string.IsNullOrEmpty(wk2.Groups[1].Value);
                int target = WeekdayIndex(wk2.Groups[2].Value);
                int current = ((int)b.DayOfWeek + 6) % 7;
                int delta = (target - current + 7) % 7;
                if (nextWeek) delta += 7;
                date = b.Date.AddDays(delta);
            }
            return ToIso(SafeDate(date.Year, date.Month, date.Day, hour, 0));
        }

        // 4) 周几（比相对日优先，例："周六20:30（明晚八点半）"以周六为准）
        var wk = WeekdayRe().Match(text);
        if (wk.Success)
        {
            bool nextWeek = !string.IsNullOrEmpty(wk.Groups[1].Value);
            int target = WeekdayIndex(wk.Groups[2].Value); // 周一=0
            int current = ((int)b.DayOfWeek + 6) % 7;
            int delta = (target - current + 7) % 7;
            if (nextWeek) delta += 7;
            else if (delta == 0) delta = 7; // "周一"当天算本周，这里取最近；如需本周可改0
            var date = b.Date.AddDays(delta);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            return ToIso(SafeDate(date.Year, date.Month, date.Day, hasClock ? hh : 9, hasClock ? mm : 0));
        }

        // 4) 相对日 今天/明天/后天/大后天/昨天
        var rel = RelativeDayRe().Match(text);
        if (rel.Success)
        {
            int delta = RelativeDelta(rel.Value);
            var date = b.Date.AddDays(delta);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            // "截止X日"用 23:59
            bool deadline = Regex.IsMatch(text, @"截止|之前|前提交");
            int hour = hasClock ? hh : (deadline ? 23 : 9);
            int minute = hasClock ? mm : (deadline ? 59 : 0);
            return ToIso(SafeDate(date.Year, date.Month, date.Day, hour, minute));
        }

        // 5) 单独的"下周"→ 下周一
        if (Regex.IsMatch(text, @"下\s*(?:周|星期|礼拜)(?![一二三四五六日天])"))
        {
            int delta = ((int)DayOfWeek.Monday - ((int)b.DayOfWeek + 6) % 7 + 7) % 7 + 7;
            var date = b.Date.AddDays(delta);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            return ToIso(SafeDate(date.Year, date.Month, date.Day, hasClock ? hh : 9, hasClock ? mm : 0));
        }

        // 6) X号 / X日
        var dayOnly = DayOnlyRe().Match(text);
        if (dayOnly.Success)
        {
            int d = int.Parse(dayOnly.Groups[1].Value);
            var clock = ExtractClock(text, out int hh, out int mm, out bool hasClock);
            int mo = b.Month;
            int year = b.Year;
            if (d < b.Day) mo++;
            if (mo > 12) { mo = 1; year++; }
            return ToIso(SafeDate(year, mo, d, hasClock ? hh : 9, hasClock ? mm : 0));
        }

        // 8) 仅钟点 → 今天
        if (ExtractClock(text, out int h2, out int m2, out bool hc))
            return ToIso(SafeDate(b.Year, b.Month, b.Day, h2, m2));

        return "";
    }

    private static bool ExtractClock(string text, out int hour, out int minute, out bool hasClock)
    {
        hour = 9; minute = 0; hasClock = false;
        var m = ClockRe().Match(text);
        if (m.Success)
        {
            hour = int.Parse(m.Groups[1].Value);
            minute = m.Groups[2].Success ? int.Parse(m.Groups[2].Value) : 0;
            hasClock = true;
            return true;
        }
        var cn = ChineseClockRe().Match(text);
        if (cn.Success)
        {
            string period = cn.Groups[1].Value;
            hour = ChineseNumber(cn.Groups[2].Value);
            string minStr = cn.Groups[3].Success ? cn.Groups[3].Value : "";
            minute = minStr.Contains("半") ? 30 : (minStr.Length > 0 ? ChineseNumber(minStr.TrimEnd('分')) : 0);
            if (period.Contains("下午") || period.Contains("晚上") || period.Contains("傍晚") || period.Contains("夜里"))
            { if (hour < 12) hour += 12; }
            hasClock = true;
            return true;
        }
        return false;
    }

    private static int ChineseNumber(string s)
    {
        if (string.IsNullOrEmpty(s)) return 0;
        if (int.TryParse(s, out var n)) return n; // 阿拉伯数字
        return s switch
        {
            "零" => 0, "一" => 1, "二" => 2, "两" => 2, "三" => 3, "四" => 4,
            "五" => 5, "六" => 6, "七" => 7, "八" => 8, "九" => 9, "十" => 10,
            "十一" => 11, "十二" => 12, "十三" => 13, "十四" => 14, "十五" => 15,
            "十六" => 16, "十七" => 17, "十八" => 18, "十九" => 19, "二十" => 20,
            "二十一" => 21, "二十二" => 22, "二十三" => 23,
            _ => 0
        };
    }

    private static int WeekdayIndex(string s) => s switch
    {
        "一" => 0, "二" => 1, "三" => 2, "四" => 3, "五" => 4, "六" => 5,
        "日" => 6, "天" => 6, _ => 0
    };

    private static int RelativeDelta(string s) => s switch
    {
        "今天" or "今日" or "当日" or "今晚" or "今早" => 0,
        "明天" or "明日" or "明晚" or "明早" => 1,
        "后天" => 2, "大后天" => 3,
        "昨天" or "昨日" or "昨晚" => -1,
        _ => 0
    };

    private static DateTime SafeDate(int y, int mo, int d, int h, int mi)
    {
        if (mo < 1) mo = 1; if (mo > 12) mo = 12;
        int maxDay = DateTime.DaysInMonth(y, mo);
        if (d < 1) d = 1; if (d > maxDay) d = maxDay;
        if (h < 0) h = 0; if (h > 23) h = 23;
        if (mi < 0) mi = 0; if (mi > 59) mi = 59;
        return new DateTime(y, mo, d, h, mi, 0);
    }

    private static string ToIso(DateTime dt) => dt.ToString("yyyy-MM-ddTHH:mm:ss", CultureInfo.InvariantCulture);

    // Regexes (compiled for performance)
    [GeneratedRegex(@"今天|今日|当日|今晚|今早|明天|明日|明晚|明早|大后天|后天|昨晚|昨天|昨日")]
    private static partial Regex RelativeDayRe();
    [GeneratedRegex(@"(下?)\s*(?:周|星期|礼拜)\s*([一二三四五六日天])")]
    private static partial Regex WeekdayRe();
    [GeneratedRegex(@"(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?")]
    private static partial Regex MonthDayRe();
    [GeneratedRegex(@"(\d{4})\s*[年/-]\s*(\d{1,2})\s*[月/-]\s*(\d{1,2})\s*[日号]?")]
    private static partial Regex YearMonthDayRe();
    [GeneratedRegex(@"(?<!\d)([01]?\d|2[0-3])\s*[:：]\s*(\d{1,2})")]
    private static partial Regex ClockRe();
    [GeneratedRegex(@"(凌晨|上午|中午|下午|傍晚|晚上|夜里)?\s*([零一二三四五六七八九十\d]{1,3})\s*[点时有]\s*(半|[零一二三四五六七八九十\d]{1,3}\s*分?)?")]
    private static partial Regex ChineseClockRe();
    [GeneratedRegex(@"(\d{1,2})\s*[日号](?!\s*[点分:：])")]
    private static partial Regex DayOnlyRe();
    [GeneratedRegex(@"第\s*([一二三四五六七八九十\d]+)\s*(?:[-~至到]\s*[一二三四五六七八九十\d]+\s*)?节")]
    private static partial Regex PeriodRe();
}
