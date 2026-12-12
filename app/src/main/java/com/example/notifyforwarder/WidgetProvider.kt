package com.example.notifyforwarder

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.util.Date

/**
 * v8.4 桌面小组件「今日待办速览」（纯本地）。
 *
 * 显示：今日未完成待办数量 + 最早截止的一条（含时间）；无待办时给出友好提示。
 * 点击整块打开 APP 待办页。数据来自 AppDatabase，不联网、不上传。
 * 在提示发出、待办增删/完成、App 启动/回到前台时调用 [refresh] 更新。
 */
class WidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, manager, appWidgetIds)
        for (id in appWidgetIds) updateOne(context, manager, id)
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        refresh(context)
    }

    companion object {
        /** 供外部在数据变化时主动刷新全部小组件实例 */
        fun refresh(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    android.content.ComponentName(context, WidgetProvider::class.java)
                )
                for (id in ids) updateOne(context, manager, id)
            } catch (e: Exception) { /* 小组件未添加 / 系统异常静默 */ }
        }

        private fun updateOne(context: Context, manager: AppWidgetManager, widgetId: Int) {
            try {
                val db = DbProvider.get(context)
                val today = TimeUtil.dateStr(Date())
                val todos = db.getVisibleTodos().filter {
                    it.status == TodoStatus.PENDING && it.dueAt.startsWith(today)
                }.sortedBy { it.dueAt }

                val views = RemoteViews(context.packageName, R.layout.widget_today)
                views.setTextViewText(R.id.widget_count, "${todos.size} 项")
                if (todos.isEmpty()) {
                    views.setTextViewText(R.id.widget_next, "今天没有待办 🎉")
                    views.setTextViewText(R.id.widget_time, "点开添加待办或查看日程")
                } else {
                    val next = todos.first()
                    views.setTextViewText(R.id.widget_next, next.title.trim().ifEmpty { "未命名待办" })
                    val time = TimeUtil.displayShort(next.dueAt)
                    val more = if (todos.size > 1) " · 另有 ${todos.size - 1} 项" else ""
                    views.setTextViewText(R.id.widget_time, "🕒 $time$more")
                }

                val intent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
                val pi = PendingIntent.getActivity(
                    context, 4001, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or NotificationHelper.immutableFlag()
                )
                views.setOnClickPendingIntent(R.id.widget_root, pi)
                manager.updateAppWidget(widgetId, views)
            } catch (e: Exception) { /* 静默降级，绝不影响主流程 */ }
        }
    }
}
