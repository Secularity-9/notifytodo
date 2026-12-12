package com.example.notifyforwarder

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 通用详情页面：待办详情 / 日程安排 / 通知流 三合一。
 * 通过 intent extra [EXTRA_TYPE] 区分页面类型，主题与首页保持一致。
 */
class DetailActivity : Activity() {

    private lateinit var db: AppDatabase
    private lateinit var config: LocalConfig
    private lateinit var p: Theme.Palette
    private lateinit var container: LinearLayout
    /** v5.5：撤销过滤要用本地规则真正重新识别；AI 复核要在识别日志里可见、可手动触发 */
    private lateinit var parser: AIParser
    private lateinit var aiConfig: AiConfig
    private lateinit var aiClient: AiClient
    private var type: String = MainActivity.TYPE_TODO
    /** v4.1：从待办点进来时要高亮定位的原通知 id（0 表示普通打开） */
    private var focusNotificationId: Long = 0
    /** v8.14.15：从通知「查看」跳进来时要高亮置顶的待办/日程 id（0 表示普通打开） */
    private var focusItemId: Long = 0
    /** v5.6：批量多选删除——当前是否多选模式 + 已选中的条目 id */
    private var multiSelectMode = false
    private val selectedIds = mutableSetOf<Long>()
    /** v5.6：顶部工具行（批量管理 / 全选 / 删除选中 / 退出），随模式切换重建 */
    private lateinit var toolRow: LinearLayout
    /** v5.7：批量 AI 审核入库——串行处理 + 进度可见，一次审完不必逐条手动纠错 */
    private var batchReviewing = false
    private lateinit var batchProgress: TextView
    /** 单次批量审核上限，防止一次烧太多 token */
    private val maxBatchReview = 40

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = DbProvider.get(this)
        config = LocalConfig(this)
        parser = AIParser().apply {
            setCustomKeywords(config.customApps.associate { it.key to it.keywords })
        }
        aiConfig = AiConfig(this)
        aiClient = AiClient(aiConfig)
        p = Theme.of(config.themeMode)
        type = intent.getStringExtra(EXTRA_TYPE) ?: MainActivity.TYPE_TODO
        focusNotificationId = intent.getLongExtra(EXTRA_FOCUS_NOTIFICATION_ID, 0L)
        focusItemId = intent.getLongExtra(EXTRA_FOCUS_ITEM_ID, 0L)
        // v5.9：主页「批量管理」入口跳进来时自动进入多选模式，省一次点击
        multiSelectMode = intent.getBooleanExtra(EXTRA_AUTO_MULTI_SELECT, false)
        buildUi()
        // v8.14.17：「查看全部」通知直达——弹窗只列未完成待办，带每条提前提醒摘要
        if (intent.getBooleanExtra(EXTRA_SHOW_PENDING_DIALOG, false)) showPendingTodoDialog()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // v8.14.17：Activity 已在前台时点通知走 onNewIntent，同样要弹「该干的事」窗
        if (intent.getBooleanExtra(EXTRA_SHOW_PENDING_DIALOG, false)) showPendingTodoDialog()
    }

    override fun onResume() {
        super.onResume()
        p = Theme.of(config.themeMode)
        refresh()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(p.bg))
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        // 顶部：返回 + 标题
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        header.addView(UiKit.ghostButton(this, "‹ 返回", p, { finish() }))
        header.addView(UiKit.text(this, title(), 18f, p.textPrimary, bold = true).apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        root.addView(header)

        // v5.6：工具行——「批量管理」进入多选；多选时变成 全选 / 删除选中(N) / 退出。
        // 通知流的「清空」按钮并入此行，避免多占一行。
        toolRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(toolRow)

        // v5.7：批量 AI 审核进度条（默认隐藏，审核中显示「已审 x/n」）
        batchProgress = UiKit.text(this, "", 12f, p.accent, bold = true).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        root.addView(batchProgress)

        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        root.addView(container)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.bg))
            addView(root)
        }
        setContentView(scroll)
        // v4.5：页面进入统一走 JellyAnim 果冻弹入
        JellyAnim.pageInActivity(this)
    }

    private fun title(): String = when (type) {
        MainActivity.TYPE_SCHEDULE -> "日程安排"
        // v3.8：通知流升级为「识别日志」，直接点明这里能看到每条通知的判定依据
        MainActivity.TYPE_NOTIFY -> "🔍 识别日志（判定记录）"
        else -> "今日待办"
    }

    private fun refresh() {
        renderToolRow()
        // 整体刷新时临时关闭过渡，避免 removeAllViews 引发整屏闪烁；
        // 单条增删由 removeCard 触发 softList 的平滑动画。
        val transition = container.layoutTransition
        container.layoutTransition = null
        container.removeAllViews()
        when (type) {
            MainActivity.TYPE_TODO -> refreshTodos()
            MainActivity.TYPE_SCHEDULE -> refreshSchedules()
            MainActivity.TYPE_NOTIFY -> refreshNotifications()
        }
        container.layoutTransition = transition
    }

    // ------------------------------------------------------------------
    // v5.6：批量多选删除（待办 / 日程 / 识别日志通用）
    // ------------------------------------------------------------------

    /** 当前页面可见的条目 id 集合，供「全选」使用 */
    private var visibleIds: List<Long> = emptyList()

    /** 渲染工具行：普通模式=批量管理(+通知流的清空)，多选模式=全选/删除/退出 */
    private fun renderToolRow() {
        toolRow.removeAllViews()
        if (!multiSelectMode) {
            // 普通模式：
            // - 识别日志页：批量 AI 审核入库（主操作）/ 批量管理 / 清空
            // - 其它页：批量管理
            if (type == MainActivity.TYPE_NOTIFY) {
                toolRow.addView(UiKit.tinyButton(this, "🤖 AI批量审核", p, "accent", {
                    startBatchAiReview()
                }).apply {
                    isEnabled = !batchReviewing
                    alpha = if (batchReviewing) 0.5f else 1f
                    layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) }
                })
            }
            // v8.13.0：日程页的批量管理入口改为独立日程管理页；其它类型入口保持原样
            toolRow.addView(UiKit.ghostButton(
                this, if (type == MainActivity.TYPE_SCHEDULE) "📅 日程管理" else "☑ 批量管理", p, {
                if (type == MainActivity.TYPE_SCHEDULE) {
                    startActivity(Intent(this, ScheduleManagerActivity::class.java))
                } else {
                    multiSelectMode = true
                    selectedIds.clear()
                    refresh()
                }
            }).apply {
                isEnabled = !batchReviewing
                layoutParams = LinearLayout.LayoutParams(
                    if (type == MainActivity.TYPE_NOTIFY) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(38), if (type == MainActivity.TYPE_NOTIFY) 1f else 0f
                ).apply { rightMargin = dp(6) }
            })
            // 通知流：清空按钮
            if (type == MainActivity.TYPE_NOTIFY) {
                toolRow.addView(UiKit.ghostButton(this, "清空", p, {
                    confirmClearNotifications()
                }).apply {
                    isEnabled = !batchReviewing
                    layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                })
            }
        } else {
            // 多选模式：全选 / 删除选中 / 退出
            toolRow.addView(UiKit.tinyButton(this, "全选", p, "soft", {
                selectedIds.clear()
                selectedIds.addAll(visibleIds)
                refresh()
            }))
            toolRow.addView(UiKit.tinyButton(this, "删除选中(${selectedIds.size})", p, "danger", {
                confirmDeleteSelected()
            }))
            toolRow.addView(UiKit.tinyButton(this, "退出", p, "accent", {
                multiSelectMode = false
                selectedIds.clear()
                refresh()
            }))
        }
    }

    /** 把一张卡片包装成可勾选条目：多选模式下左侧加复选框，点整卡切换选中 */
    private fun selectableCard(id: Long, card: LinearLayout): View {
        if (!multiSelectMode) return card
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
            // 选中态：整行加浅色高亮底
            background = Theme.rounded(
                if (id in selectedIds) p.chip else p.cardSoft, 16
            )
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        val cb = CheckBox(this).apply {
            isChecked = id in selectedIds
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(p.accent))
            setOnCheckedChangeListener { _, checked ->
                if (checked) selectedIds.add(id) else selectedIds.remove(id)
                renderToolRow() // 实时更新「删除选中(N)」计数
                row.background = Theme.rounded(
                    if (checked) p.chip else p.cardSoft, 16
                )
            }
        }
        row.addView(cb, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        // 卡片去掉自身下边距（交给 row）；停用卡片自身的点击（如待办溯源），
        // 否则它会先消费点击事件，导致整行勾选的 OnClickListener 收不到。
        card.setOnClickListener(null)
        card.isClickable = false
        card.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
        row.addView(card)
        row.setOnClickListener {
            cb.isChecked = !cb.isChecked
        }
        return row
    }

    /** 批量删除二次确认；按当前页面类型删除对应数据 */
    private fun confirmDeleteSelected() {
        if (selectedIds.isEmpty()) {
            toast("请先勾选要删除的条目")
            return
        }
        val n = selectedIds.size
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage(if (type == MainActivity.TYPE_SCHEDULE)
                "确定删除选中的 $n 项日程？由待办生成的日程将一并删除对应待办及其关联的其他日程。系统日历日程会原样保留，删除后不可恢复。"
            else
                "确定删除选中的 $n 项？系统日历日程会原样保留，删除后不可恢复。")
            .setPositiveButton("删除 $n 项") { _, _ ->
                val ids = selectedIds.toList()
                when (type) {
                    // v8.12.0：用户删待办不再碰系统日历，日历作为长期档案保留
                    MainActivity.TYPE_TODO -> ids.forEach { id ->
                        db.queryTodoById(id)?.let { CalendarSync.deleteTodoFullyKeepCalendar(this, db, it) }
                            ?: db.deleteTodo(id)
                    }
                    // v8.12.0：日程级联删除也只软删本地 + 重排提醒，不删系统日历
                    MainActivity.TYPE_SCHEDULE -> ids.forEach { id ->
                        try {
                            db.queryScheduleById(id)?.let {
                                CalendarSync.deleteScheduleCascadeTodoKeepCalendar(this, db, it)
                            }
                        } catch (e: Exception) { /* 静默降级 */ }
                    }
                    MainActivity.TYPE_NOTIFY -> ids.forEach { db.deleteNotificationWithSamples(it) }
                }
                multiSelectMode = false
                selectedIds.clear()
                refresh()
                toast("已删除 $n 项，系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** 局部移除卡片：触发 softList 平滑消失动画，空列表时补回空状态提示 */
    private fun removeCard(card: View) {
        (card.parent as? ViewGroup)?.removeView(card)
        if (container.childCount == 0) {
            container.addView(empty(when (type) {
                MainActivity.TYPE_TODO -> "暂无待办。授权通知使用权后，带动作的通知会自动生成待办。"
                MainActivity.TYPE_SCHEDULE -> "暂无日程。带时间的通知（如「明天下午3点开会」）会自动生成日程。"
                else -> "暂无识别记录。授权后，微信 / QQ / 短信 / MOOC / 知到等通知的判定结果会出现在这里。"
            }))
        }
    }

    // ------------------------------------------------------------------
    // v8.14.17：「该干的事」弹窗（通知「查看全部」直达，只列未完成待办）
    // ------------------------------------------------------------------
    /**
     * 点通知「查看全部」不再进普通待办列表，而是弹这个独立窗：
     * 只列 status=PENDING 的未完成项，每条带截止时间与提前提醒摘要，点某行直接进编辑。
     */
    private fun showPendingTodoDialog() {
        if (isFinishing) return
        val pending = db.getVisibleTodos()
            .filter { it.status == TodoStatus.PENDING }
            .sortedBy { if (it.dueAt.isBlank()) "9999" else it.dueAt }
        val labels: List<CharSequence> = if (pending.isEmpty()) {
            listOf("✅ 现在没有未完成的待办")
        } else {
            pending.map { t ->
                val due = if (t.dueAt.isBlank()) "无期限" else TimeUtil.displayShort(t.dueAt)
                val lead = LeadDaysConfig.describe(
                    this, QuickActionReceiver.KIND_TODO, t.id, t.taskType
                ).removePrefix("提前提醒：")
                "○ ${t.title} · $due · $lead"
            }
        }
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("该干的事 · ${pending.size} 项未完成")
            .setItems(labels.toTypedArray()) { _, which ->
                if (pending.isEmpty()) return@setItems
                val t = pending[which]
                TodoEditor.open(
                    this, db, config, aiConfig, aiClient, p, t,
                    { CalendarSync.canWrite(this) },
                    { refresh(); showPendingTodoDialog() },
                    { msg -> toast(msg) }
                )
            }
            .setPositiveButton("关闭", null)
            .show())
    }

    // ------------------------------------------------------------------
    // 待办详情
    // ------------------------------------------------------------------
    private fun refreshTodos() {
        val list = db.queryTodos(limit = 100).toMutableList()
        // v8.14.15：从通知「查看」跳进来时，把目标待办置顶，进页面第一眼就看到
        if (focusItemId > 0L) {
            val idx = list.indexOfFirst { it.id == focusItemId }
            if (idx > 0) {
                val focused = list.removeAt(idx)
                list.add(0, focused)
            }
        }
        visibleIds = list.map { it.id }
        if (list.isEmpty()) {
            container.addView(empty("暂无待办。授权通知使用权后，带动作的通知会自动生成待办。"))
            return
        }
        for (t in list) container.addView(selectableCard(t.id, todoCard(t)))
        UiKit.staggerIn(container)
    }

    /**
     * v6.1：把（含已完成的）待办交给 AI 整理成规范日程，并覆盖原待办/日程。
     * 删除原待办（级联日程/通知引用）+ 清理系统日历旧事件，只留 AI 整理后的一条。
     */
    private fun aiTodoToSchedule(t: TodoRecord) {
        if (!aiConfig.isReady()) {
            toast("AI 未开启：请到「我的 → AI 识别设置」开启并填入 Key")
            return
        }
        toast("已提交 AI 整理，请稍候…")
        val origin = if (t.sourceNotificationId > 0L) db.queryNotificationById(t.sourceNotificationId) else null
        val source = origin?.content?.takeIf { it.isNotBlank() }
            ?: buildString {
                append(t.title)
                if (t.dueAt.isNotBlank()) append("，时间：${TimeUtil.display(t.dueAt)}")
                if (t.note.isNotBlank()) append("。${t.note}")
            }
        aiClient.organizeSchedule(source) { ai ->
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (ai == null || !ai.hasTodo || ai.title.isBlank()) {
                    toast("AI 整理失败（网络 / Key / 额度），原待办保持不变")
                    return@runOnUiThread
                }
                // v6.3 智能分流：有时间→日程；没时间→待办；都覆盖原待办，不并存。
                val startIso = ai.dueAt.ifBlank { t.dueAt }
                val asSchedule = ai.isSchedule && startIso.isNotBlank()
                val newLoc = ai.location
                val newTitle = ai.title
                val organized = ai.organizedDescription().let {
                    if (ai.dueAt.isBlank() && t.dueAt.isNotBlank()) "$it\n时间：${TimeUtil.display(t.dueAt)}" else it
                }
                // v8.5：AI 整理生成的日程默认不自动写系统日历，需用户在详情页点「加日历」确认；
                // 本地规则路径不受影响。canWrite 同时控制旧事件清理与新事件写入。
                val canWrite = config.autoSyncCalendar && !config.aiCalendarNeedsConfirm && CalendarSync.canWrite(this)
                if (canWrite) {
                    try { CalendarSync.deleteTodoCalendarEvents(this, db, t) } catch (e: Exception) { /* 静默降级 */ }
                }
                db.deleteTodo(t.id)
                if (asSchedule) {
                    if (canWrite) {
                        try {
                            val prepMinutes = if (config.prepReminderEnabled)
                                CalendarSync.prepReminderMinutes(
                                    startIso, config.prepReminderDays, config.prepReminderTime
                                ) else -1
                            val eventId = CalendarSync.autoInsert(
                                this, newTitle, startIso, organized, location = newLoc,
                                prepReminderMinutesBefore = prepMinutes, replaceExisting = true
                            )
                            if (eventId <= 0L) toast("日程已存入 APP，系统日历写入失败（未授权？）")
                        } catch (e: Exception) {
                            toast("日程已存入 APP，系统日历写入失败")
                        }
                    }
                    db.insertSchedule(
                        ScheduleRecord(
                            title = newTitle,
                            startAt = startIso,
                            location = newLoc,
                            source = "ai_organized",
                            sourceNotificationId = t.sourceNotificationId,
                            createdAt = TimeUtil.iso(Date()),
                            description = organized,
                            calendarSynced = canWrite
                        )
                    )
                    refresh()
                    toast("AI 已整理成日程并覆盖原待办：$newTitle")
                } else {
                    db.insertTodo(
                        TodoRecord(
                            title = newTitle,
                            priority = ai.priority,
                            dueAt = "",
                            source = "ai_organized",
                            sourceNotificationId = t.sourceNotificationId,
                            status = TodoStatus.PENDING,
                            createdAt = TimeUtil.iso(Date()),
                            note = organized,
                            taskType = ai.taskType,
                            sourceApp = t.sourceApp
                        )
                    )
                    refresh()
                    toast("AI 已整理成待办（无具体时间）：$newTitle")
                }
            }
        }
    }

    private fun todoCard(t: TodoRecord): LinearLayout {
        val bg = if (p.isDark) {
            if (t.status == TodoStatus.DONE) "#1B4332" else AppSource.darkSurfaceHex(t.sourceApp)
        } else {
            if (t.status == TodoStatus.DONE) "#E8F5E9" else AppSource.lightColorHex(t.sourceApp)
        }
        val card = UiKit.card(this, p, radius = 18, pad = 14, bg = bg)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.badge(this, t.sourceApp, 30))
        head.addView(UiKit.text(this, AppSource.label(t.sourceApp), 12f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
        })
        head.addView(UiKit.chip(this, t.taskType))
        // v4.3 UI：重点作业标识 + 优先级 chip（高优先级呼吸脉冲）
        if (t.taskType == TaskType.HOMEWORK &&
            t.sourceApp in setOf(AppSource.MOOC, AppSource.ZHIDAO, AppSource.XUEXITONG)
        ) {
            head.addView(UiKit.keyHomeworkChip(this))
        }
        head.addView(UiKit.priorityChip(this, t.priority))
        head.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        card.addView(head)

        card.addView(UiKit.text(this, t.title, 15f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        val due = if (t.dueAt.isNotBlank()) "⏰ ${TimeUtil.display(t.dueAt)}" else "⏰ 无截止时间"
        card.addView(UiKit.text(this, due, 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        foot.addView(UiKit.tinyButton(this, "详情", p, "soft", { showTodoDetail(t) }))
        // v7.5：待办可编辑——编辑窗内嵌「✨AI整理回填」按钮，回填后由用户确认保存
        foot.addView(UiKit.tinyButton(this, "✏️编辑", p, "soft", {
            TodoEditor.open(
                this, db, config, aiConfig, aiClient, p, t,
                { CalendarSync.canWrite(this) }, { refresh() }, { msg -> toast(msg) }
            )
        }))
        if (t.status != TodoStatus.DONE) {
            foot.addView(UiKit.tinyButton(this, "完成", p, "success", {
                db.markTodoDone(t.id, TimeUtil.iso(Date()))
                refresh()
                toast("已标记完成")
            }))
        }
        // v6.1：含已完成待办均可 AI 写日程，写完覆盖原待办/日程，不同时出现两条
        foot.addView(UiKit.tinyButton(this, "✨AI整理", p, "accent", {
            aiTodoToSchedule(t)
        }))
        foot.addView(UiKit.tinyButton(this, "删除", p, "danger", {
            // v8.12.0：用户删除待办 → 本地级联软删 + 重排提醒，系统日历保留
            CalendarSync.deleteTodoFullyKeepCalendar(this, db, t)
            removeCard(card)
            toast("待办已删除，系统日历日程已保留")
        }))
        card.addView(foot)
        // v4.1：点整张待办卡片 → 跳到识别日志页并高亮定位它的原通知栏消息
        card.setOnClickListener { openSourceNotification(t) }
        return card
    }

    /** v4.1：打开待办对应的原通知（识别日志页 + 高亮定位）；手动待办无原通知时给出提示 */
    private fun openSourceNotification(t: TodoRecord) {
        if (t.sourceNotificationId <= 0L) {
            toast("这是手动添加的待办，没有原通知消息")
            return
        }
        val origin = db.queryNotificationById(t.sourceNotificationId)
        if (origin == null) {
            toast("原通知已被删除，无法查看")
            return
        }
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(EXTRA_TYPE, MainActivity.TYPE_NOTIFY)
            putExtra(EXTRA_FOCUS_NOTIFICATION_ID, t.sourceNotificationId)
        })
    }

    private fun showTodoDetail(t: TodoRecord) {
        // v4.1：详情里附上「原通知栏消息」原文，让用户看到这条待办从哪条通知解析而来
        val origin = if (t.sourceNotificationId > 0L) db.queryNotificationById(t.sourceNotificationId) else null
        val info = buildString {
            append("标题：${t.title}\n\n")
            append("来源：${AppSource.label(t.sourceApp)}\n")
            append("类型：${TaskType.label(t.taskType)}\n")
            append("优先级：${Priority.label(t.priority)}\n")
            append("截止时间：${if (t.dueAt.isNotBlank()) TimeUtil.display(t.dueAt) else "无"}\n")
            append("状态：${if (t.status == TodoStatus.DONE) "已完成" else "待处理"}\n")
            if (t.note.isNotBlank()) append("备注：${t.note}\n")
            append("创建时间：${TimeUtil.display(t.createdAt)}")
            if (origin != null) {
                append("\n\n──── 原通知栏消息 ────\n")
                append(origin.content)
                append("\n\n判定：${verdictLabel(origin.parseCategory)}")
                if (origin.parseReason.isNotBlank()) append("\n依据：${origin.parseReason}")
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("待办详情")
            .setMessage(info)
            .setPositiveButton("关闭", null)
        if (origin != null) {
            builder.setNeutralButton("查看原通知") { _, _ -> openSourceNotification(t) }
        }
        UiKit.softDialog(builder.show())
    }

    // ------------------------------------------------------------------
    // 日程
    // ------------------------------------------------------------------
    private fun refreshSchedules() {
        val list = db.querySchedules(limit = 100).toMutableList()
        // v8.14.15：从通知「查看」跳进来时，把目标日程置顶
        if (focusItemId > 0L) {
            val idx = list.indexOfFirst { it.id == focusItemId }
            if (idx > 0) {
                val focused = list.removeAt(idx)
                list.add(0, focused)
            }
        }
        visibleIds = list.map { it.id }
        if (list.isEmpty()) {
            container.addView(empty("暂无日程。带时间的通知（如「明天下午3点开会」）会自动生成日程。"))
            return
        }
        for (s in list) container.addView(selectableCard(s.id, scheduleCard(s)))
        UiKit.staggerIn(container)
    }

    private fun scheduleCard(s: ScheduleRecord): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 14)
        card.addView(UiKit.text(this, s.title, 15f, p.textPrimary, bold = true))

        // v4.3 UI：时间块 + 来源说明（仅呈现方式调整，数据仍取原有字段）
        val timeChip = UiKit.text(this, "🕒 ${TimeUtil.display(s.startAt)}", 12f, p.accent, bold = true).apply {
            background = Theme.rounded(p.chip, 10)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
        metaRow.addView(timeChip)
        val srcLabel = when (s.source) {
            "notification" -> "通知生成"
            "ai_fallback" -> "AI 兜底"
            else -> "手动添加"
        }
        metaRow.addView(UiKit.text(this, srcLabel, 10f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        })
        if (s.location.isNotBlank()) {
            metaRow.addView(UiKit.text(this, " · ${s.location}", 10f, p.textMuted))
        }
        card.addView(metaRow)

        if (s.description.isNotBlank()) {
            card.addView(UiKit.text(this, s.description, 11f, p.textMuted, maxLines = 2).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
        }

        // v8.11：恢复完成键 + ✨AI 编辑；原 编辑 / 加日历 / 删除 保留，分两行避免拥挤
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        actionRow.addView(UiKit.tinyButton(this,
            if (s.status == ScheduleStatus.DONE) "↩️ 撤销" else "✅ 完成", p, "success", {
                toggleScheduleDone(s)
            }))
        actionRow.addView(UiKit.tinyButton(this, "✨ AI 编辑", p, "accent", {
            aiEditSchedule(s)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        card.addView(actionRow)

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        // v6.2：编辑日程（预填原标题/时间/地点/说明，保存后覆盖更新本地与系统日历）
        // v7.5：改调 openWithAi，编辑窗内多一个「✨AI整理回填」按钮
        foot.addView(UiKit.tinyButton(this, "✏️编辑", p, "soft", {
            ScheduleEditor.openWithAi(
                this, db, config, aiConfig, aiClient, p, s,
                { CalendarSync.canWrite(this) }, { refresh() }, { msg -> toast(msg) }
            )
        }))
        foot.addView(UiKit.tinyButton(this,
            if (s.calendarSynced) "已加日历" else "加日历", p, "accent", {
                CalendarSync.openInsert(this, s.title, s.startAt, s.endAt, s.description, s.location)
                db.markScheduleSynced(s.id)
                refresh()
                toast("请在系统日历中确认保存")
            }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        foot.addView(UiKit.tinyButton(this, "删除", p, "danger", {
            confirmDeleteSchedule(s, card)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        card.addView(foot)
        return card
    }

    /** 单条日程删除：二次确认，确认后局部移除播放平滑动画 */
    private fun confirmDeleteSchedule(s: ScheduleRecord, card: View) {
        val cascade = s.sourceTodoId > 0L
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("删除日程")
            .setMessage(if (cascade)
                "确定删除日程「${s.title}」？该日程由待办生成，将一并删除对应待办及其关联的其他日程。系统日历日程会原样保留，删除后不可恢复。"
            else
                "确定删除日程「${s.title}」？系统日历日程会原样保留，删除后不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                CalendarSync.deleteScheduleCascadeTodoKeepCalendar(this, db, s)
                removeCard(card)
                toast(if (cascade) "日程及其待办已删除，系统日历日程已保留" else "日程已删除，系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    // ------------------------------------------------------------------
    // 通知流 / 识别日志
    // ------------------------------------------------------------------
    private fun refreshNotifications() {
        val list = db.queryNotifications(limit = 60).toMutableList()

        // v5.1 bug 修复：带 focus id 打开时，原来只从「最近 60 条」里找原通知，
        // 一旦这条通知比较老（被新通知挤出 60 条之外）就找不到 → 页面一片空白、什么提示都没有，
        // 用户看到的就是「点待办进了通知流但啥也没干」。改为按 id 精确查询，无条件置顶。
        if (focusNotificationId > 0L) {
            val focused = db.queryNotificationById(focusNotificationId)
            if (focused != null) {
                list.removeAll { it.id == focusNotificationId }
                list.add(0, focused)
                container.addView(UiKit.text(
                    this, "🎯 已定位到该待办的原通知（下方高亮）", 12f, p.accent, bold = true
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                })
                // 同时弹出即时提示，用户不必自己找高亮块
                Toast.makeText(this, "已定位到这条待办的原通知", Toast.LENGTH_SHORT).show()
            } else {
                // 理论上 MainActivity 已提前校验过；这里兜底，避免再次出现「静默无反应」
                container.addView(UiKit.text(
                    this, "⚠️ 没找到这条待办对应的原通知，可能已被清空", 12f, p.warning, bold = true
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                })
            }
        }

        visibleIds = list.map { it.id }
        if (list.isEmpty()) {
            container.addView(empty("暂无识别记录。授权后，每条通知的判定结论与命中依据都会显示在这里。"))
            return
        }
        for (n in list) container.addView(selectableCard(n.id, notificationCard(n)))
        // 有定位目标时关闭错峰入场，否则高亮卡片会等动画才显现，看起来像「什么都没发生」
        if (focusNotificationId > 0L) {
            for (i in 0 until container.childCount) {
                val v = container.getChildAt(i)
                v.alpha = 1f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
            }
        } else {
            UiKit.staggerIn(container)
        }
    }

    private fun notificationCard(n: NotificationRecord): LinearLayout {
        val isFocus = focusNotificationId > 0L && n.id == focusNotificationId
        val bg = if (isFocus) {
            if (p.isDark) p.chip else "#FFF7E6"   // 高亮底色（浅色用暖黄，深色用主色浅底）
        } else if (p.isDark) p.cardSoft else if (n.isFiltered) p.bg else p.card
        val card = UiKit.card(this, p, radius = 16, pad = 12, bg = bg)
        if (isFocus) card.background = Theme.rounded(bg, 16, p.accent)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.badge(this, n.sourceApp, 28))
        head.addView(UiKit.text(this, AppSource.label(n.sourceApp), 12f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
        })
        head.addView(UiKit.chip(this, n.taskType))
        head.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        head.addView(UiKit.tinyButton(this, "删除", p, "soft", {
            db.deleteNotificationWithSamples(n.id)
            refresh()
        }))
        card.addView(head)

        card.addView(UiKit.text(this, n.content, 13f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7) }
        })

        // 原有底部信息行（关联待办时补一句提示）
        val footInfo = buildString {
            append(n.sender)
            append(" · ").append(TimeUtil.display(n.receivedAt))
            append(" · 优先级").append(Priority.label(n.priority))
            append(" · ").append(n.parseCategory).append("类")
            if (n.relatedTodoId > 0) append(" · 已生成待办")
        }
        card.addView(UiKit.text(this, footInfo, 10f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })

        // v3.8：判定结论 + 理由区块，沿用 Theme 圆角与调色板，不引入新视觉语言
        val explain = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.rounded(p.cardSoft, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val verdictRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        verdictRow.addView(verdictChip(n.parseCategory))
        if (n.aiUsed) {
            verdictRow.addView(UiKit.text(this, "AI 兜底", 10f, "#FFFFFF", bold = true).apply {
                background = Theme.rounded(p.accent2, 8)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            })
        }
        explain.addView(verdictRow)

        val reason = n.parseReason.ifBlank { fallbackReason(n.parseCategory) }
        explain.addView(UiKit.text(this, reason, 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        // v5.1：一键纠错——「这不是待办」把同类通知记入本地误判样本并删掉已生成的待办；
        // 已过滤的可「撤销过滤」。这是可持续的本地闭环，遇到新误判点一下即永久生效，
        // 不用再逐个关键词打补丁，也不联网、不消耗 token。
        val correctRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        if (n.isFiltered || db.hasFalsePositive(n.content)) {
            // v5.5 修复：撤销过滤必须真正重新识别这条通知，而不是只删一个样本指纹。
            // 先清误判/正样本两库，再用本地规则重跑原文，按新结论复位通知；
            // 这样卡片当场从「已过滤」变成「仅记录」或「待办」，用户能看到确凿变化。
            correctRow.addView(UiKit.tinyButton(this, "↩ 撤销过滤并重新识别", p, "soft", {
                recheckNotification(n)
            }))
        } else {
            correctRow.addView(UiKit.tinyButton(this, "⊘ 这不是待办", p, "soft", {
                val added = db.addFalsePositive(n.content)
                // v6.6：同时喂给本地二分类模型做负样本（充电空闲时增量并入）
                db.addNbSample(n.content, label = false)
                if (n.relatedTodoId > 0L) {
                    // v8.12.0：用户「这不是待办」纠错也保留系统日历事件
                    db.queryTodoById(n.relatedTodoId)?.let {
                        CalendarSync.deleteTodoFullyKeepCalendar(this, db, it)
                    } ?: db.deleteTodo(n.relatedTodoId)
                }
                db.markNotificationFiltered(n.id)
                toast(if (added) "已记住：同类通知以后只记录不生成待办" else "这类误判已经记过了")
                refresh()
            }))
        }
        // v5.2 双向学习：任何「还没生成待办」的通知都能手动恢复为待办，
        // 同时记入本地正样本库——下次同类通知直接照此生成，越用越准，不必改规则、不联网。
        if (n.relatedTodoId <= 0L) {
            correctRow.addView(UiKit.tinyButton(this, "＋ 恢复为待办", p, "accent", {
                val restoredTitle = n.content.take(40)
                val newId = db.insertTodo(
                    TodoRecord(
                        title = restoredTitle,
                        priority = n.priority,
                        dueAt = n.extractedTime,
                        source = "manual_restore",
                        sourceNotificationId = n.id,
                        createdAt = TimeUtil.iso(Date()),
                        taskType = n.taskType,
                        sourceApp = n.sourceApp,
                        note = "手动从识别日志恢复，原通知：${n.content.take(80)}"
                    )
                )
                db.restoreNotificationAsTodo(n.id, ParseCategory.B, newId, "你手动恢复为待办（已记入本地库）")
                db.addLearnedTodo(
                    n.content, restoredTitle, n.taskType, n.priority, n.extractedTime
                )
                // v6.6：同时喂给本地二分类模型做正样本
                db.addNbSample(n.content, label = true)
                toast("已恢复并记入本地库，下次同类自动识别为待办")
                refresh()
            }).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            })
            // v5.5：手动 AI 复核入口。用户可直接让 AI 复核任意「未生成待办」的通知，
            // 结果（含「未开启/失败/判定无需处理/捞回」）当场可见并写进识别日志，
            // 彻底解决「AI 兜底看不见、不知道有没有执行」的疑虑。
            correctRow.addView(UiKit.tinyButton(this, "🤖 AI 复核", p, "soft", {
                aiReviewNotification(n)
            }).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            })
        }
        explain.addView(correctRow)

        // v5.5：AI 复核留痕——一旦 AI 复核过，把它的结论直接显示在这张卡片上
        if (n.aiNote.isNotBlank()) {
            explain.addView(UiKit.text(this, n.aiNote, 11f, p.accent2, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }
        card.addView(explain)
        return card
    }

    /**
     * v5.5：撤销过滤 → 真正重新识别。
     * 1) 清掉这条内容在误判库、正样本库里的指纹，否则下次又被旧库命中；
     * 2) 用本地规则按通知原始时间重新解析原文；
     * 3) 新结论是待办(B/C)就重建待办（C 类连同日程），否则复位成「仅记录」；
     * 4) 同步清掉 is_filtered 与旧的 AI 标记，卡片当场变样，不再出现「点了没反应」。
     */
    private fun recheckNotification(n: NotificationRecord) {
        db.clearFalsePositivesFor(n.content)
        db.clearLearnedTodoFor(n.content)
        // v6.4：重新识别会重建待办/日程，先取消这条通知此前生成的旧日程，避免系统日历残留
        if (CalendarSync.canWrite(this)) {
            try { CalendarSync.clearSchedulesForNotification(this, db, n.id) } catch (e: Exception) { /* 静默降级 */ }
        }
        val base = Calendar.getInstance(Locale.CHINA).apply {
            time = TimeUtil.parse(n.receivedAt) ?: Date()
        }
        val r = parser.parse(n.content, base, n.sourceApp)
        val isTodo = r.category == ParseCategory.B || r.category == ParseCategory.C
        var newTodoId = 0L
        if (isTodo) {
            newTodoId = db.insertTodo(
                TodoRecord(
                    title = r.title.ifEmpty { n.content.take(40) },
                    priority = r.priority,
                    dueAt = r.extractedTime,
                    source = "notification",
                    sourceNotificationId = n.id,
                    createdAt = TimeUtil.iso(Date()),
                    taskType = r.taskType,
                    sourceApp = n.sourceApp,
                    note = "撤销过滤后重新识别生成"
                )
            )
            if (r.category == ParseCategory.C && r.extractedTime.isNotBlank()) {
                db.insertSchedule(
                    ScheduleRecord(
                        title = r.title.ifEmpty { n.content.take(40) },
                        startAt = r.extractedTime,
                        location = r.location,
                        source = "notification",
                        sourceTodoId = newTodoId,
                        sourceNotificationId = n.id,
                        createdAt = TimeUtil.iso(Date()),
                        description = "撤销过滤后重新识别：${n.content.take(80)}"
                    )
                )
                if (config.autoSyncCalendar) {
                    try {
                        // v6.1：覆盖模式写入，避免重复事件
                        CalendarSync.deleteByTitle(this, "【提前准备】${r.title}")
                        CalendarSync.autoInsert(
                            this, r.title, r.extractedTime,
                            CalendarSync.calendarBody(
                                r.title, r.extractedTime, r.location,
                                "撤销过滤后重新识别：${n.content.take(80)}"
                            ), location = r.location, replaceExisting = true
                        )
                    } catch (e: Exception) { /* 日历未授权时静默降级，不影响本地待办 */ }
                }
            }
        }
        val finalCategory = if (isTodo) r.category else ParseCategory.A
        val reason = if (isTodo) {
            "撤销过滤后按本地规则重新识别：${r.parseReason}"
        } else {
            "撤销过滤后重新识别，本地规则仍判为仅记录：${r.parseReason}"
        }
        db.resetNotificationAfterRecheck(n.id, finalCategory, newTodoId, reason)
        toast(if (isTodo) "已重新识别并恢复为待办" else "已撤销过滤：本地规则仍判为仅记录")
        refresh()
    }

    /**
     * v5.5：手动 AI 复核。把 AI 从黑盒变成用户可点、结果可见的透明能力。
     * 严格保持「默认免费不联网」：没开兜底 / 没填 Key 时只提示，绝不偷跑、绝不联网。
     * 复核后无论结论如何都写进 ai_note，识别日志卡片当场显示，用户亲眼看到 AI 干没干活。
     */
    private fun aiReviewNotification(n: NotificationRecord) {
        if (!aiConfig.isReady()) {
            toast("AI 兜底未开启：请到「我的 → AI 识别设置」开启并填入 Key")
            return
        }
        if (!aiConfig.reviewSuspicious) {
            toast("「只复核嫌疑通知」开关已关闭，手动复核仍可用，但建议开启")
        }
        toast("已提交 AI 复核，请稍候…")
        aiClient.recognize(n.content) { ai ->
            runOnUiThread {
                if (ai == null) {
                    db.updateNotificationAiNote(n.id, "🤖 AI 复核失败：网络或 Key 异常，原判定保持不变")
                    toast("AI 复核失败（网络 / Key / 额度），已保持原判定")
                    refresh()
                    return@runOnUiThread
                }
                if (!ai.hasTodo) {
                    db.updateNotificationAiNote(
                        n.id, "🤖 AI 已复核：判定无需处理（${TaskType.label(ai.taskType)}），未生成待办"
                    )
                    // v6.5：手动复核判定无需处理也沉淀负样本，下次同类本地直接过滤
                    db.addFalsePositive(n.content, source = "ai")
                    db.addNbSample(n.content, label = false)  // v6.6：同步喂给本地二分类模型
                    toast("AI 复核完成：判定无需处理（已记入忽略库）")
                    refresh()
                    return@runOnUiThread
                }
                // v6.4：AI 复核前先取消这条通知此前生成的旧日程（本地记录 + 系统日历事件），
                // 避免旧标题事件与 AI 整理后的新标题事件在系统日历里并存。
                if (CalendarSync.canWrite(this)) {
                    try { CalendarSync.clearSchedulesForNotification(this, db, n.id) } catch (e: Exception) { /* 静默降级 */ }
                }
                // AI 判定为待办 → 真正捞回：建待办（含时间的建日程）并复位通知
                val newId = db.insertTodo(
                    TodoRecord(
                        title = ai.title,
                        priority = ai.priority,
                        dueAt = ai.dueAt,
                        source = "ai_fallback",
                        sourceNotificationId = n.id,
                        createdAt = TimeUtil.iso(Date()),
                        taskType = ai.taskType,
                        sourceApp = n.sourceApp,
                        note = "识别日志手动 AI 复核捞回，原通知：${n.content.take(80)}"
                    )
                )
                if (ai.dueAt.isNotBlank()) {
                    // v6.0：日程描述 / 地点一律用 AI 整理后的内容，绝不把原通知原文写进日程与系统日历。
                    // 原通知仍完整保留在识别日志（NotificationRecord.content）供溯源。
                    val organized = ai.organizedDescription()
                    val schedId = db.insertSchedule(
                        ScheduleRecord(
                            title = ai.title,
                            startAt = ai.dueAt,
                            location = ai.location,
                            source = "ai_fallback",
                            sourceTodoId = newId,
                            sourceNotificationId = n.id,
                            createdAt = TimeUtil.iso(Date()),
                            description = organized
                        )
                    )
                    // v6.0：开启自动同步时，直接把「整理后」的事项/时间/地点写进系统日历
                    // v8.5：AI 来源默认不自动写系统日历，需用户在详情页点「加日历」确认；本地规则路径不变
                    if (config.autoSyncCalendar && !config.aiCalendarNeedsConfirm) {
                        try {
                            // v6.1：覆盖模式写入，先清理历史【提前准备】独立事件，避免系统日历出现两条
                            CalendarSync.deleteByTitle(this, "【提前准备】${ai.title}")
                            val prepMinutes = if (config.prepReminderEnabled)
                                CalendarSync.prepReminderMinutes(
                                    ai.dueAt, config.prepReminderDays, config.prepReminderTime
                                ) else -1
                            val eventId = CalendarSync.autoInsert(
                                this, ai.title, ai.dueAt, organized, location = ai.location,
                                prepReminderMinutesBefore = prepMinutes, replaceExisting = true
                            )
                            if (eventId > 0L) db.markScheduleSynced(schedId)
                        } catch (e: Exception) { /* 日历未授权时静默降级，不影响本地待办 */ }
                    }
                }
                val finalCategory = if (ai.dueAt.isNotBlank()) ParseCategory.C else ParseCategory.B
                val reason = "AI Manual 复核捞回：命中「${ai.title}」→ 已生成待办"
                db.restoreNotificationAsTodo(n.id, finalCategory, newId, reason)
                db.updateNotificationAiUsed(n.id, reason)
                db.updateNotificationAiNote(n.id, "🤖 AI 已复核并捞回：判定为待办「${ai.title}」")
                // v6.5 闭环：AI 捞回的待办写进正样本库，source=ai 置信度更高；
                // v8.7 回退后不再区分日程库，一律教二分类模型。
                db.addLearnedTodo(n.content, ai.title, ai.taskType, ai.priority, ai.dueAt, source = "ai")
                db.addNbSample(n.content, label = true)
                toast("AI 已捞回并记入本地正样本库：${ai.title}（下次同类直接识别）")
                refresh()
            }
        }
    }

    // ------------------------------------------------------------------
    // v5.7：批量 AI 审核入库——海量消息一次审完，判定结果自动沉淀进本地库。
    // 待办 → 正样本库(learned_todos)；无需处理 → 负样本库(false_positives)。
    // 以后同类通知直接命中本地库、零联网零 token，不必再逐条手动点纠错。
    // ------------------------------------------------------------------

    private var batchQueue: List<NotificationRecord> = emptyList()
    private var batchIndex = 0
    private var batchRescued = 0
    private var batchIgnored = 0
    private var batchFailed = 0

    /** 入口：筛选「未生成待办 + 未被 AI 审核过」的通知，确认后串行审核 */
    private fun startBatchAiReview() {
        if (batchReviewing) return
        if (!aiConfig.isReady()) {
            UiKit.softDialog(AlertDialog.Builder(this)
                .setTitle("AI 批量审核未开启")
                .setMessage("批量审核需要联网调用你自己的 AI Key（默认关闭）。\n请到「我的 → AI 识别设置」开启并填入 Key 后再试。\n\n不开启时本 APP 完全本地、免费、不联网。")
                .setPositiveButton("知道了", null).show())
            return
        }
        // 候选：还没生成待办、也没有 AI 审核留痕的通知（含被本地过滤掉的，正是要捞回的）
        val candidates = db.queryNotifications(limit = 200)
            .filter { it.relatedTodoId <= 0L && it.aiNote.isBlank() }
            .take(maxBatchReview)
        if (candidates.isEmpty()) {
            toast("没有需要审核的消息：未生成待办的都审核过了")
            return
        }
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("🤖 批量 AI 审核入库")
            .setMessage(
                "即将逐条审核 ${candidates.size} 条未处理消息（每条调用一次你的 AI Key）：\n" +
                "• 判为待办 → 生成待办，并记入本地正样本库\n" +
                "• 判为无需处理 → 记入本地忽略库\n\n" +
                "审完后同类通知本地直接识别，不再重复消耗。约 ${candidates.size} 次调用，按你的 Key 计费。"
            )
            .setPositiveButton("开始审核 ${candidates.size} 条") { _, _ ->
                batchQueue = candidates
                batchIndex = 0
                batchRescued = 0
                batchIgnored = 0
                batchFailed = 0
                batchReviewing = true
                batchProgress.visibility = View.VISIBLE
                renderToolRow()
                reviewNextBatch()
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** 串行审核下一条，避免并发打爆 API；每条结果立即入库 + 更新进度 */
    private fun reviewNextBatch() {
        if (batchIndex >= batchQueue.size) {
            finishBatchReview()
            return
        }
        val n = batchQueue[batchIndex]
        batchProgress.text = "🤖 AI 审核中 ${batchIndex + 1}/${batchQueue.size} …"
        aiClient.recognizeBatch(n.content) { ai ->
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                when {
                    ai == null -> {
                        batchFailed++
                        db.updateNotificationAiNote(n.id, "🤖 批量审核失败：网络/Key/额度异常，保持原判定")
                    }
                    !ai.hasTodo -> {
                        batchIgnored++
                        // 判定无需处理 → 记入负样本库（AI 来源权重更高），并清掉可能冲突的正样本
                        db.addFalsePositive(n.content, source = "ai")
                        db.addNbSample(n.content, label = false)  // v6.6：同步喂给本地二分类模型
                        db.clearLearnedTodoFor(n.content)
                        db.markNotificationFiltered(n.id)
                        db.updateNotificationAiNote(n.id, "🤖 AI 批量审核：无需处理 → 已记入本地忽略库")
                    }
                    else -> {
                        batchRescued++
                        applyBatchTodo(n, ai)
                    }
                }
                batchIndex++
                batchProgress.text = "🤖 AI 已审 ${batchIndex}/${batchQueue.size} · 待办 $batchRescued · 忽略 $batchIgnored"
                reviewNextBatch()
            }
        }
    }

    /** 批量审核判定为待办：建待办(含时间的建日程) + 写正样本库 + 复位通知，一条龙 */
    private fun applyBatchTodo(n: NotificationRecord, ai: AiTodoResult) {
        // v6.4：批量审核前先取消这条通知此前生成的旧日程，避免新旧两条在系统日历并存
        if (CalendarSync.canWrite(this)) {
            try { CalendarSync.clearSchedulesForNotification(this, db, n.id) } catch (e: Exception) { /* 静默降级 */ }
        }
        val newId = db.insertTodo(
            TodoRecord(
                title = ai.title,
                priority = ai.priority,
                dueAt = ai.dueAt,
                source = "ai_batch",
                sourceNotificationId = n.id,
                createdAt = TimeUtil.iso(Date()),
                taskType = ai.taskType,
                sourceApp = n.sourceApp,
                note = "AI 批量审核捞回，原通知：${n.content.take(80)}"
            )
        )
        if (ai.dueAt.isNotBlank()) {
            // v6.0：批量 AI 审核的日程同样用整理后描述 + 整理后地点，系统日历不再出现原通知原文
            val organized = ai.organizedDescription()
            val schedId = db.insertSchedule(
                ScheduleRecord(
                    title = ai.title,
                    startAt = ai.dueAt,
                    location = ai.location,
                    source = "ai_batch",
                    sourceTodoId = newId,
                    sourceNotificationId = n.id,
                    createdAt = TimeUtil.iso(Date()),
                    description = organized
                )
            )
            // v6.0：批量审核同样在开启自动同步时写入「整理后」的系统日历日程
            // v8.5：AI 来源默认不自动写系统日历，需用户在详情页点「加日历」确认；本地规则路径不变
            if (config.autoSyncCalendar && !config.aiCalendarNeedsConfirm) {
                try {
                    // v6.1：覆盖模式写入，避免系统日历重复事件
                    CalendarSync.deleteByTitle(this, "【提前准备】${ai.title}")
                    val prepMinutes = if (config.prepReminderEnabled)
                        CalendarSync.prepReminderMinutes(
                            ai.dueAt, config.prepReminderDays, config.prepReminderTime
                        ) else -1
                    val eventId = CalendarSync.autoInsert(
                        this, ai.title, ai.dueAt, organized, location = ai.location,
                        prepReminderMinutesBefore = prepMinutes, replaceExisting = true
                    )
                    if (eventId > 0L) db.markScheduleSynced(schedId)
                } catch (e: Exception) { /* 静默降级 */ }
            }
        }
        val finalCategory = if (ai.dueAt.isNotBlank()) ParseCategory.C else ParseCategory.B
        val reason = "AI 批量审核捞回：命中「${ai.title}」→ 已生成待办并入正样本库"
        db.restoreNotificationAsTodo(n.id, finalCategory, newId, reason)
        db.updateNotificationAiUsed(n.id, reason)
        db.updateNotificationAiNote(n.id, "🤖 AI 批量审核并捞回：「${ai.title}」→ 已记入本地正样本库")
        // 关键：写入本地正样本库（AI 来源权重），下次同类通知本地直接生成，不再走 AI。
        // v8.7 回退后一律按二分类待办样本沉淀，同类被反复确认时置信度持续上升。
        db.addLearnedTodo(n.content, ai.title, ai.taskType, ai.priority, ai.dueAt, source = "ai")
        db.addNbSample(n.content, label = true)
    }

    /** 审核完成：恢复按钮、汇总可见，并确认结果已沉淀到库 */
    private fun finishBatchReview() {
        batchReviewing = false
        batchProgress.visibility = View.GONE
        refresh()
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("✅ 批量审核完成")
            .setMessage(
                "共审核 ${batchQueue.size} 条：\n" +
                "• 捞回待办 $batchRescued 条 → 已入正样本库（下次同类自动生成）\n" +
                "• 无需处理 $batchIgnored 条 → 已入忽略库（下次同类自动过滤）\n" +
                "• 失败 $batchFailed 条 → 保持原判定，未改动\n\n" +
                "本地库已更新，越用越准、越用越少依赖 AI。"
            )
            .setPositiveButton("知道了", null).show())
    }

    /** 判定结论文字：与 ParseCategory 一一对应 */
    private fun verdictLabel(category: String): String = when (category) {
        ParseCategory.C -> "待办+日程"
        ParseCategory.B -> "待办"
        ParseCategory.A -> "仅记录·闲聊"
        ParseCategory.FILTERED -> "已过滤"
        else -> "未解析"
    }

    /** 判定结论配色：全部取自当前主题调色板，深浅色主题自动适配 */
    private fun verdictColor(category: String): String = when (category) {
        ParseCategory.C -> p.success
        ParseCategory.B -> p.accent
        ParseCategory.A -> p.textSecondary
        ParseCategory.FILTERED -> p.danger
        else -> p.textMuted
    }

    /** 结论 chip：形状 / 底色沿用 UiKit.chip 与 Theme.rounded 的既有风格 */
    private fun verdictChip(category: String): TextView =
        UiKit.text(this, verdictLabel(category), 11f, verdictColor(category), bold = true).apply {
            background = Theme.rounded(p.chip, 10)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(2) }
        }

    /** 旧数据（升级前入库、parse_reason 为空）的兜底说明，保证每条通知都有可解释文案 */
    private fun fallbackReason(category: String): String = when (category) {
        ParseCategory.C -> "命中动作词并识别到时间，生成待办与日程。"
        ParseCategory.B -> "命中动作/事务词但无明确时间，生成待办。"
        ParseCategory.A -> "未命中动作/时间词，判为普通消息，仅记录不生成待办。"
        ParseCategory.FILTERED -> "命中噪声规则，已过滤，仅保留记录。"
        else -> "尚未解析，仅保留记录。"
    }

    private fun confirmClearNotifications() {
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("清空通知流")
            .setMessage("仅删除本机通知记录，待办与日程保留。确定继续？")
            .setPositiveButton("确定") { _, _ ->
                db.clearNotifications()
                refresh()
                toast("通知流已清空")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    private fun empty(msg: String): TextView = UiKit.text(this, msg, 12f, p.textMuted).apply {
        setPadding(dp(8), dp(20), dp(8), dp(20))
    }

    // ==================================================================
    // v8.11：日程完成键 + ✨AI 编辑（手动 AI 不限流，结果回填表单后用户确认保存）
    // ==================================================================

    private fun toggleScheduleDone(s: ScheduleRecord) =
        ScheduleActions.toggleDone(this, db, s, { msg -> toast(msg) }) { refresh() }

    private fun aiEditSchedule(s: ScheduleRecord) =
        ScheduleActions.aiEdit(
            this, db, config, aiConfig, aiClient, p, s,
            { CalendarSync.canWrite(this) }, { msg -> toast(msg) }, { refresh() }
        )

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_TYPE = "type"
        /** v4.1：待点击「查看原通知」时传入，通知流页据此置顶高亮该通知 */
        const val EXTRA_FOCUS_NOTIFICATION_ID = "focus_notification_id"
        /** v5.9：主页「批量管理」入口跳进来时直接进多选模式 */
        const val EXTRA_AUTO_MULTI_SELECT = "auto_multi_select"
        /** v8.14.15：通知「查看」跳进来时高亮置顶的待办/日程 id */
        const val EXTRA_FOCUS_ITEM_ID = "focus_item_id"
        /** v8.14.17：通知「查看全部」跳进来时弹「该干的事」窗（只列未完成待办） */
        const val EXTRA_SHOW_PENDING_DIALOG = "show_pending_dialog"
    }
}
