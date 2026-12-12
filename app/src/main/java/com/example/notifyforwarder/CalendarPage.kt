package com.example.notifyforwarder

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * v8.0 日历页（第 5 个 Tab）——月视图 + 当日事项。
 *
 * 纯展示层：数据来自 [CalendarData.build]（只读聚合），本类不写数据库、不改任何业务逻辑。
 * 视觉：雾青/雾紫低饱和配色、半透明玻璃卡片、柔和圆角、事项小圆点按类型着色，清爽科技感。
 */
class CalendarPage(
    private val activity: MainActivity,
    private val p: Theme.Palette
) {
    private val monthFmt = SimpleDateFormat("yyyy年 MM月", Locale.CHINA)
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private val dayFmt = SimpleDateFormat("d", Locale.CHINA)

    private var cursor: Calendar = Calendar.getInstance(Locale.CHINA).apply {
        set(Calendar.DAY_OF_MONTH, 1)
    }
    private var selectedDate: String = dateFmt.format(Date())
    /** v8.3：不再写死——每次渲染动态同步真实日期，跨天后「今天」高亮自动跟随 */
    private var today: String = dateFmt.format(Date())
    /** 用户是否手动翻看过其它月份 / 选过其它日期；为 true 时跨天不强行拉回今天 */
    private var userNavigating = false
    private val todayHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val todayWatcher = object : Runnable {
        override fun run() {
            val realToday = dateFmt.format(Date())
            if (realToday != today && ::tvMonth.isInitialized) {
                syncToday(realToday)
                render()
            }
            // 每分钟检查一次是否跨天（开销极小；页面常驻，故一直挂着）
            todayHandler.postDelayed(this, 60_000L)
        }
    }

    /**
     * 把「今天」同步到真实日期。跨天/跨月时：
     * - 若用户此前没手动翻月份，显示月份自动跟到新的今天所在月；
     * - 若用户此前选中的就是旧的今天，选中格也跟到新的今天；
     * - 用户手动浏览其它月份/日期时保持不动，不打扰。
     */
    private fun syncToday(realToday: String) {
        val oldToday = today
        today = realToday
        if (!userNavigating) {
            selectedDate = realToday
            val now = Calendar.getInstance(Locale.CHINA)
            cursor = Calendar.getInstance(Locale.CHINA).apply { set(Calendar.DAY_OF_MONTH, 1) }
        } else if (selectedDate == oldToday) {
            // 用户没主动选别的日子，只是停在昨天 → 跟随到今天
            selectedDate = realToday
        }
    }

    private lateinit var tvMonth: TextView
    private lateinit var grid: LinearLayout
    private lateinit var dayList: LinearLayout
    private lateinit var tvDayTitle: TextView

    private var todoProvider: () -> List<TodoRecord> = { emptyList() }
    private var scheduleProvider: () -> List<ScheduleRecord> = { emptyList() }

    /** 设置数据提供者（由 MainActivity 接入 db 查询） */
    fun setDataProviders(todos: () -> List<TodoRecord>, schedules: () -> List<ScheduleRecord>) {
        todoProvider = todos
        scheduleProvider = schedules
    }

    /** 构建整页视图 */
    fun build(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 页头（科技感标题 + 说明）
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.gradient(p.bannerStart, p.bannerEnd, 18)
            setPadding(activity.dp(16), activity.dp(15), activity.dp(16), activity.dp(15))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(12) }
            addView(UiKit.text(activity, "🗓️  日历总览", 19f, "#FFFFFF", bold = true))
            addView(UiKit.text(
                activity, "日程落格 · 考试/作业提前铺开 · 点某天看当天事项", 11f, "#EDE9FE"
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = activity.dp(6) }
            })
        })

        // 月份导航卡
        val nav = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GlassKit.cardDrawable(activity, p, 18)
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(10) }
        }
        val prev = navBtn("‹")
        tvMonth = UiKit.text(activity, "", 16f, p.textPrimary, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val next = navBtn("›")
        val todayBtn = UiKit.text(activity, "今天", 12f, p.accent, bold = true).apply {
            background = Theme.rounded(p.chip, 14)
            setPadding(activity.dp(10), activity.dp(5), activity.dp(10), activity.dp(5))
            setOnClickListener {
                userNavigating = false
                val now = Calendar.getInstance(Locale.CHINA)
                today = dateFmt.format(now.time)
                cursor = Calendar.getInstance(Locale.CHINA).apply { set(Calendar.DAY_OF_MONTH, 1) }
                selectedDate = today
                render()
            }
        }
        prev.setOnClickListener { shiftMonth(-1) }
        next.setOnClickListener { shiftMonth(1) }
        nav.addView(prev); nav.addView(tvMonth); nav.addView(next)
        nav.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(activity.dp(8), 1) })
        nav.addView(todayBtn)
        root.addView(nav)

        // 星期表头
        root.addView(weekHeader())

        // 月历网格（容器，动态填充 6 行 x 7 列）
        grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassKit.cardDrawable(activity, p, 18)
            setPadding(activity.dp(6), activity.dp(8), activity.dp(6), activity.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(12) }
        }
        root.addView(grid)

        // 当日事项标题 + 列表
        tvDayTitle = UiKit.text(activity, "", 15f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(6) }
        }
        root.addView(tvDayTitle)
        dayList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(dayList)

        render()
        // v8.3：启动跨天检测（页面常驻，每分钟比对一次真实日期，跨天自动重绘）
        todayHandler.removeCallbacks(todayWatcher)
        todayHandler.post(todayWatcher)
        return root
    }

    /** 供外部（切 Tab / 数据变化）刷新 */
    fun refresh() {
        if (::tvMonth.isInitialized) render()
    }

    private fun navBtn(symbol: String): TextView = UiKit.text(activity, symbol, 24f, p.textPrimary, bold = true).apply {
        gravity = Gravity.CENTER
        background = Theme.rounded(p.cardSoft, 14)
        layoutParams = LinearLayout.LayoutParams(activity.dp(38), activity.dp(38))
        setOnClickListener { }
    }

    private fun weekHeader(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = activity.dp(2) }
        val weeks = listOf("日", "一", "二", "三", "四", "五", "六")
        weeks.forEach {
            addView(UiKit.text(activity, it, 11f, p.textMuted, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    private fun shiftMonth(delta: Int) {
        userNavigating = true
        cursor.add(Calendar.MONTH, delta)
        render()
    }

    /** 重绘月份网格 + 当日事项 */
    private fun render() {
        // v8.3：渲染前先按真实时间校准「今天」，杜绝跨天后高亮停在昨天
        val realToday = dateFmt.format(Date())
        if (realToday != today) syncToday(realToday)
        tvMonth.text = monthFmt.format(cursor.time)

        val data = CalendarData.build(todoProvider(), scheduleProvider())

        grid.removeAllViews()
        val first = (cursor.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
        val startDow = first.get(Calendar.DAY_OF_WEEK) - 1 // 0=周日
        val daysInMonth = first.getActualMaximum(Calendar.DAY_OF_MONTH)

        var day = 1 - startDow
        val totalCells = 42 // 固定 6 行，布局稳定
        for (week in 0 until 6) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            for (col in 0 until 7) {
                row.addView(dayCell(day, daysInMonth, data))
                day++
            }
            // 若本月 6 行全空可省略最后一行，但保持 42 格更稳定；这里始终加行
            grid.addView(row)
            if (day > daysInMonth && week >= 4) break // 至少 5 行，覆盖完就停
        }

        renderDay(data)
    }

    /** 单个日期格 */
    private fun dayCell(
        dayNum: Int,
        daysInMonth: Int,
        data: Map<String, List<CalendarData.Entry>>
    ): View {
        val inMonth = dayNum in 1..daysInMonth
        val cellDate = if (inMonth) {
            String.format(Locale.CHINA, "%04d-%02d-%02d",
                cursor.get(Calendar.YEAR), cursor.get(Calendar.MONTH) + 1, dayNum)
        } else ""

        val isToday = cellDate == today
        val isSelected = cellDate == selectedDate

        val cell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(activity.dp(2), activity.dp(7), activity.dp(2), activity.dp(7))
            layoutParams = LinearLayout.LayoutParams(0, activity.dp(52), 1f).apply {
                leftMargin = activity.dp(2); rightMargin = activity.dp(2)
            }
            background = when {
                isSelected -> Theme.rounded(p.accent, 12)
                isToday -> Theme.rounded(p.chip, 12, p.accent)
                else -> null
            }
            alpha = if (inMonth) 1f else 0.28f
        }

        val dateColor = when {
            isSelected || isToday -> "#FFFFFF"
            inMonth -> p.textPrimary
            else -> p.textMuted
        }
        cell.addView(UiKit.text(activity, if (inMonth) dayNum.toString() else "", 12f, dateColor, bold = isToday || isSelected))

        // 事项小圆点（最多 3 个，按类型着色）
        val dots = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(4) }
        }
        if (inMonth) {
            val entries = CalendarData.entriesOn(data, cellDate)
            val colors = entries.take(3).map { dotColor(it.type) }.distinct().take(3)
            colors.forEach { c ->
                dots.addView(View(activity).apply {
                    background = Theme.circle(c)
                    layoutParams = LinearLayout.LayoutParams(activity.dp(5), activity.dp(5)).apply {
                        leftMargin = activity.dp(2); rightMargin = activity.dp(2)
                    }
                })
            }
        }
        cell.addView(dots)

        if (inMonth) {
            cell.setOnClickListener {
                userNavigating = true
                selectedDate = cellDate
                val data2 = CalendarData.build(todoProvider(), scheduleProvider())
                renderDay(data2)
                // 重绘网格以更新选中态
                render()
            }
        }
        return cell
    }

    /** 渲染选中日期的事项列表 */
    private fun renderDay(data: Map<String, List<CalendarData.Entry>>) {
        if (!::tvDayTitle.isInitialized) return
        val entries = CalendarData.entriesOn(data, selectedDate)
        val isToday = selectedDate == today
        tvDayTitle.text = "${selectedDate.substring(5)}${if (isToday) " · 今天" else ""}  ·  ${entries.size} 项"

        dayList.removeAllViews()
        if (entries.isEmpty()) {
            dayList.addView(UiKit.text(activity, "这一天暂无事项", 12f, p.textMuted).apply {
                background = GlassKit.cardDrawable(activity, p, 14)
                setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(12))
            })
            return
        }
        for ((idx, e) in entries.withIndex()) {
            dayList.addView(entryCard(e, idx))
        }
        UiKit.staggerIn(dayList)
    }

    /** 当日事项卡片（v8.1：标题两行 + 时间/地点摘要，整卡可点击看详情） */
    private fun entryCard(e: CalendarData.Entry, index: Int): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GlassKit.cardDrawable(activity, p, 14)
            setPadding(activity.dp(12), activity.dp(11), activity.dp(12), activity.dp(11))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(8) }
        }
        // 左侧类型色条
        card.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor(dotColor(e.type)))
            layoutParams = LinearLayout.LayoutParams(activity.dp(4), activity.dp(34)).apply {
                rightMargin = activity.dp(10)
            }
        })
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        // 标题最多两行，空间不够自动折行/省略，点进去看完整内容
        col.addView(UiKit.text(activity, e.title, 13f, p.textPrimary, bold = true, maxLines = 2))
        // 摘要行：时间 + 地点（任一非空才显示），让列表里就能看到关键信息
        val summary = buildString {
            if (e.timeText.isNotBlank()) append(e.timeText)
            if (e.location.isNotBlank()) {
                if (isNotEmpty()) append("  ·  ")
                append("📍").append(e.location)
            }
        }
        if (summary.isNotEmpty()) {
            col.addView(UiKit.text(activity, summary, 11f, p.textSecondary, maxLines = 1).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = activity.dp(3) }
            })
        }
        card.addView(col)
        // 右侧类型 chip + "›" 可点击提示
        card.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(UiKit.text(activity, TaskType.shortLabel(e.type), 10f, TaskType.chipFgHex(e.type), bold = true).apply {
                background = Theme.rounded(TaskType.chipBgHex(e.type), 10)
                setPadding(activity.dp(7), activity.dp(2), activity.dp(7), activity.dp(2))
            })
            addView(UiKit.text(activity, "›", 16f, p.textMuted, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = activity.dp(2) }
            })
        })
        card.setOnClickListener { showEntryDetail(e) }
        return card
    }

    /** 点击事项：条理展示完整时间 / 地点 / 内容 / 来源，空间不够时点开看全 */
    private fun showEntryDetail(e: CalendarData.Entry) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GlassKit.cardDrawable(activity, p, 16)
            setPadding(activity.dp(18), activity.dp(16), activity.dp(18), activity.dp(12))
        }
        // 标题（可多行完整显示）
        box.addView(UiKit.text(activity, e.title, 16f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(10) }
        })
        // 类型 / 来源 chip 行
        box.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(10) }
            addView(UiKit.text(activity, TaskType.shortLabel(e.type), 10f, TaskType.chipFgHex(e.type), bold = true).apply {
                background = Theme.rounded(TaskType.chipBgHex(e.type), 10)
                setPadding(activity.dp(7), activity.dp(2), activity.dp(7), activity.dp(2))
            })
            val kind = e.sourceKind.ifEmpty { if (e.isCountdown) "倒计时准备" else "事项" }
            addView(UiKit.text(activity, kind, 10f, p.textSecondary, bold = true).apply {
                background = Theme.rounded(p.chip, 10)
                setPadding(activity.dp(7), activity.dp(2), activity.dp(7), activity.dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = activity.dp(6) }
            })
        })
        // 详情行：时间 / 地点 / 内容 / 倒计时说明
        fun detailRow(label: String, value: String) {
            if (value.isBlank()) return
            box.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = activity.dp(6) }
                addView(UiKit.text(activity, label, 12f, p.textMuted, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(activity.dp(52), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                addView(UiKit.text(activity, value, 12f, p.textPrimary).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
            })
        }
        detailRow("时间", e.detailTime.ifEmpty { e.timeText })
        detailRow("地点", e.location)
        if (e.isCountdown) detailRow("提醒", "这是提前铺开的准备条目，${e.timeText}")
        detailRow("内容", e.description)

        val scroll = ScrollView(activity).apply { addView(box) }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("日程详情")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .create()
        dialog.show()
        UiKit.softDialog(dialog)
    }

    /** 类型对应圆点色（v8.1：跟随 TaskType 主题配色，不再硬编码） */
    private fun dotColor(type: String): String = TaskType.chipFgHex(type)
}
