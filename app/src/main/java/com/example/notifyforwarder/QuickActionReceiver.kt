package com.example.notifyforwarder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Date

/**
 * v8.4 通知栏快捷操作：在到点提醒的通知上直接「完成 / 稍后提醒 / 加日历」，
 * 无需打开 APP。全部本地处理，操作后重排提醒并刷新桌面小组件。
 *
 * 广播为显式组件 + 应用内发送，exported=false，第三方无法伪造。
 */
class QuickActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_TODO
        val id = intent.getLongExtra(EXTRA_ID, -1L)
        if (id < 0) return

        val db = DbProvider.get(context)
        // v8.13.0：条目已在 APP 内删除时，常驻通知可能还挂着；先清通知并拒绝后续动作，
        // 否则 query*ById 不过滤 deleted，会把已删除的日程重新写进系统日历。
        val stillVisible = if (kind == KIND_TODO) db.isTodoVisible(id) else db.isScheduleVisible(id)
        if (!stillVisible) {
            NotificationHelper.cancelReminder(context, id)
            return
        }
        val config = LocalConfig(context)
        when (action) {
            ACTION_DONE -> markDone(context, db, kind, id)
            ACTION_SNOOZE -> snooze(context, db, kind, id)
            ACTION_CALENDAR -> addToCalendar(context, db, kind, id, config)
        }
        WidgetProvider.refresh(context)
    }

    /** 完成：v8.11 恢复 v8.8 能力——日程快捷「完成」是真完成，不再是 snooze 10 分钟 */
    private fun markDone(context: Context, db: AppDatabase, kind: String, id: Long) {
        val now = TimeUtil.iso(Date())
        if (kind == KIND_TODO) {
            db.markTodoDone(id, now)
            db.setTodoRemindStage(id, 9999, now) // 停止后续档位提醒
        } else {
            db.markScheduleDone(id, now)
            db.setScheduleRemindStage(id, 9999, now) // 已完成的日程不再提醒
        }
        NotificationHelper.cancelReminder(context, id)
        ReminderScheduler.rescheduleAll(context)
        // v8.15.0：磨砂卡（独立 ID 4004）不在 rescheduleAll 的刷新范围内，
        // 若用户正在试用磨砂卡，点完成/稍后后单独刷一次，保证卡片实时更新。
        FancyCardTrial.refreshIfShown(context)
    }

    /** 稍后提醒：把时间往后推 10 分钟并重置提醒档位，让周期扫描再次命中 */
    private fun snooze(context: Context, db: AppDatabase, kind: String, id: Long) {
        val now = Date()
        val laterIso = TimeUtil.iso(Date(now.time + SNOOZE_MINUTES * 60_000L))
        val nowIso = TimeUtil.iso(now)
        if (kind == KIND_TODO) {
            val t = db.queryTodoById(id) ?: return
            db.updateTodo(t.copy(dueAt = laterIso, remindStage = 9999, lastRemindedAt = ""))
        } else {
            val s = db.queryScheduleById(id) ?: return
            db.updateSchedule(s.copy(startAt = laterIso, remindStage = 9999, lastRemindedAt = ""))
        }
        NotificationHelper.cancelReminder(context, id)
        ReminderScheduler.rescheduleAll(context)
        FancyCardTrial.refreshIfShown(context) // v8.15.0：磨砂卡实时刷新
    }

    /** 加日历：把这条待办/日程写进系统日历（沿用统一清洗网关） */
    private fun addToCalendar(context: Context, db: AppDatabase, kind: String, id: Long, config: LocalConfig) {
        // v8.13.0：提醒改为 setOngoing(true) 常驻，三个 Action 都必须显式清掉通知，
        // 否则点「加日历」后通知会一直挂着。先 cancel 再处理，保证任何分支都不残留。
        NotificationHelper.cancelReminder(context, id)
        if (!config.autoSyncCalendar) return
        if (kind == KIND_TODO) {
            val t = db.queryTodoById(id) ?: return
            if (t.dueAt.isBlank()) return
            val loc = CalendarData.splitNote(t.note).first
            val desc = CalendarSync.calendarBody(t.title, t.dueAt, loc, t.note)
            val eventId = CalendarSync.autoInsert(context, t.title, t.dueAt, desc, -1, loc)
            if (eventId >= 0) {
                android.widget.Toast.makeText(context, "已加入系统日历", android.widget.Toast.LENGTH_SHORT).show()
            }
        } else {
            val s = db.queryScheduleById(id) ?: return
            if (s.startAt.isBlank()) return
            val eventId = CalendarSync.autoInsert(context, s.title, s.startAt, s.description, -1, s.location)
            if (eventId >= 0) {
                db.markScheduleSynced(id)
                android.widget.Toast.makeText(context, "已加入系统日历", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val ACTION_DONE = "com.example.notifyforwarder.QUICK_DONE"
        const val ACTION_SNOOZE = "com.example.notifyforwarder.QUICK_SNOOZE"
        const val ACTION_CALENDAR = "com.example.notifyforwarder.QUICK_CALENDAR"
        const val EXTRA_KIND = "kind"
        const val EXTRA_ID = "item_id"
        const val KIND_TODO = "todo"
        const val KIND_SCHEDULE = "schedule"
        const val SNOOZE_MINUTES = 10

        fun pendingIntent(context: Context, action: String, kind: String, id: Long): android.app.PendingIntent {
            val intent = Intent(context, QuickActionReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_ID, id)
            }
            return android.app.PendingIntent.getBroadcast(
                context, (id % 100_000L).toInt() + action.hashCode(),
                intent, NotificationHelper.immutableFlag()
            )
        }
    }
}
