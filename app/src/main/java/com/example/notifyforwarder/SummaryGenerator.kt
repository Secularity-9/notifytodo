package com.example.notifyforwarder

/**
 * 每日总结生成器（源自用户提供的 SummaryGenerator 设计，适配现有 SQLite 架构）。
 *
 * 【修复已删除待办混入总结的核心】
 * 所有统计 / 展示 / 提醒入口一律走 db.getVisibleTodos()（内部 WHERE deleted=0），
 * 绝不直接读全量表；只有「已剔除 N 条」的计数才调用 countDeletedTodos()。
 * ReviewGenerator 的完整复盘与晚间播报也通过本类取数，口径完全一致。
 *
 * 纯本地运行，不联网、不依赖第三方库。
 */
object SummaryGenerator {

    data class Summary(
        val lines: List<String>,
        val excludedDeleted: Int,
        val activeCount: Int
    )

    /** 统一取数入口：ReviewGenerator 的完整复盘 / 晚间播报也只拿可见项 */
    fun visibleTodos(db: AppDatabase): List<TodoRecord> = db.getVisibleTodos()
    fun visibleSchedules(db: AppDatabase): List<ScheduleRecord> = db.getVisibleSchedules()

    /** 只取可见（未删除）待办与日程构建总结 */
    fun build(db: AppDatabase): Summary {
        val todos = db.getVisibleTodos()
        val schedules = db.getVisibleSchedules()

        val lines = mutableListOf<String>()
        val order = mapOf(Priority.HIGH to 0, Priority.MID to 1, Priority.LOW to 2)
        todos.sortedBy { order[it.priority] ?: 9 }.forEach { t ->
            val due = if (t.dueAt.isNotBlank()) TimeUtil.displayShort(t.dueAt) else "无明确时间"
            val done = if (t.status == TodoStatus.DONE) "（已完成）" else ""
            lines.add("· [${TaskType.shortLabel(t.taskType)}] ${AppSource.label(t.sourceApp)}：${t.title} — $due$done")
        }
        if (todos.isEmpty()) lines.add("今日暂无活跃待办，享受空闲时光 🌿")

        if (schedules.isNotEmpty()) {
            lines.add("")
            lines.add("🗓 日程（${schedules.size}）")
            schedules.forEach { s ->
                lines.add("· ${TimeUtil.displayShort(s.startAt)}  ${s.title}")
            }
        }

        return Summary(lines, db.countDeletedTodos(), todos.size)
    }

    /** 生成给 UI 展示的完整文本（含「已剔除」提示） */
    fun buildForUi(db: AppDatabase): String {
        val s = build(db)
        return buildString {
            append("📋 待办与日程汇总\n")
            append(s.lines.joinToString("\n"))
            append("\n\n✅ 已自动剔除 ${s.excludedDeleted} 条已删除待办，")
            append("不再参与总结、统计与提醒。")
        }
    }
}
