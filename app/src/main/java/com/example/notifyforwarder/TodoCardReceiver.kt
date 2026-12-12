package com.example.notifyforwarder

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Date

/**
 * v8.14.0：通知栏「今日待办」卡片的四个按钮接收器。
 *
 * - ACTION_CARD_TOGGLE：翻转「常驻中」开关，卡片随即按新状态重建；
 * - ACTION_CARD_DONE_ALL：把今日未完成待办与日程全部标记完成（日程完成不动系统日历）；
 * - ACTION_CARD_NEW：带 extra 打开 MainActivity 的新增待办弹窗；
 * - ACTION_CARD_DETAIL：打开 DetailActivity 的待办列表。
 *
 * 全部为应用内显式广播，Manifest 注册 exported=false，第三方无法伪造。
 * 数据库操作用 goAsync() 包住，与 AlarmReceiver 保持一致。
 */
class TodoCardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext

        // 打开页面不需要数据库，留在广播主线程，走 PendingIntent.getActivity().send()
        when (action) {
            ACTION_CARD_NEW -> {
                openActivity(
                    appContext, 4101,
                    Intent(appContext, MainActivity::class.java).apply {
                        putExtra(MainActivity.EXTRA_OPEN_ADD_TODO, true)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                )
                return
            }
            ACTION_CARD_DETAIL -> {
                openActivity(
                    appContext, 4102,
                    Intent(appContext, DetailActivity::class.java).apply {
                        putExtra(DetailActivity.EXTRA_TYPE, MainActivity.TYPE_TODO)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    }
                )
                return
            }
        }

        val pending = goAsync()
        Thread {
            try {
                when (action) {
                    ACTION_CARD_TOGGLE -> {
                        val config = LocalConfig(appContext)
                        config.cardOngoing = !config.cardOngoing
                        TodoCardNotifier.refresh(appContext)
                    }
                    ACTION_CARD_DONE_ALL -> doneAll(appContext)
                }
            } catch (e: Exception) {
                Log.w(TAG, "卡片动作执行失败：${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    /**
     * 标记今日全部完成：待办与日程一起完成，集合口径与 TodoCardNotifier 完全一致。
     * 日程只改 status / completed_at（markScheduleDone），绝不碰系统日历事件——完成不是删除。
     * 完成后统一走 rescheduleAll + refresh + WidgetProvider.refresh 的收敛链。
     */
    private fun doneAll(context: Context) {
        val db = DbProvider.get(context)
        val today = TimeUtil.dateStr(Date())
        val dayStart = "${today}T00:00:00"
        val dayEnd = "${today}T23:59:59"
        val now = TimeUtil.iso(Date())

        val todayTodos = db.queryTodosDueBetween(dayStart, dayEnd)
        val todaySchedules = db.querySchedulesBetween(dayStart, dayEnd)
            .filter { it.status == TodoStatus.PENDING }
        val todoTargets: List<TodoRecord>
        val scheduleTargets: List<ScheduleRecord>
        if (todayTodos.isEmpty() && todaySchedules.isEmpty()) {
            // 空卡兜底：两类都取全部未完成项前 5 条
            todoTargets = db.getVisibleTodos()
                .filter { it.status == TodoStatus.PENDING }
                .sortedBy { if (it.dueAt.isBlank()) "9999" else it.dueAt }
                .take(5)
            scheduleTargets = db.querySchedules()
                .filter { it.status == TodoStatus.PENDING }
                .sortedBy { if (it.startAt.isBlank()) "9999" else it.startAt }
                .take(5)
        } else {
            todoTargets = todayTodos
            scheduleTargets = todaySchedules
        }
        for (todo in todoTargets) {
            db.markTodoDone(todo.id, now)
            db.setTodoRemindStage(todo.id, 9999, now)
            NotificationHelper.cancelReminder(context, todo.id)
        }
        // v8.14.0 补：日程一键完成。markScheduleDone 只改 APP 内状态，系统日历事件原样保留
        for (schedule in scheduleTargets) {
            db.markScheduleDone(schedule.id, now)
            db.setScheduleRemindStage(schedule.id, 9999, now)
            NotificationHelper.cancelReminder(context, schedule.id)
        }
        ReminderScheduler.rescheduleAll(context)
        TodoCardNotifier.refresh(context)
        WidgetProvider.refresh(context)
    }

    /** 通过 PendingIntent.getActivity 打开页面，带 NEW_TASK 兼容从通知栏启动 */
    private fun openActivity(context: Context, requestCode: Int, intent: Intent) {
        try {
            val pi = PendingIntent.getActivity(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or NotificationHelper.immutableFlag()
            )
            pi.send()
        } catch (e: Exception) {
            Log.w(TAG, "卡片跳转失败：${e.javaClass.simpleName}")
        }
    }

    companion object {
        const val ACTION_CARD_TOGGLE = "com.example.notifyforwarder.CARD_TOGGLE"
        const val ACTION_CARD_DONE_ALL = "com.example.notifyforwarder.CARD_DONE_ALL"
        const val ACTION_CARD_NEW = "com.example.notifyforwarder.CARD_NEW"
        const val ACTION_CARD_DETAIL = "com.example.notifyforwarder.CARD_DETAIL"
        private const val TAG = "TodoCardReceiver"
    }
}
