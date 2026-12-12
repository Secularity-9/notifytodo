package com.example.notifyforwarder

import java.util.Calendar

/**
 * 教育类通知专属解析器（源自用户提供的 NotificationParser 设计，适配现有项目架构）。
 *
 * 解析顺序：知到 / 中国大学MOOC / 学习通 专属正则优先 → 命中即锁定「高优先级」；
 * 未命中时返回 null，交回现有 AIParser 的通用规则（噪声过滤、社交私信过滤、
 * 时间抽取、C/B/A 分类等全部保留），因此不会削弱 v3.9/v4.0/v4.1 的识别精度。
 *
 * 与用户原版的差异（适配说明）：
 * - 原版用独立数据模型 TodoType/Priority，这里直接复用现有 TaskType/Priority 常量；
 * - 原版「学习通」规则取 groupValues[2]（日期+时间整体）当日期，这里修正为 groupValues[3]；
 * - 纯本地正则，不联网、不依赖任何第三方库。
 */
object NotificationParser {

    data class ParseResult(
        val taskType: String,
        val priority: String,
        val text: String,
        val dueAtMillis: Long?,
        val ruleName: String
    )

    private data class Rule(
        val app: String,
        val regex: Regex,
        val mapper: (MatchResult) -> ParseResult
    )

    private const val DATE = """(\d{1,2}月\d{1,2}日|\d{4}[-/]\d{1,2}[-/]\d{1,2}|今天|明天|后天)"""
    private const val TIME = """(\d{1,2}:\d{2})?"""

    private val RULES = listOf(
        // —— 中国大学MOOC：作业 / 考试 / 测验 截止 ——
        Rule(
            AppSource.MOOC,
            Regex("(作业|考试|测验).*?$DATE\\s*$TIME")
        ) { m ->
            val type = if (m.groupValues[1].contains("考试")) TaskType.EXAM else TaskType.HOMEWORK
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(2), m.groupValues.getOrNull(3)),
                "中国大学MOOC 专属规则"
            )
        },
        // —— 知到：签到 / 打卡 / 作业 / 见面课 ——
        Rule(
            AppSource.ZHIDAO,
            Regex("(签到|打卡|作业|见面课).{0,30}?$DATE")
        ) { m ->
            val kw = m.groupValues[1]
            val type = if (kw.contains("签到") || kw.contains("打卡")) TaskType.CHECKIN else TaskType.HOMEWORK
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(2), null),
                "知到专属规则"
            )
        },
        // —— 学习通：作业 / 签到 / 考试 / 测验 ——
        Rule(
            AppSource.XUEXITONG,
            Regex("(作业|签到|考试|测验).{0,20}?($DATE\\s*$TIME)")
        ) { m ->
            val type = when (m.groupValues[1]) {
                "签到" -> TaskType.CHECKIN
                "考试", "测验" -> TaskType.EXAM
                else -> TaskType.HOMEWORK
            }
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(3), m.groupValues.getOrNull(4)),
                "学习通专属规则"
            )
        },
        // —— 反向语序：日期在前、任务在后（「12月5日签到」「明天…有考试」）——
        Rule(
            AppSource.MOOC,
            Regex("$DATE\\s*$TIME.{0,30}?(作业|考试|测验)")
        ) { m ->
            val type = if (m.groupValues[3].contains("考试")) TaskType.EXAM else TaskType.HOMEWORK
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(1), m.groupValues.getOrNull(2)),
                "中国大学MOOC 专属规则（日期在前）"
            )
        },
        Rule(
            AppSource.ZHIDAO,
            Regex("$DATE.{0,30}?(签到|打卡|作业|见面课)")
        ) { m ->
            val kw = m.groupValues[2]
            val type = if (kw.contains("签到") || kw.contains("打卡")) TaskType.CHECKIN else TaskType.HOMEWORK
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(1), null),
                "知到专属规则（日期在前）"
            )
        },
        Rule(
            AppSource.XUEXITONG,
            Regex("$DATE\\s*$TIME.{0,30}?(作业|签到|考试|测验)")
        ) { m ->
            val type = when (m.groupValues[3]) {
                "签到" -> TaskType.CHECKIN
                "考试", "测验" -> TaskType.EXAM
                else -> TaskType.HOMEWORK
            }
            ParseResult(
                type, Priority.HIGH, m.groupValues[0],
                parseDue(m.groupValues.getOrNull(1), m.groupValues.getOrNull(2)),
                "学习通专属规则（日期在前）"
            )
        }
    )

    /** 主入口：依次尝试该来源的所有专属规则（正向语序 → 反向语序），未命中返回 null 交回通用规则 */
    fun parse(app: String, rawText: String): ParseResult? {
        for (rule in RULES) {
            if (rule.app != app) continue
            val match = rule.regex.find(rawText) ?: continue
            return runCatching { rule.mapper(match) }.getOrNull()
        }
        return null
    }

    /** 日期归一化：把「11月25日 / 2026-11-25 / 今天 / 明天 / 后天」换算为时间戳 */
    private fun parseDue(dateStr: String?, timeStr: String?): Long? {
        if (dateStr.isNullOrBlank()) return null
        val cal = Calendar.getInstance()
        when {
            dateStr == "今天" -> { /* 保持今日 */ }
            dateStr == "明天" -> cal.add(Calendar.DAY_OF_YEAR, 1)
            dateStr == "后天" -> cal.add(Calendar.DAY_OF_YEAR, 2)
            dateStr.contains("月") && dateStr.contains("日") -> {
                val md = Regex("(\\d{1,2})月(\\d{1,2})日").find(dateStr) ?: return null
                cal.set(Calendar.MONTH, md.groupValues[1].toInt() - 1)
                cal.set(Calendar.DAY_OF_MONTH, md.groupValues[2].toInt())
            }
            else -> {
                val ymd = Regex("(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})").find(dateStr) ?: return null
                cal.set(ymd.groupValues[1].toInt(), ymd.groupValues[2].toInt() - 1, ymd.groupValues[3].toInt())
            }
        }
        val hm = timeStr?.let { Regex("(\\d{1,2}):(\\d{2})").find(it) }
        if (hm != null) {
            cal.set(Calendar.HOUR_OF_DAY, hm.groupValues[1].toInt())
            cal.set(Calendar.MINUTE, hm.groupValues[2].toInt())
        } else {
            cal.set(Calendar.HOUR_OF_DAY, 23)
            cal.set(Calendar.MINUTE, 59)
        }
        cal.set(Calendar.SECOND, 0)
        return cal.timeInMillis
    }
}
