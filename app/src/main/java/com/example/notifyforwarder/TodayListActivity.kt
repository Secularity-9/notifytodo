package com.example.notifyforwarder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Date

/**
 * v8.14.19：「今天该干的事」独立窗口。
 *
 * 用户反馈：通知卡片最多 6 行、标题还被主动截短，字显示不全；磨砂卡点一行就直接完成，容易误触。
 * 本窗口是完整清单页——通知「看全部」入口统一跳这里：
 * - 完整显示今天到期的待办 + 日程，外加未来 7 天内生效了「提前 N 天提醒」的事项；
 * - 标题自动换行、不截断、不省略；可上下滚动，条数不限；
 * - 每条明确分两个可点区域：**点标题/卡片进编辑**，**点「✓ 完成」按钮才完成**——杜绝误触；
 * - 已完成项置底、标题加删除线，可「撤销」；
 * - 纯本地读库，不联网。
 */
class TodayListActivity : Activity() {

    private lateinit var db: AppDatabase
    private lateinit var config: LocalConfig
    private lateinit var aiConfig: AiConfig
    private lateinit var aiClient: AiClient
    private lateinit var p: Theme.Palette
    private lateinit var listContainer: LinearLayout
    private lateinit var summaryText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = DbProvider.get(this)
        config = LocalConfig(this)
        aiConfig = AiConfig(this)
        aiClient = AiClient(aiConfig)
        p = Theme.of(config.themeMode)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(p.bg))
        }

        // 顶部：返回 + 标题 + 日期 + 口径说明
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(6))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(UiKit.ghostButton(this, "‹ 返回", p, { finish() }))
        titleRow.addView(UiKit.text(this, "📋 今天该干的事", 19f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(6) }
        })
        header.addView(titleRow)
        summaryText = UiKit.text(this, "", 12f, p.textSecondary).apply {
            background = GlassKit.pillDrawable(this@TodayListActivity, p)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        header.addView(summaryText)
        header.addView(UiKit.text(
            this,
            "点标题可编辑；点「✓ 完成」才算完成，避免误触。已完成项移到最下面。",
            11f, p.textMuted
        ).apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) } })
        // v8.14.20：用户反馈「窗口里没有日常加待办，啥也没有」——窗口直接加「＋ 手动添加待办/日程」，
        // 复用主页现成的手动添加弹窗（含 AI 整理、日历写入），不必退回主页再操作。
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        addRow.addView(UiKit.primaryButton(this, "＋ 手动添加待办", p, { openAdd(true) }, 40).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(5) }
        })
        addRow.addView(UiKit.primaryButton(this, "＋ 手动添加日程", p, { openAdd(false) }, 40).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(5) }
        })
        header.addView(addRow)
        root.addView(header)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.bg))
            addView(listContainer)
        }
        // v8.14.22：修复「窗口打开但列表全空」——root 是【竖向】LinearLayout，
        // 过去写 LayoutParams(0, 0, 1f) 的 weight 只作用于高度，宽度被定成 0dp，
        // 整张 ScrollView 渲染成 0 像素宽，标题/按钮（直接挂在 root 上）看得见、列表却一条不显示。
        // 竖向布局要占满宽度必须写 MATCH_PARENT，weight=1 只留给高度。
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        refresh()
        JellyAnim.pageInActivity(this)
    }

    override fun onResume() {
        super.onResume()
        if (::listContainer.isInitialized) refresh()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * v8.14.20：打开主页的手动添加弹窗。待办复用已有 EXTRA_OPEN_ADD_TODO；
     * 日程新增对称的 EXTRA_OPEN_ADD_SCHEDULE。
     * 关键：不能用 FLAG_ACTIVITY_CLEAR_TOP——那会清掉栈里的本窗口，用户保存后回不来。
     * 只用 SINGLE_TOP（本窗口在栈顶时 MainActivity 会新建实例压栈），本窗口留在栈底，
     * 保存后按返回 → 本窗口 onResume → refresh → 立刻看到新项。
     */
    private fun openAdd(isTodo: Boolean) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                putExtra(
                    if (isTodo) MainActivity.EXTRA_OPEN_ADD_TODO else MainActivity.EXTRA_OPEN_ADD_SCHEDULE,
                    true
                )
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast("打开添加失败，请从主页“+”添加")
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hasCalendarPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** 完整刷新：今日到期 + 未来 7 天生效提前提醒的事项，待办与日程合并展示，未完成在前。 */
    private fun refresh() {
        val today = TimeUtil.dateStr(Date())
        val dayStart = "${today}T00:00:00"
        val dayEnd = "${today}T23:59:59"
        val futureEnd = TimeUtil.iso(Date(System.currentTimeMillis() + 7L * 24 * 60 * 60 * 1000L))

        val todosToday = db.queryTodosDueBetween(dayStart, dayEnd).toMutableList()
        // v8.14.21：queryTodosDueBetween 只查 status=pending，今天已完成的待办查不出来；
        // 与状态栏卡片同口径补 queryDoneTodosOn(today)，已完成项在窗口里置底加删除线可见。
        todosToday.addAll(db.queryDoneTodosOn(today))
        val schedulesToday = db.querySchedulesBetween(dayStart, dayEnd).toMutableList()

        if (config.dayLeadEnabled) {
            for (t in db.queryTodosDueBetween(dayEnd, futureEnd)) {
                val leads = DayLeadReminder.effectiveLeads(
                    this, QuickActionReceiver.KIND_TODO, t.id, t.taskType
                )
                if (leads.isNotEmpty()) todosToday.add(t)
            }
            for (s in db.querySchedulesBetween(dayEnd, futureEnd)) {
                if (s.status != ScheduleStatus.PENDING) continue
                val leads = DayLeadReminder.effectiveLeads(
                    this, QuickActionReceiver.KIND_SCHEDULE, s.id, TaskType.GENERAL
                )
                if (leads.isNotEmpty()) schedulesToday.add(s)
            }
        }
        // v8.14.21：与状态栏常驻卡同口径的「空兜底」——未填截止时间的待办 due_at 为空，
        // queryTodosDueBetween 用 due_at>=? 永远查不到它们；状态栏卡片有兜底能显示，
        // 窗口此前没有 → 用户看到「状态栏有待办、点进来却空白」。这里补齐：
        // 今日到期 + 未来提醒都为空时，取全部未完成待办/日程（窗口不限制条数，全部显示）。
        if (todosToday.isEmpty() && schedulesToday.isEmpty()) {
            todosToday.addAll(
                db.getVisibleTodos().filter { it.status == TodoStatus.PENDING }
                    .sortedBy { if (it.dueAt.isBlank()) "9999" else it.dueAt }
            )
            schedulesToday.addAll(
                db.querySchedules().filter { it.status == ScheduleStatus.PENDING }
                    .sortedBy { if (it.startAt.isBlank()) "9999" else it.startAt }
            )
        }
        // 去重（今日 + 未来窗口可能交叠）
        val todos = todosToday.distinctBy { it.id }
        val schedules = schedulesToday.distinctBy { it.id }
        val pendingTodos = todos.filter { it.status == TodoStatus.PENDING }
        val doneTodos = todos.filter { it.status == TodoStatus.DONE }

        summaryText.text = "今天 $today · 待办 ${pendingTodos.size} 项未完成 / ${doneTodos.size} 项已完成 · 日程 ${schedules.size} 项"

        listContainer.removeAllViews()
        val anyTodo = todos.isNotEmpty()
        val anySchedule = schedules.isNotEmpty()
        if (!anyTodo && !anySchedule) {
            // v8.14.22：空状态直接报库内计数——若这里显示库中其实有数据，就是渲染问题；若真为 0 才是数据问题。
            val rawPending = db.getVisibleTodos().count { it.status == TodoStatus.PENDING }
            val rawSchedules = db.querySchedules().count { it.status == ScheduleStatus.PENDING }
            listContainer.addView(UiKit.text(
                this,
                "🎉 今天没有待办和日程\n（库内未完成：待办 $rawPending 条 · 日程 $rawSchedules 条）",
                15f, p.textSecondary
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(40), dp(12), dp(40))
            })
            return
        }

        if (anyTodo) {
            listContainer.addView(UiKit.text(this, "待办", 15f, p.accent, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            })
            pendingTodos.forEach { listContainer.addView(todoCard(it, today)) }
            doneTodos.forEach { listContainer.addView(todoCard(it, today)) }
        }

        if (anySchedule) {
            listContainer.addView(UiKit.text(this, "日程", 15f, p.accent, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12); bottomMargin = dp(6) }
            })
            schedules.sortedBy { if (it.startAt.isBlank()) "9999" else it.startAt }
                .forEach { listContainer.addView(scheduleCard(it, today)) }
        }
    }

    /** 待办卡片：标题完整换行不截断；点卡片进编辑；点「完成 / 撤销」按钮才改状态。 */
    private fun todoCard(t: TodoRecord, today: String): LinearLayout {
        val done = t.status == TodoStatus.DONE
        val card = UiKit.card(this, p, radius = 14, pad = 14)
        val title = UiKit.text(this, t.title.trim().ifEmpty { "未命名待办" }, 15f, p.textPrimary, bold = true)
        // 完整显示：不设 maxLines、不 ellipsize，自动换行
        title.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (done) title.paintFlags = title.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        card.addView(title)

        val meta = StringBuilder()
        if (t.dueAt.isNotBlank()) meta.append("⏰ ${TimeUtil.display(t.dueAt)}")
        if (TimeUtil.dateStr(TimeUtil.parse(t.dueAt) ?: Date(todayToMillis(today))) != today && t.dueAt.isNotBlank()) {
            meta.append(" · 截止 ${TimeUtil.displayShort(t.dueAt)}")
        }
        val leads = DayLeadReminder.effectiveLeads(this, QuickActionReceiver.KIND_TODO, t.id, t.taskType)
        if (leads.isNotEmpty()) meta.append(" · 提前${leads.maxOrNull()}天提醒")
        if (meta.isNotEmpty()) {
            card.addView(UiKit.text(this, meta.toString(), 12f, p.textSecondary).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }
        // v8.14.20：待办备注/原文也完整显示（此前窗口只列标题，溯源说明看不到）
        if (t.note.isNotBlank()) {
            card.addView(UiKit.text(this, t.note.trim(), 12f, p.textMuted).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        if (!done) {
            btnRow.addView(UiKit.tinyButton(this, "✓ 完成", p, tone = "success") {
                val now = TimeUtil.iso(Date())
                db.markTodoDone(t.id, now)
                db.setTodoRemindStage(t.id, 9999, now)
                NotificationHelper.cancelReminder(this, t.id)
                toast("已完成")
                ReminderScheduler.rescheduleAll(this)
                refresh()
            })
        } else {
            // v8.14.23：待办也能撤销完成（此前只有日程有撤销键）。恢复 PENDING + 重置提醒档位，
            // 与日程 ScheduleActions.toggleDone 的撤销分支同一处理链：清旧提醒→重排→刷新。
            btnRow.addView(UiKit.tinyButton(this, "↩ 撤销", p, tone = "soft") {
                db.markTodoUndone(t.id)
                NotificationHelper.cancelReminder(this, t.id)
                ReminderScheduler.rescheduleAll(this)
                toast("已撤销完成，待办恢复待处理")
                refresh()
            })
        }
        btnRow.addView(UiKit.tinyButton(this, "✏️ 编辑", p, tone = "soft") {
            TodoEditor.open(
                this, db, config, aiConfig, aiClient, p, t,
                { hasCalendarPermission() }, { refresh() }, { msg -> toast(msg) }
            )
        })
        card.addView(btnRow)

        // 点卡片正文进编辑（与"完成"按钮分离，互不干扰）
        title.setOnClickListener {
            TodoEditor.open(
                this, db, config, aiConfig, aiClient, p, t,
                { hasCalendarPermission() }, { refresh() }, { msg -> toast(msg) }
            )
        }
        UiKit.pressEffect(title)
        return card
    }

    /** 日程卡片：同样标题完整显示、完成与编辑分离。 */
    private fun scheduleCard(s: ScheduleRecord, today: String): LinearLayout {
        val done = s.status == ScheduleStatus.DONE
        val card = UiKit.card(this, p, radius = 14, pad = 14)
        val title = UiKit.text(this, s.title.trim().ifEmpty { "未命名日程" }, 15f, p.textPrimary, bold = true)
        title.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (done) title.paintFlags = title.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        card.addView(title)

        val meta = StringBuilder()
        if (s.startAt.isNotBlank()) meta.append("🕒 ${TimeUtil.display(s.startAt)}")
        if (s.location.isNotBlank()) meta.append(" · 📍 ${s.location.trim()}")
        val leads = DayLeadReminder.effectiveLeads(this, QuickActionReceiver.KIND_SCHEDULE, s.id, TaskType.GENERAL)
        if (leads.isNotEmpty()) meta.append(" · 提前${leads.maxOrNull()}天提醒")
        if (meta.isNotEmpty()) {
            card.addView(UiKit.text(this, meta.toString(), 12f, p.textSecondary).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }
        if (s.description.isNotBlank()) {
            card.addView(UiKit.text(this, s.description.trim(), 12f, p.textMuted).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        btnRow.addView(UiKit.tinyButton(this, if (done) "↩ 撤销" else "✓ 完成", p,
            tone = if (done) "soft" else "success") {
            ScheduleActions.toggleDone(this, db, s, { msg -> toast(msg) }) { refresh() }
        })
        btnRow.addView(UiKit.tinyButton(this, "✏️ 编辑", p, tone = "soft") {
            ScheduleEditor.open(
                this, db, config, p, s, { hasCalendarPermission() },
                { refresh() }, { msg -> toast(msg) }
            )
        })
        card.addView(btnRow)

        title.setOnClickListener {
            ScheduleEditor.open(
                this, db, config, p, s, { hasCalendarPermission() },
                { refresh() }, { msg -> toast(msg) }
            )
        }
        UiKit.pressEffect(title)
        return card
    }

    private fun todayToMillis(today: String): Long = try {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA).parse(today)?.time
            ?: System.currentTimeMillis()
    } catch (_: Exception) {
        System.currentTimeMillis()
    }
}
