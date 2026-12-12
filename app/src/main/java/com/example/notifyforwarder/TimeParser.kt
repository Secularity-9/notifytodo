package com.example.notifyforwarder

import java.util.Calendar
import java.util.Locale

/**
 * 相对时间解析引擎（由电脑端 time_parser.py 移植，逻辑保持一致）。
 *
 * 以通知接收时间为基准，把中文相对时间表达折算为绝对 Calendar：
 * - 绝对日期：X月X日 / X月X号 / X-X；
 * - 相对日：今天 / 明天 / 后天 / 大后天 / 昨天；
 * - 周几：周三 / 星期五 / 下周三 / 下周（默认下周一）；
 * - 钟点：晚上8点 / 下午3点半 / 9:30 / 22点15分；
 * - 组合：明天下午3点 / 截止11月20日18点 / 下周三上午10点。
 *
 * 设计约定：时间已过不自动顺延，按解析出的当日绝对时间存储，
 * 若已过则自然计入「逾期」（与电脑端一致）。
 */
class TimeParser {

    private val relativeDayMap = mapOf(
        "今天" to 0, "今日" to 0, "当日" to 0,
        "今晚" to 0, "今早" to 0,
        "明天" to 1, "明日" to 1, "明晚" to 1, "明早" to 1,
        "大后天" to 3, "后天" to 2,
        "昨天" to -1, "昨日" to -1, "昨晚" to -1
    )

    // datetime.weekday()：周一=0 ... 周日=6
    private val weekdayMap = mapOf(
        "一" to 0, "二" to 1, "三" to 2, "四" to 3,
        "五" to 4, "六" to 5, "日" to 6, "天" to 6
    )

    // 长词放前面，避免「大后天」被「后天」截断
    private val relativeDayRegex = Regex(
        "今天|今日|当日|今晚|今早|明天|明日|明晚|明早|大后天|后天|昨晚|昨天|昨日"
    )
    private val weekdayRegex = Regex("""(下?)\s*(?:周|星期|礼拜)\s*([一二三四五六日天])""")
    private val nextWeekRegex = Regex("""下\s*(?:周|星期|礼拜)(?![一二三四五六日天])""")
    private val monthDayRegex = Regex("""(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]?""")
    // v5.6：带年份的绝对日期（2026年12月22日 / 2026-12-22 / 2026/12/22）优先于月日解析
    private val yearMonthDayRegex = Regex("""(\d{4})\s*[年/-]\s*(\d{1,2})\s*[月/-]\s*(\d{1,2})\s*[日号]?""")
    // v5.6：时间段「8-10点 / 14-16时」里的数字对不能当月日——后面紧跟 点/时/分/:/：/半 时排除，
    // 交给钟点解析处理，避免「8-10点开会」被误判成 8 月 10 日。
    private val monthDayDashRegex = Regex("""(?<!\d)(\d{1,2})\s*[-/]\s*(\d{1,2})(?![\d:：点时半])""")
    private val dayOnlyRegex = Regex("""(\d{1,2})\s*[日号](?!\s*[点分:：])""")
    private val clockRegex = Regex(
        """(?<period>凌晨|上午|中午|下午|傍晚|晚上|夜里)?\s*(?<hour>\d{1,2})\s*(?<sep>[:：点时])\s*(?<minute>\d{1,2})?\s*(?<half>半|分)?"""
    )
    /** v3.5 新增：中文数字钟点，如「八点半」「十点」「十一点半」 */
    private val chineseClockRegex = Regex(
        """(?<cn>[零一二三四五六七八九十]{1,3})\s*[点时]\s*(?<half>半|分)?"""
    )

    companion object {
        fun now(): Calendar = Calendar.getInstance(Locale.CHINA)
    }

    /**
     * 解析文本中的时间表达，返回绝对时间；无时间表达返回 null。
     * 解析优先级：绝对月日 > 相对日 > 下周X/周X > 下周 > X号 > 仅钟点（今天）。
     */
    fun parseRelative(text: String, base: Calendar): Calendar? {
        if (text.isBlank()) return null
        val (datePart, dateEnd) = parseDatePart(text, base) ?: return null

        val result = datePart.clone() as Calendar
        val (hour, minute, clockFound) = parseClockPart(text)
        if (clockFound) {
            result.set(Calendar.HOUR_OF_DAY, hour)
            result.set(Calendar.MINUTE, minute)
        } else {
            // 未解析出钟点：看日期之后的文本有没有时辰词（如「晚上」→ 20 点）
            val tail = if (dateEnd <= text.length) text.substring(dateEnd) else ""
            result.set(Calendar.HOUR_OF_DAY, defaultHourFromPeriod(tail))
            result.set(Calendar.MINUTE, 0)
        }
        result.set(Calendar.SECOND, 0)
        result.set(Calendar.MILLISECOND, 0)
        return result
    }

    /** 是否含任何可识别的时间表达（用于 C/B 分类快速判断） */
    fun hasTimeExpression(text: String): Boolean {
        if (text.isBlank()) return false
        return relativeDayRegex.containsMatchIn(text)
            || weekdayRegex.containsMatchIn(text)
            || nextWeekRegex.containsMatchIn(text)
            || monthDayRegex.containsMatchIn(text)
            || yearMonthDayRegex.containsMatchIn(text)
            || monthDayDashRegex.containsMatchIn(text)
            || clockRegex.containsMatchIn(text)
            || chineseClockRegex.containsMatchIn(text)
            || dayOnlyRegex.containsMatchIn(text)
            || text.contains("截止")
    }

    // ------------------------------------------------------------------
    // 内部 helpers
    // ------------------------------------------------------------------
    /** 返回 (零点日期, 日期表达式结束位置) */
    private fun parseDatePart(text: String, base: Calendar): Pair<Calendar, Int>? {
        // 0) v5.6：带年份绝对日期优先（2026年12月22日 / 2026-12-22）
        yearMonthDayRegex.find(text)?.let { m ->
            val year = m.groupValues[1].toIntOrNull() ?: return@let
            if (year in 2000..2100) {
                return buildMonthDay(
                    m.groupValues[2].toIntOrNull() ?: 0,
                    m.groupValues[3].toIntOrNull() ?: 0,
                    base,
                    year
                ) to m.range.last + 1
            }
        }
        // 1) 绝对月日：X月X日 / X-X
        monthDayRegex.find(text)?.let { m ->
            return buildMonthDay(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                base
            ) to m.range.last + 1
        }
        monthDayDashRegex.find(text)?.let { m ->
            return buildMonthDay(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                base
            ) to m.range.last + 1
        }

        // 2) 周几优先：周六 / 下周三。
        // 比「明晚」等相对日更明确，例如「周六20:30（明晚八点半）」应以「周六」为准，
        // 否则当今天不是周五时，括号里的补充说明会把日期算错一天。
        weekdayRegex.find(text)?.let { m ->
            val prefix = m.groupValues[1]
            val target = weekdayMap[m.groupValues[2]] ?: 0
            val current = (base.get(Calendar.DAY_OF_WEEK) + 5) % 7 // 周一=0
            var delta = (target - current + 7) % 7
            if (prefix.contains("下")) {
                // 下周一 + target 天，必定落在下一自然周
                delta = 7 - current + target
            }
            val c = base.clone() as Calendar
            c.add(Calendar.DAY_OF_MONTH, delta)
            zeroTime(c)
            return c to m.range.last + 1
        }

        // 3) 相对日：今天/明天/明晚/后天/昨天
        relativeDayRegex.find(text)?.let { m ->
            val c = base.clone() as Calendar
            c.add(Calendar.DAY_OF_MONTH, relativeDayMap[m.value] ?: 0)
            zeroTime(c)
            return c to m.range.last + 1
        }

        // 4) 单独的「下周」→ 下周一
        nextWeekRegex.find(text)?.let { m ->
            val current = (base.get(Calendar.DAY_OF_WEEK) + 5) % 7
            val c = base.clone() as Calendar
            c.add(Calendar.DAY_OF_MONTH, 7 - current)
            zeroTime(c)
            return c to m.range.last + 1
        }

        // 5) 仅「X号」→ 当月 X 号（不顺延）
        dayOnlyRegex.find(text)?.let { m ->
            val dayNum = m.groupValues[1].toIntOrNull() ?: 0
            if (dayNum in 1..31) {
                val c = base.clone() as Calendar
                zeroTime(c)
                c.set(Calendar.DAY_OF_MONTH, dayNum)
                // 防止 2 月 30 日被 Calendar 静默滚到下个月
                if (c.get(Calendar.DAY_OF_MONTH) == dayNum) return c to m.range.last + 1
            }
        }

        // 6) 无日期但有时辰/钟点 → 默认今天
        if (clockRegex.containsMatchIn(text)) {
            val c = base.clone() as Calendar
            zeroTime(c)
            return c to 0
        }
        return null
    }

    /**
     * 构造月日日期；年份优先取显式给出的 year，否则取基准年。
     * 仅当未显式指定年份时，才对「已过去超过半年」的日期顺延到明年。
     */
    private fun buildMonthDay(month: Int, day: Int, base: Calendar, year: Int? = null): Calendar {
        val c = base.clone() as Calendar
        zeroTime(c)
        if (month in 1..12 && day in 1..31) {
            if (year != null) c.set(Calendar.YEAR, year)
            c.set(Calendar.MONTH, month - 1)
            c.set(Calendar.DAY_OF_MONTH, day)
            if (c.get(Calendar.MONTH) != month - 1 || c.get(Calendar.DAY_OF_MONTH) != day) {
                val fallback = base.clone() as Calendar
                zeroTime(fallback)
                return fallback
            }
            if (year == null) {
                val baseZero = base.clone() as Calendar
                zeroTime(baseZero)
                val diffDays = (c.timeInMillis - baseZero.timeInMillis) / 86_400_000L
                if (diffDays < -180) c.add(Calendar.YEAR, 1)
            }
        }
        return c
    }

    /** 返回 (小时, 分钟, 是否找到) */
    private fun parseClockPart(text: String): Triple<Int, Int, Boolean> {
        // 1) 阿拉伯数字钟点（原有逻辑）：20:30 / 晚上8点 / 下午3点半
        val m = clockRegex.find(text)
        if (m != null) {
            val period = m.groups["period"]?.value ?: ""
            var hour = m.groups["hour"]?.value?.toIntOrNull() ?: return Triple(0, 0, false)
            val minuteStr = m.groups["minute"]?.value
            val half = m.groups["half"]?.value ?: ""
            val minute = if (!minuteStr.isNullOrBlank()) (minuteStr.toIntOrNull() ?: 0)
            else if (half == "半") 30 else 0

            if (period in setOf("下午", "晚上", "傍晚", "夜里") && hour < 12) hour += 12
            else if (period == "中午" && hour < 11) hour += 12

            if (hour > 23 || minute > 59) return Triple(0, 0, false)
            return Triple(hour, minute, true)
        }

        // 2) v3.5 新增：中文数字钟点，如「明晚八点半」「晚上十点」
        val cm = chineseClockRegex.find(text) ?: return Triple(0, 0, false)
        var hour = chineseNumberToInt(cm.groups["cn"]?.value ?: "") ?: return Triple(0, 0, false)
        val half = cm.groups["half"]?.value ?: ""
        val minute = if (half == "半") 30 else 0
        // 取钟点前若干字符判断上下午：「明晚八点半」→ 含「晚」，8 点补成 20 点
        val before = if (cm.range.first > 0) text.substring(0, cm.range.first).takeLast(6) else ""
        if ((before.contains("晚") || before.contains("下午") || before.contains("傍晚")) && hour < 12) {
            hour += 12
        }
        if (hour > 23 || minute > 59) return Triple(0, 0, false)
        return Triple(hour, minute, true)
    }

    /** 中文数字转整数：一~九 / 十 / 十一~十九 / 二十~九十九 */
    private fun chineseNumberToInt(s: String): Int? {
        if (s.isEmpty()) return null
        if (s == "十") return 10
        if (s.startsWith("十")) {
            val d = cnDigit(s.substring(1)) ?: return null
            return 10 + d
        }
        if (s.contains("十")) {
            val parts = s.split("十")
            val tens = cnDigit(parts[0]) ?: return null
            val ones = if (parts[1].isEmpty()) 0 else cnDigit(parts[1]) ?: return null
            return tens * 10 + ones
        }
        return cnDigit(s)
    }

    private fun cnDigit(c: String): Int? = when (c) {
        "零" -> 0; "一" -> 1; "二" -> 2; "三" -> 3; "四" -> 4
        "五" -> 5; "六" -> 6; "七" -> 7; "八" -> 8; "九" -> 9
        else -> null
    }

    /** 未明确钟点但有时辰词时，给出代表性小时 */
    private fun defaultHourFromPeriod(text: String): Int = when {
        "晚上" in text || "夜里" in text -> 20
        "下午" in text || "傍晚" in text -> 15
        "中午" in text -> 12
        "上午" in text || "早上" in text || "凌晨" in text -> 9
        else -> 0
    }

    private fun zeroTime(c: Calendar) {
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
    }
}
