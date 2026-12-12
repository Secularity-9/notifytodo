package com.example.notifyforwarder

import android.content.Context
import java.util.Calendar
import java.util.Locale

/**
 * v8.2 过期自动清理器（纯本地，零联网）。
 *
 * 职责：把「截止/开始时间已过」的**未完成**待办与日程自动软删除（可到回收站恢复）。
 *
 * 设计底线（务必保持）：
 * - 只清「未完成 + 有明确时间 + 时间已过 + 超过宽限期」的条目；已完成待办保留给复盘/历史；
 * - v8.12.0：**系统日历事件一律保留**——日历是长期档案，过期清理只软删 APP 内记录，
 *   不调用任何 CalendarContract 删除；用户以后仍能在系统日历里查到历史安排；
 * - 软删除用 [AppDatabase.softDeleteXxx] 只打标记，绝不调用 `deleteTodo`——
 *   后者会级联物理删关联日程，导致日程无法恢复；
 * - 待办与日程各自按自身时间独立判断，互不连带：过期待办不会删掉它未来时间的关联日程；
 * - 默认每天最多自动执行一次（[LocalConfig.lastExpiryCleanDate] 去重），可在设置里开关与调宽限期；
 * - 清理后重排 APP 提醒，避免已软删事项继续响铃。
 */
object ExpiryCleaner {

    data class Result(
        val todosCleaned: Int = 0,
        val schedulesCleaned: Int = 0
    ) {
        val total: Int get() = todosCleaned + schedulesCleaned
    }

    /**
     * 执行过期清理。
     * @param force 为 true 时忽略「每天一次」去重（用于回收站/手动触发）
     * @param nowMillis 注入当前时间便于验算；默认取系统时间
     */
    fun run(
        context: Context,
        db: AppDatabase,
        config: LocalConfig,
        force: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): Result {
        if (!config.autoCleanExpired && !force) return Result()
        val today = TimeUtil.dateStr(java.util.Date(nowMillis))
        if (!force && config.lastExpiryCleanDate == today) return Result()

        // 截止边界 = 现在 - 宽限期；早于该时间的视为「过期且已过宽限」
        val cutoffMillis = nowMillis - config.expiryGraceHours * 60L * 60L * 1000L
        val cutoffIso = TimeUtil.iso(java.util.Date(cutoffMillis))

        var todoCount = 0
        var scheduleCount = 0

        // 1) 过期未完成的待办（queryOverdueTodos 内部限定 status=pending + due_at<cutoff + deleted=0）
        val overdueTodos = db.queryOverdueTodos(cutoffIso)
        for (t in overdueTodos) {
            // v8.12.0：只软删本地待办，系统日历事件保留（长期档案）
            db.softDeleteTodoOnly(t.id)
            // v8.13.0：常驻通知划不掉，事项移入回收站时必须主动清通知
            NotificationHelper.cancelReminder(context, t.id)
            todoCount++
        }

        // 2) 过期日程（开始时间已过 + 未软删）
        val expiredSchedules = db.queryExpiredSchedules(cutoffIso)
        for (s in expiredSchedules) {
            // v8.12.0：只软删本地日程，不删系统日历事件
            db.softDeleteScheduleOnly(s.id)
            // v8.13.0：只清这一条被软删日程的常驻通知，不级联、不触碰日历
            NotificationHelper.cancelReminder(context, s.id)
            scheduleCount++
        }

        if (todoCount + scheduleCount > 0) {
            // 已软删事项不再进入 APP 提醒候选
            ReminderScheduler.rescheduleAll(context)
        }
        if (todoCount + scheduleCount > 0 || !force) {
            config.lastExpiryCleanDate = today
        }
        return Result(todoCount, scheduleCount)
    }

    /** 供「我的 → 清理设置」显示的边界说明文本 */
    fun graceLabel(hours: Int): String = when {
        hours <= 0 -> "过期即清理"
        hours < 24 -> "过期 $hours 小时后清理"
        else -> "过期 ${hours / 24} 天后清理"
    }

    /** 当天日期（供验算/UI，避免各处重复 formatting） */
    fun todayOf(nowMillis: Long): String =
        TimeUtil.dateStr(java.util.Date(nowMillis))
}
