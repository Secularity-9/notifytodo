package com.example.notifyforwarder

/**
 * v8.13.0：通知栏文案格式化（纯逻辑，无 Android 依赖，便于 Python 脚本忠实验算）。
 *
 * 重要口径：**只用于通知展示，绝不修改数据库里的标题**。
 * 用户抱怨「通知栏内容有限、标题还带来源名字、看不出要表达啥」，
 * 因此这里把来源前缀和冗余空白去掉、把提醒档位挪到标题尾部，
 * 折叠态一眼看清「做什么 + 什么时候」，展开态通过 BigTextStyle 仍能看到全文。
 */
object NoticeFormatter {

    /** 需要一起折叠的空白：ASCII 空白 + 中文全角空格 */
    private val WS = Regex("[ \\t\\n\\r\\f\\v\\u3000]+")

    /** 行首「短词 + 冒号」来源前缀：如「学习通：」「微信：」，冒号前不超过 8 字且不含空白 */
    private val SOURCE_PREFIX = Regex("^([^ \\t\\n\\r\\f\\v\\u3000：:]{1,8})[：:][ \\t\\n\\r\\f\\v\\u3000]*")

    /** 通知展示标题的最大主体长度（超出截断并加省略号） */
    private const val MAX_COMPACT_LENGTH = 18

    /**
     * 精简标题：去来源前缀 → 折叠连续空白 → 超 18 字截断。
     * 仅作用于通知副本，调用方不得把结果写回数据库。
     */
    fun compactTitle(raw: String): String {
        val noPrefix = SOURCE_PREFIX.replace(raw.trim(), "")
        val collapsed = WS.replace(noPrefix, " ").trim()
        return if (collapsed.length > MAX_COMPACT_LENGTH)
            collapsed.take(MAX_COMPACT_LENGTH) + "…"
        else collapsed
    }

    /**
     * 通知标题：考试用 🔴、普通用 ⏰；主体是事项，档位放尾部。
     * 例：`🔴 高数考试 · 距考试还有 30 分钟`、`⏰ 交作业 · 还有 1 小时截止`。
     */
    fun noticeTitle(compact: String, leadLabel: String, isExam: Boolean): String {
        val subject = compact.ifBlank { "待办事项" }
        val lead = leadLabel.trim().ifBlank { "即将到期" }
        return "${if (isExam) "🔴" else "⏰"} $subject · $lead"
    }

    /**
     * 通知正文（一行）：`时间 截止/开始` + 可选 ` · 📍地点`。
     * 没有地点时不带 📍，避免占位符号占掉通知栏宽度。
     */
    fun noticeBody(timeLine: String, location: String?): String {
        val time = WS.replace(timeLine.trim(), " ").trim().ifEmpty { "时间待确认" }
        val place = location?.let { WS.replace(it.trim(), " ").trim() }.orEmpty()
        return if (place.isEmpty()) time else "$time · 📍$place"
    }

    /**
     * BigTextStyle 展开后的全文：原文标题 + 时间 + 地点 + 可选说明，逐行展示。
     * 折叠态精简、展开态完整，兼顾「一眼看清」和「信息不丢」。
     */
    fun longText(rawTitle: String, timeLine: String, location: String?, description: String? = null): String {
        val lines = mutableListOf<String>()
        lines.add(rawTitle.trim().ifEmpty { "未命名事项" })
        lines.add(WS.replace(timeLine.trim(), " ").trim().ifEmpty { "时间待确认" })
        val place = location?.let { WS.replace(it.trim(), " ").trim() }.orEmpty()
        if (place.isNotEmpty()) lines.add("地点：$place")
        val desc = description?.let { WS.replace(it.trim(), " ").trim() }.orEmpty()
        if (desc.isNotEmpty()) lines.add(desc)
        return lines.joinToString("\n")
    }
}
