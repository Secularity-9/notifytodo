package com.example.notifyforwarder

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 今日复盘生成器（用户重点功能，由电脑端 review.py 移植）。
 *
 * 统计口径：
 * - 已完成待办：status=done 且 完成日期 = 复盘日；
 * - 逾期待办：status=pending 且 截止时间 < 当前时间；
 * - 明天任务：截止在明天的待办 + 日程安排在明天的日程（按标题去重）。
 *
 * 文本结构与电脑端完全一致，便于一键复制后粘贴到任意地方。
 */
class ReviewGenerator(private val db: AppDatabase) {
    // v4.5：所有统计统一经 SummaryGenerator 取可见数据（getVisibleTodos 内部剔除已删除项）
    private val summary = SummaryGenerator

    fun generate(reviewDateStr: String, nowIso: String): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val date = try { sdf.parse(reviewDateStr) ?: Date() } catch (e: Exception) { Date() }

        val tomorrowCal = Calendar.getInstance(Locale.CHINA).apply {
            time = date
            add(Calendar.DAY_OF_MONTH, 1)
        }
        val tomorrowStr = sdf.format(tomorrowCal.time)
        val dayAfterCal = Calendar.getInstance(Locale.CHINA).apply {
            time = tomorrowCal.time
            add(Calendar.DAY_OF_MONTH, 1)
        }
        val tomorrowStart = "${tomorrowStr}T00:00:00"
        val tomorrowEnd = "${sdf.format(dayAfterCal.time)}T00:00:00"

        // 三类统计：统一走 SummaryGenerator 的可见数据（已删除待办在源头剔除）
        val visibleTodos = summary.visibleTodos(db)
        val visibleSchedules = summary.visibleSchedules(db)
        val done = visibleTodos.filter {
            it.status == TodoStatus.DONE && it.completedAt.startsWith(reviewDateStr)
        }
        val overdue = visibleTodos.filter {
            it.status == TodoStatus.PENDING && it.dueAt.isNotBlank() && it.dueAt < nowIso
        }
        val tomorrowTodos = visibleTodos.filter {
            it.status == TodoStatus.PENDING && it.dueAt >= tomorrowStart && it.dueAt < tomorrowEnd
        }
        val tomorrowSchedules = visibleSchedules.filter {
            it.startAt >= tomorrowStart && it.startAt < tomorrowEnd
        }

        val lines = mutableListOf<String>()
        lines.add("今日复盘 $reviewDateStr")
        lines.add("")

        // ✅ 已完成
        lines.add("✅ 已完成待办")
        if (done.isEmpty()) {
            lines.add("无")
        } else {
            for (t in done) lines.add("- ${t.title.trim().ifEmpty { "未命名待办" }}")
        }
        lines.add("")

        // ⚠️ 逾期
        lines.add("⚠️ 逾期待办")
        if (overdue.isEmpty()) {
            lines.add("无")
        } else {
            for (t in overdue) {
                val title = t.title.trim().ifEmpty { "未命名待办" }
                val due = TimeUtil.display(t.dueAt)
                lines.add(if (due.isEmpty()) "- $title" else "- $title（截止 $due）")
            }
        }
        lines.add("")

        // 📅 明天任务（待办 + 日程，按标题去重）
        lines.add("📅 明天任务")
        val tomorrowLines = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (t in tomorrowTodos) {
            val title = t.title.trim()
            if (title.isEmpty() || !seen.add(title)) continue
            val whenStr = TimeUtil.display(t.dueAt)
            tomorrowLines.add(if (whenStr.isEmpty()) "- $title" else "- $title（$whenStr）")
        }
        for (s in tomorrowSchedules) {
            val title = s.title.trim()
            if (title.isEmpty() || !seen.add(title)) continue
            val whenStr = TimeUtil.display(s.startAt)
            tomorrowLines.add(if (whenStr.isEmpty()) "- $title" else "- $title（$whenStr）")
        }
        if (tomorrowLines.isEmpty()) lines.add("无") else lines.addAll(tomorrowLines)

        return lines.joinToString("\n")
    }

    /**
     * v4.1 晚间播报：给用户「每天该干的事」的精简清单，直接推到通知栏。
     * 与完整复盘分开：这里以「明天安排」为主，附「今天还没做完」，
     * 让用户在锁屏 / 下拉通知栏时不用点进 APP 就能看到日程与待办。
     */
    fun generateNightlyBrief(reviewDateStr: String, nowIso: String): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        val date = try { sdf.parse(reviewDateStr) ?: Date() } catch (e: Exception) { Date() }

        val tomorrowCal = Calendar.getInstance(Locale.CHINA).apply {
            time = date
            add(Calendar.DAY_OF_MONTH, 1)
        }
        val tomorrowStr = sdf.format(tomorrowCal.time)
        val dayAfterCal = Calendar.getInstance(Locale.CHINA).apply {
            time = tomorrowCal.time
            add(Calendar.DAY_OF_MONTH, 1)
        }
        val tomorrowStart = "${tomorrowStr}T00:00:00"
        val tomorrowEnd = "${sdf.format(dayAfterCal.time)}T00:00:00"

        // v4.5：晚间播报同样只取可见项（已删除待办绝不出现在通知栏播报里）
        val tomorrowTodos = summary.visibleTodos(db).filter {
            it.status == TodoStatus.PENDING && it.dueAt >= tomorrowStart && it.dueAt < tomorrowEnd
        }
        val tomorrowSchedules = summary.visibleSchedules(db).filter {
            it.startAt >= tomorrowStart && it.startAt < tomorrowEnd
        }
        val pending = summary.visibleTodos(db).filter { it.status == TodoStatus.PENDING }.take(100)

        val lines = mutableListOf<String>()
        lines.add("🌙 晚间播报 · ${tomorrowStr} 明天安排")

        lines.add("")
        lines.add("【明天的日程 / 待办】")
        val seen = mutableSetOf<String>()
        val taskLines = mutableListOf<String>()
        for (s in tomorrowSchedules) {
            val title = s.title.trim()
            if (title.isEmpty() || !seen.add(title)) continue
            val whenStr = TimeUtil.displayShort(s.startAt)
            taskLines.add(if (whenStr.isEmpty()) "- $title" else "- $whenStr  $title")
        }
        for (t in tomorrowTodos) {
            val title = t.title.trim()
            if (title.isEmpty() || !seen.add(title)) continue
            val whenStr = TimeUtil.displayShort(t.dueAt)
            taskLines.add(if (whenStr.isEmpty()) "- $title" else "- $whenStr  $title")
        }
        if (taskLines.isEmpty()) lines.add("无") else lines.addAll(taskLines)

        lines.add("")
        lines.add("【今天还没做完】")
        if (pending.isEmpty()) {
            lines.add("无，今天都完成了 👍")
        } else {
            for (t in pending.take(20)) {
                val title = t.title.trim().ifEmpty { "未命名待办" }
                val due = if (t.dueAt.isNotBlank()) "（截止 ${TimeUtil.displayShort(t.dueAt)}）" else ""
                lines.add("- $title$due")
            }
            if (pending.size > 20) lines.add("……另有 ${pending.size - 20} 项，点开查看")
        }
        return lines.joinToString("\n")
    }
}
