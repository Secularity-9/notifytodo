package com.example.notifyforwarder

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v8.14.1：通知栏常驻「今日待办 + 日程」概览卡，按用户设计文档重构四分区。
 *
 * 设计口径（用户已确认，不可变更）：
 * 1. 通知栏长期挂着同一张卡；到点提醒更新这张**同一 ID** 的卡，触发项置顶，不刷屏。
 * 2. 「常驻中」开关可点；RemoteViews 不支持原生 Switch，用 layer-list 自绘模拟。
 * 3. AI 只精简**通知显示**，绝不改数据库标题。无 Key 走本地规则，绝不联网。
 * 4. 待办与日程统一成 [CardRow] 一起排序、置顶、一键完成；完成不动系统日历。
 * 5. v8.14.1 设计文档：顶部状态栏(Workbuddy/时间/本地已存/常驻中) + 进度概览(计数/说明/进度条)
 *    + 最多6行列表(可点勾选框/标题+时间/优先级胶囊/逾期橙色/已完成删除线) + 底部三按钮。
 *    深蓝紫磨砂底 + 浅色字：解决系统浅色主题把通知文字染白导致的「白底白字看不见」。
 *
 * 刷新链：rescheduleAll / 到点提醒 / 卡片按钮 → refresh；refresh 内部绝不回调 rescheduleAll（防递归）。
 */
object TodoCardNotifier {

    /** 固定通知 ID，与 10000+ 单条提醒、2001/2002 复盘播报、3001 通知捕获、4001 小组件错开 */
    const val CARD_ID = 4003

    private const val CHANNEL_NORMAL = "reminder_v2"
    private const val CHANNEL_URGENT = "reminder_urgent_v2"
    private const val ACCENT_COLOR = 0xFF3D7CFF.toInt()
    private const val MAX_ROWS = 6
    private const val TAG = "TodoCardNotifier"

    /**
     * 卡片唯一行类型：待办与日程都转成它再合并。
     * title 始终是原文（用于 focus 匹配与缓存 key）；tag/tagUrgent/overdue 只用于展示。
     */
    private data class CardRow(
        val kind: String,
        val id: Long,
        val title: String,
        val timeIso: String,
        val done: Boolean,
        val tag: String,
        val tagUrgent: Boolean,
        val overdue: Boolean,
        /** v8.14.18：是否为「未来到期」事项（提前 N 天提醒的目标），用于显示截止日期与提前天数 */
        val future: Boolean = false,
        /** v8.14.18：该条生效的最大提前天数，0 表示跟随默认/不提醒 */
        val leadDays: Int = 0
    )

    /** 上次发布使用的渠道；Android 通知发布后不能换 channel，切换时先 cancel 再 notify */
    @Volatile
    private var lastChannel: String = ""

    /**
     * v8.14.5：最后一次发布结果（内存态，供首屏诊断横幅读取）。
     * 真机排查用——记录 notify 是否真的调用、有无异常、当时通知栏活卡数量。
     */
    @Volatile
    var lastPublishResult: String = "尚未发布"
        private set

    fun refresh(context: Context, focusKey: String = "", urgent: Boolean = false) {
        try {
            val appContext = context.applicationContext
            val config = LocalConfig(appContext)
            val db = DbProvider.get(appContext)
            NotificationHelper.ensureChannels(appContext)

            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            // v8.14.11：磨砂卡转正为唯一常驻卡时，标准卡 4003 让位——直接取消并返回，
            // 杜绝两卡重复打架。关闭磨砂卡后本分支失效，标准卡照常发布。
            if (config.fancyCardEnabled) {
                nm.cancel(CARD_ID)
                return
            }

            // 首次升级：清掉 v8.13.0 残留的单条常驻通知（只清本 APP 的 10000..10999），
            // 刻意不 cancelAll()，否则会连 22:30 晚间播报一起误清。
            if (!config.cardMigrated) {
                for (i in 10000..10999) nm.cancel(i)
                config.cardMigrated = true
            }

            // ---------- 今日集合 = 待办 ∪ 日程（与卡片「标记全部完成」同口径） ----------
            val today = TimeUtil.dateStr(Date())
            val dayStart = "${today}T00:00:00"
            val dayEnd = "${today}T23:59:59"
            val nowIso = TimeUtil.iso(Date())
            val pendingToday = db.queryTodosDueBetween(dayStart, dayEnd)
            val doneToday = db.queryDoneTodosOn(today)
            val schedulesToday = db.querySchedulesBetween(dayStart, dayEnd)

            val todoRows = (pendingToday + doneToday).map {
                val isUrgent = it.priority == Priority.HIGH || it.taskType == TaskType.EXAM
                CardRow(
                    QuickActionReceiver.KIND_TODO, it.id, it.title.trim(), it.dueAt,
                    it.status == TodoStatus.DONE,
                    if (isUrgent) "紧急" else shortTaskType(it.taskType),
                    isUrgent,
                    !it.dueAt.isBlank() && it.dueAt < nowIso && it.status != TodoStatus.DONE
                )
            }
            val scheduleRows = schedulesToday.map {
                val isUrgent = isUrgentTitle(it.title)
                CardRow(
                    QuickActionReceiver.KIND_SCHEDULE, it.id, it.title.trim(), it.startAt,
                    it.status == TodoStatus.DONE,
                    if (isUrgent) "紧急" else "日程",
                    isUrgent,
                    !it.startAt.isBlank() && it.startAt < nowIso && it.status != TodoStatus.DONE
                )
            }
            var all: List<CardRow> = (todoRows + scheduleRows).distinctBy { "${it.kind}:${it.id}" }
            val doneCount = db.countDoneTodosOn(today) +
                schedulesToday.count { it.status == TodoStatus.DONE }

            // v8.14.18：并入未来 7 天内到期、且实际生效了「提前 N 天提醒」的未完成事项。
            // 此前常驻卡只取「今天」的事项，提前 1~7 天提醒的作业根本不显示在状态栏上，
            // 用户误以为提醒没生效。放在空卡兜底之前：有未来提醒事项时优先显示它们并带 future 标记。
            if (config.dayLeadEnabled) {
                val futureEnd = TimeUtil.iso(Date(System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000L))
                for (t in db.queryTodosDueBetween(dayEnd, futureEnd)) {
                    val leads = DayLeadReminder.effectiveLeads(
                        appContext, QuickActionReceiver.KIND_TODO, t.id, t.taskType
                    )
                    if (leads.isEmpty()) continue
                    all = all + CardRow(
                        QuickActionReceiver.KIND_TODO, t.id, t.title.trim(), t.dueAt, false,
                        if (t.priority == Priority.HIGH) "紧急" else shortTaskType(t.taskType),
                        false, false, future = true, leadDays = leads.maxOrNull() ?: 0
                    )
                }
                for (s in db.querySchedulesBetween(dayEnd, futureEnd)) {
                    if (s.status != ScheduleStatus.PENDING) continue
                    val leads = DayLeadReminder.effectiveLeads(
                        appContext, QuickActionReceiver.KIND_SCHEDULE, s.id, TaskType.GENERAL
                    )
                    if (leads.isEmpty()) continue
                    all = all + CardRow(
                        QuickActionReceiver.KIND_SCHEDULE, s.id, s.title.trim(), s.startAt, false,
                        "日程", false, false, future = true, leadDays = leads.maxOrNull() ?: 0
                    )
                }
                all = all.distinctBy { "${it.kind}:${it.id}" }
            }

            // 空卡兜底：待办与日程都取全部未完成项按时间前 5 条
            if (all.isEmpty()) {
                val fallbackTodos = db.getVisibleTodos().filter { it.status == TodoStatus.PENDING }
                val fallbackSchedules = db.querySchedules().filter { it.status == TodoStatus.PENDING }
                all = (fallbackTodos.map {
                    CardRow(
                        QuickActionReceiver.KIND_TODO, it.id, it.title.trim(), it.dueAt, false,
                        if (it.priority == Priority.HIGH) "紧急" else shortTaskType(it.taskType),
                        it.priority == Priority.HIGH,
                        !it.dueAt.isBlank() && it.dueAt < nowIso
                    )
                } + fallbackSchedules.map {
                    CardRow(
                        QuickActionReceiver.KIND_SCHEDULE, it.id, it.title.trim(), it.startAt, false,
                        "日程", false,
                        !it.startAt.isBlank() && it.startAt < nowIso
                    )
                }).sortedBy { if (it.timeIso.isBlank()) "9999" else it.timeIso }.take(MAX_ROWS)
            }
            val total = all.size
            val pct = if (total > 0) (doneCount * 100 / total).coerceIn(0, 100) else 0

            // ---------- 排序：focusKey 置顶 → 未完成按时间升序 → 已完成末尾 ----------
            val focus = focusKey.trim()
            val sorted = all.sortedWith(
                compareBy<CardRow> { rec ->
                    when {
                        focus.isNotEmpty() && rec.title.trim() == focus -> 0
                        rec.done -> 2
                        else -> 1
                    }
                }.thenBy { rec ->
                    if (rec.done) "9999"
                    else if (rec.timeIso.isBlank()) "9999"
                    else rec.timeIso
                }
            ).take(MAX_ROWS)

            // ---------- 先用缓存 / 本地规则立即出卡，绝不阻塞 ----------
            val rawTitles = sorted.map {
                it.title.trim().ifEmpty {
                    if (it.kind == QuickActionReceiver.KIND_SCHEDULE) "未命名日程" else "未命名待办"
                }
            }
            val display = rawTitles.map { raw ->
                val cached = ShortTitleCache.get(appContext, raw)
                if (!cached.isNullOrBlank()) cached else NoticeFormatter.compactTitle(raw)
            }
            // v8.14.8：display 不再加 📅 前缀——vivo 上出现「📅📅」双图标（display 一次 + 正文一次）。
            // 日程区分标记统一只在 buildStandardCardText 里加一次；focusKey/AI 缓存仍用原始 title，不受影响。

            val channel = if (urgent) CHANNEL_URGENT else CHANNEL_NORMAL
            if (channel != lastChannel) {
                nm.cancel(CARD_ID)
                lastChannel = channel
            }

            val contentPi = openTodosIntent(appContext)

            // ---------- 发布通知 ----------
            // v8.14.6 决定性修复：用户 vivo 手机上，测试通知（标准 Builder + BigTextStyle）
            // 能显示，而本卡用了 setCustomContentView/setCustomBigContentView 自定义 RemoteViews
            // 却始终不显示——权限/渠道/smallIcon 全部排除，问题就在自定义布局本身
            // （setInt("setBackgroundResource") 反射 + 约292dp 超高布局，vivo SystemUI 渲染时丢弃）。
            // 现改为标准 BigTextStyle，与测试通知走完全相同的渲染路径，保证能显示；
            // 待办+日程列表、紧急标记、时间、完成状态全部放进 BigText，核心功能不丢。
            val bigText = buildStandardCardText(sorted, display, doneCount, total, today)
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appContext, channel)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appContext)
            }
            builder.setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle("今日 $doneCount/$total · 待办+日程")
                .setContentText(display.firstOrNull() ?: "今天没有待办或日程")
                .setStyle(Notification.BigTextStyle().bigText(bigText))
                .setContentIntent(contentPi)
                .setOngoing(config.cardOngoing)
                .setVisibility(NotificationHelper.lockVisibility(appContext))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setColor(ACCENT_COLOR)
                .setOnlyAlertOnce(false)
            NotificationHelper.publicVersion(appContext, channel)?.let { builder.setPublicVersion(it) }
            // v8.14.6：保留一键完成 / 新建 / 详情动作（标准通知 action，兼容性最好）
            builder.addAction(R.drawable.ic_notif_small, "全部完成",
                broadcastIntent(appContext, TodoCardReceiver.ACTION_CARD_DONE_ALL))
            builder.addAction(R.drawable.ic_notif_small, "新建任务",
                broadcastIntent(appContext, TodoCardReceiver.ACTION_CARD_NEW))
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                builder.setVibrate(
                    if (urgent) longArrayOf(0, 400, 150, 400, 150, 400, 150, 900)
                    else longArrayOf(0, 250, 120, 250, 120, 600)
                )
                @Suppress("DEPRECATION")
                builder.setSound(null)
            }
            nm.notify(CARD_ID, builder.build())
            // v8.14.5：记录发布结果与系统实际活卡数——notify 调用成功≠系统真的显示
            val alive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications.count { it.id == CARD_ID }
            } else -1
            lastPublishResult = "✅ 标准卡已发布 · 系统活卡数=$alive · 渠道=$channel"

            // ---------- 可选 AI 精简：有 Key 且标题未缓存才联网；幂等不递归 ----------
            // v8.14.2：AI 精简独立 try 包住——卡片已经发布成功，AI 任何异常都不能
            // 把 catch 引到 publishFallbackCard 覆盖掉漂亮的自定义卡。
            try {
                val aiConfig = AiConfig(appContext)
                val missing = rawTitles.distinct().filter { ShortTitleCache.get(appContext, it).isNullOrBlank() }
                if (aiConfig.isReady() && missing.isNotEmpty()) {
                    AiClient(aiConfig).shortenTitles(missing) { results ->
                        for (raw in missing) {
                            val fromAi = results[raw]?.trim().orEmpty()
                            val short = if (fromAi.isEmpty()) NoticeFormatter.compactTitle(raw)
                            else fromAi.take(12)
                            ShortTitleCache.set(appContext, raw, short)
                        }
                        // v8.14.0 修正：透传外层参数，避免异步重建丢 focus 置顶与考试强震动渠道
                        refresh(appContext, focusKey = focusKey, urgent = urgent)
                    }
                }
            } catch (aiE: Exception) {
                Log.w(TAG, "AI 精简跳过（不影响已发布卡片）", aiE)
            }
        } catch (e: Exception) {
            // v8.14.2：打完整堆栈，真机「没有通知栏」时能定位到底哪一步失败
            Log.w(TAG, "卡片刷新失败", e)
            lastPublishResult = "❌ 刷新异常：${e.javaClass.simpleName}: ${Privacy.mask(e.message)}"
            publishFallbackCard(context)
        }
    }

    /**
     * v8.14.2 保底：明细构建任何一步失败，也要让通知栏里有这张卡，绝不留空。
     * 用系统标准样式（不依赖自定义 RemoteViews），确保就算布局 inflate 出问题也能看到。
     */
    private fun publishFallbackCard(context: Context) {
        try {
            val ctx = context.applicationContext
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            NotificationHelper.ensureChannels(ctx)
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(ctx, CHANNEL_NORMAL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(ctx)
            }
            builder.setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle("📅 待办 + 日程")
                .setContentText("点击打开查看今日安排")
                // v8.14.16：vivo 标准卡也改为打开待办详情页看全部（原 openTodosIntent 只回首页）
                .setContentIntent(
                    NotificationHelper.openItemIntent(ctx, QuickActionReceiver.KIND_TODO, 0L, CARD_ID)
                )
                .setOngoing(true)
                .setVisibility(NotificationHelper.lockVisibility(ctx))
            NotificationHelper.publicVersion(ctx, CHANNEL_NORMAL)?.let { builder.setPublicVersion(it) }
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
            nm.notify(CARD_ID, builder.build())
        } catch (e2: Exception) {
            Log.w(TAG, "保底卡片也发布失败", e2)
        }
    }

    /**
     * v8.14.2：通知诊断——供「我的」页自检按钮调用，返回人类可读的权限/渠道状态。
     * 只读系统状态，不联网、不外传。
     */
    fun diagnose(context: Context): String {
        val ctx = context.applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val sb = StringBuilder()
        val enabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            nm.areNotificationsEnabled()
        } else true
        sb.append("通知总开关：").append(if (enabled) "已开启" else "❌ 已关闭").append('\n')
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            for (id in arrayOf(CHANNEL_NORMAL, CHANNEL_URGENT)) {
                val ch = nm.getNotificationChannel(id)
                val state = when {
                    ch == null -> "❌ 渠道不存在"
                    ch.importance == NotificationManager.IMPORTANCE_NONE -> "❌ 渠道被关闭"
                    else -> "正常（重要性 ${ch.importance}）"
                }
                sb.append("渠道 $id：$state").append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    fun cancelCard(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(CARD_ID)
    }

    /**
     * v8.14.8：把待办+日程列表渲染成标准通知的 BigText 文本。
     * v8.14.6 起替代自定义 RemoteViews——国产 ROM 对自定义通知布局兼容差，标准 BigText 与测试通知同路径，必显示。
     * v8.14.8 修复 v8.14.7 的三个丑点（真机截图反馈）：
     *   ① ▓░ 进度条 + ━ 分隔线在 vivo 字体下渲染成灰色噪点 → 改纯文字「进度 0/6」；
     *   ② 📅 双图标（display 一次 + 正文一次）→ display 去掉，正文只加一次；
     *   ③ 时间过长折行（时钟emoji + 12-05 09:00 挤到第二行）→ 同日只显 HH:mm、跨日显 MM-dd、去掉时钟 emoji。
     * 不动任何渲染机制（Builder/BigTextStyle/smallIcon/action/notify 全保留）。
     */
    private fun buildStandardCardText(
        rows: List<CardRow>, display: List<String>, doneCount: Int, total: Int, today: String
    ): String = buildString {
        append("进度 $doneCount/$total")
        if (rows.isEmpty()) {
            append("\n今天没有待办或日程 🎉")
        } else {
            rows.forEachIndexed { i, rec ->
                append('\n')
                append(if (rec.done) "✔ " else if (rec.overdue) "⚠ " else if (rec.kind == QuickActionReceiver.KIND_SCHEDULE) "▸ " else "· ")
                append(display.getOrNull(i) ?: rec.title)
                if (rec.tagUrgent) append(" !")
                val t = compactCardTime(rec.timeIso, today)
                if (t.isNotEmpty()) {
                    if (rec.overdue) append(" 已过 $t")
                    else if (!rec.done) append("  $t")
                }
                // v8.14.18：未来到期事项在状态栏明确写出「截止 MM-dd · 提前N天」，
                // 此前只有 HH:mm / MM-dd 一个裸时间，用户看不出这是提前提醒、也看不出哪天截止。
                if (rec.future && !rec.done) {
                    val dueDate = try {
                        TimeUtil.parse(rec.timeIso)?.let { SimpleDateFormat("MM-dd", Locale.CHINA).format(it) }
                    } catch (_: Exception) { null }
                    if (dueDate != null) append(" · 截止$dueDate")
                    if (rec.leadDays > 0) append(" · 提前${rec.leadDays}天")
                }
            }
        }
    }

    /** v8.14.8：通知卡紧凑时间——今天只显 HH:mm，跨天显 MM-dd，空则空串；绝不带时钟 emoji 以免折行 */
    private fun compactCardTime(iso: String, today: String): String {
        if (iso.isBlank()) return ""
        return try {
            val date = TimeUtil.parse(iso) ?: return ""
            if (TimeUtil.dateStr(date) == today) {
                SimpleDateFormat("HH:mm", Locale.CHINA).format(date)
            } else {
                SimpleDateFormat("MM-dd", Locale.CHINA).format(date)
            }
        } catch (e: Exception) {
            ""
        }
    }

    private fun fillCompact(
        views: RemoteViews, timeNow: String, pct: Int, doneCount: Int, total: Int, firstTitle: String?
    ) {
        views.setTextViewText(R.id.card_time, timeNow)
        views.setTextViewText(R.id.card_compact_count, "今日待办 $doneCount/$total")
        views.setProgressBar(R.id.card_compact_progress, pct, 100, false)
        views.setTextViewText(R.id.card_compact_title, firstTitle ?: "今天没有待办 🎉")
    }

    private fun fillBig(
        views: RemoteViews, timeNow: String, pct: Int, doneCount: Int, total: Int,
        rows: List<CardRow>, display: List<String>, ongoing: Boolean,
        hasMore: Boolean, today: String
    ) {
        views.setTextViewText(R.id.card_time, timeNow)
        views.setTextViewText(R.id.card_count, "今日待办 $doneCount / $total")
        // 进度概览说明行：全完成 / 无待办 / 常规 + 逾期提醒
        val overdueCount = rows.count { it.overdue }
        val summary = when {
            total == 0 -> "暂无今日待办，点击新建"
            doneCount >= total -> "🎉 今日任务全部完成"
            else -> "已完成${doneCount}项，剩余${total - doneCount}项待处理" +
                if (overdueCount > 0) " · ⚠ 存在逾期任务" else ""
        }
        views.setTextViewText(R.id.card_summary, summary)
        views.setProgressBar(R.id.card_progress, pct, 100, false)
        views.setImageViewResource(
            R.id.card_toggle,
            if (ongoing) R.drawable.bg_switch_on else R.drawable.bg_switch_off
        )
        views.setViewVisibility(R.id.card_more, if (hasMore) View.VISIBLE else View.GONE)

        val rowIds = intArrayOf(
            R.id.card_row_0, R.id.card_row_1, R.id.card_row_2,
            R.id.card_row_3, R.id.card_row_4, R.id.card_row_5
        )
        val checkIds = intArrayOf(
            R.id.card_check_0, R.id.card_check_1, R.id.card_check_2,
            R.id.card_check_3, R.id.card_check_4, R.id.card_check_5
        )
        val titleIds = intArrayOf(
            R.id.card_title_0, R.id.card_title_1, R.id.card_title_2,
            R.id.card_title_3, R.id.card_title_4, R.id.card_title_5
        )
        val strikeIds = intArrayOf(
            R.id.card_strike_0, R.id.card_strike_1, R.id.card_strike_2,
            R.id.card_strike_3, R.id.card_strike_4, R.id.card_strike_5
        )
        val tagIds = intArrayOf(
            R.id.card_tag_0, R.id.card_tag_1, R.id.card_tag_2,
            R.id.card_tag_3, R.id.card_tag_4, R.id.card_tag_5
        )
        val metaIds = intArrayOf(
            R.id.card_meta_0, R.id.card_meta_1, R.id.card_meta_2,
            R.id.card_meta_3, R.id.card_meta_4, R.id.card_meta_5
        )
        for (i in 0 until MAX_ROWS) {
            if (i < rows.size) {
                val rec = rows[i]
                views.setViewVisibility(rowIds[i], View.VISIBLE)
                views.setImageViewResource(
                    checkIds[i],
                    when {
                        rec.done -> R.drawable.bg_card_check_done
                        rec.overdue -> R.drawable.bg_card_check_overdue
                        else -> R.drawable.bg_card_check_todo
                    }
                )
                views.setTextViewText(titleIds[i], display.getOrNull(i) ?: "未命名事项")
                // 已完成显示删除线；未完成隐藏
                views.setViewVisibility(
                    strikeIds[i], if (rec.done) View.VISIBLE else View.GONE
                )
                // 优先级胶囊：紧急橙色底白字，普通浅底深字（TextView 背景用 setInt 反射设置）
                views.setInt(
                    tagIds[i], "setBackgroundResource",
                    if (rec.tagUrgent) R.drawable.bg_tag_urgent else R.drawable.bg_tag_normal
                )
                views.setTextViewText(tagIds[i], rec.tag)
                views.setTextColor(
                    tagIds[i],
                    if (rec.tagUrgent) 0xFFFFFFFF.toInt() else 0xFF1F2430.toInt()
                )
                // 右侧时间：完成→已完成；逾期→⚠+时间；其余→今天只显 HH:mm
                val shortTime = shortTimeForToday(rec.timeIso, today)
                val meta = when {
                    rec.done -> "已完成"
                    rec.overdue && shortTime.isNotEmpty() -> "⚠ $shortTime"
                    shortTime.isEmpty() -> "待定"
                    else -> shortTime
                }
                views.setTextViewText(metaIds[i], meta)
            } else {
                views.setViewVisibility(rowIds[i], View.GONE)
            }
        }
    }

    /** 今日事项只显示 HH:mm，跨日事项显示 MM-dd HH:mm（配合设计文档「今天 18:00」） */
    private fun shortTimeForToday(iso: String, today: String): String {
        if (iso.isBlank()) return ""
        return try {
            val date = TimeUtil.parse(iso) ?: return TimeUtil.displayShort(iso)
            if (TimeUtil.dateStr(date) == today) {
                SimpleDateFormat("HH:mm", Locale.CHINA).format(date)
            } else {
                SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(date)
            }
        } catch (e: Exception) {
            TimeUtil.displayShort(iso)
        }
    }

    /** taskType 转短标签，避免胶囊过宽 */
    private fun shortTaskType(type: String): String = when (type) {
        TaskType.EXAM -> "考试"
        TaskType.HOMEWORK -> "作业"
        TaskType.CHECKIN -> "打卡"
        TaskType.REPLY -> "消息"
        else -> "普通"
    }

    /** 日程无 priority 字段：标题命中考试/紧急关键词才标紧急，避免误标 */
    private fun isUrgentTitle(title: String): Boolean {
        val t = title.trim()
        return t.contains("考试") || t.contains("紧急") || t.contains("ddl", true) ||
            t.contains("截止") || t.contains("期末")
    }

    private fun broadcastIntent(context: Context, action: String): PendingIntent {
        val intent = Intent(context, TodoCardReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            context, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or NotificationHelper.immutableFlag()
        )
    }

    private fun openTodosIntent(context: Context): PendingIntent {
        // v8.14.17：保留函数名与调用点（历史验算依赖），行为改成弹「该干的事」窗——
        // 只列未完成待办，每条带提前提醒摘要；不再进入 APP 普通待办列表（已完成混在一起区分度差）。
        return NotificationHelper.openPendingDialogIntent(context, CARD_ID)
    }
}
