package com.example.notifyforwarder

import android.content.Context
import java.util.Date

/**
 * v8.11.4：已完成待办自动清理器（纯本地，零联网）。
 *
 * 与 [ExpiryCleaner] 严格分离，职责不重叠：
 * - ExpiryCleaner：清「过期未完成」的待办/日程（v8.12.0 起也不再清系统日历事件，日历一律长期保留）；
 * - 本清理器：只清「已完成 + 完成时间超过保留期（默认 3 天）」的待办，
 *   **绝不碰系统日历事件，也绝不碰 schedules 日程表**（用户明确要求「日历中保存着」）。
 *
 * 设计底线（务必保持）：
 * - 只软删 todos.deleted=1（可到「我的 → 回收站」恢复），
 *   绝不调用 db.deleteTodo——后者会级联物理删关联日程，导致日历/日程丢失；
 * - 只处理 status=done 且 completed_at 非空且早于 cutoff 的记录；
 *   老数据里没有完成时间的不纳入，避免误删；
 * - 默认每天最多自动执行一次（[LocalConfig.lastDoneCleanDate] 去重），可在清理设置里开关与调天数；
 * - 本清理器不访问日历、不写日程表，无异常降级路径。
 */
object DoneTodoCleaner {

    data class Result(val todosCleaned: Int = 0)

    /**
     * 执行已完成待办清理。
     * @param force 为 true 时忽略「每天一次」去重（用于清理设置里手动触发）
     * @param nowMillis 注入当前时间便于验算；默认取系统时间
     */
    fun run(
        context: Context,
        db: AppDatabase,
        config: LocalConfig,
        force: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): Result {
        if (!config.autoCleanDoneTodos && !force) return Result()
        val today = TimeUtil.dateStr(Date(nowMillis))
        if (!force && config.lastDoneCleanDate == today) return Result()

        val cutoffMillis = nowMillis - config.doneTodoRetentionDays * 24L * 60L * 60L * 1000L
        val cutoffIso = TimeUtil.iso(Date(cutoffMillis))

        // 只查已完成的待办；日历事件与 schedules 日程表完全不读不写
        val oldDone = db.queryDoneTodosCompletedBefore(cutoffIso)
        for (t in oldDone) {
            db.softDeleteTodoOnly(t.id)
            // v8.13.0：常驻通知划不掉，已完成待办移入回收站时同步清通知；不碰日历与日程
            NotificationHelper.cancelReminder(context, t.id)
        }

        if (oldDone.isNotEmpty() || !force) {
            config.lastDoneCleanDate = today
        }
        return Result(oldDone.size)
    }

    /** 供「我的 → 清理设置」显示的保留期说明文本 */
    fun retentionLabel(days: Int): String =
        "完成后保留 $days 天，超期移入回收站（日历与日程保留）"
}
