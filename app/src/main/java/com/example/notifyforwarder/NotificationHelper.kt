package com.example.notifyforwarder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 本地通知工具：创建通知渠道并发出提醒 / 复盘通知。
 * Android 8+ 必须有 Channel 才能显示通知；Android 13+ 还需运行时授权 POST_NOTIFICATIONS
 * （在 MainActivity 中申请）。
 *
 * v8.13.0 醒目提醒口径：**不响铃、常驻通知栏、精简文案、样式醒目**。
 * 老渠道 [CHANNEL_REMINDER] 保留兼容历史通知；Android 不会因代码改动更新已存在渠道，
 * 因此新提醒改走新建的 reminder_v2 / reminder_urgent_v2 渠道，确保覆盖安装后立即生效。
 */
object NotificationHelper {

    private const val CHANNEL_REMINDER = "reminder"
    /** v8.13.0：醒目常驻提醒（静音 + 自定义震动 + 锁屏可见） */
    private const val CHANNEL_REMINDER_V2 = "reminder_v2"
    /** v8.13.0：考试强震动提醒 */
    private const val CHANNEL_REMINDER_URGENT_V2 = "reminder_urgent_v2"
    private const val CHANNEL_REVIEW = "review"
    /** v8.13.0：22:30 晚间播报专用（静音 + 一次强震动） */
    private const val CHANNEL_REVIEW_V2 = "review_v2"
    private const val CHANNEL_INCOMING = "incoming"
    /** v8.7：时间变更通知专用渠道（带「撤销」动作，高重要性保证用户能看到） */
    private const val CHANNEL_TIME_CHANGE = "time_change"
    /** v8.14.12：天级提前提醒（考试提前1天 / 作业互评提前2天1天），有声高重要，与静音常驻卡区分 */
    private const val CHANNEL_DAY_LEAD = "day_lead"

    private val VIBRATE_NORMAL = longArrayOf(0, 250, 120, 250, 120, 600)
    private val VIBRATE_URGENT = longArrayOf(0, 400, 150, 400, 150, 400, 150, 900)
    /** 通知栏强调色：图标 / 按钮着色，让提醒在密密麻麻的通知栏里更醒目 */
    private val ACCENT_COLOR = 0xFF3D7CFF.toInt()
    private const val LED_COLOR = 0xFFFFC107.toInt()

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            createChannel(
                nm, CHANNEL_REMINDER, "待办提醒", "到点的待办与日程提醒", NotificationManager.IMPORTANCE_HIGH
            )
            createStrongChannel(
                nm, CHANNEL_REMINDER_V2, "醒目提醒", "静音常驻 · 震动 · 锁屏可见", VIBRATE_NORMAL
            )
            createStrongChannel(
                nm, CHANNEL_REMINDER_URGENT_V2, "考试强提醒", "考试专用强震动 · 静音常驻", VIBRATE_URGENT
            )
            createChannel(
                nm, CHANNEL_REVIEW, "今日复盘", "每晚自动生成的今日复盘", NotificationManager.IMPORTANCE_HIGH
            )
            createStrongChannel(
                nm, CHANNEL_REVIEW_V2, "晚间播报", "22:30 明日安排 · 一次强震动", longArrayOf(0, 500, 200, 500, 200, 1000)
            )
            createChannel(
                nm, CHANNEL_INCOMING, "通知捕获", "新通知已解析入库的轻提示", NotificationManager.IMPORTANCE_LOW
            )
            createChannel(
                nm, CHANNEL_TIME_CHANGE, "时间变更", "待办时间被自动改期，可一键撤销", NotificationManager.IMPORTANCE_HIGH
            )
            createChannel(
                nm, CHANNEL_DAY_LEAD, "提前提醒", "考试/作业/互评的天级提前提醒（有声）", NotificationManager.IMPORTANCE_HIGH
            )
        }
    }

    private fun createChannel(
        nm: NotificationManager, id: String, name: String, desc: String, importance: Int
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val existing = nm.getNotificationChannel(id)
            if (existing != null) return
            val channel = NotificationChannel(id, name, importance).apply {
                description = desc
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
        }
    }

    /**
     * v8.13.0 醒目渠道：明确静音、自定义震动、呼吸灯、锁屏 PUBLIC。
     * 渠道一旦创建系统不再因代码改参数更新，故全部使用新 id。
     */
    private fun createStrongChannel(
        nm: NotificationManager, id: String, name: String, desc: String, pattern: LongArray
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(id) != null) return
            val channel = NotificationChannel(id, name, NotificationManager.IMPORTANCE_HIGH).apply {
                description = desc
                enableVibration(true)
                vibrationPattern = pattern
                setSound(null, null)
                enableLights(true)
                lightColor = LED_COLOR
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    /** 待办 / 日程到点提醒（无快捷操作的兼容入口） */
    fun showReminder(context: Context, id: Int, title: String, body: String) {
        show(context, id, CHANNEL_REMINDER, title, body, null)
    }

    /**
     * v8.14.15：天级提前提醒（每条事项自定义 N 天，走有声的 day_lead 渠道）。
     * 点击通知正文直接打开对应待办/日程详情页并置顶该项——修复此前 contentIntent=null
     * 导致「查看」点击无反应的问题。
     */
    fun showDayLead(
        context: Context, id: Int, title: String, body: String,
        kind: String, itemId: Long, requestCode: Int
    ) {
        show(context, id, CHANNEL_DAY_LEAD, title, body, openItemIntent(context, kind, itemId, requestCode))
    }

    /**
     * v8.14.17：「查看全部」直达「该干的事」弹窗——DetailActivity 打开时只列未完成待办，
     * 每条带提前提醒摘要。vivo/OriginOS 上自定义 RemoteViews 子 View 点击不可靠，
     * 故关键跳转一律挂整条通知的 contentIntent。
     */
    fun openPendingDialogIntent(context: Context, requestCode: Int): PendingIntent {
        // v8.14.19：改跳「今天该干的事」独立窗口——完整显示待办+日程、标题不截断、
        // 完成与编辑分离（此前弹窗只列未完成待办、单行列表字显示不全，磨砂卡点行还直接完成）。
        val intent = Intent(context, TodayListActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
    }

    /**
     * v8.14.15：统一的「打开对应事项详情」PendingIntent。
     * kind 决定打开待办页还是日程页；EXTRA_FOCUS_ITEM_ID 让详情页把该项置顶。
     * requestCode 用通知 id，保证不同事项不串台；FLAG_UPDATE_CURRENT 保证 extra 刷新。
     * v8.14.17：itemId=0 是「看全部」入口（磨砂卡/标准卡），改走未完成待办弹窗；
     * itemId>0 仍是单条详情置顶，v8.14.15 行为与历史验算保持不变。
     */
    fun openItemIntent(context: Context, kind: String, itemId: Long, requestCode: Int): PendingIntent {
        if (itemId <= 0L) return openPendingDialogIntent(context, requestCode)
        val type = if (kind == QuickActionReceiver.KIND_SCHEDULE)
            MainActivity.TYPE_SCHEDULE else MainActivity.TYPE_TODO
        val intent = Intent(context, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_TYPE, type)
            putExtra(DetailActivity.EXTRA_FOCUS_ITEM_ID, itemId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
    }

    /**
     * v8.14.13：锁屏可见性。默认 PRIVATE（锁屏不泄露待办正文），
     * 用户可在「我的」页关掉 lockScreenPrivate 改回 PUBLIC。
     */
    fun lockVisibility(context: Context): Int =
        if (LocalConfig(context).lockScreenPrivate) Notification.VISIBILITY_PRIVATE
        else Notification.VISIBILITY_PUBLIC

    /**
     * v8.14.13：锁屏占位通知——PRIVATE 时锁屏只显示这句脱敏文案，
     * 展开/解锁后才是真实待办内容。channel 用传入渠道保持一致。
     */
    fun publicVersion(context: Context, channel: String): Notification? {
        if (!LocalConfig(context).lockScreenPrivate) return null
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return b.setSmallIcon(R.drawable.ic_notif_small)
            .setContentTitle("通知待办助手")
            .setContentText("你有新提醒，解锁后查看")
            .build()
    }

    /**
     * v8.4：带快捷操作的到点提醒——通知上直接「完成 / 稍后 10 分钟 / 加日历」。
     * v8.13.0：静音 + 常驻（setOngoing）+ 精简折叠态 / 完整展开态，考试走更强震动渠道。
     *
     * @param urgent 考试类提醒：换用 reminder_urgent_v2 渠道与更强震动节奏
     * @param longText BigTextStyle 展开后的完整信息；默认退回 body
     */
    fun showReminderWithActions(
        context: Context, id: Int, title: String, body: String,
        kind: String, itemId: Long, urgent: Boolean = false, longText: String = body
    ) {
        ensureChannels(context)
        val channel = if (urgent) CHANNEL_REMINDER_URGENT_V2 else CHANNEL_REMINDER_V2
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val pattern = if (urgent) VIBRATE_URGENT else VIBRATE_NORMAL

        builder.setSmallIcon(R.drawable.ic_notif_small)
            .setContentTitle(title)
            .setContentText(body)
            // v8.14.15：点击正文打开对应事项详情（修复「查看」点了没反应）
            .setContentIntent(openItemIntent(context, kind, itemId, id))
            // 到点后一直挂着，用户不瞅也不会被划掉错过；处理完由 QuickActionReceiver 主动 cancel
            .setOngoing(true)
            .setStyle(Notification.BigTextStyle().bigText(longText))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(lockVisibility(context))
            .setColor(ACCENT_COLOR)
        publicVersion(context, channel)?.let { builder.setPublicVersion(it) }
        @Suppress("DEPRECATION")
        builder.setPriority(Notification.PRIORITY_MAX)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Android 8 以下没有渠道，震动 / 静音只能设在通知本身
            @Suppress("DEPRECATION")
            builder.setVibrate(pattern)
            @Suppress("DEPRECATION")
            builder.setSound(null)
        }

        builder.addAction(
            android.R.drawable.ic_menu_save, "完成",
            QuickActionReceiver.pendingIntent(context, QuickActionReceiver.ACTION_DONE, kind, itemId)
        )
        builder.addAction(
            android.R.drawable.ic_menu_revert, "稍后10分钟",
            QuickActionReceiver.pendingIntent(context, QuickActionReceiver.ACTION_SNOOZE, kind, itemId)
        )
        builder.addAction(
            android.R.drawable.ic_menu_add, "加日历",
            QuickActionReceiver.pendingIntent(context, QuickActionReceiver.ACTION_CALENDAR, kind, itemId)
        )
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(id, builder.build())
    }

    /** v8.4：撤销一条提醒通知（快捷操作处理后调用） */
    fun cancelReminder(context: Context, id: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel((id % 100_000L).toInt() + 10_000)
    }

    /**
     * v8.13.0：清空本地业务数据 / 全部数据时，一次清掉本 APP 的所有通知（含常驻提醒）。
     * NotificationManager.cancelAll() 只作用于当前 APP，绝不影响其它应用的通知。
     */
    fun cancelAllAppNotifications(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancelAll()
    }

    /**
     * v8.7：时间变更通知——正文写明「旧时间 → 新时间」，并带一个「撤销」动作。
     * 撤销 PendingIntent 由 UndoTimeChangeReceiver 构造，旧信息走 extra，不入库。
     */
    fun showTimeChangeWithUndo(
        context: Context, id: Int, title: String, body: String, undoIntent: PendingIntent
    ) {
        ensureChannels(context)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_TIME_CHANGE)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(R.drawable.ic_notif_small)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .addAction(android.R.drawable.ic_menu_revert, "撤销", undoIntent)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(id, builder.build())
    }

    /** v8.7：撤销后清掉时间变更通知，避免用户重复点击 */
    fun cancelTimeChange(context: Context, id: Int) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(id)
    }

    /** 新通知解析入库的轻提示（避免打扰，默认重要性低） */
    fun showIncoming(context: Context, title: String, body: String) {
        show(context, 3001, CHANNEL_INCOMING, title, body, null)
    }

    /** 复盘通知：点击后打开复盘页（可一键复制） */
    fun showReview(context: Context, text: String) {
        val intent = Intent(context, ReviewActivity::class.java).apply {
            putExtra(ReviewActivity.EXTRA_TEXT, text)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 2001, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
        show(context, 2001, CHANNEL_REVIEW, "今日复盘已生成", "点击查看并一键复制", pi)
    }

    /**
     * v4.1 晚间播报：把「明天日程 + 今天未做完」正文直接放进通知栏。
     * 用户不用点进 APP，下拉通知栏即可看到每天该干的事；点击再进复盘页看全文 / 复制。
     * v8.13.0：默认 22:30，标题精简到首行 18 字，全文仍在 BigTextStyle 里；
     * 静音 + 一次强震动（review_v2 渠道，老 review 渠道保留兼容）。
     */
    fun showNightlyBrief(context: Context, text: String) {
        val intent = Intent(context, ReviewActivity::class.java).apply {
            putExtra(ReviewActivity.EXTRA_TEXT, text)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 2002, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
        ensureChannels(context)
        val firstLine = text.lineSequence().map { it.trim() }
            .firstOrNull { it.isNotEmpty() }?.ifEmpty { "明天安排已生成" }
            ?: "明天安排已生成"
        val short = if (firstLine.length > 18) firstLine.take(18) + "…" else firstLine
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_REVIEW_V2)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(R.drawable.ic_notif_small)
            .setContentTitle("🌙 $short")
            .setContentText(short)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setVisibility(lockVisibility(context))
            .setContentIntent(pi)
        // v8.14.13：脱敏公开版单独挂；上方的 lockVisibility 已是最终可见性，
        // 这里绝不能再硬编码 VISIBILITY_PUBLIC 覆盖锁屏隐私。
        publicVersion(context, CHANNEL_REVIEW_V2)?.let { builder.setPublicVersion(it) }
        builder.setColor(ACCENT_COLOR)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Android 8 以下没有渠道：等价于渠道的 setVibrationPattern(longArrayOf(0, 500, 200, 500, 200, 1000))，
            // 通知 Builder 侧对应 API 是 setVibrate；8+ 由 review_v2 渠道的振动 pattern 生效。
            @Suppress("DEPRECATION")
            builder.setVibrate(longArrayOf(0, 500, 200, 500, 200, 1000))
            @Suppress("DEPRECATION")
            builder.setSound(null)
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(2002, builder.build())
    }

    private fun show(
        context: Context, id: Int, channel: String,
        title: String, body: String, intent: PendingIntent?
    ) {
        ensureChannels(context)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        builder.setSmallIcon(R.drawable.ic_notif_small)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setVisibility(lockVisibility(context))
        publicVersion(context, channel)?.let { builder.setPublicVersion(it) }
        if (intent != null) builder.setContentIntent(intent)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(id, builder.build())
    }

    fun immutableFlag(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
}
