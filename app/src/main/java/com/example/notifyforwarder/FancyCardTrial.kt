package com.example.notifyforwarder

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v8.14.11：深蓝紫磨砂卡「转正版」——修三个用户反馈：
 *   ① 完成待办/日程后磨砂卡不实时更新：refreshIfShown 改看 LocalConfig.fancyCardEnabled（持久化），
 *      并挂到全局 mutation 收敛点 ReminderScheduler.rescheduleAll / MainActivity.refreshAll，
 *      凡完成/批量完成/日程完成都会刷新，不再只靠 QuickActionReceiver 一条路。
 *   ② 与标准卡重复打架：启用磨砂卡时 enable() 先让标准卡 4003 让位；
 *      TodoCardNotifier.refresh 见 fancyCardEnabled=true 直接 cancel(4003) 返回，永不双卡并存。
 *      取消磨砂卡后 cancel() 立即恢复标准卡。ROM 吞卡时 enable() 自动回滚保底。
 *   ③ 只显 4 行：行数 4→6，纯 TextView 布局（vivo 已验证极简布局可渲染）。
 *
 * 避 vivo 失败诱因仍保持：不用 setInt 反射背景（写死 XML）、零 FrameLayout/Button/ProgressBar。
 */
object FancyCardTrial {
    const val FANCY_ID = 4004
    private const val TAG = "FancyCardTrial"
    private const val CHANNEL = "reminder_v2"
    private const val MAX_ROWS = 6

    @Volatile
    var lastTrialResult: String = "尚未试用"
        private set

    /** 磨砂卡是否正在显示（内存态，仅供诊断展示；是否刷新改看 LocalConfig.fancyCardEnabled 持久化） */
    @Volatile
    private var shown: Boolean = false

    data class TrialRow(
        val kind: String, val id: Long, val title: String,
        val time: String, val done: Boolean, val schedule: Boolean,
        /** v8.14.18：生效的提前天数，>0 表示这是「提前 N 天提醒」的未来事项 */
        val leadDays: Int = 0
    )

    fun publish(context: Context) {
        try {
            val ctx = context.applicationContext
            NotificationHelper.ensureChannels(ctx)
            val db = DbProvider.get(ctx)
            val today = TimeUtil.dateStr(Date())
            val dayStart = "${today}T00:00:00"
            val dayEnd = "${today}T23:59:59"

            val pending = db.queryTodosDueBetween(dayStart, dayEnd)
            val done = db.queryDoneTodosOn(today)
            val schedules = db.querySchedulesBetween(dayStart, dayEnd)
            val all: MutableList<TrialRow> = ArrayList()
            (pending + done).forEach {
                all.add(TrialRow(QuickActionReceiver.KIND_TODO, it.id, it.title.trim(),
                    compactTime(it.dueAt, today), it.status == TodoStatus.DONE, false))
            }
            schedules.forEach {
                all.add(TrialRow(QuickActionReceiver.KIND_SCHEDULE, it.id, it.title.trim(),
                    compactTime(it.startAt, today), it.status == TodoStatus.DONE, true))
            }
            // v8.14.18：并入未来 7 天内到期、且实际生效了提前提醒的未完成事项，
            // 让磨砂卡同样显示「截止 MM-dd · 提前N天」（此前只取今天，未来作业不显示）。
            if (LocalConfig(ctx).dayLeadEnabled) {
                val futureEnd = TimeUtil.iso(Date(System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000L))
                db.queryTodosDueBetween(dayEnd, futureEnd).forEach {
                    val leads = DayLeadReminder.effectiveLeads(
                        ctx, QuickActionReceiver.KIND_TODO, it.id, it.taskType
                    )
                    if (leads.isEmpty()) return@forEach
                    all.add(TrialRow(QuickActionReceiver.KIND_TODO, it.id, it.title.trim(),
                        compactTime(it.dueAt, today), false, false, leads.maxOrNull() ?: 0))
                }
                db.querySchedulesBetween(dayEnd, futureEnd).forEach {
                    if (it.status != ScheduleStatus.PENDING) return@forEach
                    val leads = DayLeadReminder.effectiveLeads(
                        ctx, QuickActionReceiver.KIND_SCHEDULE, it.id, TaskType.GENERAL
                    )
                    if (leads.isEmpty()) return@forEach
                    all.add(TrialRow(QuickActionReceiver.KIND_SCHEDULE, it.id, it.title.trim(),
                        compactTime(it.startAt, today), false, true, leads.maxOrNull() ?: 0))
                }
            }
            if (all.isEmpty()) {
                db.getVisibleTodos().filter { it.status == TodoStatus.PENDING }.take(MAX_ROWS).forEach {
                    all.add(TrialRow(QuickActionReceiver.KIND_TODO, it.id, it.title.trim(),
                        compactTime(it.dueAt, today), false, false))
                }
            }
            val total = all.size
            val doneCount = all.count { it.done }
            val sorted = all.sortedWith(compareBy<TrialRow> { if (it.done) 1 else 0 }
                .thenBy { if (it.time.isBlank()) "9999" else it.time }).take(MAX_ROWS)

            val views = RemoteViews(ctx.packageName, R.layout.notification_fancy_trial)
            views.setTextViewText(R.id.fancy_title, "今日 $doneCount/$total · 待办+日程")
            views.setTextViewText(R.id.fancy_progress, "进度 $doneCount/$total")
            val rowIds = intArrayOf(
                R.id.fancy_row_0, R.id.fancy_row_1, R.id.fancy_row_2,
                R.id.fancy_row_3, R.id.fancy_row_4, R.id.fancy_row_5
            )
            for (i in rowIds.indices) {
                if (i < sorted.size) {
                    val r = sorted[i]
                    val mark = if (r.done) "✔ " else if (r.schedule) "▸ " else "○ "
                    var line = mark + r.title + if (r.time.isEmpty()) "" else "  " + r.time
                    // v8.14.18：未来事项补「提前N天」标记（time 已是跨日 MM-dd，即截止日期）
                    if (r.leadDays > 0 && !r.done) line += " · 提前${r.leadDays}天"
                    views.setTextViewText(rowIds[i], line)
                    views.setViewVisibility(rowIds[i], android.view.View.VISIBLE)
                    // v8.14.19：点任意一行都打开「今天该干的事」完整窗口，不再直接完成——
                    // 此前未完成行绑 ACTION_DONE，用户在通知栏一碰就误完成且无撤销。
                    // 完成/编辑改到窗口内用独立按钮，杜绝误触。
                    // itemId 传 0 → openItemIntent 内部走 openPendingDialogIntent → TodayListActivity。
                    views.setOnClickPendingIntent(
                        rowIds[i],
                        NotificationHelper.openItemIntent(ctx, QuickActionReceiver.KIND_TODO, 0L, FANCY_ID)
                    )
                } else {
                    views.setViewVisibility(rowIds[i], android.view.View.GONE)
                    views.setOnClickPendingIntent(rowIds[i], null)
                }
            }
            // v8.14.16：vivo/OriginOS 对自定义 RemoteViews 子 View 点击支持极差，
            // 「看全部」改为引导用户点整条通知——标准 contentIntent 才是 vivo 稳定点击路径。
            views.setTextViewText(R.id.fancy_more, "还有 ${total - MAX_ROWS} 项 · 点本条通知看全部")
            val showMore = total > MAX_ROWS
            views.setViewVisibility(R.id.fancy_more,
                if (showMore) android.view.View.VISIBLE else android.view.View.GONE)
            // 保留子点击绑定：支持子 View 点击的 ROM 仍可直接点这一行，vivo 靠整条通知兜底。
            if (showMore) {
                views.setOnClickPendingIntent(
                    R.id.fancy_more,
                    NotificationHelper.openItemIntent(
                        ctx, QuickActionReceiver.KIND_TODO, 0L, FANCY_ID + 1
                    )
                )
            } else {
                views.setOnClickPendingIntent(R.id.fancy_more, null)
            }

            // v8.14.16：整条通知的 contentIntent 改为打开待办详情页看全部（vivo 唯一稳定点击路径）
            val pi = NotificationHelper.openItemIntent(
                ctx, QuickActionReceiver.KIND_TODO, 0L, FANCY_ID
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
            }
            builder.setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle("今日 $doneCount/$total · 待办+日程")
                // v8.14.16：折叠态也写明引导，点整条通知看全部
                .setContentText("点此通知查看全部待办与日程")
                .setContentIntent(pi)
                .setOngoing(true)
                .setVisibility(NotificationHelper.lockVisibility(ctx))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setColor(0xFF3D7CFF.toInt())
            NotificationHelper.publicVersion(ctx, CHANNEL)?.let { builder.setPublicVersion(it) }
            builder.setCustomContentView(views)
            builder.setCustomBigContentView(views)

            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.notify(FANCY_ID, builder.build())
            shown = true
            val alive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications.count { it.id == FANCY_ID }
            } else -1
            lastTrialResult = "✅ 磨砂卡可交互 · 活卡数=$alive · 点开看完整清单（完成/编辑在窗口里）"
        } catch (e: Exception) {
            Log.w(TAG, "磨砂卡发布失败", e)
            lastTrialResult = "❌ 磨砂卡失败：${e.javaClass.simpleName}: ${Privacy.mask(e.message)}"
        }
    }

    /** v8.14.11：启用磨砂卡为主卡——持久化开关 + 让标准卡让位；ROM 吞卡自动回滚保底 */
    fun enable(context: Context) {
        val ctx = context.applicationContext
        try {
            LocalConfig(ctx).fancyCardEnabled = true
            // 发布前先让标准卡 4003 让位，杜绝两卡重复
            TodoCardNotifier.refresh(ctx)
            publish(ctx)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            val alive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications.count { it.id == FANCY_ID }
            } else -1
            if (alive == 0) {
                LocalConfig(ctx).fancyCardEnabled = false
                TodoCardNotifier.refresh(ctx)
                lastTrialResult = "❌ 磨砂卡不被系统支持，已自动回退标准卡"
            } else {
                lastTrialResult = "✅ 磨砂卡已启用为主卡 · 活卡数=$alive"
            }
        } catch (e: Exception) {
            Log.w(TAG, "磨砂卡启用失败", e)
            LocalConfig(ctx).fancyCardEnabled = false
            TodoCardNotifier.refresh(ctx)
            lastTrialResult = "❌ 启用失败：${e.javaClass.simpleName}，已回退标准卡"
        }
    }

    /** v8.14.11：关闭磨砂卡——清持久化开关 + 取消 4004 + 立即恢复标准卡 */
    fun cancel(context: Context) {
        try {
            val ctx = context.applicationContext
            LocalConfig(ctx).fancyCardEnabled = false
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.cancel(FANCY_ID)
            shown = false
            TodoCardNotifier.refresh(ctx)
            lastTrialResult = "已关闭磨砂卡，标准卡已恢复"
        } catch (e: Exception) {
            lastTrialResult = "移除失败：${e.javaClass.simpleName}"
        }
    }

    fun isShown(): Boolean = shown

    /** v8.14.11：看持久化开关而非内存态——完成/批量完成/日程完成都会刷新磨砂卡 */
    fun refreshIfShown(context: Context) {
        if (LocalConfig(context.applicationContext).fancyCardEnabled) publish(context)
    }

    /** 今天只显 HH:mm，跨天显 MM-dd，不带时钟 emoji（避免折行/噪点） */
    private fun compactTime(iso: String, today: String): String {
        if (iso.isBlank()) return ""
        return try {
            val d = TimeUtil.parse(iso) ?: return ""
            if (TimeUtil.dateStr(d) == today) {
                SimpleDateFormat("HH:mm", Locale.CHINA).format(d)
            } else {
                SimpleDateFormat("MM-dd", Locale.CHINA).format(d)
            }
        } catch (e: Exception) {
            ""
        }
    }
}
