package com.example.notifyforwarder

import android.content.Context
import android.widget.Toast

/**
 * v8.7 时间变更——【执行层】。
 *
 * 只在「本地严格筛选 + AI 二次确认」都同意后调用。负责把新时间落到
 * 待办 / 日程 / 系统日历，重排提醒，并发出带「撤销」动作的通知；
 * 撤销走 Intent extra 携带的旧信息，恢复时同样只改时间相关字段。
 *
 * 信息丢失红线：标题永远以新通知解析结果（TimeChangeMatch.newTitle）为准；
 * 旧标题只用于日历事件按标题定位删除与撤销回写，绝不反过来覆盖新通知。
 */
object TimeChangeApplier {

    /** 变更留痕标记：写进待办 note，撤销时按行剔除，不污染业务字段 */
    private const val NOTE_MARK = "[时间变更 v8.7]"

    /**
     * 执行一次时间变更。
     *
     * @param nid 本次新通知入库 id（用于把通知关联到被改期的旧待办）
     */
    fun apply(
        context: Context,
        db: AppDatabase,
        config: LocalConfig,
        match: TimeChangeDetector.TimeChangeMatch,
        nid: Long
    ) {
        val todo = db.queryTodoById(match.todo.id) ?: return
        val oldTitle = todo.title
        val oldTime = todo.dueAt
        val newTitle = match.newTitle
        val newTime = match.newTime

        // 二次确认到执行之间，"只处理 pending 且未删除"再校验一次，避免并发误改已完成项
        if (todo.status != TodoStatus.PENDING || todo.dueAt != match.oldTime) return

        // 1) 待办：标题用新通知解析结果；时间改为新时间；提醒档位重置让 ReminderScheduler 重新排
        db.updateTodo(
            todo.copy(
                title = newTitle,
                dueAt = newTime,
                remindStage = 9999,
                lastRemindedAt = "",
                note = appendNote(todo.note, oldTime, newTime)
            )
        )

        // 2) 关联日程：标题/开始时间同步，提醒档位重置
        val schedules = db.querySchedulesByTodoId(todo.id)
        schedules.forEach { s ->
            db.updateSchedule(
                s.copy(
                    title = newTitle,
                    startAt = newTime,
                    remindStage = 9999,
                    lastRemindedAt = ""
                )
            )
            // updateSchedule 不写 remind_stage/last_reminded_at，必须走专用方法重置档位
            db.setScheduleRemindStage(s.id, 9999, "")
        }

        // 3) 系统日历：旧标题事件先删，再以新标题/新时间覆盖写入（含提前准备提醒口径）
        if (config.autoSyncCalendar) {
            try {
                // 旧事件按「旧待办标题 + 旧日程标题」双口径清，避免标题不一致留下残留
                CalendarSync.deleteScheduleEvents(context, oldTitle)
                schedules.forEach { CalendarSync.deleteScheduleEvents(context, it.title) }

                val prepMinutes = if (config.prepReminderEnabled) {
                    CalendarSync.prepReminderMinutes(
                        newTime, config.prepReminderDays, config.prepReminderTime
                    )
                } else -1
                CalendarSync.autoInsert(
                    context,
                    newTitle,
                    newTime,
                    "时间由 ${TimeUtil.display(oldTime)} 改为 ${TimeUtil.display(newTime)}",
                    location = schedules.firstOrNull()?.location.orEmpty(),
                    prepReminderMinutesBefore = prepMinutes,
                    replaceExisting = true
                )
            } catch (e: Exception) {
                // 日历属危险权限，失败静默降级，绝不影响 APP 内待办/日程已改的事实
            }
        }

        // 4) 重排提醒：按新时间生效
        ReminderScheduler.rescheduleAll(context)

        // 5) 通知留痕 + 关联到被改期的旧待办（本次新通知不再生成新待办）
        if (nid > 0L) {
            db.updateNotificationParse(nid, ParseCategory.C, todo.id)
            db.updateNotificationAiNote(nid, "v8.7 时间变更：由 ${TimeUtil.display(oldTime)} → ${TimeUtil.display(newTime)}；" +
                "标题/正文以新通知为准，可点通知「撤销」恢复")
        }

        // 6) 可撤销通知
        NotificationHelper.showTimeChangeWithUndo(
            context,
            UndoTimeChangeReceiver.notificationId(todo.id),
            "时间已更新",
            "《${newTitle}》\n${TimeUtil.display(oldTime)} → ${TimeUtil.display(newTime)}",
            UndoTimeChangeReceiver.pendingIntent(
                context, todo.id, oldTime, newTime, oldTitle, newTitle
            )
        )
    }

    /**
     * 撤销：把待办/日程/系统日历恢复到旧标题与旧时间。
     *
     * 撤销信息全部来自 Intent extra（不入库、不新增 DB 字段，保持 DB v11 结构不变）。
     * 安全校验：当前标题/时间必须确实等于变更后的值，防止重复点击或期间被用户手动改过
     * 造成「把用户的新编辑覆盖回旧值」二次伤害。
     */
    fun undo(
        context: Context,
        db: AppDatabase,
        config: LocalConfig,
        todoId: Long,
        oldTitle: String,
        oldTime: String,
        newTitle: String,
        newTime: String
    ) {
        val todo = db.queryTodoById(todoId) ?: return
        if (todo.title != newTitle || todo.dueAt != newTime) return

        // 1) 待办恢复旧标题/旧时间，清掉变更留痕，重置提醒档位
        db.updateTodo(
            todo.copy(
                title = oldTitle,
                dueAt = oldTime,
                remindStage = 9999,
                lastRemindedAt = "",
                note = removeNote(todo.note)
            )
        )

        // 2) 关联日程同步恢复
        val schedules = db.querySchedulesByTodoId(todoId)
        schedules.forEach { s ->
            db.updateSchedule(
                s.copy(
                    title = oldTitle,
                    startAt = oldTime,
                    remindStage = 9999,
                    lastRemindedAt = ""
                )
            )
            db.setScheduleRemindStage(s.id, 9999, "")
        }

        // 3) 系统日历：删新标题事件，再按旧标题/旧时间覆盖写回
        if (config.autoSyncCalendar) {
            try {
                CalendarSync.deleteScheduleEvents(context, newTitle)
                schedules.forEach { CalendarSync.deleteScheduleEvents(context, newTitle) }
                val prepMinutes = if (config.prepReminderEnabled) {
                    CalendarSync.prepReminderMinutes(
                        oldTime, config.prepReminderDays, config.prepReminderTime
                    )
                } else -1
                CalendarSync.autoInsert(
                    context,
                    oldTitle,
                    oldTime,
                    "已撤销时间变更，恢复至 ${TimeUtil.display(oldTime)}",
                    location = schedules.firstOrNull()?.location.orEmpty(),
                    prepReminderMinutesBefore = prepMinutes,
                    replaceExisting = true
                )
            } catch (e: Exception) {
                // 日历失败静默，APP 内恢复已完成
            }
        }

        // 4) 重排提醒并提示用户
        ReminderScheduler.rescheduleAll(context)
        Toast.makeText(context, "已撤销时间变更", Toast.LENGTH_SHORT).show()
    }

    /** 变更留痕：在 note 末尾追加一行，重复的旧记录先剔除 */
    private fun appendNote(original: String, oldTime: String, newTime: String): String {
        val base = removeNote(original).trimEnd()
        val line = "$NOTE_MARK 时间由 ${TimeUtil.display(oldTime)} 改为 ${TimeUtil.display(newTime)}"
        return if (base.isBlank()) line else "$base\n$line"
    }

    /** 剔除所有变更留痕行（撤销往返后 note 与变更前一致） */
    private fun removeNote(note: String): String =
        note.lineSequence().filterNot { it.contains(NOTE_MARK) }.joinToString("\n")
}
