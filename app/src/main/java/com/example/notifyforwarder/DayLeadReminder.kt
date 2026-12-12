package com.example.notifyforwarder

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v8.14.15：天级提前提醒引擎（APP 通知栏，不依赖系统日历）。
 *
 * - 每条待办 / 日程可在编辑页单独设「提前 N 天每天提醒」：从提前第 N 天起每天响一次，
 *   直到最后 1 天，文案带「最后期限 / 截止」；
 * - 未单独设置时回落到类别默认（见 [leadsFor]）：考试提前 1 天、作业/互评提前 2 天和 1 天；
 * - 设为关闭（[LeadDaysConfig.OFF]）则该条不参与天级提醒。
 *
 * 触发：复用 AlarmReceiver 的 1 分钟扫描（DayLeadReminder.scan），
 * 幂等键 = 类型 + 事项id + 提前天数 + 自然日，存 SharedPreferences("day_lead_state")，
 * 确保同一天不重复响、完成后不再响、进程重启不丢状态。
 */
object DayLeadReminder {

    private const val PREFS = "day_lead_state"
    private const val KEY_SENT = "sent"
    /** v8.14.15：覆盖最大 lead=7 天 + 1 天缓冲（原 3 天不够） */
    private const val MAX_SCAN_DAYS = 7L

    /** 各类别的默认提前天数（未单独设置时使用；不接系统日历的 prepReminderDays） */
    fun leadsFor(category: String): IntArray = when (category) {
        TaskType.EXAM -> intArrayOf(1)
        TaskType.HOMEWORK -> intArrayOf(2, 1)
        TaskType.PEER_REVIEW -> intArrayOf(2, 1)
        else -> intArrayOf()
    }

    /**
     * v8.14.15：某条事项实际生效的提前天数序列（从大到小）。
     * 用户在编辑页设了 N（1..7）→ 从 N 到 1 每天；关闭 → 空；未设置 → 类别默认。
     */
    fun effectiveLeads(
        context: Context, kind: String, id: Long, category: String
    ): IntArray {
        val days = if (kind == QuickActionReceiver.KIND_SCHEDULE)
            LeadDaysConfig.getScheduleLeadDays(context, id)
        else
            LeadDaysConfig.getTodoLeadDays(context, id)
        return when {
            days == LeadDaysConfig.OFF -> intArrayOf()
            days in 1..LeadDaysConfig.MAX -> (days downTo 1).toList().toIntArray()
            else -> leadsFor(category)
        }
    }

    /** 通知 ID 落在 11000..11999：待办 11000..11499，日程 11500..11999 */
    private fun notificationIdFor(kind: String, itemId: Long, lead: Int): Int {
        val base = if (kind == QuickActionReceiver.KIND_SCHEDULE) 11500 else 11000
        return base + (itemId % 250L).toInt() * 2 + (lead % 2)
    }

    /**
     * 扫描未来 7 天内到期的未完成待办与日程，按实际生效的提前天数决定是否今天提醒。
     * 幂等：同一 (kind, id, lead, 今天) 只响一次。
     */
    fun scan(context: Context, db: AppDatabase, now: Date = Date()) {
        try {
            if (!LocalConfig(context).dayLeadEnabled) return
            val nowIso = TimeUtil.iso(now)
            val endIso = TimeUtil.iso(Date(now.time + MAX_SCAN_DAYS * 24 * 60 * 60 * 1000L))
            val today = TimeUtil.dateStr(now)
            val yesterday = dateShift(today, -1)

            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val sent = (prefs.getStringSet(KEY_SENT, emptySet()) ?: emptySet()).toMutableSet()
            // v8.14.18：是否实际发出过提醒——只有发过才联动刷新常驻卡，避免每分钟空刷。
            var sentAny = false

            // 待办：queryTodosDueBetween 已过滤 deleted=0 且 status=PENDING
            // v8.14.18：去掉旧的 `if (!todo.remindEnabled) continue` 误挡——
            // 天级提前提醒是独立功能（总开关 dayLeadEnabled + 单条 LeadDaysConfig），
            // 用户的「到点提醒」开关不该连带掐死提前 N 天提醒。要单独关这条请设 LeadDaysConfig.OFF。
            for (todo in db.queryTodosDueBetween(nowIso, endIso)) {
                val target = TimeUtil.parse(todo.dueAt) ?: continue
                val dayDiff = daysBetween(today, TimeUtil.dateStr(target))
                val leads = effectiveLeads(context, QuickActionReceiver.KIND_TODO, todo.id, todo.taskType)
                for (lead in leads) {
                    if (dayDiff != lead) continue
                    val key = "todo|${todo.id}|$lead|$today"
                    if (!sent.add(key)) continue       // 今天已响过，跳过
                    prefs.edit().putStringSet(KEY_SENT, sent).apply()
                    val id = notificationIdFor(QuickActionReceiver.KIND_TODO, todo.id, lead)
                    NotificationHelper.showDayLead(
                        context, id,
                        dayLeadTitle(todo.title, todo.taskType, lead),
                        dayLeadBody(todo.dueAt, todo.taskType, lead),
                        QuickActionReceiver.KIND_TODO, todo.id, id
                    )
                    sentAny = true
                }
            }

            // v8.14.15：日程同样参与天级提醒（此前只扫待办）
            // v8.14.18：同样去掉 remindEnabled 误挡，理由同上。
            for (s in db.querySchedulesBetween(nowIso, endIso)) {
                if (s.status != ScheduleStatus.PENDING) continue
                val target = TimeUtil.parse(s.startAt) ?: continue
                val dayDiff = daysBetween(today, TimeUtil.dateStr(target))
                val leads = effectiveLeads(context, QuickActionReceiver.KIND_SCHEDULE, s.id, TaskType.GENERAL)
                for (lead in leads) {
                    if (dayDiff != lead) continue
                    val key = "schedule|${s.id}|$lead|$today"
                    if (!sent.add(key)) continue
                    prefs.edit().putStringSet(KEY_SENT, sent).apply()
                    val id = notificationIdFor(QuickActionReceiver.KIND_SCHEDULE, s.id, lead)
                    NotificationHelper.showDayLead(
                        context, id,
                        dayLeadTitle(s.title, TaskType.GENERAL, lead),
                        dayLeadBody(s.startAt, TaskType.GENERAL, lead),
                        QuickActionReceiver.KIND_SCHEDULE, s.id, id
                    )
                    sentAny = true
                }
            }

            // v8.14.18：发出过提前提醒就联动刷新常驻卡——vivo 状态栏要实时看到
            // 「提前 N 天 / 截止」的倒计时。两张卡都刷（磨砂卡未启用时 refreshIfShown 内部 no-op）。
            if (sentAny) {
                TodoCardNotifier.refresh(context)
                FancyCardTrial.refreshIfShown(context)
            }

            // 裁剪历史键：只保留今天 + 昨天的，避免无限增长
            val kept = sent.filter { key ->
                val keyDay = key.substringAfterLast('|')
                keyDay >= yesterday
            }.toSet()
            if (kept.size != sent.size) prefs.edit().putStringSet(KEY_SENT, kept).apply()
        } catch (_: Exception) {
            // 提醒引擎绝不打断主流程
        }
    }

    /** 两个 yyyy-MM-dd 相差的自然日数（b - a） */
    private fun daysBetween(a: String, b: String): Int {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        return try {
            val da = fmt.parse(a)?.time ?: return 0
            val db = fmt.parse(b)?.time ?: return 0
            Math.round((db - da) / 86_400_000.0).toInt()
        } catch (_: Exception) {
            0
        }
    }

    /** yyyy-MM-dd 前后平移 days 天 */
    private fun dateShift(dateStr: String, days: Int): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
        return try {
            val d = fmt.parse(dateStr) ?: return dateStr
            fmt.format(Date(d.time + days * 86_400_000L))
        } catch (_: Exception) {
            dateStr
        }
    }

    /**
     * v8.14.17：每条提醒都在标题里写明「提前 N 天」——用户反馈此前状态栏看不出这是提前几天的提醒。
     * 最后一天（lead<=1）保留「最后期限 / 截止」语义（历史验算依赖）。
     */
    private fun dayLeadTitle(title: String, category: String, lead: Int): String {
        val action = if (category == TaskType.EXAM) "考试"
        else if (category == TaskType.HOMEWORK || category == TaskType.PEER_REVIEW) "截止"
        else "处理"
        return when {
            lead <= 1 -> "「$title」提前1天·最后期限（明天$action）"
            else -> "「$title」提前 ${lead} 天要$action"
        }
    }

    private fun dayLeadBody(dueIso: String, category: String, lead: Int): String {
        val time = if (dueIso.isBlank()) "时间待定" else TimeUtil.display(dueIso)
        val prefix = if (lead <= 1) "提前1天提醒 · 最后期限 / 截止" else "提前 ${lead} 天提醒"
        var body = "$prefix · $time"
        if (category == TaskType.PEER_REVIEW) body += "\n互评事项，请及时完成"
        // v8.14.17：作业 / 互评的提前提醒写明「该做 + 提前几天」，并引导点通知看事项详情
        if (lead <= 2 && (category == TaskType.HOMEWORK || category == TaskType.PEER_REVIEW)) {
            body += "\n该做的事请及时完成 · 点此通知查看详情"
        }
        return body
    }
}
