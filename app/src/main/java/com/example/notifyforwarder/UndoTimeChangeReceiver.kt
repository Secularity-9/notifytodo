package com.example.notifyforwarder

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * v8.7 时间变更撤销接收器。
 *
 * 显式组件 + 应用内 PendingIntent 广播，exported=false，第三方无法伪造。
 * 撤销所需的旧标题/旧时间/新标题/新时间全部随 Intent extra 传递——
 * 不入库、不改表结构；历史 v8.7 原为 DB_VERSION=11，本次回退版保留 v13 以兼容覆盖安装。
 */
class UndoTimeChangeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_UNDO_TIME_CHANGE) return
        val todoId = intent.getLongExtra(EXTRA_TODO_ID, -1L)
        if (todoId <= 0L) return

        val oldTitle = intent.getStringExtra(EXTRA_OLD_TITLE).orEmpty()
        val oldTime = intent.getStringExtra(EXTRA_OLD_TIME).orEmpty()
        val newTitle = intent.getStringExtra(EXTRA_NEW_TITLE).orEmpty()
        val newTime = intent.getStringExtra(EXTRA_NEW_TIME).orEmpty()
        if (oldTitle.isBlank() || oldTime.isBlank() || newTitle.isBlank() || newTime.isBlank()) return

        try {
            TimeChangeApplier.undo(
                context = context,
                db = DbProvider.get(context),
                config = LocalConfig(context),
                todoId = todoId,
                oldTitle = oldTitle,
                oldTime = oldTime,
                newTitle = newTitle,
                newTime = newTime
            )
            NotificationHelper.cancelTimeChange(context, notificationId(todoId))
            WidgetProvider.refresh(context)
        } catch (e: Exception) {
            // 撤销失败静默降级，不影响其他功能；用户仍可在详情页手动改回时间
        }
    }

    companion object {
        const val ACTION_UNDO_TIME_CHANGE = "com.example.notifyforwarder.UNDO_TIME_CHANGE"
        const val EXTRA_TODO_ID = "time_change_todo_id"
        const val EXTRA_OLD_TITLE = "time_change_old_title"
        const val EXTRA_OLD_TIME = "time_change_old_time"
        const val EXTRA_NEW_TITLE = "time_change_new_title"
        const val EXTRA_NEW_TIME = "time_change_new_time"

        /** 通知 id：按 todoId 取模，避免与提醒通知 id 段冲突 */
        fun notificationId(todoId: Long): Int = 30_000 + (todoId % 10_000L).toInt()

        fun pendingIntent(
            context: Context,
            todoId: Long,
            oldTime: String,
            newTime: String,
            oldTitle: String,
            newTitle: String
        ): PendingIntent {
            val intent = Intent(context, UndoTimeChangeReceiver::class.java).apply {
                action = ACTION_UNDO_TIME_CHANGE
                putExtra(EXTRA_TODO_ID, todoId)
                putExtra(EXTRA_OLD_TIME, oldTime)
                putExtra(EXTRA_NEW_TIME, newTime)
                putExtra(EXTRA_OLD_TITLE, oldTitle)
                putExtra(EXTRA_NEW_TITLE, newTitle)
            }
            return PendingIntent.getBroadcast(
                context,
                notificationId(todoId),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or NotificationHelper.immutableFlag()
            )
        }
    }
}
