package com.example.notifyforwarder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.Notification
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 主界面（v4.4 · 5 模块 + 底部 4 Tab 重构版）。
 *
 * 「待办」Tab 自上而下 5 模块：
 *   ① 标题区（渐变标题 + 副标题 + 授权状态 + 主题切换）
 *   ② 通知使用权模块（状态 + 开启使用权 / 通知权限 + 监听 APP 数量）
 *   ③ APP 白名单模块（16 项彩色圆点勾选列表 + 新增 APP）
 *   ④ 今日待办模块（来源配色 + 四类标签 + 优先级 + 统计 + 完成 / 删除）
 *   ⑤ 日程安排模块（时间块 + 来源 + 加日历 / 单条删除 / 全部清空）
 *
 * 底部 4 Tab：待办 / 日程 / 复盘 / 我的。
 * 原「数据概览、功能中心、识别日志、AI 设置、个人设置、测试数据、复盘设置、晚间播报」
 * 全部搬迁到「日程 / 复盘 / 我的」三个 Tab，功能入口一个不丢。
 *
 * 默认全部本地运行、不联网；仅当用户手动开启 AI 兜底并填入 Key 后才会走外部模型。
 */
class MainActivity : Activity() {

    private lateinit var db: AppDatabase
    private lateinit var config: LocalConfig
    private lateinit var aiConfig: AiConfig
    private lateinit var aiClient: AiClient
    private lateinit var p: Theme.Palette
    private lateinit var tvBannerStatus: TextView
    private lateinit var tvThemeToggle: TextView
    private lateinit var statsContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgress: TextView
    private lateinit var tvAuthStatus: TextView
    // v8.14.3：「我的」页顶部通知栏状态卡——直接显示权限/渠道状态，用户能一眼看懂
    private lateinit var tvNotificationStatus: TextView
    // v8.14.5：首屏通知诊断横幅文字
    private lateinit var tvNotifDiag: TextView
    private lateinit var todoHomeContainer: LinearLayout
    private lateinit var scheduleHomeContainer: LinearLayout

    // ---- v4.4：5 模块 + 底部 4 Tab 布局 ----
    private lateinit var tabHost: FrameLayout
    private lateinit var whitelistInlineContainer: LinearLayout
    /** v4.6：白名单可折叠容器（默认收起，点标题展开） */
    private lateinit var whitelistBody: LinearLayout
    private lateinit var tvWhitelistSummary: TextView
    private lateinit var tvWhitelistArrow: TextView
    /** v8.5：白名单空勾选警示（未勾选任何 APP 时显示，只提示不改监听逻辑） */
    private lateinit var tvWhitelistSecurityHint: TextView
    private var whitelistExpanded = false
    private lateinit var scheduleFullContainer: LinearLayout
    private lateinit var tvTodoStats: TextView
    private lateinit var weeklyChartContainer: LinearLayout
    private val tabPages = mutableListOf<View>()
    private val tabLabels = mutableListOf<TextView>()
    private val tabIcons = mutableListOf<TextView>()
    /** v5.0：单一共享胶囊（滑动时跟随手指连续移动，松手吸附），替代原来每 Tab 独立光斑 */
    private lateinit var slidePill: View
    private var dockTabWidth = 0f      // 单个 Tab 的宽度（px）
    private var dockBarLeftPx = 0f     // bar 相对 dockWrap 的左边界（px）
    private var currentTab = 0
    /** v8.0：日历页（第 5 个 Tab） */
    private var calendarPage: CalendarPage? = null

    private var whitelistDialog: AlertDialog? = null
    private var addAppDialog: AlertDialog? = null
    private var pickerDialog: AlertDialog? = null
    /** v5.3：手动添加日程弹窗 */
    private var addScheduleDialog: AlertDialog? = null
    /** v6.3：手动添加待办弹窗 */
    private var addTodoDialog: AlertDialog? = null
    /** v8.11：识图选中的相册图片 URI（系统相册选图，不需要拍照权限） */
    private var pendingImageUri: Uri? = null

    /** v8.14.12：识图多事项确认队列（递归逐个弹窗，旋转屏幕可恢复） */
    private var visionQueue: java.util.ArrayDeque<AiVisionItem> = java.util.ArrayDeque()
    private var visionTotal = 0
    private var visionWritten = 0
    private var visionDialog: AlertDialog? = null

    /** 本机已安装应用条目（用于「从本机已安装应用挑选」） */
    private data class InstalledAppInfo(
        val label: String,
        val pkg: String,
        val icon: android.graphics.drawable.Drawable?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = DbProvider.get(this)
        config = LocalConfig(this)
        aiConfig = AiConfig(this)
        aiClient = AiClient(aiConfig)
        p = Theme.of(config.themeMode)

        NotificationHelper.ensureChannels(this)
        // v8.14.2 修复「通知栏没有卡片」：先申请通知权限，授权成功回调里立即补发卡片。
        // 旧版先 refresh 后申请权限；Android 13+ 无权限时 notify 被系统静默丢弃且无回调重发，
        // 覆盖安装重置权限后卡片就永远不出现。
        requestNotificationPermission()
        ReminderScheduler.rescheduleAll(this)

        // v8.2：过期自动清理（每天一次，后台线程，内部已去重；若清了数据再由 onResume 刷新 UI）
        runExpiryCleanupIfNeeded()

        buildUi()
        // v8.14.4：权限已开但通知栏没卡片时，弹一次自检诊断窗（vivo 等 ROM 会静默拦截通知）
        showNotificationSelfCheckIfNeeded()
        // v8.14.0：通知卡片「＋新建任务」带 extra 进来时，直接弹出新增待办弹窗
        if (intent.getBooleanExtra(EXTRA_OPEN_ADD_TODO, false)) {
            showAddTodoDialog()
        }
        // v8.14.20：「今天该干的事」窗口「＋手动添加日程」带 extra 进来时，直接弹出新增日程弹窗
        if (intent.getBooleanExtra(EXTRA_OPEN_ADD_SCHEDULE, false)) {
            showAddScheduleDialog()
        }
        // v8.14.12：旋转/重建后恢复未确认完的识图队列，从剩余项继续弹窗
        restoreVisionQueue(savedInstanceState)
    }

    /** v8.14.12：保存未确认完的识图队列（旋转屏幕不丢） */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        try {
            val arr = org.json.JSONArray()
            visionQueue.forEach { arr.put(it.toJson()) }
            outState.putString("pending_vision_queue", arr.toString())
            outState.putInt("pending_vision_total", visionTotal)
            outState.putInt("pending_vision_written", visionWritten)
        } catch (_: Exception) { }
    }

    /** v8.14.12：恢复识图队列，若有剩余项则继续弹窗 */
    private fun restoreVisionQueue(state: Bundle?) {
        val s = state?.getString("pending_vision_queue") ?: return
        if (s.isBlank()) return
        try {
            val arr = org.json.JSONArray(s)
            val restored = (0 until arr.length()).map { AiVisionItem.fromJson(arr.getJSONObject(it)) }
            if (restored.isEmpty()) return
            visionQueue.clear()
            visionQueue.addAll(restored)
            visionTotal = state.getInt("pending_vision_total", restored.size)
            visionWritten = state.getInt("pending_vision_written", 0)
            showNextVisionItem()
        } catch (_: Exception) { }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 栈中已有 MainActivity 时走这里，同样直接弹出新增待办弹窗
        if (intent.getBooleanExtra(EXTRA_OPEN_ADD_TODO, false)) {
            showAddTodoDialog()
        }
        // v8.14.20：栈中已有 MainActivity 时，「＋手动添加日程」同样弹窗
        if (intent.getBooleanExtra(EXTRA_OPEN_ADD_SCHEDULE, false)) {
            showAddScheduleDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        p = Theme.of(config.themeMode)
        // v8.2：App 常驻跨天时，回到前台也会检查一次（内部按天去重，重复调用无副作用）
        runExpiryCleanupIfNeeded(onCleaned = { refreshAll() })
        refreshAll()
        // v8.14.3：从系统设置页返回后立即刷新通知栏状态显示
        if (::tvNotificationStatus.isInitialized) tvNotificationStatus.post { refreshNotificationStatus() }
    }

    /**
     * v8.2：后台执行过期清理。清理本身很快，但涉及系统日历查询，故放单线程池；
     * 有清理结果时回主线程刷新 UI 并轻提示一次（每天最多一次，不打扰）。
     * v8.11.4：同时执行已完成待办清理（只软删待办、日历与日程保留），两者各自按天去重。
     */
    private fun runExpiryCleanupIfNeeded(onCleaned: (() -> Unit)? = null) {
        Thread {
            try {
                val r = ExpiryCleaner.run(this, db, config)
                val dr = DoneTodoCleaner.run(this, db, config)
                // v8.5：通知原始正文按保留期（默认 30 天）自动替换为占位文本，只留元数据。
                NoticeRetentionCleaner.run(db, config)
                if (r.total > 0 || dr.todosCleaned > 0) {
                    runOnUiThread {
                        onCleaned?.invoke()
                        toast("已自动移走 ${r.total} 条过期事项、${dr.todosCleaned} 条已完成待办（回收站可恢复，日历与日程保留）")
                    }
                }
            } catch (e: Exception) { /* 清理异常静默，绝不影响 App 启动 */ }
        }.start()
    }

    // ------------------------------------------------------------------
    // 界面构建
    // ------------------------------------------------------------------
    /**
     * 整体布局——顶部内容区 + 底部 5 Tab（v8.0 新增「日历」页）。
     * 待办 Tab 严格按文档自上而下 5 模块；日程 / 日历 / 复盘 / 我的承载原有全部功能入口。
     * 所有业务逻辑（解析、提醒、复盘、日历、白名单）保持原样，仅改变呈现位置。
     */
    private fun buildUi() {
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // v4.8：透明，让底层环境光斑透出
            setBackgroundColor(Color.TRANSPARENT)
        }
        tabHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        tabPages.clear()
        tabPages.add(buildTodoPage())
        tabPages.add(buildSchedulePage())
        tabPages.add(buildCalendarPage())   // v8.0：日历总览
        tabPages.add(buildReviewPage())
        tabPages.add(buildMinePage())
        tabPages.forEachIndexed { i, view ->
            view.visibility = if (i == 0) View.VISIBLE else View.GONE
            tabHost.addView(view)
        }
        shell.addView(tabHost)
        shell.addView(buildTabBar())

        // v4.8：根布局加环境光斑层（底层漂移，内容半透明玻璃透出层次）
        val stage = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(p.bg))
        }
        val glowA = View(this).apply {
            // v8.1：提亮淡青雾光斑（低饱和，替代原高饱和宝蓝）
            background = GlassKit.glowDrawable(this@MainActivity, if (p.isDark) "#3E6570" else "#C6E7E3")
            layoutParams = FrameLayout.LayoutParams(dp(230), dp(230)).apply {
                leftMargin = -dp(50); topMargin = -dp(40)
            }
        }
        val glowB = View(this).apply {
            // v8.1：提亮浅紫雾光斑
            background = GlassKit.glowDrawable(this@MainActivity, if (p.isDark) "#59527D" else "#DED5EF")
            layoutParams = FrameLayout.LayoutParams(dp(270), dp(270)).apply {
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
                rightMargin = -dp(70); bottomMargin = dp(50)
            }
        }
        stage.addView(glowA)
        stage.addView(glowB)
        stage.addView(shell, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        setContentView(stage)
        // 光斑缓慢漂移（无障碍开启时自动跳过）
        stage.post {
            GlassKit.floatLight(glowA, 0f, dp(34).toFloat(), 0f, dp(26).toFloat(), 1f, 1.14f, 15000L)
            GlassKit.floatLight(glowB, 0f, -dp(28).toFloat(), 0f, -dp(32).toFloat(), 1f, 1.1f, 19000L)
        }
        // v4.5：页面进入统一走 JellyAnim 果冻弹入
        JellyAnim.pageInActivity(this)
        switchTab(0)
    }

    /** 页面外壳：每个 Tab 一个独立可滚动页面 */
    private fun pageShell(): Pair<ScrollView, LinearLayout> {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(20))
        }
        val scroll = ScrollView(this).apply {
            // v4.8：透明，让底层环境光斑透出
            setBackgroundColor(Color.TRANSPARENT)
            addView(content)
        }
        return scroll to content
    }

    /** 二级页面头部（图标 + 标题 + 副标题） */
    private fun pageHeader(icon: String, title: String, subtitle: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.gradient(p.bannerStart, p.bannerEnd, 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            addView(UiKit.text(this@MainActivity, "$icon  $title", 19f, "#FFFFFF", bold = true))
            addView(UiKit.text(this@MainActivity, subtitle, 11f, "#EDE9FE").apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            })
        }

    /** ① 待办 Tab：文档规定的自上而下 5 模块 */
    private fun buildTodoPage(): ScrollView {
        val (scroll, page) = pageShell()
        // ① 标题区
        page.addView(banner())
        // v8.14.16：通知诊断入口已移入「我的 → 设置与工具」弹窗，待办首屏不再常驻横幅挡视野

        // v8.11：第一页 AI 识图入口（选图 → 预览确认 → 加日程）。
        // 这是本项目唯一上传用户内容的路径，首次点击会先弹隐私确认。
        page.addView(UiKit.ghostButton(this, "📷 AI 识图（选图 → 预览 → 加日程）", p, {
            openImageRecognition()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(2); bottomMargin = dp(6) }
        })

        // v8.1：通知使用权 / 白名单移到页面最下方，首屏最显眼位置让给待办与日程
        // ④ 今日待办模块
        val todoSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val todoHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14); bottomMargin = dp(6) }
            addView(View(this@MainActivity).apply {
                setBackgroundColor(Color.parseColor(p.accent))
                layoutParams = LinearLayout.LayoutParams(dp(4), dp(16)).apply { rightMargin = dp(8) }
            })
            addView(UiKit.text(this@MainActivity, "今日待办（按来源配色 · 四类标签）", 15f, p.textPrimary, bold = true, maxLines = 1))
            addView(View(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            addView(UiKit.tinyButton(this@MainActivity, "刷新待办", p, "accent", { refreshAll() }))
        }
        todoSection.addView(todoHead)
        tvTodoStats = UiKit.text(this, "", 11f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        todoSection.addView(tvTodoStats)
        // v5.9：主页直接给「查看全部 / 批量管理」实体按钮（此前只有详情页工具行才有，主页找不到）
        val todoTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        todoTools.addView(UiKit.ghostButton(this, "查看全部", p, {
            openDetail(TYPE_TODO)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(6) }
        })
        todoTools.addView(UiKit.ghostButton(this, "☑ 批量管理", p, {
            openDetail(TYPE_TODO, autoMultiSelect = true)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
        })
        todoSection.addView(todoTools)
        // v6.3：第一页直接手动添加待办（标题/类型/优先级/时间/地点/说明都好填）
        todoSection.addView(UiKit.primaryButton(this, "＋ 手动添加待办", p, {
            showAddTodoDialog()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(6) }
        })
        todoHomeContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        todoSection.addView(todoHomeContainer)
        page.addView(todoSection)

        // ⑤ 日程安排模块
        val schSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val schHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14); bottomMargin = dp(6) }
            addView(View(this@MainActivity).apply {
                setBackgroundColor(Color.parseColor(p.accent2))
                layoutParams = LinearLayout.LayoutParams(dp(4), dp(16)).apply { rightMargin = dp(8) }
            })
            addView(UiKit.text(this@MainActivity, "日程安排（带时间的事件）", 15f, p.textPrimary, bold = true))
        }
        schSection.addView(schHead)
        scheduleHomeContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        schSection.addView(scheduleHomeContainer)
        // v8.13.0：主页日程模块的两个入口统一进「独立日程管理页」（改时间 / 地点 / 说明）
        val schTools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        schTools.addView(UiKit.ghostButton(this, "📅 日程管理", p, {
            openScheduleManager()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(6) }
        })
        schTools.addView(UiKit.ghostButton(this, "✏️ 编辑日程", p, {
            openScheduleManager()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
        })
        schSection.addView(schTools)
        // v6.3：第一页直接手动添加日程（无需切到日程 Tab）
        schSection.addView(UiKit.primaryButton(this, "＋ 手动添加日程", p, {
            showAddScheduleDialog()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(6) }
        })
        val schFoot = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        schFoot.addView(UiKit.ghostButton(this, "同步到系统日历", p, { syncAllSchedules() }))
        schFoot.addView(UiKit.tinyButton(this, "全部清空", p, "danger", { confirmClearSchedules() }))
        schSection.addView(schFoot)
        page.addView(schSection)

        // v8.1：通知使用权 / APP 白名单挪到最下方（首屏优先待办/日程，权限与配置 relegated 到底部）
        page.addView(authCard())
        page.addView(whitelistInlineCard())

        page.addView(footnote())
        return scroll
    }

    /** ② 日程 Tab：完整日程列表 + 批量操作 */
    private fun buildSchedulePage(): ScrollView {
        val (scroll, page) = pageShell()
        page.addView(pageHeader("📅", "日程安排", "带时间的事件 · 手动添加 / 单条删除 / 加系统日历"))
        // v5.3：手动添加日程入口（标题 + 时间 + 地点，可直接写入系统日历）
        page.addView(UiKit.primaryButton(this, "＋ 手动添加日程", p, { showAddScheduleDialog() }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
            ).apply { bottomMargin = dp(8) }
        })
        // v8.13.0：日程 Tab 入口改为独立日程管理页（编辑 / 完成 / 加日历 / 删除）
        page.addView(UiKit.ghostButton(this, "📅 日程管理（编辑 / 完成 / 删除）", p, {
            openScheduleManager()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { bottomMargin = dp(10) }
        })
        scheduleFullContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        page.addView(scheduleFullContainer)
        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        foot.addView(UiKit.ghostButton(this, "同步到系统日历", p, { syncAllSchedules() }))
        foot.addView(UiKit.tinyButton(this, "全部清空", p, "danger", { confirmClearSchedules() }))
        page.addView(foot)
        return scroll
    }

    /** ③ 复盘 Tab：原有手动总结 / 复盘时间 / 晚间播报全部搬到这里 */
    private fun buildReviewPage(): ScrollView {
        val (scroll, page) = pageShell()
        page.addView(pageHeader("📊", "今日复盘", "每晚 22:30 自动生成 · 也可随时手动总结并一键复制"))

        val btnBox = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnBox.addView(UiKit.primaryButton(this, "立即生成总结", p, { showReviewDialog(realtime = true) }))
        btnBox.addView(UiKit.ghostButton(this, "查看今日复盘", p, { showReviewDialog() }))
        page.addView(btnBox)

        // v8.4：学习周报图表（近7天完成趋势 + 类型分布，纯本地可视化）
        weeklyChartContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(weeklyChartContainer)

        page.addView(UiKit.section(this, p, "复盘设置"))
        val card = UiKit.card(this, p, radius = 18, pad = 14)
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        timeRow.addView(UiKit.text(this, "复盘时间", 13f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
        })
        val etTime = EditText(this).apply {
            setText(config.reviewTime)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.parseColor(p.textPrimary))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        timeRow.addView(etTime)
        timeRow.addView(UiKit.ghostButton(this, "保存", p, {
            val v = etTime.text.toString().trim()
            if (Regex("""^([01]?\d|2[0-3]):[0-5]\d$""").matches(v)) {
                config.reviewTime = v
                ReminderScheduler.rescheduleAll(this)
                toast("复盘时间已设为 $v")
            } else {
                toast("格式应为 HH:mm，例如 22:00")
            }
        }))
        card.addView(timeRow)

        val switches = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        switches.addView(CheckBox(this).apply {
            text = "启用每晚自动复盘"
            isChecked = config.reviewEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.reviewEnabled = checked
                ReminderScheduler.rescheduleAll(this@MainActivity)
            }
        })
        switches.addView(CheckBox(this).apply {
            text = "晚间播报：默认 22:30 推送明日日程到通知栏"
            isChecked = config.nightlyBriefEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.nightlyBriefEnabled = checked
                toast(if (checked) "晚间播报已开启，${config.reviewTime} 自动推送" else "晚间播报已关闭")
            }
        })
        // v8.14.13：锁屏隐私保护（默认开）——锁屏只显示「你有新提醒」，不泄露待办/日程正文
        switches.addView(CheckBox(this).apply {
            text = "锁屏隐藏通知内容（解锁后才显示待办详情）"
            isChecked = config.lockScreenPrivate
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.lockScreenPrivate = checked
                TodoCardNotifier.refresh(this@MainActivity)
                FancyCardTrial.refreshIfShown(this@MainActivity)
                toast(if (checked) "锁屏已隐藏通知内容" else "锁屏将显示通知内容")
            }
        })
        card.addView(switches)
        page.addView(card)

        val preview = UiKit.ghostButton(this, "🔔 预览晚间播报（立即发一条通知）", p, {
            val now = Date()
            val brief = ReviewGenerator(db).generateNightlyBrief(TimeUtil.dateStr(now), TimeUtil.iso(now))
            NotificationHelper.showNightlyBrief(this, brief)
            toast("已发送晚间播报通知，下拉通知栏查看")
        })
        preview.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(8) }
        page.addView(preview)
        return scroll
    }

    /** ④ 我的 Tab：统计 / 功能入口 / 设置 / 数据管理，原功能全部保留 */
    /**
     * v8.14.5：首屏通知诊断横幅——把通知真实状态放最顶部，用户一打开就看到。
     * 真机多轮排查「通知栏没有卡片」仍无解，需要一个能直接截图反馈的诊断视图。
     * 只读系统状态 + 进程内发布记录，不联网。
     */
    private fun notificationDiagBanner(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 14).apply {
            setBackgroundColor(Color.parseColor("#FFF3E0")) // 浅橙底，醒目但不刺眼
        }
        val title = UiKit.text(this, "🔔 通知诊断（点按钮测试）", 14f, "#8A4B00", bold = true)
        title.setBackgroundColor(Color.TRANSPARENT)
        card.addView(title)
        tvNotifDiag = UiKit.text(this, "", 12f, "#5C3A00").apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            setTextColor(Color.parseColor("#5C3A00"))
        }
        card.addView(tvNotifDiag)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val testBtn = UiKit.primaryButton(this, "发测试通知", p, { sendTestNotification() }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(5) }
        }
        val repostBtn = UiKit.ghostButton(this, "强制重发卡片", p, {
            NotificationHelper.ensureChannels(this)
            TodoCardNotifier.refresh(this)
            refreshNotifDiag()
            toast("已重发，请下拉通知栏")
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        }
        row.addView(testBtn)
        row.addView(repostBtn)
        card.addView(row)

        // v8.14.9：磨砂卡试探——独立 ID 4004，标准卡 4003 完全不受影响
        val fancyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val fancyBtn = UiKit.primaryButton(this, "启用紫色磨砂卡为主卡", p, {
            FancyCardTrial.enable(this)
            toast(if (LocalConfig(this).fancyCardEnabled) "磨砂卡已启用，标准卡让位，点待办即完成" else "磨砂卡不被系统支持，已回退标准卡")
            refreshNotifDiag()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(5) }
        }
        val removeFancyBtn = UiKit.ghostButton(this, "关闭磨砂卡·恢复标准卡", p, {
            FancyCardTrial.cancel(this)
            toast("已关闭磨砂卡，标准卡恢复")
            refreshNotifDiag()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        }
        fancyRow.addView(fancyBtn)
        fancyRow.addView(removeFancyBtn)
        card.addView(fancyRow)
        card.post { refreshNotifDiag() }
        return card
    }

    /** v8.14.5：刷新首屏诊断横幅文字（权限 / 渠道 / 活卡 / 发布结果） */
    private fun refreshNotifDiag() {
        if (!::tvNotifDiag.isInitialized) return
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            val totalOn = nm.areNotificationsEnabled()
            val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            val alive = nm.activeNotifications.count { it.id == TodoCardNotifier.CARD_ID }
            val chState = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = nm.getNotificationChannel("reminder_v2")
                when {
                    ch == null -> "渠道不存在"
                    ch.importance == android.app.NotificationManager.IMPORTANCE_NONE -> "渠道被关闭❌"
                    else -> "渠道正常(重要${ch.importance})"
                }
            } else "系统<8.0无需渠道"
            tvNotifDiag.text = buildString {
                append("权限总开关：").append(if (totalOn) "开" else "❌关").append("　显示权限：").append(if (granted) "有" else "❌无").append('\n')
                append(chState).append("　系统活卡数：").append(alive).append('\n')
                append("发布记录：").append(TodoCardNotifier.lastPublishResult).append('\n')
                append("常驻卡模式：").append(if (LocalConfig(this@MainActivity).fancyCardEnabled) "紫色磨砂卡" else "标准卡").append('\n')
                append("磨砂卡试探：").append(FancyCardTrial.lastTrialResult)
            }
        } catch (e: Exception) {
            tvNotifDiag.text = "诊断读取失败：${e.javaClass.simpleName}"
        }
    }

    /** v8.14.5：发一条最朴素的标准通知做二分定位——能看到它=通道通，看不到=系统拦截 */
    private fun sendTestNotification() {
        try {
            NotificationHelper.ensureChannels(this)
            val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
            val pi = PendingIntent.getActivity(
                this, 9999, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, "reminder_v2")
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            builder.setSmallIcon(R.drawable.ic_notif_small)
                .setContentTitle("🔔 通知通道测试")
                .setContentText("如果你在通知栏看到这条，说明通知通道是通的")
                .setContentIntent(pi)
                .setAutoCancel(true)
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
            nm.notify(9999, builder.build())
            toast("测试通知已发出，请下拉通知栏查看")
            refreshNotifDiag()
        } catch (e: Exception) {
            toast("测试通知失败：${e.javaClass.simpleName}")
        }
    }

    /**
     * v8.14.3：「我的」页置顶通知栏状态卡。
     * 把 Android 通知显示权限（POST_NOTIFICATIONS，与「通知使用权」是两回事）的状态
     * 直接显示在界面上，并给出三个明确出口：运行时申请 / 系统通知设置页 / 重新发布卡片。
     * 真机「通知栏什么都没有」九成是这个权限被拒或被系统关闭。
     */
    private fun notificationStatusCard(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 16)
        card.addView(UiKit.text(this, "🔔 通知栏状态（常驻卡片）", 15f, p.textPrimary, bold = true))
        tvNotificationStatus = UiKit.text(this, "", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(tvNotificationStatus)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        row1.addView(UiKit.primaryButton(this, "开启通知权限", p, { requestNotificationPermission() }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(5) }
        })
        row1.addView(UiKit.ghostButton(this, "系统设置里开启", p, { openAppNotificationSettings() }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
        })
        card.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        row2.addView(UiKit.ghostButton(this, "🔄 重新发布卡片", p, {
            NotificationHelper.ensureChannels(this)
            TodoCardNotifier.refresh(this)
            refreshNotificationStatus()
            toast("已尝试重新发布，请下拉通知栏查看")
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(38)
            )
        })
        card.addView(row2)
        card.post { refreshNotificationStatus() }
        return card
    }

    /** v8.14.3：刷新「我的」页通知栏状态卡文字（权限 + 渠道 + 卡片是否存在） */
    private fun refreshNotificationStatus() {
        if (!::tvNotificationStatus.isInitialized) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        val totalOn = nm.areNotificationsEnabled()
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val active = nm.activeNotifications
        val cardAlive = active.any { it.id == TodoCardNotifier.CARD_ID }
        tvNotificationStatus.text = buildString {
            append(if (totalOn && granted) "✅ 通知权限已开启" else "❌ 通知权限未开启——卡片不会显示")
            append('\n')
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = nm.getNotificationChannel("reminder_v2")
                if (ch == null || ch.importance == android.app.NotificationManager.IMPORTANCE_NONE) {
                    append("❌ 「醒目提醒」渠道被关闭")
                } else {
                    append("✅ 提醒渠道正常")
                }
                append('\n')
            }
            append(if (cardAlive) "✅ 常驻卡片已在通知栏" else "⚠️ 常驻卡片当前不在通知栏，点下方按钮发布")
        }
        tvNotificationStatus.setTextColor(
            Color.parseColor(if (totalOn && granted) p.success else p.danger)
        )
    }

    /**
     * v8.14.4：启动自检——权限全开但通知栏没卡片时弹一次诊断窗。
     * vivo / OPPO 等 ROM 会静默拦截通知（尤其旧版用系统 smallIcon 时），用户完全没有线索。
     * 只弹一次（cardSelfCheckShown），之后用户可随时在「我的」页自检。
     */
    private fun showNotificationSelfCheckIfNeeded() {
        if (config.cardSelfCheckShown) return
        window.decorView.postDelayed({
            try {
                val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
                val totalOn = nm.areNotificationsEnabled()
                val cardAlive = nm.activeNotifications.any { it.id == TodoCardNotifier.CARD_ID }
                // 只有「权限已开 + 卡片却在通知栏不存在」这种反常情况才弹——正是 vivo 拦截的表现
                if (totalOn && !cardAlive) {
                    config.cardSelfCheckShown = true
                    val diag = TodoCardNotifier.diagnose(this)
                    AlertDialog.Builder(this)
                        .setTitle("⚠️ 通知栏自检")
                        .setMessage(
                            "$diag\n\n你的通知权限已开启，但通知栏里没有常驻卡片。\n" +
                                "vivo / OPPO 等手机可能把通知静默拦截了。请：\n" +
                                "① 点「重新发布」看能否出现；\n" +
                                "② 若仍没有，点「系统设置」确认本 App 的「横幅通知 / 锁屏通知」子开关也打开了；\n" +
                                "③ vivo 用户可在 i管家 → 通知管理里检查本 App。"
                        )
                        .setPositiveButton("重新发布") { _, _ ->
                            NotificationHelper.ensureChannels(this)
                            TodoCardNotifier.refresh(this)
                        }
                        .setNeutralButton("系统设置") { _, _ -> openAppNotificationSettings() }
                        .setNegativeButton("知道了", null)
                        .show()
                }
            } catch (e: Exception) {
                // 自检失败绝不影响 App 正常使用
            }
        }, 1500)
    }

    /** v8.14.3：跳到本 App 的系统通知设置页——权限被永久拒绝后唯一的开启入口 */
    private fun openAppNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
        } catch (e: Exception) {
            // 少数机型不支持该 action，退回到应用详情页
            try {
                val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.parse("package:$packageName")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(fallback)
            } catch (e2: Exception) {
                toast("无法打开通知设置：${Privacy.mask(e2.message)}")
            }
        }
    }

    private fun buildMinePage(): ScrollView {
        val (scroll, page) = pageShell()
        page.addView(pageHeader("👤", "我的", "设置 · 识别日志 · 数据管理 · 全部本地运行"))

        // v8.14.3：通知栏状态卡置顶——真机「没有通知栏」时用户第一眼就能看到权限状态并一键开启
        page.addView(notificationStatusCard())

        page.addView(UiKit.section(this, p, "数据概览"))
        statsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        page.addView(statsContainer)

        page.addView(UiKit.section(this, p, "功能中心"))
        page.addView(functionGrid())

        page.addView(UiKit.section(this, p, "设置与工具"))
        val card = UiKit.card(this, p, radius = 18, pad = 14)
        // v8.5：隐私与安全说明——五节透明化告知，置顶让用户在开启任何能力前先看到边界
        val privacyBtn = UiKit.ghostButton(this, "🔒 隐私与安全说明", p, { showPrivacySecurityDialog() })
        privacyBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(privacyBtn)
        val aiBtn = UiKit.ghostButton(this, "🤖 AI 识别设置（本地免费 · 可选兜底）", p, { showAiSettingsDialog() })
        aiBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(aiBtn)
        // v8.14.16：通知诊断从待办首屏搬到这里——点入口弹窗显示原诊断卡（测试通知/强制重发/磨砂卡开关全保留）
        val notifDiagBtn = UiKit.ghostButton(this, "🔔 通知诊断与自检", p, {
            UiKit.softDialog(AlertDialog.Builder(this)
                .setTitle("通知诊断")
                .setView(notificationDiagBanner())
                .setPositiveButton("关闭", null)
                .show())
        })
        notifDiagBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(notifDiagBtn)
        val profileBtn = UiKit.ghostButton(this, "👤 个人设置（名字 · 日历同步 · 提前准备）", p, { showProfileSettingsDialog() })
        profileBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(profileBtn)
        // v8.2：过期自动清理设置 + 回收站（恢复被清理的待办/日程）
        val cleanBtn = UiKit.ghostButton(this, "🧹 过期自动清理设置", p, { showExpirySettingsDialog() })
        cleanBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(cleanBtn)
        val recycleBtn = UiKit.ghostButton(this, "🗑️ 回收站（恢复已清理 / 已删除）", p, { showRecycleBinDialog() })
        recycleBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(recycleBtn)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(UiKit.ghostButton(this, "插入测试数据", p, { insertTestData() }))
        row.addView(UiKit.ghostButton(this, "清空本地数据", p, { confirmClear() }))
        card.addView(row)
        // v8.5：彻底清空（含学习样本与本地模型），与普通清空并列展示但二次确认更严格
        val clearAllBtn = UiKit.ghostButton(this, "🗑️ 彻底清空全部数据", p, { confirmClearEverything() })
        clearAllBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(clearAllBtn)
        card.addView(CheckBox(this).apply {
            text = "启用到点提醒（待办 / 日程）"
            isChecked = config.reminderEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.reminderEnabled = checked
                ReminderScheduler.rescheduleAll(this@MainActivity)
            }
        })
        page.addView(card)
        page.addView(footnote())
        return scroll
    }

    /** v8.0：日历总览 Tab（月视图 + 当日事项，纯展示不改数据） */
    private fun buildCalendarPage(): ScrollView {
        val (scroll, page) = pageShell()
        calendarPage = CalendarPage(this, p).apply {
            setDataProviders(
                todos = { db.getVisibleTodos() },
                schedules = { db.getVisibleSchedules() }
            )
            page.addView(build())
        }
        return scroll
    }

    /** 底部 5 Tab（v8.0 加入日历；液态玻璃胶囊 + 手指滑动选择） */
    private fun buildTabBar(): FrameLayout {
        tabLabels.clear(); tabIcons.clear()

        // 外层留白，让药丸悬浮于内容之上（对应 .tabbar padding）
        val dockWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(66)
            ).apply { topMargin = dp(4) }
            setBackgroundColor(Color.TRANSPARENT)
        }
        // 玻璃本体（Z 值最低，作为底板）
        val glass = View(this).apply {
            background = GlassKit.pillDrawable(this@MainActivity, p)
            elevation = dp(1).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58)
            ).apply {
                leftMargin = dp(14); rightMargin = dp(14); topMargin = dp(4)
            }
        }
        dockWrap.addView(glass)
        // 顶部液态高光
        val highlight = View(this).apply {
            background = resources.getDrawable(R.drawable.glass_top_highlight, null)
            elevation = dp(2).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58)
            ).apply {
                leftMargin = dp(14); rightMargin = dp(14); topMargin = dp(4)
            }
        }
        dockWrap.addView(highlight)

        // v5.0：单一共享胶囊，Z 介于高光(2dp)与内容(3dp)之间——盖住底板但托住图标文字。
        // 滑动时 translationX 连续跟随手指，松手吸附，替代原来每 Tab 独立光斑的离散切换。
        slidePill = View(this).apply {
            background = GlassKit.spotDrawable(this@MainActivity, p)
            elevation = dp(2).toFloat() + 0.5f
            layoutParams = FrameLayout.LayoutParams(0, dp(48)).apply {
                leftMargin = dp(20); topMargin = dp(9)
            }
        }
        dockWrap.addView(slidePill)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = dp(3).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(58)
            ).apply {
                leftMargin = dp(16); rightMargin = dp(16); topMargin = dp(4)
            }
        }
        // v8.0：新增「🗓️ 日历」页，位于日程与复盘之间
        val tabs = listOf("📋" to "待办", "📅" to "日程", "🗓️" to "日历", "📊" to "复盘", "👤" to "我的")
        tabs.forEachIndexed { idx, (icon, label) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
                // v5.0：不能设 OnClickListener——clickable 的 item 会吞掉 DOWN，
                // 后续 MOVE/UP 就不会冒泡到 dockWrap，滑动手势收不到。点击改由 dockWrap 统一判定。
                isClickable = false
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
                )
            }
            val active = idx == 0
            val iv = UiKit.text(this, icon, 14f, if (active) "#FFFFFF" else p.textMuted).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            // v8.1：标签宽度占满 tab 且居中不换行，修复 5-Tab 下「日历」只显示一个字的问题
            val tv = UiKit.text(this, label, 10f, if (active) "#FFFFFF" else p.textMuted, bold = true).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(1) }
            }
            col.addView(iv); col.addView(tv)
            item.addView(col)
            tabIcons.add(iv); tabLabels.add(tv)
            bar.addView(item)
        }
        dockWrap.addView(bar)

        // 测量完成后设置胶囊宽度（单 Tab 宽 - 8dp 左右留白）并对齐当前 Tab
        dockWrap.post {
            val barW = bar.width
            if (barW > 0) {
                dockTabWidth = barW / tabs.size.toFloat()   // v8.0：5 Tab，不再硬编码 4
                dockBarLeftPx = dp(16).toFloat()
                val lp = slidePill.layoutParams as FrameLayout.LayoutParams
                lp.width = (dockTabWidth - dp(8)).toInt().coerceAtLeast(dp(20))
                slidePill.layoutParams = lp
                slidePill.translationX = currentTab * dockTabWidth
            }
        }

        // v5.0 滑动手势：胶囊实时跟随手指，松手按最近位置吸附并切换 Tab
        var downX = 0f
        var downPillX = 0f
        var dragging = false
        dockWrap.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downPillX = slidePill.translationX
                    dragging = false
                    // 消费 DOWN，保证后续 MOVE/UP 全部送达 dockWrap
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.x - downX
                    if (!dragging && abs(dx) > dp(5)) dragging = true
                    if (dragging && dockTabWidth > 0f) {
                        // 边界约束在最左 / 最右 Tab 之间
                        slidePill.translationX = (downPillX + dx).coerceIn(0f, dockTabWidth * (tabs.size - 1))
                        val frac = slidePill.translationX / dockTabWidth
                        // 果冻拉伸：越靠近两个 Tab 正中间胶囊越"鼓"，回到 Tab 中心恢复原宽
                        val wobble = (1f - abs(frac - Math.round(frac)) * 2f).coerceIn(0f, 1f)
                        slidePill.scaleX = 1f + 0.07f * wobble
                        val nearest = Math.round(frac).coerceIn(0, tabs.size - 1)
                        applyTabColors(nearest) // 滑动中实时给最近 Tab 白字反馈
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dockTabWidth > 0f) {
                        val target = if (dragging) {
                            Math.round(slidePill.translationX / dockTabWidth).coerceIn(0, tabs.size - 1)
                        } else {
                            ((ev.x - dockBarLeftPx) / dockTabWidth).toInt().coerceIn(0, tabs.size - 1)
                        }
                        if (target != currentTab || dragging) switchTab(target)
                    }
                    dragging = false
                    true
                }
                else -> false
            }
        }
        return dockWrap
    }

    /** v5.0：胶囊平滑吸附到目标 Tab（果冻回弹）；系统开启减少动态效果时直接落终态 */
    private fun animatePillTo(index: Int, duration: Long = 420L) {
        if (dockTabWidth <= 0f) return
        val target = index * dockTabWidth
        if (GlassKit.reducedMotion(this)) {
            slidePill.translationX = target
            slidePill.scaleX = 1f
            return
        }
        // 位置 + 宽度一起用果冻曲线回弹，滑动拉伸后弹回原宽
        slidePill.animate().translationX(target).scaleX(1f)
            .setDuration(duration)
            .setInterpolator(GlassKit.EASE_JELLY)
            .start()
    }

    /** 刷新 5 个 Tab 的图标/文字配色（选中白字，未选中弱化灰） */
    private fun applyTabColors(index: Int) {
        tabLabels.forEachIndexed { i, t ->
            t.setTextColor(Color.parseColor(if (i == index) "#FFFFFF" else p.textMuted))
        }
        tabIcons.forEachIndexed { i, t ->
            t.setTextColor(Color.parseColor(if (i == index) "#FFFFFF" else p.textMuted))
        }
    }

    /** 切换 Tab：只显示当前页，胶囊吸附过去 */
    private fun switchTab(index: Int) {
        currentTab = index
        tabPages.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        applyTabColors(index)
        animatePillTo(index)
        refreshAll()
    }

    /** 底部说明（原主页脚注，搬到待办页与我的页） */
    private fun footnote(): TextView = UiKit.text(
        this,
        "本应用不联网、不需要电脑、不上传任何通知内容。\n" +
            "教育类（MOOC / 知到 / 学习通 / 教务系统）的作业、考试、打卡、签到会自动标为高优先级。\n" +
            "国内 ROM（小米 / 华为 / OPPO / vivo）请额外开启「自启动」与「后台运行」。",
        10f, p.textMuted
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
    }

    /** ① 渐变欢迎横幅 */
    private fun banner(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.gradient(p.bannerStart, p.bannerEnd, 24)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.text(this, "通知待办助手 · 本地版", 18f, "#FFFFFF", bold = true))
        head.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        tvThemeToggle = TextView(this).apply {
            text = if (p.isDark) "☀️ 浅色" else "🌙 深色"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = Theme.rounded("#33FFFFFF", 16)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener {
                config.themeMode = if (p.isDark) ThemeMode.LIGHT else ThemeMode.DARK
                recreate()
            }
        }
        head.addView(tvThemeToggle)
        card.addView(head)

        card.addView(UiKit.text(
            this,
            "无需电脑｜通知解析 · 待办 · 日程 · 提醒 · 复盘 全部在本机完成",
            12f, "#EDE9FE"
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        tvBannerStatus = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = Theme.rounded("#33FFFFFF", 12)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(tvBannerStatus)

        // ★ 手动实时总结：随时一键基于最新数据生成
        val summaryBtn = TextView(this).apply {
            text = "📊 立即生成总结"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = Theme.rounded("#33FFFFFF", 16)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { showReviewDialog(realtime = true) }
        }
        card.addView(summaryBtn)

        UiKit.cardHoverEffect(card)
        // v4.8：Hero 液态光泽循环扫过
        card.post { GlassKit.sheen(card) }
        return card
    }

    /** ③ APP 监听进度卡片 */
    private fun listenerProgressCard(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 16)
        card.addView(UiKit.text(this, "APP 监听进度", 15f, p.textPrimary, bold = true))

        tvProgress = UiKit.text(this, "", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(tvProgress)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
            ).apply { topMargin = dp(10) }
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(p.accent))
        }
        card.addView(progressBar)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        row.addView(UiKit.primaryButton(this, "管理 APP 白名单", p, { showWhitelistDialog() }))
        row.addView(UiKit.ghostButton(this, "新增 APP", p, { showAddAppDialog() }))
        card.addView(row)
        return card
    }

    /** ④ 授权卡片 */
    private fun authCard(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 16)
        card.addView(UiKit.text(this, "通知使用权", 15f, p.textPrimary, bold = true))

        tvAuthStatus = UiKit.text(this, "", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(tvAuthStatus)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        row.addView(UiKit.primaryButton(this, "开启通知使用权", p, { openListenerSettings() }))
        row.addView(UiKit.ghostButton(this, "通知权限", p, { requestNotificationPermission() }))
        card.addView(row)
        // v8.14.3：自检入口统一挪到「我的」页顶部通知栏状态卡（此处不再重复放置）
        return card
    }

    /** ⑤ 功能中心 2x2 网格 */
    private fun functionGrid(): LinearLayout {
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(UiKit.entryCard(this, p, "📝", "今日待办", "查看全部待办 · 完成 / 删除") {
            openDetail(TYPE_TODO)
        })
        row1.addView(UiKit.entryCard(this, p, "📅", "日程安排", "带时间的事件 · 加系统日历") {
            openDetail(TYPE_SCHEDULE)
        })
        grid.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(UiKit.entryCard(this, p, "🔔", "通知流", "最近通知 · 支持单条删除") {
            openDetail(TYPE_NOTIFY)
        })
        row2.addView(UiKit.entryCard(this, p, "📊", "今日复盘", "完成 / 逾期 / 明天 · 一键复制") {
            showReviewDialog()
        })
        grid.addView(row2)

        // v5.9：学习库可视化入口——看到本地正/负样本库里到底记了什么
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(UiKit.entryCard(
            this, p, "🔍", "识别日志", "看看每条通知怎么判的 · 结论 / 依据 / AI 兜底"
        ) {
            openDetail(TYPE_NOTIFY)
        })
        grid.addView(row3)

        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row4.addView(UiKit.entryCard(
            this, p, "🧠", "学习库数据", "本地记住的正/负样本 · 条数 / 明细 / 单条删除"
        ) {
            showLearningLibraryDialog()
        })
        grid.addView(row4)

        return grid
    }

    /** ⑥ 快捷工具 */
    private fun toolsCard(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 16)

        val realtimeBtn = UiKit.primaryButton(this, "📊 手动实时总结（随时一键生成）", p, {
            showReviewDialog(realtime = true)
        })
        realtimeBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { bottomMargin = dp(8) }
        card.addView(realtimeBtn)

        val aiBtn = UiKit.ghostButton(this, "🤖 AI 识别设置（本地免费 · 可选兜底）", p, {
            showAiSettingsDialog()
        })
        aiBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(aiBtn)

        // v4.0：个人设置（我的名字 / @提及过滤 / 自动写系统日历）
        val profileBtn = UiKit.ghostButton(this, "👤 个人设置（名字 · 日历同步）", p, {
            showProfileSettingsDialog()
        })
        profileBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(8) }
        card.addView(profileBtn)

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(UiKit.ghostButton(this, "插入测试数据", p, { insertTestData() }))
        row1.addView(UiKit.ghostButton(this, "清空本地数据", p, { confirmClear() }))
        card.addView(row1)

        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        timeRow.addView(UiKit.text(this, "复盘时间", 13f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
        })
        val etTime = EditText(this).apply {
            setText(config.reviewTime)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.parseColor(p.textPrimary))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(90), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        timeRow.addView(etTime)
        timeRow.addView(UiKit.ghostButton(this, "保存", p, {
            val v = etTime.text.toString().trim()
            if (Regex("""^([01]?\d|2[0-3]):[0-5]\d$""").matches(v)) {
                config.reviewTime = v
                ReminderScheduler.rescheduleAll(this)
                toast("复盘时间已设为 $v")
            } else {
                toast("格式应为 HH:mm，例如 22:00")
            }
        }))
        card.addView(timeRow)

        val switches = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        switches.addView(CheckBox(this).apply {
            text = "启用到点提醒（待办 / 日程）"
            isChecked = config.reminderEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.reminderEnabled = checked
                ReminderScheduler.rescheduleAll(this@MainActivity)
            }
        })
        switches.addView(CheckBox(this).apply {
            text = "启用每晚自动复盘"
            isChecked = config.reviewEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.reviewEnabled = checked
                ReminderScheduler.rescheduleAll(this@MainActivity)
            }
        })
        // v4.1：晚间播报开关——把明天日程正文直接推到通知栏，不用点进 APP
        switches.addView(CheckBox(this).apply {
            text = "晚间播报：默认 22:30 推送明日日程到通知栏"
            isChecked = config.nightlyBriefEnabled
            setTextColor(Color.parseColor(p.textSecondary))
            setOnCheckedChangeListener { _, checked ->
                config.nightlyBriefEnabled = checked
                toast(if (checked) "晚间播报已开启，${config.reviewTime} 自动推送" else "晚间播报已关闭")
            }
        })
        card.addView(switches)

        // v4.1：手动预览，方便立即验证播报内容与通知权限是否正常
        val previewBtn = UiKit.ghostButton(this, "🔔 预览晚间播报（立即发一条通知）", p, {
            val now = Date()
            val today = TimeUtil.dateStr(now)
            val brief = ReviewGenerator(db).generateNightlyBrief(today, TimeUtil.iso(now))
            NotificationHelper.showNightlyBrief(this, brief)
            toast("已发送晚间播报通知，下拉通知栏查看")
        })
        previewBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(10) }
        card.addView(previewBtn)
        return card
    }

    // ------------------------------------------------------------------
    // 刷新
    // ------------------------------------------------------------------
    private fun refreshAll() {
        refreshBannerStatus()
        refreshHomeTodos()
        refreshHomeSchedules()
        refreshFullSchedules()
        refreshStats()
        refreshProgress()
        refreshWeeklyChart()
        // v8.4：数据变化后刷新桌面小组件
        WidgetProvider.refresh(this)
        // v8.14.2 修复「通知栏没有卡片」：每次回到前台自愈补发常驻卡片。
        // 卡片曾因无通知权限 / 系统回收而消失时，进 App 即可恢复，无需等下一次数据变更。
        TodoCardNotifier.refresh(this)
        // v8.14.11：磨砂卡转正后，回到前台/完成待办同样刷新磨砂卡（内部看持久化开关，未启用 no-op）。
        FancyCardTrial.refreshIfShown(this)
        // v8.14.18：回前台补扫天级提前提醒——vivo/国产 ROM 的省电策略可能冻结后台闹钟，
        // 用户一打开 APP 就能补发当天该响的提前提醒。scan 内部有 (kind,id,lead,自然日) 幂等键，
        // 同日重复调用不会重复响；再套一层「每自然日一次」避免无谓全表扫描。
        val todayScanKey = TimeUtil.dateStr(Date())
        if (getSharedPreferences("day_lead_scan", MODE_PRIVATE)
                .getString("last_scan_day", "") != todayScanKey) {
            getSharedPreferences("day_lead_scan", MODE_PRIVATE)
                .edit().putString("last_scan_day", todayScanKey).apply()
            DayLeadReminder.scan(this, db)
        }
        // v8.0：日历页随刷新重绘（只在当前显示日历时，避免无谓计算）
        if (currentTab == 2) calendarPage?.refresh()
    }

    /**
     * v8.4：学习周报可视化——近7天完成柱状图 + 类型分布，纯本地、只读，不改任何业务数据。
     */
    private fun refreshWeeklyChart() {
        if (!::weeklyChartContainer.isInitialized) return
        weeklyChartContainer.removeAllViews()
        val report = WeeklyReport.build(db.getVisibleTodos())
        val card = UiKit.card(this, p, radius = 18, pad = 14).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10); bottomMargin = dp(4) }
        }
        card.addView(UiKit.text(this, "📈 学习周报 · 近 7 天", 15f, p.textPrimary, bold = true))
        val summaryText = "完成 ${report.total} 项 · 活跃 ${report.activeDays} 天" +
            (report.maxDay?.let { " · 最多 ${it.label}（${it.count} 项）" } ?: "")
        card.addView(UiKit.text(this, summaryText, 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })

        // 柱状图：7 根柱子，高度按当天完成数 / 最大值缩放
        val maxCount = (report.days.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
        val chart = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(96)
            ).apply { topMargin = dp(12) }
        }
        for (day in report.days) {
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, dp(96), 1f)
            }
            val barHeight = (dp(6) + (day.count.toFloat() / maxCount) * dp(62)).toInt().coerceAtLeast(dp(6))
            val bar = View(this).apply {
                background = Theme.rounded(
                    if (day.count > 0) p.accent else p.divider, 6
                )
                layoutParams = LinearLayout.LayoutParams(dp(18), barHeight).apply {
                    bottomMargin = dp(4)
                }
            }
            col.addView(bar)
            if (day.count > 0) {
                col.addView(UiKit.text(this, day.count.toString(), 9f, p.textSecondary, bold = true))
            }
            col.addView(UiKit.text(this, day.label, 10f, p.textMuted, bold = true))
            chart.addView(col)
        }
        card.addView(chart)

        // 类型分布 chip 行
        if (report.types.isNotEmpty()) {
            val typeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            for (tc in report.types.take(4)) {
                typeRow.addView(UiKit.text(this, "${tc.label} ${tc.count}", 10f,
                    TaskType.chipFgHex(tc.type), bold = true).apply {
                    background = Theme.rounded(TaskType.chipBgHex(tc.type), 10)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(5) }
                })
            }
            card.addView(typeRow)
        }
        weeklyChartContainer.addView(card)
    }

    // ------------------------------------------------------------------
    // 置顶板块：今日待办 / 日程安排（首页直接展示实际内容）
    // ------------------------------------------------------------------
    private fun homeTodoSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(UiKit.section(this@MainActivity, p, "今日待办", "查看全部") {
            openDetail(TYPE_TODO)
        })
        todoHomeContainer = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        addView(todoHomeContainer)
    }

    private fun homeScheduleSection(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(UiKit.section(this@MainActivity, p, "日程安排", "查看全部") {
            openDetail(TYPE_SCHEDULE)
        })
        scheduleHomeContainer = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
        }
        addView(scheduleHomeContainer)
        // v5.3：首页也放一个轻量添加入口，不用切到日程 Tab
        addView(UiKit.ghostButton(this@MainActivity, "＋ 手动添加日程", p, {
            showAddScheduleDialog()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(6) }
        })
    }

    /** 首页待办列表：最多显示 5 条未完成任务 */
    private fun refreshHomeTodos() {
        todoHomeContainer.removeAllViews()
        val pending = db.queryTodos(limit = 100).filter { it.status != TodoStatus.DONE }
        if (pending.isEmpty()) {
            todoHomeContainer.addView(homeEmpty("暂无待办。授权通知使用权后，带动作的通知会自动生成待办。"))
            return
        }
        for (t in pending.take(5)) todoHomeContainer.addView(homeTodoCard(t))
        if (pending.size > 5) {
            todoHomeContainer.addView(UiKit.text(this, "还有 ${pending.size - 5} 项，点「查看全部」查看", 11f, p.accent).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
        }
        UiKit.staggerIn(todoHomeContainer)
        val offCount = config.visibleApps().count { !config.isAppEnabled(it) }
        tvTodoStats.text = "共 ${pending.size} 条 · 未监听来源 $offCount 个"
    }

    /** 首页待办卡片（紧凑版） */
    /**
     * v6.1：把（含已完成的）待办交给 AI 整理成一条规范日程，并用它「覆盖」原待办/日程——
     * 删除原待办（级联删关联日程与通知引用）、清理系统日历旧事件，只留 AI 整理后的一条。
     * 全程遵循默认免费不联网：未开启 AI 兜底 / 没填 Key 时只提示，绝不偷跑。
     */
    private fun aiTodoToSchedule(t: TodoRecord) {
        if (!aiConfig.isReady()) {
            toast("AI 未开启：请到「我的 → AI 识别设置」开启并填入 Key")
            return
        }
        toast("已提交 AI 整理，请稍候…")
        // 优先用原通知原文（信息最全），没有则用待办标题 + 截止时间
        val origin = if (t.sourceNotificationId > 0L) db.queryNotificationById(t.sourceNotificationId) else null
        val source = origin?.content?.takeIf { it.isNotBlank() }
            ?: buildString {
                append(t.title)
                if (t.dueAt.isNotBlank()) append("，时间：${TimeUtil.display(t.dueAt)}")
                if (t.note.isNotBlank()) append("。${t.note}")
            }
        aiClient.organizeSchedule(source) { ai ->
            runOnUiThread {
                if (ai == null || !ai.hasTodo || ai.title.isBlank()) {
                    toast("AI 整理失败（网络 / Key / 额度），原待办保持不变")
                    return@runOnUiThread
                }
                // v6.3 智能分流：AI 判定有时间→日程；没时间→待办。二者都不会与原待办并存。
                val startIso = ai.dueAt.ifBlank { t.dueAt }   // 兜底：AI 没给时间仍沿用原待办时间
                val asSchedule = ai.isSchedule && startIso.isNotBlank()
                val newLoc = ai.location
                val newTitle = ai.title
                val organized = ai.organizedDescription().let {
                    if (ai.dueAt.isBlank() && t.dueAt.isNotBlank()) "$it\n时间：${TimeUtil.display(t.dueAt)}" else it
                }
                // 1) 先清掉原待办及其关联日程在系统日历里的旧事件（含标题不同的本地 C 类日程）
                if (config.autoSyncCalendar && hasCalendarPermission()) {
                    try { CalendarSync.deleteTodoCalendarEvents(this, db, t) } catch (e: Exception) { /* 静默降级 */ }
                }
                // 2) 覆盖：删除原待办（级联删关联日程、清通知引用）
                db.deleteTodo(t.id)
                if (asSchedule) {
                    // 有时间 → 写日程，并写入系统日历
                    if (config.autoSyncCalendar && hasCalendarPermission()) {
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
                            calendarSynced = config.autoSyncCalendar && hasCalendarPermission()
                        )
                    )
                    refreshAll()
                    toast("AI 已整理成日程并覆盖原待办：$newTitle")
                } else {
                    // 没时间 → 写待办（地点并入说明），同样覆盖原待办，不进系统日历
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
                    refreshAll()
                    toast("AI 已整理成待办（无具体时间）：$newTitle")
                }
            }
        }
    }

    private fun homeTodoCard(t: TodoRecord): LinearLayout {
        val bg = if (p.isDark) {
            AppSource.darkSurfaceHex(t.sourceApp)
        } else {
            AppSource.lightColorHex(t.sourceApp)
        }
        val card = UiKit.card(this, p, radius = 16, pad = 12, bg = bg)

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(UiKit.badge(this, t.sourceApp, 26))
        head.addView(UiKit.text(this, AppSource.label(t.sourceApp), 11f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(6) }
        })
        head.addView(UiKit.chip(this, t.taskType))
        // v4.3 UI：MOOC / 知到 / 学习通的作业叠加「重点作业」标识
        if (t.taskType == TaskType.HOMEWORK &&
            t.sourceApp in setOf(AppSource.MOOC, AppSource.ZHIDAO, AppSource.XUEXITONG)
        ) {
            head.addView(UiKit.keyHomeworkChip(this))
        }
        // v4.3 UI：优先级 chip（高优先级呼吸脉冲）
        head.addView(UiKit.priorityChip(this, t.priority))
        head.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        card.addView(head)

        card.addView(UiKit.text(this, t.title, 14f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        val due = if (t.dueAt.isNotBlank()) "⏰ ${TimeUtil.displayShort(t.dueAt)}" else "⏰ 无截止时间"
        card.addView(UiKit.text(this, due, 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        })

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        // v7.5：待办可编辑——编辑窗同样内嵌「✨AI整理回填」按钮
        foot.addView(UiKit.tinyButton(this, "✏️编辑", p, "soft", {
            TodoEditor.open(
                this, db, config, aiConfig, aiClient, p, t,
                { hasCalendarPermission() }, { refreshAll() }, { msg -> toast(msg) }
            )
        }))
        foot.addView(UiKit.tinyButton(this, "完成", p, "success", {
            db.markTodoDone(t.id, TimeUtil.iso(Date()))
            refreshAll()
            toast("已标记完成")
        }))
        // v6.1：已完成待办也能 AI 写日程，写完覆盖原待办/日程，不同时出现两条
        foot.addView(UiKit.tinyButton(this, "✨AI整理", p, "accent", {
            aiTodoToSchedule(t)
        }))
        foot.addView(UiKit.tinyButton(this, "删除", p, "danger", {
            // v8.12.0：用户删除待办不再碰系统日历，日历作为长期档案保留
            CalendarSync.deleteTodoFullyKeepCalendar(this, db, t)
            refreshAll()
            toast("待办已删除，系统日历日程已保留")
        }))
        card.addView(foot)
        // v4.1：点首页待办卡片 → 识别日志页高亮它的原通知消息
        card.setOnClickListener { openSourceNotification(t) }
        return card
    }

    /** v4.1：从待办跳识别日志并高亮原通知；手动待办 / 原通知已删除时给出明确提示 */
    private fun openSourceNotification(t: TodoRecord) {
        if (t.sourceNotificationId <= 0L) {
            toast("这是手动添加的待办，没有原通知消息")
            return
        }
        if (db.queryNotificationById(t.sourceNotificationId) == null) {
            toast("原通知已被删除，无法查看")
            return
        }
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_TYPE, TYPE_NOTIFY)
            putExtra(DetailActivity.EXTRA_FOCUS_NOTIFICATION_ID, t.sourceNotificationId)
        })
    }

    /** 首页日程列表：最多显示 5 条 */
    private fun refreshHomeSchedules() {
        scheduleHomeContainer.removeAllViews()
        val list = db.querySchedules(limit = 50).take(5)
        if (list.isEmpty()) {
            scheduleHomeContainer.addView(homeEmpty("暂无日程。带时间的通知（如「明天下午3点开会」）会自动生成。"))
            return
        }
        for (s in list) scheduleHomeContainer.addView(homeScheduleCard(s))
        UiKit.staggerIn(scheduleHomeContainer)
    }

    /** 首页日程卡片（紧凑版） */
    private fun homeScheduleCard(s: ScheduleRecord): LinearLayout {
        val card = UiKit.card(this, p, radius = 16, pad = 12)
        card.addView(UiKit.text(this, s.title, 14f, p.textPrimary, bold = true))

        // v4.3 UI：时间块 + 来源说明（仅视觉呈现，来源取值沿用原有 source 字段）
        val timeChip = UiKit.text(this, "🕒 ${TimeUtil.displayShort(s.startAt)}", 11f, p.accent, bold = true).apply {
            background = Theme.rounded(p.chip, 10)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        metaRow.addView(timeChip)
        // v5.3：地点 chip（有地点才显示）
        if (s.location.isNotBlank()) {
            metaRow.addView(UiKit.text(this, "📍 ${s.location}", 11f, p.textSecondary).apply {
                background = Theme.rounded(p.chip, 10)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            })
        }
        val srcLabel = when (s.source) {
            "notification" -> "通知生成"
            "ai_fallback" -> "AI 兜底"
            "manual" -> "手动添加"
            else -> "手动添加"
        }
        metaRow.addView(UiKit.text(this, srcLabel, 10f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        })
        card.addView(metaRow)

        // v8.11：恢复日程完成键 + ✨AI 编辑；原有 编辑 / 加日历 / 删除 一个不挤掉，分两行放
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        actionRow.addView(UiKit.tinyButton(this,
            if (s.status == ScheduleStatus.DONE) "↩️ 撤销" else "✅ 完成", p, "success", {
                toggleScheduleDone(s)
            }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        actionRow.addView(UiKit.tinyButton(this, "✨ AI 编辑", p, "accent", {
            aiEditSchedule(s) { refreshAll() }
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
        // v7.5：改调 openWithAi，编辑窗内多一个「✨AI整理回填」按钮；原 open 签名保持不变
        foot.addView(UiKit.tinyButton(this, "✏️编辑", p, "soft", {
            ScheduleEditor.openWithAi(
                this, db, config, aiConfig, aiClient, p, s,
                { hasCalendarPermission() }, { refreshAll() }, { msg -> toast(msg) }
            )
        }))
        foot.addView(UiKit.tinyButton(this,
            if (s.calendarSynced) "已加日历" else "加日历", p, "accent", {
                CalendarSync.openInsert(this, s.title, s.startAt, s.endAt, s.description, s.location)
                db.markScheduleSynced(s.id)
                refreshAll()
                toast("请在系统日历中确认保存")
            }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        foot.addView(UiKit.tinyButton(this, "删除", p, "danger", {
            confirmDeleteSchedule(s)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        card.addView(foot)
        return card
    }

    private fun homeEmpty(msg: String): TextView = UiKit.text(this, msg, 12f, p.textMuted).apply {
        setPadding(dp(8), dp(12), dp(8), dp(12))
        background = Theme.rounded(p.card, 16, p.divider)
    }

    private fun isListenerGranted(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        return enabled.contains(packageName)
    }

    private fun refreshBannerStatus() {
        val granted = isListenerGranted()
        val monitored = config.visibleApps().count { config.isMonitored(it) }
        tvBannerStatus.text = if (granted) "✅ 通知使用权已开启 · 正在本地监听 $monitored 个 APP"
        else "⚠️ 通知使用权未开启 · 点下方按钮授权"
        tvAuthStatus.text = if (granted) {
            "✅ 已授权，通知解析 / 待办 / 日程 / 提醒 / 复盘 全部在本机完成\n当前监听 $monitored 个 APP"
        } else {
            "❌ 未授权：点「开启通知使用权」并勾选本应用\n当前监听 $monitored 个 APP"
        }
        tvAuthStatus.setTextColor(Color.parseColor(if (granted) p.success else p.danger))
        tvThemeToggle.text = if (p.isDark) "☀️ 浅色" else "🌙 深色"
    }

    private fun refreshStats() {
        statsContainer.removeAllViews()
        val s = db.dashboardStats(TimeUtil.dateStr(Date()))

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(UiKit.statCard(this, p, "今日通知总数", s.todayNotifications.toString(), "条", p.accent, "🔔"))
        row1.addView(UiKit.statCard(this, p, "待办总数", s.totalTodos.toString(), "项", p.accent2, "📝"))
        statsContainer.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        row2.addView(UiKit.statCard(this, p, "已完成任务", s.doneTodos.toString(), "项", p.success, "✅"))
        row2.addView(UiKit.statCard(this, p, "待办正确率", s.accuracyPercent.toString(), "%", p.warning, "📈"))
        statsContainer.addView(row2)
    }

    /**
     * v5.9：学习库可视化——把本地正/负样本库的条数与明细摆出来，看得见"越用越准"。
     * 每条可单条删除，底部可整库清空；全部本机操作，不联网。
     */
    private fun showLearningLibraryDialog() {
        val contentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.card))
            addView(contentBox)
        }

        fun redraw() {
            contentBox.removeAllViews()
            val positives = db.listLearnedTodos()
            val negatives = db.listFalsePositives()

            // v8.11：数据体检卡——把三张库的真实条数（含历史 label=2）摆在最上面
            val health = db.learningLibraryHealth()
            contentBox.addView(UiKit.card(this, p, radius = 14, pad = 12).apply {
                addView(UiKit.text(this@MainActivity, "🔬 数据体检（真实条数）", 14f, p.textPrimary, bold = true))
                addView(UiKit.text(
                    this@MainActivity,
                    "相似度待办库 ${health.learnedTodos} 条 · 忽略库 ${health.falsePositives} 条\n" +
                        "NB 样本库 ${health.nbSamples} 条（其中历史 label=2 日程样本 ${health.nbLabel2} 条）\n" +
                        "NB 模型词项 ${health.nbModelTokens} 个",
                    12f, p.textSecondary
                ).apply { setPadding(0, dp(6), 0, dp(6)) })
                addView(UiKit.text(
                    this@MainActivity,
                    "三张表从未 DROP：v8.9/v8.10 写成 label=2 的日程样本只是界面不显示，数据仍在。",
                    10f, p.textMuted, maxLines = 3
                ))
                if (health.nbLabel2 > 0) {
                    addView(UiKit.ghostButton(this@MainActivity,
                        "把历史日程样本(label=2)迁回待办库（${health.nbLabel2} 条）", p, {
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("迁移历史日程样本")
                                .setMessage(
                                    "将 ${db.countNbLabel2()} 条 label=2 历史样本改为待办(label=1)，" +
                                        "并按指纹去重写入待办正样本库，随后重训 NB 模型。事务执行，可重复执行不重复写入。确定继续？"
                                )
                                .setPositiveButton("开始迁移") { _, _ ->
                                    Thread {
                                        val r = db.migrateLabel2ToTodo()
                                        runOnUiThread {
                                            toast("已迁移 ${r.first} 条，写入/强化正样本 ${r.second} 条，NB 模型已重训")
                                            redraw()
                                        }
                                    }.start()
                                }
                                .setNegativeButton("取消", null)
                                .show().let { UiKit.softDialog(it) }
                        }).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
                        ).apply { topMargin = dp(8) }
                    })
                }
            })

            // v8.7 回退：只剩 待办库 / 忽略库 两格（没有日程库）
            val statRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            statRow.addView(UiKit.statCard(this, p, "待办库", positives.size.toString(), "条", p.success, "✅"))
            statRow.addView(UiKit.statCard(this, p, "忽略库", negatives.size.toString(), "条", p.danger, "🚫"))
            contentBox.addView(statRow)

            // v6.6：本地二分类模型状态 + 立即训练（充电空闲也会自动训练）
            val nbModel = db.loadNbModel()
            val pendingTrain = db.countPendingNbSamples()
            val nbState = if (nbModel.isReady()) "二分类已就绪" else
                "冷启动中（每类需 ${NbClassifier.MIN_TRAIN_PER_CLASS} 条）"
            contentBox.addView(UiKit.card(this, p, radius = 14, pad = 12).apply {
                addView(UiKit.text(
                    this@MainActivity,
                    "🧮 本地二分类模型（TF-IDF+贝叶斯）",
                    14f, p.textPrimary, bold = true
                ))
                addView(UiKit.text(
                    this@MainActivity,
                    "状态：$nbState · 已训练 待办${nbModel.todo.docCount}/忽略${nbModel.ignore.docCount} 条 · 待学习 $pendingTrain 条",
                    11f, p.textSecondary
                ).apply { setPadding(0, dp(4), 0, 0) })
                addView(UiKit.text(
                    this@MainActivity,
                    "只用本机、不联网、零 token。你标记「是待办/忽略」的样本会在充电且息屏时自动增量学习，" +
                        "也可手动立即训练。二分类模型只回答「是不是待办」，时间/地点仍按当前通知解析，不被库样本覆盖。",
                    10f, p.textMuted, maxLines = 5
                ).apply { setPadding(0, dp(4), 0, dp(6) ) })
                addView(UiKit.tinyButton(this@MainActivity, "⚡ 立即训练模型", p, "accent", {
                    toast("开始本地训练…（不联网）")
                    NbTrainer.trainNow(this@MainActivity) { n ->
                        runOnUiThread {
                            toast(if (n > 0) "已并入 $n 条样本，模型已更新" else "暂无新样本或样本不足，暂不训练")
                            redraw()
                        }
                    }
                }))
            })

            contentBox.addView(UiKit.text(
                this,
                "✅ 只用本机，不联网。现在按「相似度 + 置信度」判断同类：措辞不同也认得出，" +
                    "命中/确认越多置信度越高、越用越准。正样本在 AI 复核捞回或你手动恢复时自动累积。",
                11f, p.textMuted
            ).apply { setPadding(dp(4), dp(10), dp(4), dp(6)) })

            // 正样本明细
            contentBox.addView(UiKit.text(this, "✅ 正样本 · 判定为待办（${positives.size}）", 14f, p.textPrimary, bold = true).apply {
                setPadding(dp(4), dp(10), dp(4), dp(6))
            })
            if (positives.isEmpty()) {
                contentBox.addView(UiKit.text(this, "（空）点识别日志里「＋恢复为待办」或批量 AI 审核后会自动记入。", 11f, p.textMuted).apply {
                    setPadding(dp(8), dp(6), dp(8), dp(10))
                })
            } else {
                for (s in positives) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    info.addView(UiKit.text(this@MainActivity, s.title.ifEmpty { "（无标题）" }, 13f, p.textPrimary, bold = true, maxLines = 1))
                    info.addView(UiKit.text(this@MainActivity, s.sample, 11f, p.textSecondary, maxLines = 2).apply {
                        setPadding(0, dp(2), 0, 0)
                    })
                    // v6.5：命中次数/置信度可视化——让用户直观看到「越用越准」
                    val conf = LearningEngine.confidenceOf(s.hits, s.weight)
                    info.addView(UiKit.text(
                        this@MainActivity,
                        "📈 命中 ${s.hits} 次 · 置信度 $conf · 权重 ${s.weight}（AI 判定=2）",
                        10f, p.success, maxLines = 1
                    ).apply { setPadding(0, dp(3), 0, 0) })
                    row.addView(info)
                    row.addView(UiKit.tinyButton(this, "删除", p, "danger", {
                        db.deleteLearnedTodoByFingerprint(s.fingerprint)
                        redraw()
                    }))
                    contentBox.addView(UiKit.card(this, p, radius = 14, pad = 10).apply { addView(row) })
                }
            }

            // 忽略样本明细
            contentBox.addView(UiKit.text(this, "🚫 忽略库 · 判定无需处理（${negatives.size}）", 14f, p.textPrimary, bold = true).apply {
                setPadding(dp(4), dp(10), dp(4), dp(6))
            })
            if (negatives.isEmpty()) {
                contentBox.addView(UiKit.text(this, "（空）点识别日志里「这不是待办」或批量 AI 审核判为无需处理后会自动记入。", 11f, p.textMuted).apply {
                    setPadding(dp(8), dp(6), dp(8), dp(10))
                })
            } else {
                for (s in negatives) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    val negInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    negInfo.addView(UiKit.text(this@MainActivity, s.sample, 12f, p.textSecondary, maxLines = 2))
                    val conf = LearningEngine.confidenceOf(s.hits, s.weight)
                    negInfo.addView(UiKit.text(
                        this@MainActivity,
                        "📈 命中 ${s.hits} 次 · 置信度 $conf · 权重 ${s.weight}（AI 判定=2）",
                        10f, p.danger, maxLines = 1
                    ).apply { setPadding(0, dp(3), 0, 0) })
                    row.addView(negInfo)
                    row.addView(UiKit.tinyButton(this, "删除", p, "danger", {
                        db.deleteFalsePositiveByFingerprint(s.fingerprint)
                        redraw()
                    }))
                    contentBox.addView(UiKit.card(this, p, radius = 14, pad = 10).apply { addView(row) })
                }
            }
            // v6.6：复核列表——模型拿不准(中间概率)的通知，由用户标记「是待办/忽略」形成闭环
            val reviewItems = db.listReviewQueue()
            contentBox.addView(UiKit.text(
                this, "🔍 待复核 · 模型拿不准的通知（${reviewItems.size}）",
                14f, p.textPrimary, bold = true
            ).apply { setPadding(dp(4), dp(12), dp(4), dp(6)) })
            if (reviewItems.isEmpty()) {
                contentBox.addView(UiKit.text(
                    this, "（空）模型对概率落在中间区间的通知会放进这里，等你标记后再学习。",
                    11f, p.textMuted
                ).apply { setPadding(dp(8), dp(6), dp(8), dp(8)) })
            } else {
                for (item in reviewItems) {
                    val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    row.addView(UiKit.text(
                        this@MainActivity, item.content.take(120), 12f, p.textSecondary, maxLines = 3
                    ))
                    row.addView(UiKit.text(
                        this@MainActivity,
                        "待办概率 ${(item.prob * 100).toInt()}% · 来源 ${item.sourceApp}",
                        10f, p.textMuted, maxLines = 1
                    ).apply { setPadding(0, dp(2), 0, dp(6)) })
                    val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    btnRow.addView(UiKit.tinyButton(this@MainActivity, "✅ 是待办", p, "success", {
                        db.addLearnedTodo(item.content, item.content.take(40), TaskType.GENERAL, Priority.LOW, "")
                        db.addNbSample(item.content, label = true)
                        db.removeReview(item.id)
                        toast("已记为待办，充电空闲时会学习")
                        redraw()
                    }).apply { layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f) })
                    btnRow.addView(UiKit.tinyButton(this@MainActivity, "🚫 忽略", p, "danger", {
                        db.addFalsePositive(item.content)
                        db.addNbSample(item.content, label = false)
                        db.removeReview(item.id)
                        toast("已记为忽略，充电空闲时会学习")
                        redraw()
                    }).apply {
                        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(6) }
                    })
                    row.addView(btnRow)
                    contentBox.addView(UiKit.card(this, p, radius = 14, pad = 10).apply { addView(row) })
                }
            }

            // 底部：整库清空（本地不可逆，二次确认）
            val clearRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(4), dp(14), dp(4), dp(4))
            }
            clearRow.addView(UiKit.ghostButton(this, "清空正样本", p, {
                AlertDialog.Builder(this)
                    .setTitle("清空正样本库")
                    .setMessage("确定删除全部 ${db.countLearnedTodos()} 条正样本？不可恢复。")
                    .setPositiveButton("清空") { _, _ -> db.clearLearnedTodos(); redraw() }
                    .setNegativeButton("取消", null)
                    .show().let { UiKit.softDialog(it) }
            }).apply { layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f) })
            clearRow.addView(UiKit.ghostButton(this, "清空忽略库", p, {
                AlertDialog.Builder(this)
                    .setTitle("清空忽略库")
                    .setMessage("确定删除全部 ${db.countFalsePositives()} 条忽略样本？不可恢复。")
                    .setPositiveButton("清空") { _, _ -> db.clearFalsePositives(); redraw() }
                    .setNegativeButton("取消", null)
                    .show().let { UiKit.softDialog(it) }
            }).apply { layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f) })
            contentBox.addView(clearRow)
        }
        redraw()

        val dialog = AlertDialog.Builder(this)
            .setTitle("🧠 本地学习库数据")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .create()
        UiKit.softDialog(dialog).show()
    }

    private fun refreshProgress() {
        val keys = config.visibleApps()
        val enabled = keys.count { config.isMonitored(it) }
        progressBar.max = keys.size.coerceAtLeast(1)
        progressBar.progress = enabled
        val customCount = AppRegistry.extraKeys().size
        val removedCount = config.removedBuiltinApps.size
        tvProgress.text = "$enabled / ${keys.size} 个 APP 正在监听" +
            "（自定义 $customCount 项 · 已移除 $removedCount 项，重启后保持）"
        refreshWhitelistSummary()
    }

    // ------------------------------------------------------------------
    // v4.4：白名单内嵌模块 / 日程批量操作（复用原有能力，不改业务逻辑）
    // ------------------------------------------------------------------
    /** ③ APP 白名单模块：可折叠标题 + 监听进度 + 16 项彩色圆点勾选列表 + 新增 APP */
    private fun whitelistInlineCard(): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 14)

        // 标题行（整行可点击，点击切换折叠 / 展开）
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { toggleWhitelist() }
            UiKit.pressEffect(this, 0.98f)
        }
        header.addView(UiKit.text(this, "APP 白名单", 14f, p.textPrimary, bold = true))
        tvWhitelistSummary = UiKit.text(this, "", 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(8)
            }
            gravity = Gravity.END
        }
        header.addView(tvWhitelistSummary)
        tvWhitelistArrow = UiKit.text(this, "▾", 16f, p.accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
            rotation = 0f
        }
        header.addView(tvWhitelistArrow)
        card.addView(header)

        // v8.5：空勾选警示——放在标题行下方、可折叠内容之前；只提示，不触碰任何监听逻辑
        tvWhitelistSecurityHint = UiKit.text(
            this,
            "⚠️ 当前未勾选任何 APP，不会读取任何通知。请展开列表手动勾选需要的来源。",
            11f, p.warning
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(tvWhitelistSecurityHint)

        // 可折叠内容：默认收起，只占标题一行高度
        whitelistBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        tvProgress = UiKit.text(this, "", 11f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        whitelistBody.addView(tvProgress)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(7)
            ).apply { topMargin = dp(8) }
            progressTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(p.accent))
        }
        whitelistBody.addView(progressBar)

        whitelistInlineContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        for (key in config.visibleApps()) {
            whitelistInlineContainer.addView(whitelistRow(key))
        }
        whitelistBody.addView(whitelistInlineContainer)

        val addBtn = UiKit.primaryButton(this, "＋ 新增 APP", p, { showAddAppDialog() })
        addBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(8) }
        whitelistBody.addView(addBtn)
        card.addView(whitelistBody)
        refreshWhitelistSummary()
        return card
    }

    /** 点击白名单标题：切换折叠状态（不改变任何监听逻辑） */
    private fun toggleWhitelist() {
        whitelistExpanded = !whitelistExpanded
        whitelistBody.visibility = if (whitelistExpanded) View.VISIBLE else View.GONE
        tvWhitelistArrow.animate().rotation(if (whitelistExpanded) 180f else 0f)
            .setDuration(220).start()
        refreshWhitelistSummary()
    }

    /** 折叠标题右侧摘要：已监听数量 + 展开/收起提示 */
    private fun refreshWhitelistSummary() {
        if (!::whitelistBody.isInitialized || !::tvWhitelistSummary.isInitialized) return
        val total = config.visibleApps().size
        val enabled = config.visibleApps().count { config.isMonitored(it) }
        tvWhitelistSummary.text = "已监听 $enabled / $total · ${if (whitelistExpanded) "点此收起" else "点此展开"}"
        // v8.5：未勾选任何来源时给出警示；勾选数 > 0 即隐藏（仅提示，不改监听逻辑）
        if (::tvWhitelistSecurityHint.isInitialized) {
            tvWhitelistSecurityHint.visibility = if (enabled > 0) View.GONE else View.VISIBLE
        }
    }

    /**
     * v6.3：手动添加待办弹窗——主页第一页入口。
     * 字段都好填：标题必填；类型/优先级用下拉；时间可选（无时间=纯待办）；
     * 地点可选（并入备注）；说明可选。保存后走本地库，默认不联网。
     */
    private fun showAddTodoDialog() {
        addTodoDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        fun field(hint: String, size: Float): EditText = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = size
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        box.addView(UiKit.text(this,
            "填标题即可保存。可加时间（有时间的待办会参与分级提醒），也可留空。",
            12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })

        val etTitle = field("待办标题，例如：提交高数作业", 15f)
        box.addView(etTitle)

        // 类型 / 优先级：用 Spinner 下拉，填写更省事
        val types = arrayOf("一般", "作业", "考试", "签到打卡", "需要回复")
        val typeValues = arrayOf(TaskType.GENERAL, TaskType.HOMEWORK, TaskType.EXAM, TaskType.CHECKIN, TaskType.REPLY)
        val priorities = arrayOf("低", "中", "高")
        val priorityValues = arrayOf(Priority.LOW, Priority.MID, Priority.HIGH)
        val spType = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_item, types
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        val spPriority = android.widget.Spinner(this).apply {
            setSelection(1) // 默认「中」
            adapter = android.widget.ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_item, priorities
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        val spinners = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        spinners.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) }
            addView(UiKit.text(this@MainActivity, "类型", 11f, p.textMuted))
            addView(spType)
        })
        spinners.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(UiKit.text(this@MainActivity, "优先级", 11f, p.textMuted))
            addView(spPriority)
        })
        box.addView(spinners.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        // 时间（可选）
        var pickedDue: String = ""
        var timeButton: TextView? = null
        val btnTime = UiKit.ghostButton(this, "🕒 设置截止时间（可选）", p, {
            val c = TimeUtil.parse(pickedDue)?.let { d ->
                Calendar.getInstance().apply { time = d }
            } ?: Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
            DatePickerDialog(
                this,
                { _, year, month, day ->
                    TimePickerDialog(
                        this,
                        { _, hour, minute ->
                            val s = Calendar.getInstance().apply { set(year, month, day, hour, minute, 0) }
                            pickedDue = TimeUtil.iso(s)
                            timeButton?.text = "🕒 ${TimeUtil.display(pickedDue)}"
                        },
                        c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true
                    ).show()
                },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)
            ).show()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(8) }
        }
        timeButton = btnTime
        box.addView(btnTime)
        val cbClearTime = CheckBox(this).apply {
            text = "无截止时间（纯待办）"
            isChecked = true
            setTextColor(Color.parseColor(p.textSecondary))
            textSize = 12f
        }
        cbClearTime.setOnCheckedChangeListener { _, checked -> if (checked) {
            pickedDue = ""; timeButton?.text = "🕒 设置截止时间（可选）"
        } }
        box.addView(cbClearTime)

        // 地点（可选，并入备注）+ 说明（可选）
        val etLocation = field("📍 地点（可不填），例如：三教 301", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val etNote = field("补充说明（可不填）：做什么 / 带什么 / 注意什么", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        box.addView(etLocation)
        box.addView(etNote)

        // v7.1：手动添加待办也能一键 AI 整理——把随手写的一句话拆成
        // 标题 / 截止时间 / 地点 / 类型 / 优先级 / 说明，回填后由用户确认再保存。
        // 只在用户主动点按钮且已开启 AI 时联网；未开启只提示，默认不联网的底线不变。
        val btnAiOrganize = UiKit.ghostButton(this, "✨ AI 整理（把一句话变成规范待办）", p, {
            val raw = listOf(
                etTitle.text.toString().trim(),
                etLocation.text.toString().trim(),
                etNote.text.toString().trim()
            ).filter { it.isNotBlank() }.joinToString("。")
            if (raw.isBlank()) {
                toast("先写点内容，再让 AI 整理")
            } else if (!aiConfig.isReady()) {
                toast("AI 未开启：请到「我的 → AI 识别设置」开启并填入 Key")
            } else {
                toast("已提交 AI 整理，请稍候…")
                aiClient.organizeSchedule(raw) { ai ->
                    runOnUiThread {
                        if (addTodoDialog?.isShowing != true) return@runOnUiThread
                        if (ai == null || !ai.hasTodo || ai.title.isBlank()) {
                            toast("AI 整理失败（网络 / Key / 额度），请手动填写")
                            return@runOnUiThread
                        }
                        etTitle.setText(ai.title)
                        if (ai.dueAt.isNotBlank()) {
                            pickedDue = ai.dueAt
                            timeButton?.text = "🕒 ${TimeUtil.display(pickedDue)}"
                            cbClearTime.isChecked = false
                        } else {
                            pickedDue = ""
                            timeButton?.text = "🕒 设置截止时间（可选）"
                            cbClearTime.isChecked = true
                        }
                        val ti = when (ai.taskType) {
                            TaskType.HOMEWORK, "作业", "作业截止" -> 1
                            TaskType.EXAM, "考试", "考试任务" -> 2
                            TaskType.CHECKIN, "签到打卡", "打卡", "打卡任务" -> 3
                            TaskType.REPLY, "需要回复", "回复", "消息回复" -> 4
                            else -> 0
                        }
                        spType.setSelection(ti)
                        val pi = when (ai.priority) {
                            Priority.HIGH, "高" -> 2
                            Priority.MID, "中" -> 1
                            else -> 0
                        }
                        spPriority.setSelection(pi)
                        if (ai.location.isNotBlank()) etLocation.setText(ai.location)
                        if (ai.description.isNotBlank()) etNote.setText(ai.description)
                        toast("AI 整理完成，确认后点保存")
                    }
                }
            }
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(10) }
        }
        box.addView(btnAiOrganize)

        addTodoDialog = AlertDialog.Builder(this)
            .setTitle("手动添加待办")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val title = etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast("请输入待办标题")
                    return@setPositiveButton
                }
                val dueAt = if (cbClearTime.isChecked) "" else pickedDue
                val location = etLocation.text.toString().trim()
                val noteExtra = etNote.text.toString().trim()
                val note = buildString {
                    if (location.isNotBlank()) append("地点：$location")
                    if (noteExtra.isNotBlank()) {
                        if (isNotBlank()) append("\n")
                        append(noteExtra)
                    }
                }
                db.insertTodo(
                    TodoRecord(
                        title = title,
                        priority = priorityValues[spPriority.selectedItemPosition],
                        dueAt = dueAt,
                        source = "manual",
                        status = TodoStatus.PENDING,
                        createdAt = TimeUtil.iso(Date()),
                        note = note,
                        taskType = typeValues[spType.selectedItemPosition],
                        sourceApp = AppSource.OTHER
                    )
                )
                ReminderScheduler.rescheduleAll(this)
                refreshAll()
                toast(if (dueAt.isNotBlank()) "待办已保存（含截止时间）" else "待办已保存")
            }
            .setNegativeButton("取消", null)
            .let { UiKit.softDialog(it.show()) }
    }

    /**
     * v5.3：手动添加日程弹窗。
     * 字段：标题（必填）+ 日期时间（DatePicker/TimePicker，可不勾「无具体时间」）
     *      + 地点（可不填）+ 是否同步系统日历。
     * 时间/地点均可对接系统日历：有权限用官方 API 直接写入，无权限则打开系统日历预填由用户确认。
     */
    private fun showAddScheduleDialog() {
        addScheduleDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun field(hint: String, size: Float): EditText = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = size
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val etTitle = field("日程标题，例如：高数期中考试", 15f)

        // 默认时间 = 当前时间往后 1 小时，取整到 5 分钟
        val defCal = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
        defCal.set(Calendar.MINUTE, defCal.get(Calendar.MINUTE) / 5 * 5)
        defCal.set(Calendar.SECOND, 0)
        var pickedStart: String = TimeUtil.iso(defCal)
        var pickedEnd: String = ""
        var timeButton: TextView? = null

        val btnTime = UiKit.ghostButton(this, "🕒 ${TimeUtil.display(pickedStart)}", p, {
            val c = TimeUtil.parse(pickedStart)?.let { d ->
                Calendar.getInstance().apply { time = d }
            } ?: Calendar.getInstance()
            DatePickerDialog(
                this,
                { _, year, month, day ->
                    TimePickerDialog(
                        this,
                        { _, hour, minute ->
                            val s = Calendar.getInstance().apply {
                                set(year, month, day, hour, minute, 0)
                            }
                            val e = Calendar.getInstance().apply {
                                set(year, month, day, hour, minute, 0)
                                add(Calendar.HOUR_OF_DAY, 1)
                            }
                            pickedStart = TimeUtil.iso(s)
                            pickedEnd = TimeUtil.iso(e)
                            timeButton?.text = "🕒 ${TimeUtil.display(pickedStart)}"
                        },
                        c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true
                    ).show()
                },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)
            ).show()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(8) }
        }
        timeButton = btnTime

        val cbNoTime = CheckBox(this).apply {
            text = "无具体时间（仅建日程，不写系统日历时间）"
            setTextColor(Color.parseColor(p.textSecondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }

        val etLocation = field("📍 地点（可不填），例如：三教 301", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        // 补充说明（随日程一并保存）
        val etDesc = field("补充说明（可不填）：做什么 / 带什么 / 注意什么", 14f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val cbSyncCal = CheckBox(this).apply {
            text = "同步到手机系统日历（时间 + 地点）"
            isChecked = config.autoSyncCalendar
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        box.addView(UiKit.text(this,
            "填好标题即可保存；时间、地点都可留空。开启同步后，日程会出现在手机自带日历里。",
            12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        box.addView(etTitle)
        box.addView(btnTime)
        box.addView(cbNoTime)
        box.addView(etLocation)
        box.addView(etDesc)
        box.addView(cbSyncCal)

        // v8.11：手动添加日程弹窗内也加 ✨AI 整理（手动 AI 路径不限流），只回填字段不入库
        var aiOrganizeButton: TextView? = null
        aiOrganizeButton = UiKit.ghostButton(this, "✨ AI 整理回填（标题/时间/地点/说明）", p, {
            val raw = AiFormInput.join(
                etTitle.text.toString(), etLocation.text.toString(), etDesc.text.toString()
            )
            when {
                raw.isBlank() -> toast("先写点内容，再让 AI 整理")
                aiConfig.apiKey.isBlank() -> toast("请到「我的 → AI 识别设置」填入 Key")
                else -> {
                    aiOrganizeButton?.isEnabled = false
                    aiOrganizeButton?.text = "整理中…"
                    aiClient.organizeSchedule(raw) { ai ->
                        runOnUiThread {
                            aiOrganizeButton?.isEnabled = true
                            aiOrganizeButton?.text = "✨ AI 整理回填（标题/时间/地点/说明）"
                            if (ai == null || ai.title.isBlank()) {
                                toast("AI 整理失败（网络 / Key），原内容不变")
                                return@runOnUiThread
                            }
                            if (ai.title.isNotBlank()) etTitle.setText(ai.title)
                            if (ai.location.isNotBlank()) etLocation.setText(ai.location)
                            if (ai.description.isNotBlank()) etDesc.setText(ai.description)
                            if (ai.dueAt.isNotBlank()) {
                                pickedStart = ai.dueAt
                                pickedEnd = ""
                                cbNoTime.isChecked = false
                                timeButton?.text = "🕒 ${TimeUtil.display(pickedStart)}"
                            }
                            toast("AI 已回填，确认后点保存")
                        }
                    }
                }
            }
        })
        box.addView(aiOrganizeButton.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(8) }
        })

        addScheduleDialog = AlertDialog.Builder(this)
            .setTitle("手动添加日程")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val title = etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast("请输入日程标题")
                    return@setPositiveButton
                }
                val location = etLocation.text.toString().trim()
                val desc = etDesc.text.toString().trim()
                val hasTime = !cbNoTime.isChecked
                // 无具体时间时，startAt 留空；日程仍在 APP 内可见，只是不写入日历时间
                val startIso = if (hasTime) pickedStart else ""
                val endIso = if (hasTime) pickedEnd else ""
                val fullDesc = buildString {
                    append("手动添加的日程")
                    if (location.isNotBlank()) append("\n地点：$location")
                    if (desc.isNotBlank()) append("\n$desc")
                }
                val newId = db.insertSchedule(
                    ScheduleRecord(
                        title = title,
                        startAt = startIso,
                        endAt = endIso,
                        location = location,
                        source = "manual",
                        remindEnabled = hasTime,
                        createdAt = TimeUtil.iso(Date()),
                        description = fullDesc
                    )
                )
                // 同步系统日历：仅「填了时间」且用户勾选时才写；地点一并带过去
                var synced = false
                if (cbSyncCal.isChecked && hasTime) {
                    val calDesc = "由「通知待办助手」添加${if (location.isNotBlank()) "\n地点：$location" else ""}${if (desc.isNotBlank()) "\n$desc" else ""}"
                    if (hasCalendarPermission()) {
                        val eventId = CalendarSync.autoInsert(
                            this, title, startIso, calDesc, location = location, replaceExisting = true
                        )
                        if (eventId > 0L) {
                            db.markScheduleSynced(newId)
                            synced = true
                        }
                    } else {
                        // 无权限：打开系统日历新建页并预填时间 + 地点，由用户手动确认保存
                        CalendarSync.openInsert(this, title, startIso, endIso, calDesc, location)
                    }
                }
                ReminderScheduler.rescheduleAll(this)
                refreshAll()
                toast(
                    when {
                        synced -> "日程已保存，并已写入系统日历"
                        cbSyncCal.isChecked && hasTime -> "日程已保存，请在系统日历中确认"
                        else -> "日程已保存到 APP"
                    }
                )
            }
            .setNegativeButton("取消", null)
            .let { UiKit.softDialog(it.show()) }
    }

    /** 批量把未同步的日程写进系统日历（直接复用已有 autoInsert 能力） */
    private fun syncAllSchedules() {
        val list = db.querySchedules(limit = 500).filterNot { it.calendarSynced }
        if (list.isEmpty()) {
            toast("没有待同步的日程")
            return
        }
        if (!hasCalendarPermission()) {
            toast("请先在「我的 → 个人设置」授权日历权限")
            return
        }
        var ok = 0
        for (s in list) {
            try {
                CalendarSync.deleteByTitle(this, "【提前准备】${s.title}")
                val id = CalendarSync.autoInsert(
                    this, s.title, s.startAt, s.description, location = s.location, replaceExisting = true
                )
                if (id > 0L) {
                    db.markScheduleSynced(s.id)
                    ok++
                }
            } catch (e: Exception) {
                // 单条失败不影响其它日程
            }
        }
        refreshAll()
        toast("已同步 $ok / ${list.size} 条到系统日历")
    }

    /** 清空全部日程（v8.12.0：只清 APP 内日程，系统日历事件原样保留为长期档案） */
    private fun confirmClearSchedules() {
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("清空日程")
            .setMessage("确定清空全部日程？由待办生成的日程将一并删除对应待办及其关联的其他日程。系统日历里的日程会原样保留。此操作不可恢复。")
            .setPositiveButton("清空") { _, _ ->
                val list = db.querySchedules(limit = 2000)
                // 同一待办可能挂多条日程：级联删除第一条时兄弟日程已被一并删掉，
                // 这里记下去重，避免对同一待办重复重排提醒。
                val handledTodoIds = mutableSetOf<Long>()
                list.forEach { s ->
                    if (s.sourceTodoId > 0L && !handledTodoIds.add(s.sourceTodoId)) return@forEach
                    CalendarSync.deleteScheduleCascadeTodoKeepCalendar(this, db, s)
                }
                refreshAll()
                toast("已清空 ${list.size} 条日程，系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** 日程 Tab 的完整列表刷新 */
    private fun refreshFullSchedules() {
        if (!::scheduleFullContainer.isInitialized) return
        scheduleFullContainer.removeAllViews()
        val list = db.querySchedules(limit = 200)
        if (list.isEmpty()) {
            scheduleFullContainer.addView(homeEmpty("暂无日程。带时间的通知（如「明天下午3点开会」）会自动生成。"))
            return
        }
        for (s in list) scheduleFullContainer.addView(homeScheduleCard(s))
        UiKit.staggerIn(scheduleFullContainer)
    }

    // ------------------------------------------------------------------
    // 弹窗：APP 白名单 / 新增 APP / 复盘
    // ------------------------------------------------------------------
    /** APP 白名单弹窗：动态列表，可增删；勾选=开启监听，取消=暂停监听 */
    private fun showWhitelistDialog() {
        whitelistDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            UiKit.softList(this)
        }
        box.addView(UiKit.text(this, "勾选 = 开启监听，取消 = 暂停监听；删除后重启不会恢复", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })

        for (key in config.visibleApps()) {
            box.addView(whitelistRow(key))
        }

        val addBtn = UiKit.primaryButton(this, "＋ 添加应用", p, { showAddAppDialog() })
        addBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { topMargin = dp(10) }
        box.addView(addBtn)

        val scroll = ScrollView(this).apply { addView(box) }
        whitelistDialog = UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("APP 白名单")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show())
    }

    /** 白名单单行：彩色圆形图标 + 名称 + 复选框（暂停）+ 删除按钮 */
    private fun whitelistRow(app: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(8), dp(4), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        addView(UiKit.badge(this@MainActivity, app, 30))
        addView(UiKit.text(this@MainActivity, AppSource.label(app), 14f, p.textPrimary).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(CheckBox(this@MainActivity).apply {
            isChecked = config.isAppEnabled(app)
            setOnCheckedChangeListener { _, checked ->
                config.setAppEnabled(app, checked)
                refreshProgress()
                toast("${AppSource.label(app)}：${if (checked) "已开启监听" else "已暂停监听"}")
            }
            // v4.3 UI：复选框果冻按压反馈（不改勾选行为）
            UiKit.pressEffect(this, 0.9f)
        })
        addView(UiKit.tinyButton(this@MainActivity, "删除", p, "danger", {
            config.removeApp(app)
            refreshProgress()
            // 直接移除该行，触发 softList 的平滑消失动画，不重建弹窗避免闪烁
            (this@apply.parent as? ViewGroup)?.removeView(this@apply)
            toast("${AppSource.label(app)} 已从白名单移除")
        }))
    }

    /** 添加应用弹窗：手动输入 + 从本机已安装应用挑选 + 自定义解析关键词 */
    private fun showAddAppDialog() {
        addAppDialog?.dismiss()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun field(hint: String, size: Float): EditText = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = size
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val etName = field("APP 名称，例如：学习通", 14f)
        val etPkg = field("包名（关键字），例如：chaoxing", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val etKeywords = field("自定义解析关键词（英文逗号分隔），例如：作业,签到,截止", 13f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val pickBtn = UiKit.ghostButton(this, "📱 从本机已安装应用挑选", p, {
            showInstalledAppsPicker { label, pkg ->
                etName.setText(label)
                etPkg.setText(pkg)
            }
        })
        pickBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { bottomMargin = dp(10) }

        val cbEdu = CheckBox(this).apply {
            text = "教育类（作业 / 考试 / 签到自动高优先级）"
            setTextColor(Color.parseColor(p.textSecondary))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        box.addView(pickBtn)
        box.addView(etName)
        box.addView(etPkg)
        box.addView(etKeywords)
        box.addView(cbEdu)

        var selectedColor = "#6366F1"
        val colors = listOf("#6366F1", "#EC4899", "#10B981", "#F59E0B", "#EF4444", "#0EA5E9")
        val colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val swatches = mutableListOf<TextView>()
        for (c in colors) {
            val sw = TextView(this).apply {
                background = Theme.circle(c)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) }
                setOnClickListener {
                    selectedColor = c
                    swatches.forEach { it.background = Theme.circle((it.tag as? String) ?: "#6366F1") }
                    background = Theme.rounded(c, 12, "#FFFFFF")
                }
                tag = c
            }
            swatches.add(sw)
            colorRow.addView(sw)
        }
        box.addView(UiKit.text(this, "选择图标颜色", 11f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        box.addView(colorRow)

        addAppDialog = AlertDialog.Builder(this)
            .setTitle("添加应用")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val name = etName.text.toString().trim()
                if (name.isEmpty()) {
                    toast("请输入 APP 名称")
                    return@setPositiveButton
                }
                val keywords = etKeywords.text.toString()
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                config.addCustomApp(
                    name, selectedColor, cbEdu.isChecked, etPkg.text.toString(), keywords
                )
                refreshProgress()
                showWhitelistDialog()
                toast("已添加 $name${if (keywords.isNotEmpty()) "（${keywords.size} 个解析关键词）" else ""}")
            }
            .setNegativeButton("取消", null)
            .let { UiKit.softDialog(it.show()) }
    }

    /** 从本机已安装应用挑选，回填名称与包名 */
    private fun showInstalledAppsPicker(onPick: (label: String, pkg: String) -> Unit) {
        pickerDialog?.dismiss()
        val pm = packageManager
        val apps = try {
            pm.getInstalledPackages(0).mapNotNull { info ->
                val label = info.applicationInfo?.loadLabel(pm)?.toString()?.trim()
                if (label.isNullOrEmpty()) null
                else InstalledAppInfo(label, info.packageName, info.applicationInfo?.loadIcon(pm))
            }.distinctBy { it.pkg }.sortedBy { it.label }
        } catch (e: Exception) {
            emptyList()
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val etSearch = EditText(this).apply {
            hint = "搜索应用名称或包名"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 13f
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        box.addView(etSearch)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(listBox) }

        fun render(query: String) {
            listBox.removeAllViews()
            val q = query.trim().lowercase(Locale.CHINA)
            val filtered = apps.filter {
                q.isEmpty() ||
                    it.label.lowercase(Locale.CHINA).contains(q) ||
                    it.pkg.lowercase(Locale.CHINA).contains(q)
            }.take(100)
            if (filtered.isEmpty()) {
                listBox.addView(UiKit.text(this, "没有匹配的应用", 12f, p.textMuted).apply {
                    setPadding(dp(8), dp(16), dp(8), dp(16))
                })
            }
            for (app in filtered) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(dp(6), dp(9), dp(6), dp(9))
                    background = Theme.rounded(p.cardSoft, 12)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(4) }
                    setOnClickListener {
                        onPick(app.label, app.pkg)
                        pickerDialog?.dismiss()
                    }
                }
                row.addView(ImageView(this).apply {
                    setImageDrawable(app.icon)
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28)).apply { rightMargin = dp(8) }
                })
                val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                info.addView(UiKit.text(this, app.label, 13f, p.textPrimary, bold = true, maxLines = 1))
                info.addView(UiKit.text(this, app.pkg, 10f, p.textMuted, maxLines = 1).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                })
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                listBox.addView(row)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { render(s?.toString() ?: "") }
        })
        render("")
        box.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(420)
        ))

        pickerDialog = UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("本机已安装应用（${apps.size}）")
            .setView(box)
            .setNegativeButton("返回", null)
            .show())
    }

    /** 总结 / 复盘弹窗：realtime=true 时基于当前最新数据重新生成并覆盖当天记录 */
    private fun showReviewDialog(realtime: Boolean = false) {
        val today = TimeUtil.dateStr(Date())
        val now = TimeUtil.iso(Date())
        val text = if (realtime) {
            ReviewGenerator(db).generate(today, now).also { db.saveReviewLog(today, it) }
        } else {
            db.getReviewLog(today) ?: ReviewGenerator(db).generate(today, now).also {
                db.insertReviewLog(today, it)
            }
        }

        // v4.7：结构化卡片视图（渐变横幅 + 统计条 + 三个分区），解析失败时降级显示原文
        val body = SummaryView.build(this, p, text) ?: TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.parseColor(p.textPrimary))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.card))
            addView(body)
        }
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle(if (realtime) "实时总结" else "今日复盘")
            .setView(scroll)
            .setPositiveButton("一键复制") { _, _ -> copyText(text) }
            .setNeutralButton("重新生成") { _, _ -> showReviewDialog(realtime = true) }
            .setNegativeButton("关闭", null)
            .show())
    }

    /** v8.11.2：AI 当前可用性一行状态（用于设置面板自检卡） */
    private fun currentAiStatusLine(): String {
        val why = aiConfig.unavailableReason()
        return if (why.isBlank()) {
            "🟢 AI 状态：就绪（两库分歧时会自动复核）"
        } else {
            "🔴 AI 状态：$why"
        }
    }

    /** v8.12.0：识图独立状态行——仅用于展示，不拦截识图；用 imageUnavailableReason 提示主开关状态 */
    private fun currentVisionStatusLine(): String {
        val why = aiConfig.imageUnavailableReason()
        return if (why.isBlank()) {
            "🟢 识图状态：就绪（${aiConfig.visionSummary()}，手动不限流）"
        } else {
            "🔴 识图状态：$why"
        }
    }

    /**
     * v8.12.0：一键识图自检。用内置样图真实调用一次，结论弹窗直接可见；
     * 结果只含服务商/模型/端点与失败原因，绝不含 Key 或图片原文。
     */
    private fun testVisionFromUi(diagText: TextView? = null) {
        // v8.12.0 修正：自检只查 Key，不查 AI 兜底主开关（用户决定的 AI 操作不受限）
        val why = aiConfig.imageKeyReadyReason()
        if (why.isNotBlank()) {
            UiKit.softDialog(AlertDialog.Builder(this)
                .setTitle("识图自检 · 前置条件未满足")
                .setMessage("$why\n\n识图只需填好自己的 Key，无需开启 AI 兜底主开关，也不受后台限流。")
                .setPositiveButton("去 AI 设置") { _, _ -> showAiSettingsDialog() }
                .setNegativeButton("知道了", null)
                .show())
            return
        }
        toast("正在用内置样图测试识图连接…")
        aiClient.testVisionConnection { result ->
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                UiKit.softDialog(AlertDialog.Builder(this)
                    .setTitle("识图连接自检结果")
                    .setMessage(result)
                    .setPositiveButton("知道了", null)
                    .show())
                diagText?.text = currentVisionStatusLine()
            }
        }
    }

    /** v3.6 AI 设置面板：兜底默认关闭，费用说明置顶，视觉沿用 UiKit 保持风格统一 */
    private fun showAiSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun field(hint: String, password: Boolean = false, prefill: String = ""): EditText =
            EditText(this).apply {
                this.hint = hint
                inputType = if (password)
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT
                setText(prefill)
                textSize = 13f
                setTextColor(Color.parseColor(p.textPrimary))
                setHintTextColor(Color.parseColor(p.textMuted))
                background = Theme.rounded(p.cardSoft, 10, p.divider)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

        // 费用说明置顶，用户一眼看清「默认免费、仅兜底计费」
        val feeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.rounded(p.cardSoft, 14, p.divider)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        feeCard.addView(UiKit.text(this, "💰 费用说明", 13f, p.accent, bold = true))
        feeCard.addView(UiKit.text(
            this,
            "默认：纯本地关键词 + 语境规则识别，完全免费、不消耗 token、不联网。\n" +
                "AI 只复核「拿不准的少数」：有学习关键词、却被本地判为不用做的嫌疑通知；" +
                "纯噪声（音乐/导航/充电）不送。\n" +
                "你每次点「这不是待办 / 恢复为待办」都会记进本地库，越用越准、越用越少靠 AI。\n" +
                "v5.5：识别日志每条未生成待办的通知都有「🤖 AI 复核」按钮，可手动让 AI 看一眼；" +
                "AI 的结论（含无需处理 / 捞回）会显示在卡片上，AI 有没有干活一目了然。\n" +
                "按 flash 价，50 条/天里仅少数复核，约几分钱/天；Key 只存本机。",
            12f, p.textSecondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        box.addView(feeCard)

        // v8.11.2：AI 自检卡——一眼看清当前可用性 + 一键真实调用验证 Key/网络/模型。
        val diagText = UiKit.text(this, currentAiStatusLine(), 12f, p.accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        box.addView(diagText)
        val testBtn = UiKit.ghostButton(this, "🧪 测试 AI 连接（真实调用一次，手动不限流）", p, {
            val precheck = aiConfig.unavailableReason()
            if (precheck.isNotBlank()) {
                toast("AI 不可用：$precheck")
            } else {
                toast("正在测试 AI 连接…")
                aiClient.recognize("明天上午10点在三教301交高等数学作业", enforceQuota = false) { r ->
                    runOnUiThread {
                        val msg = if (r != null) {
                            "✅ AI 连接成功！模型可正常返回（示例识别：${r.title}）"
                        } else {
                            "❌ AI 调用失败：${aiClient.lastError.ifBlank { "未知原因，请检查网络与 Key" }}"
                        }
                        UiKit.softDialog(AlertDialog.Builder(this@MainActivity)
                            .setTitle("AI 连接自检结果")
                            .setMessage(msg)
                            .setPositiveButton("知道了", null)
                            .show())
                        diagText.text = currentAiStatusLine()
                    }
                }
            }
        })
        box.addView(testBtn)

        // v8.12.0：识图独立自检——文字连接成功不代表识图可用，必须单独验证视觉链路
        val visionDiagText = UiKit.text(this, currentVisionStatusLine(), 12f, p.accent2, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        box.addView(visionDiagText)
        box.addView(UiKit.ghostButton(this, "🧪 测试识图连接（内置样图，真实调用一次）", p, {
            testVisionFromUi(visionDiagText)
        }))

        val cbEnable = CheckBox(this).apply {
            text = "启用 AI 兜底复核（默认关闭）"
            isChecked = aiConfig.enabled
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 14f
        }
        box.addView(cbEnable)

        val cbReviewSuspicious = CheckBox(this).apply {
            text = "只复核拿不准的嫌疑通知（推荐开）"
            isChecked = aiConfig.reviewSuspicious
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(14); topMargin = dp(2) }
        }
        box.addView(cbReviewSuspicious)

        box.addView(UiKit.text(this, "服务商", 12f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        // RadioGroup 依赖子控件唯一 id 管理互斥选择，缺少 id 会导致点击切换状态错乱。
        val rbDeepSeek = RadioButton(this).apply {
            id = View.generateViewId()
            text = "DeepSeek"
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 13f
        }
        val rbDoubao = RadioButton(this).apply {
            id = View.generateViewId()
            text = "豆包"
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 13f
        }
        group.addView(rbDeepSeek)
        group.addView(rbDoubao)
        // 先 addView 再 check 设置初始选中，确保 RadioGroup 正确记录 checkedId。
        group.check(
            if (aiConfig.provider == AiConfig.PROVIDER_DOUBAO) rbDoubao.id else rbDeepSeek.id
        )
        box.addView(group)

        val etKey = field("API Key（仅保存在本机）", password = true, prefill = aiConfig.apiKey)
        val etModel = field("模型 ID / 接入点 ID（DeepSeek 可留空）", prefill = aiConfig.model)
        val etVision = field(
            "识图视觉模型（仅豆包需填接入点，留空默认 doubao-1.5-vision-pro；DeepSeek 固定 deepseek-flash 无需填）",
            prefill = aiConfig.visionModel
        )
        box.addView(etKey)
        box.addView(etModel)
        box.addView(etVision)
        box.addView(UiKit.text(
            this,
            "v8.11.1：识图跟随当前服务商（DeepSeek / 豆包都支持识图），复用上面的 Key；" +
                "识图是你手动触发的例外，会把图片发给 AI 服务，不受后台限流。",
            11f, p.textMuted
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        box.addView(UiKit.text(
            this,
            "DeepSeek 留空默认 deepseek-chat；豆包请填火山引擎接入点 ID。关闭兜底时填入的 Key 不会使用。",
            11f, p.textMuted
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        box.addView(UiKit.ghostButton(this, "♻️ 重置 AI 限流/熔断状态", p, {
            aiConfig.resetCallState()
            diagText.text = currentAiStatusLine()
            visionDiagText.text = currentVisionStatusLine()
            toast("已清除当日额度/间隔/熔断状态，可重新测试（识图本来就不受限流）")
        }))

        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("AI 识别设置")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                aiConfig.enabled = cbEnable.isChecked
                aiConfig.reviewSuspicious = cbReviewSuspicious.isChecked
                aiConfig.provider = if (rbDoubao.isChecked)
                    AiConfig.PROVIDER_DOUBAO else AiConfig.PROVIDER_DEEPSEEK
                aiConfig.apiKey = etKey.text.toString().trim()
                aiConfig.model = etModel.text.toString().trim()
                aiConfig.visionModel = etVision.text.toString().trim()
                if (aiConfig.enabled && aiConfig.apiKey.isBlank()) {
                    toast("已开启兜底但未填 Key，将不会生效")
                } else {
                    toast("AI 设置已保存，可点「测试 AI 连接 / 测试识图连接」分别验证")
                }
                diagText.text = currentAiStatusLine()
                visionDiagText.text = currentVisionStatusLine()
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /**
     * v8.2：过期自动清理设置——开关 + 宽限期 + 立即清理一次。
     */
    private fun showExpirySettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(6))
        }
        box.addView(UiKit.text(this, "过期自动清理", 17f, p.textPrimary, bold = true))
        box.addView(UiKit.text(
            this,
            "到期未完成的事项会在打开 App 时自动移入回收站（每天一次），并清除系统日历里的对应事件。已完成的待办不受影响。",
            12f, p.textSecondary
        ).apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) } })

        val sw = CheckBox(this).apply {
            text = "启用过期自动清理"
            isChecked = config.autoCleanExpired
            setTextColor(Color.parseColor(p.textPrimary))
        }
        box.addView(sw.apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) } })

        val graceLabel = UiKit.text(this, ExpiryCleaner.graceLabel(config.expiryGraceHours), 13f, p.textPrimary, bold = true)
        box.addView(graceLabel.apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) } })
        val seek = android.widget.SeekBar(this).apply {
            max = 7
            progress = when {
                config.expiryGraceHours <= 0 -> 0
                config.expiryGraceHours < 24 -> 1
                else -> (config.expiryGraceHours / 24).coerceIn(1, 7)
            }
        }
        val graceHint = UiKit.text(this, "0=过期即清；也可选过期 1 小时 / 1~7 天后", 11f, p.textMuted)
        box.addView(seek); box.addView(graceHint)
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                val hours = when (v) { 0 -> 0; 1 -> 1; else -> v * 24 }
                config.expiryGraceHours = hours
                graceLabel.text = ExpiryCleaner.graceLabel(hours)
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        // v8.11.4：已完成待办清理（独立区块，绝不碰日历/日程）
        box.addView(UiKit.text(this, "已完成待办清理", 16f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        })
        box.addView(UiKit.text(
            this,
            "完成时间超过保留期的待办会在打开 App 时自动移入回收站（每天一次）。系统日历事件与 APP 日程原样保留，不会清除。",
            12f, p.textSecondary
        ).apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) } })

        val doneSw = CheckBox(this).apply {
            text = "启用已完成待办自动清理"
            isChecked = config.autoCleanDoneTodos
            setTextColor(Color.parseColor(p.textPrimary))
        }
        box.addView(doneSw.apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) } })

        val retentionLabel = UiKit.text(this, "完成后保留 ${config.doneTodoRetentionDays} 天", 13f, p.textPrimary, bold = true)
        box.addView(retentionLabel.apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) } })
        val daySeek = android.widget.SeekBar(this).apply {
            max = 30
            progress = config.doneTodoRetentionDays.coerceIn(1, 30)
        }
        box.addView(daySeek)
        box.addView(UiKit.text(this, "保留 1~30 天，默认 3 天；拖到底 30 天", 11f, p.textMuted))
        daySeek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, v: Int, fromUser: Boolean) {
                if (!fromUser) return
                val days = v.coerceIn(1, 30)
                config.doneTodoRetentionDays = days
                retentionLabel.text = "完成后保留 $days 天"
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val nowBtn = UiKit.ghostButton(this, "立即清理一次", p, {
            Thread {
                try {
                    val r = ExpiryCleaner.run(this@MainActivity, db, config, force = true)
                    val dr = DoneTodoCleaner.run(this@MainActivity, db, config, force = true)
                    runOnUiThread {
                        toast("已清理 ${r.total} 条过期事项、${dr.todosCleaned} 条已完成待办（日历与日程保留）")
                        refreshAll()
                    }
                } catch (e: Exception) { runOnUiThread { toast("清理失败") } }
            }.start()
        })
        btnRow.addView(nowBtn.apply { layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) } })
        btnRow.addView(UiKit.ghostButton(this, "回收站", p, { showRecycleBinDialog() }).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        })
        box.addView(btnRow.apply { layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) } })

        UiKit.softDialog(AlertDialog.Builder(this)
            .setView(box)
            .setPositiveButton("完成") { _, _ ->
                config.autoCleanExpired = sw.isChecked
                config.autoCleanDoneTodos = doneSw.isChecked
                refreshAll()
            }
            .create()).show()
    }

    /**
     * v8.2：回收站——列出已软删的待办与日程，支持恢复（恢复日程会尝试重新写回系统日历）。
     */
    private fun showRecycleBinDialog() {
        val deletedTodos = db.queryDeletedTodos()
        val deletedSchedules = db.queryDeletedSchedules()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        box.addView(UiKit.text(this, "回收站 · 待办 ${deletedTodos.size} / 日程 ${deletedSchedules.size}", 16f, p.textPrimary, bold = true))

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(360)
            ).apply { topMargin = dp(10) }
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        if (deletedTodos.isEmpty() && deletedSchedules.isEmpty()) {
            listBox.addView(UiKit.text(this, "回收站是空的", 13f, p.textMuted).apply {
                setPadding(dp(4), dp(20), dp(4), dp(20))
            })
        }
        for (t in deletedTodos) {
            listBox.addView(recycleRow(
                title = t.title,
                sub = "待办 · ${TimeUtil.displayShort(t.dueAt)}",
                fg = TaskType.chipFgHex(t.taskType),
                bg = TaskType.chipBgHex(t.taskType),
                onRestore = {
                    db.restoreTodo(t.id)
                    ReminderScheduler.rescheduleAll(this)
                    toast("已恢复待办：${t.title}")
                    showRecycleBinDialog()
                }
            ))
        }
        for (s in deletedSchedules) {
            listBox.addView(recycleRow(
                title = s.title,
                sub = "日程 · ${TimeUtil.displayShort(s.startAt)}",
                fg = TaskType.chipFgHex(TaskType.GENERAL),
                bg = TaskType.chipBgHex(TaskType.GENERAL),
                onRestore = {
                    db.restoreSchedule(s.id)
                    // 若原来同步过系统日历且时间在将来，尝试写回（无权限则静默跳过）
                    val future = TimeUtil.parse(s.startAt)?.time ?: 0L
                    if (s.calendarSynced && future > System.currentTimeMillis() && config.autoSyncCalendar) {
                        try {
                            CalendarSync.autoInsert(
                                this, s.title, s.startAt, s.description,
                                -1, s.location, -1, true
                            )
                            db.markScheduleSynced(s.id)
                        } catch (e: Exception) { /* 静默降级 */ }
                    }
                    ReminderScheduler.rescheduleAll(this)
                    toast("已恢复日程：${s.title}")
                    showRecycleBinDialog()
                }
            ))
        }
        listScroll.addView(listBox)
        box.addView(listScroll)

        UiKit.softDialog(AlertDialog.Builder(this)
            .setView(box)
            .setPositiveButton("关闭") { _, _ -> refreshAll() }
            .create()).show()
    }

    /** 回收站单行：标题 + 类型/时间 + 恢复按钮 */
    private fun recycleRow(title: String, sub: String, fg: String, bg: String, onRestore: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GlassKit.cardDrawable(this@MainActivity, p, 12)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(UiKit.text(this, title, 12f, p.textPrimary, bold = true, maxLines = 1).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        col.addView(UiKit.text(this, sub, 10f, fg).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        row.addView(col.apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) })
        row.addView(UiKit.tinyButton(this, "恢复", p, "success", onRestore))
        return row
    }

    /**
     * v4.0 个人设置：配置 @提及判断所用的名字，以及是否自动写入系统日历。
     * 视觉沿用 UiKit.softDialog + Theme 卡片风格，与 AI 设置面板保持一致。
     */
    private fun showProfileSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        // 说明卡：把两条规则一次讲清楚，避免用户不知道名字有什么用
        val tipCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.rounded(p.cardSoft, 14, p.divider)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        tipCard.addView(UiKit.text(this, "📌 识别与分流说明", 13f, p.accent, bold = true))
        tipCard.addView(UiKit.text(
            this,
            "• 群里 @ 了别人但没 @ 你时，不生成待办（@所有人 / @全体成员 / @all 会正常保留）。\n" +
                "• 有明确时间的日程自动写入手机系统日历；没时间的待办仍留在 APP 内。\n" +
                "• v4.2：识别到截止日期（作业 / 考试等）后，会再提前 N 天、在你设定的固定时间往系统日历插入一条「提前准备」日程。",
            12f, p.textSecondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        box.addView(tipCard)

        box.addView(UiKit.text(this, "我的名字（用于判断是否 @ 了我）", 13f, p.textPrimary, bold = true))
        val etName = EditText(this).apply {
            setText(config.myName)
            hint = "例如：你本人"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 14f
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        box.addView(etName)

        val cbCalendar = CheckBox(this).apply {
            text = "自动写入系统日历（有时间的日程）"
            isChecked = config.autoSyncCalendar
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        box.addView(cbCalendar)

        box.addView(UiKit.text(
            this,
            "首次开启会弹出系统日历权限请求（WRITE_CALENDAR / READ_CALENDAR），请点「允许」；" +
                "若拒绝，日程仍会保存在 APP 内，可在系统设置中授权后重新打开此开关。",
            11f, p.textMuted
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        // ---------------- v4.2：提前准备日程 ----------------
        box.addView(UiKit.text(this, "⏰ 提前准备日程（识别到截止日期后自动生成）", 13f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })

        val cbPrep = CheckBox(this).apply {
            text = "在系统日历插入提前准备日程"
            isChecked = config.prepReminderEnabled
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        box.addView(cbPrep)

        box.addView(UiKit.text(this, "提前几天（按截止日期往前推）", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        var rbDay2: RadioButton? = null
        var rbDay3: RadioButton? = null
        val rgDays = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        for ((label, days) in listOf("提前 1 天" to 1, "提前 2 天" to 2, "提前 3 天" to 3)) {
            RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                textSize = 13f
                isChecked = config.prepReminderDays == days
                setTextColor(Color.parseColor(p.textPrimary))
                when (days) {
                    2 -> rbDay2 = this
                    3 -> rbDay3 = this
                }
                rgDays.addView(this)
            }
        }
        box.addView(rgDays)

        box.addView(UiKit.text(this, "固定时间点（24 小时制，如 20:00）", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        val etPrepTime = EditText(this).apply {
            setText(config.prepReminderTime)
            hint = "20:00"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 14f
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        box.addView(etPrepTime)

        box.addView(UiKit.text(
            this,
            "例：作业 11 月 25 日 23:59 截止 + 提前 2 天 + 20:00 → 11 月 23 日 20:00 在系统日历提醒你准备。" +
                "若通知来得太晚、算出的时间已过，则自动跳过，不会塞进过期日程。",
            11f, p.textMuted
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("个人设置")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                val name = etName.text.toString().trim()
                config.myName = name.ifEmpty { "你本人" }
                // 提前准备日程依赖系统日历写入：勾了它就把日历同步一并打开，避免"设了却没生效"
                if (cbPrep.isChecked && !cbCalendar.isChecked) cbCalendar.isChecked = true
                config.autoSyncCalendar = cbCalendar.isChecked
                config.prepReminderEnabled = cbPrep.isChecked
                val selectedDay = when {
                    rbDay2?.id == rgDays.checkedRadioButtonId -> 2
                    rbDay3?.id == rgDays.checkedRadioButtonId -> 3
                    else -> 1
                }
                config.prepReminderDays = selectedDay
                val timeRaw = etPrepTime.text.toString().trim()
                val timeValid = Regex("^([01]?\\d|2[0-3]):[0-5]\\d$").matches(timeRaw)
                if (timeValid) config.prepReminderTime = timeRaw
                val msg = if (timeValid) "个人设置已保存"
                else "个人设置已保存（时间点格式不对，已保留 ${config.prepReminderTime}）"
                // 最小打扰：不在开屏 / onResume 主动弹权限，只在用户主动保存开启时申请
                if (cbCalendar.isChecked && !hasCalendarPermission()) {
                    requestCalendarPermission()
                    toast("$msg，请允许日历权限以启用自动写入")
                } else {
                    toast(msg)
                }
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** 是否已同时具备读取 / 写入系统日历权限 */
    private fun hasCalendarPermission(): Boolean =
        checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    /** 申请系统日历权限（仅在个人设置里主动开启自动同步时调用） */
    private fun requestCalendarPermission() {
        requestPermissions(
            arrayOf(Manifest.permission.WRITE_CALENDAR, Manifest.permission.READ_CALENDAR),
            REQ_CALENDAR
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CALENDAR) {
            val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            toast(
                if (granted) "日历权限已授予，有时间的日程将自动写入"
                else "未授予日历权限，日程仅保留在 APP 内"
            )
        } else if (requestCode == REQ_NOTIFICATIONS) {
            // v8.14.2 修复「通知栏没有卡片」：授权后立即补发常驻卡片。
            // 此前 1001 结果完全无人处理，用户点了「允许」也不会重发，卡片永久缺失。
            val granted = grantResults.isNotEmpty() &&
                grantResults.all { it == PackageManager.PERMISSION_GRANTED }
            if (granted) {
                NotificationHelper.ensureChannels(this)
                TodoCardNotifier.refresh(this)
                ReminderScheduler.rescheduleAll(this)
                toast("通知权限已开启，桌面常驻卡片已恢复")
            } else {
                // v8.14.3：被拒绝时给明确出路——直接引导去系统通知设置页，而不是只弹一句 toast
                AlertDialog.Builder(this)
                    .setTitle("需要通知权限")
                    .setMessage("通知栏常驻卡片需要「通知权限」。你刚才没有授予，系统不会再弹窗。\n\n点「去系统设置」打开本 App 的通知开关，回来即可看到卡片。")
                    .setPositiveButton("去系统设置") { _, _ -> openAppNotificationSettings() }
                    .setNegativeButton("暂时不要", null)
                    .show()
            }
            refreshNotificationStatus()
        }
    }

    // ------------------------------------------------------------------
    // 操作
    // ------------------------------------------------------------------
    private fun openDetail(type: String, autoMultiSelect: Boolean = false) {
        startActivity(Intent(this, DetailActivity::class.java).apply {
            putExtra(DetailActivity.EXTRA_TYPE, type)
            putExtra(DetailActivity.EXTRA_AUTO_MULTI_SELECT, autoMultiSelect)
        })
    }

    /** v8.13.0：主页日程模块 / 日程 Tab 统一进入独立日程管理页 */
    private fun openScheduleManager() {
        startActivity(Intent(this, ScheduleManagerActivity::class.java))
    }

    private fun copyText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("今日复盘", text))
        toast("已复制到剪贴板")
    }

    /** 插入模拟通知（含教育类），验证解析与任务标签 */
    private fun insertTestData() {
        val base = Calendar.getInstance(Locale.CHINA)
        val parser = AIParser()
        val samples = listOf(
            AppSource.WECHAT to "明天下午3点开会，记得准备材料",
            // v4.1：社交私信跟学习无关 → 仅记录不生成待办（识别日志里可看到判定）
            AppSource.WECHAT to "麻烦回复一下张三的消息（社交闲聊测试·应不生成待办）",
            AppSource.WECHAT to "在吗？今晚吃啥（社交闲聊测试·应不生成待办）",
            AppSource.QQ to "在？帮我点个外卖呗（社交闲聊测试·应不生成待办）",
            // v4.1：同样是微信私信，但含学习词 → 照常生成待办
            AppSource.WECHAT to "明天上午把数据结构作业交了，别忘了（学习私信测试·应生成待办）",
            AppSource.OTHER to "【广告】限时抢购优惠券，点击领取",
            AppSource.MOOC to "中国大学MOOC：你的《计算机网络》作业将于11月21日23:59截止，请及时提交",
            AppSource.ZHIDAO to "知到：明天上午9点签到，别忘了打卡",
            AppSource.ZHIDAO to "知到：12月5日14:00进行期末考试，请提前复习",
            AppSource.XUEXITONG to "学习通：明天上午10点签到打卡，别迟到",
            AppSource.JIAOWU to "教务系统：12月10日14:00高等数学期末考试，请提前到场",
            // v3.5 新增：校园生活事务通知（含括号补充说明 + 中文时间 + @所有人）
            AppSource.OTHER to "通知：周六20:30（明晚八点半）年级会生活部将组织寝室卫生检查。如有请假离校的同学，务必提前整理好个人位置再离开，做到人走断电。@所有人",
            // v3.6 新增：无时间也应纳入待办（本地免费识别）
            AppSource.OTHER to "记得复习一下高等数学，把真题也过一遍",
            AppSource.OTHER to "把这份资料整理一下，备注写清楚重点",
            AppSource.OTHER to "阅读一下群里发的文档，做好笔记",
            // v3.9 新增：非学生场景噪声——应被识别日志标为「已过滤」，不生成待办
            AppSource.MOOC to "网易云音乐：正在播放 周杰伦 - 晴天（切歌测试，应被过滤）",
            AppSource.OTHER to "高德地图：驾车导航已开启，前方路况拥堵，注意限速（应被过滤）"
        )
        for ((app, content) in samples) {
            val result = parser.parse(content, base, app)
            val nowIso = TimeUtil.iso(Date())
            val nid = db.insertNotification(
                NotificationRecord(
                    sourceApp = app,
                    sender = "测试数据",
                    content = content,
                    receivedAt = nowIso,
                    parseCategory = result.category,
                    isFiltered = result.isFiltered,
                    priority = result.priority,
                    extractedTime = result.extractedTime,
                    // v3.8：测试数据也带上判定理由，便于在识别日志里直接验收
                    parseReason = result.parseReason,
                    taskType = result.taskType
                )
            )
            var todoId = 0L
            val title = result.title.ifEmpty { content.take(40) }
            when (result.category) {
                ParseCategory.C -> {
                    todoId = db.insertTodo(
                        TodoRecord(
                            title = title, priority = result.priority, dueAt = result.extractedTime,
                            source = "notification", sourceNotificationId = nid, createdAt = nowIso,
                            taskType = result.taskType, sourceApp = app
                        )
                    )
                    if (result.extractedTime.isNotBlank()) {
                        db.insertSchedule(
                            ScheduleRecord(
                                title = title, startAt = result.extractedTime,
                                source = "notification", sourceNotificationId = nid,
                                sourceTodoId = todoId, createdAt = nowIso,
                                description = "由测试通知生成：$content"
                            )
                        )
                    }
                }
                ParseCategory.B -> {
                    todoId = db.insertTodo(
                        TodoRecord(
                            title = title, priority = result.priority, dueAt = "",
                            source = "notification", sourceNotificationId = nid, createdAt = nowIso,
                            taskType = result.taskType, sourceApp = app
                        )
                    )
                }
            }
            db.updateNotificationParse(nid, result.category, todoId)
        }
        toast("已插入 17 条测试数据（含社交闲聊过滤验证）")
        refreshAll()
    }

    /** 单条日程删除：二次确认，避免误删；v8.12.0 起系统日历日程一律保留 */

    private fun confirmDeleteSchedule(s: ScheduleRecord) {
        val cascade = s.sourceTodoId > 0L
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("删除日程")
            .setMessage(if (cascade)
                "确定删除日程「${s.title}」？该日程由待办生成，将一并删除对应待办及其关联的其他日程。系统日历里的日程会原样保留。删除后不可恢复。"
            else
                "确定删除日程「${s.title}」？系统日历里的日程会原样保留，删除后不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                CalendarSync.deleteScheduleCascadeTodoKeepCalendar(this, db, s)
                refreshAll()
                toast(if (cascade) "日程及其待办已删除，系统日历日程已保留" else "日程已删除，系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /**
     * v8.5：隐私与安全说明——五节透明化告知，准确反映本项目现状。
     * v8.6：限流文案同步新行为——手动 AI 整理/复核不限次，只有后台自动兜底受限流；
     * 限流数值直接读 config，避免文案与实际行为不一致。
     */
    private fun showPrivacySecurityDialog() {
        val sb = StringBuilder()
        sb.append("【读取范围】\n")
        sb.append("只读取你在「APP 白名单」里手动勾选的应用通知；默认全部关闭。\n")
        sb.append("取消勾选后立即停止采集，不入库、不解析。\n\n")

        sb.append("【发给 AI 的内容】\n")
        sb.append("默认完全不联网、不发任何数据。只有你手动开启 AI 兜底并填入自己的 Key 后，才会调用豆包 / DeepSeek。\n")
        sb.append("发送前自动剔除手机号、证件号、账号、密码、邮箱、验证码等敏感字段。\n")
        sb.append("你手动点的 AI 整理 / 复核 / 批量审核不限次数；只有开启后的后台自动兜底复核受限流：")
        sb.append("每天最多 ${aiConfig.aiDailyLimit} 次、两次至少间隔 ${aiConfig.aiMinIntervalSec} 秒；连续失败会自动熔断。\n")
        sb.append("v8.7 时间变更识别：本地先在待办里严格筛出高相似候选项后，才会请求 AI 二次确认是不是同一件事的改期；未配置 Key 时只按本地高置信规则判定，不会外发通知内容。\n\n")

        sb.append("【数据存放】\n")
        sb.append("待办 / 日程 / 通知记录只保存在本机 SQLite；API Key 用 Android Keystore 加密；禁止明文 HTTP 与云备份；数据库受安卓沙箱保护。\n")
        sb.append("本项目坚持零第三方库离线构建，未做整库加密，请知悉。\n\n")

        sb.append("【数据删除】\n")
        sb.append("通知原始正文默认保留 30 天后自动清除（可在设置调整）；删单条通知会同步清掉对应学习样本；「彻底清空全部数据」会连同学习样本一起删除。\n")
        sb.append("v8.12.0：所有用户删除入口（单条日程/待办、批量清空日程、彻底清空本地数据、过期清理）都**不会删除系统日历事件**，日历作为长期档案保留；只有改期/编辑这类「替换」才会删旧事件再写新事件。\n\n")

        sb.append("【日程权限】\n")
        sb.append("AI 生成的日程默认不会自动写入系统日历，需你在详情页点「加日历」确认；本地规则识别的日程按你原有的日历同步设置执行。\n\n")

        sb.append("本应用无需登录，不收集设备标识、位置等无关信息。\n\n")
        sb.append("当前版本：v8.12.0（versionCode 67）。")

        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("隐私与安全说明")
            .setMessage(sb.toString())
            .setPositiveButton("我知道了", null)
            .show())
    }

    /** v8.5：彻底清空全部数据——连同学习样本与本地模型一起删除，二次确认、不可恢复 */
    private fun confirmClearEverything() {
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("彻底清空全部数据")
            .setMessage("将删除本机全部通知、待办、日程与复盘记录，并连同全部学习样本与本地模型一起删除，恢复为全新状态。系统日历日程会原样保留。此操作不可恢复，确定继续？")
            .setPositiveButton("确定清空") { _, _ ->
                // v8.13.0：常驻通知划不掉，数据全清前先清掉本 APP 的全部通知
                NotificationHelper.cancelAllAppNotifications(this)
                db.clearEverythingIncludingLearning()
                // v8.14.13：隐私加固——连同 AI Key（加密）、精简标题缓存一起抹掉，真正恢复全新状态
                aiConfig.clearAllSecrets()
                ShortTitleCache.clearAll(this)
                LeadDaysConfig.clearAll(this) // v8.14.15：连每条事项的提前提醒配置一起抹掉
                refreshAll()
                toast("已彻底清空本机数据（含 AI Key 与学习样本），系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    private fun confirmClear() {
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("清空本地数据")
            .setMessage("将删除本机的全部通知、待办、日程与复盘记录，系统日历日程会原样保留，不可恢复。确定继续？")
            .setPositiveButton("确定清空") { _, _ ->
                // v8.12.0：日历是长期档案——清空本地业务数据时绝不删系统日历事件
                // v8.13.0：数据没了常驻通知也必须消失（只清本 APP 通知）
                NotificationHelper.cancelAllAppNotifications(this)
                db.clearAllBusinessData()
                refreshAll()
                toast("本地数据已清空，系统日历日程已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    private fun openListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            toast("无法打开设置：${Privacy.mask(e.message)}")
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            }
        }
        // v8.14.2：不再对 Android 12- 弹「无需单独通知权限」toast（打扰且无意义）
    }

    // ==================================================================
    // v8.11：AI 识图（选图 → 隐私确认 → 预览确认 → 加日程）
    // ==================================================================

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK_IMAGE || resultCode != Activity.RESULT_OK) return
        val uri = data?.data
        if (uri == null) {
            toast("未选择图片")
            return
        }
        pendingImageUri = uri
        val bitmap = try {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        }
        if (bitmap == null) {
            toast("读取图片失败，请换一张试试")
            return
        }
        toast("正在识别图片…")
        // v8.14.12：识图改为多事项链路——一张图拆成多条，逐条分类/确认/建库。
        // 手动 AI 路径仍不受后台限流；错误弹窗保持原样。
        aiClient.recognizeImageMulti(bitmap) { items, error ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    !items.isNullOrEmpty() -> {
                        if (items.size == 1) showImagePreviewDialog(items.first())   // 单条兼容路径
                        else showVisionConfirmQueue(items)                            // 多条连续弹窗
                    }
                    error.isNotBlank() -> {
                        UiKit.softDialog(AlertDialog.Builder(this)
                            .setTitle("识图失败 · 精确原因")
                            .setMessage(
                                "❌ $error\n\n当前识图链路：${aiConfig.visionSummary()}\n" +
                                    "（诊断信息绝不会包含你的 Key 或图片原文。）"
                            )
                            .setPositiveButton("去 AI 设置") { _, _ -> showAiSettingsDialog() }
                            .setNeutralButton("测试识图连接") { _, _ -> testVisionFromUi() }
                            .setNegativeButton("知道了", null)
                            .show())
                    }
                    else -> toast("✅ 识图成功：这张图片里没有识别到待办，未生成任何数据")
                }
            }
        }
    }

    /** 首次点击弹隐私确认；同意后调系统相册（不拍照，不需要相机权限） */
    private fun openImageRecognition() {
        fun launchPicker() {
            // v8.12.0 修正：识图唯一准入 = Key 可用 + 端点非空；不要求 AI 兜底主开关
            val why = aiConfig.imageKeyReadyReason()
            if (why.isNotBlank()) {
                UiKit.softDialog(AlertDialog.Builder(this)
                    .setTitle("识图暂不可用")
                    .setMessage(
                        "识图需要先到「我的 → AI 识别设置」填入 ${aiConfig.providerLabel()} Key。\n" +
                            "$why\n\n识图只需填 Key，无需开启 AI 兜底主开关，也不受后台额度限制；不填 Key 时本 APP 完全本地、免费、不联网。"
                    )
                    .setPositiveButton("去 AI 设置") { _, _ -> showAiSettingsDialog() }
                    .setNegativeButton("知道了", null)
                    .show())
                return
            }
            val pickIntent = Intent(Intent.ACTION_PICK).apply { type = "image/*" }
            val target = if (pickIntent.resolveActivity(packageManager) != null) pickIntent else
                Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
            try {
                startActivityForResult(target, REQ_PICK_IMAGE)
            } catch (e: Exception) {
                toast("未找到可用的相册应用")
            }
        }
        if (aiConfig.imagePrivacyAccepted) {
            launchPicker()
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("📷 AI 识图 · 隐私确认")
            .setMessage(
                "识别图片时会把你选中的图片发送给 AI 服务（${aiConfig.providerLabel()} 视觉模型）进行识别，" +
                    "不会用于其他用途。\n这是本应用唯一需要联网上传用户内容的路径，首次使用需要你明确同意。"
            )
            .setPositiveButton("同意并选图") { _, _ ->
                aiConfig.imagePrivacyAccepted = true
                launchPicker()
            }
            .setNegativeButton("不同意", null)
            .create()
        UiKit.softDialog(dialog).show()
    }

    /**
     * v8.14.12：识图单项确认弹窗（可编辑标题/分类/开始时间/截止时间）。
     * @param onDone 确认(true)/跳过(false) 后回调，队列用它在写库后弹下一项；单条路径默认收尾刷新。
     * 保留 showImagePreviewDialog(ai) 单参数调用与「确认加入」「取消」字面串（历史脚本依赖）。
     */
    private fun showImagePreviewDialog(
        ai: AiVisionItem,
        index: Int = 0,
        total: Int = 1,
        onDone: (Boolean) -> Unit = { ReminderScheduler.rescheduleAll(this); refreshAll() }
    ): AlertDialog {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        fun field(hint: String, size: Float): EditText = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = size
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val etTitle = field("标题", 15f).apply { setText(ai.title) }

        // 分类下拉：考试 / 作业 / 互评 / 其他
        val catLabels = arrayOf("考试", "作业", "互评", "其他")
        val catValues = arrayOf(TaskType.EXAM, TaskType.HOMEWORK, TaskType.PEER_REVIEW, TaskType.GENERAL)
        var currentCategory = if (ai.category in catValues) ai.category else TaskType.GENERAL
        val spCategory = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, catLabels
            )
            setSelection(catValues.indexOf(currentCategory).coerceAtLeast(0))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
            ).apply { topMargin = dp(8) }
        }
        spCategory.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                currentCategory = catValues[position]
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val etLocation = field("📍 地点（可不填）", 14f).apply {
            setText(ai.location)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val etDesc = field("📝 说明（可不填）", 14f).apply {
            setText(ai.description)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        // 双时间字段：开始时间 + 截止时间（各自可点击设置、各自可勾选无时间）
        var pickedStart: String = ai.startAt
        var pickedDeadline: String = ai.deadline
        var hasStart = ai.startAt.isNotBlank()
        var hasDeadline = ai.deadline.isNotBlank()

        fun timeButton(
            initial: String,
            onPicked: (String) -> Unit,
            onClear: (Boolean) -> Unit
        ): Pair<TextView, CheckBox> {
            var value = initial
            lateinit var cb: CheckBox
            var btnRef: TextView? = null
            val btn = UiKit.ghostButton(this, "", p, {
                val c = (if (value.isNotBlank()) TimeUtil.parse(value)?.let { d ->
                    Calendar.getInstance().apply { time = d }
                } else null) ?: Calendar.getInstance()
                DatePickerDialog(
                    this,
                    { _, year, month, day ->
                        TimePickerDialog(
                            this,
                            { _, hour, minute ->
                                val st = Calendar.getInstance().apply { set(year, month, day, hour, minute, 0) }
                                value = TimeUtil.iso(st)
                                cb.isChecked = false
                                onPicked(value)
                                btnRef?.text = "🕒 ${TimeUtil.display(value)}"
                            },
                            c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true
                        ).show()
                    },
                    c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)
                ).show()
            }).apply {
                text = if (value.isNotBlank()) "🕒 ${TimeUtil.display(value)}" else "🕒 无具体时间（点击设置）"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
                ).apply { topMargin = dp(8) }
            }
            btnRef = btn
            cb = CheckBox(this).apply {
                text = "无具体时间"
                setTextColor(Color.parseColor(p.textSecondary))
                textSize = 12f
                isChecked = value.isBlank()
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
                setOnCheckedChangeListener { _, checked -> onClear(checked) }
            }
            return btn to cb
        }

        val (btnStart, cbStartNoTime) = timeButton(
            pickedStart,
            { pickedStart = it; hasStart = true },
            { hasStart = !it }
        )
        val (btnDeadline, cbDeadlineNoTime) = timeButton(
            pickedDeadline,
            { pickedDeadline = it; hasDeadline = true },
            { hasDeadline = !it }
        )

        val hintText = if (total > 1)
            "识别到第 $index/$total 项。分类/时间由 AI 判断，可直接修改；点「确认加入」写入并继续下一项。"
        else
            "AI 识别结果可以直接修改；点「确认加入」才会生成待办与日程，点取消什么都不做。"

        box.addView(UiKit.text(this, hintText, 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        box.addView(etTitle)
        box.addView(UiKit.text(this, "分类（AI 判断，可改）", 12f, p.textSecondary))
        box.addView(spCategory)
        box.addView(UiKit.text(this, "开始时间（如考试开考）", 12f, p.textSecondary))
        box.addView(btnStart)
        box.addView(cbStartNoTime)
        box.addView(UiKit.text(this, "截止时间（如作业 deadline）", 12f, p.textSecondary))
        box.addView(btnDeadline)
        box.addView(cbDeadlineNoTime)
        box.addView(etLocation)
        box.addView(etDesc)

        val dialogBuilder = AlertDialog.Builder(this)
            .setTitle(if (total > 1) "📷 AI 识图 · 第 $index/$total 项" else "📷 AI 识图 · 预览确认")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("确认加入") { _, _ ->
                val title = etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast("请输入标题")
                    // 校验失败不推进队列（回调由调用方在 onDone 里推进，这里直接返回不调 onDone）
                    return@setPositiveButton
                }
                val startIso = if (hasStart) pickedStart else ""
                val deadlineIso = if (hasDeadline) pickedDeadline else ""
                // 统一时间语义：考试取开始时间，其余取截止时间
                val primary = when (currentCategory) {
                    TaskType.EXAM -> startIso.ifBlank { deadlineIso }
                    else -> deadlineIso.ifBlank { startIso }
                }
                val loc = etLocation.text.toString().trim()
                val desc = etDesc.text.toString().trim()
                val nowIso = TimeUtil.iso(Date())
                val note = if (currentCategory == TaskType.PEER_REVIEW) "AI识图生成·互评" else "AI识图生成"
                // v8.14.14：AI 识图判定的事件同样沉淀进两个本地库——
                // 相似度库记住类别/时间/优先级（source=ai 双倍权重），NB 库记住二分类正样本。
                // 与 AI 复核路径口径一致（listener 621 行 / DetailActivity 1061 行），下次同类事件本地直接判定、跳过 AI。
                try {
                    db.addLearnedTodo(title, title, currentCategory, ai.priority, primary, source = "ai")
                    db.addNbSample(title, label = true)
                } catch (_: Exception) {
                    // 学习库落库失败不影响待办/日程主流程，下次识别仍可重新学习
                }
                val todoId = db.insertTodo(
                    TodoRecord(
                        title = title,
                        priority = ai.priority,
                        dueAt = primary,
                        source = "ai_image",
                        createdAt = nowIso,
                        taskType = currentCategory,
                        note = note
                    )
                )
                if (primary.isNotBlank()) {
                    db.insertSchedule(
                        ScheduleRecord(
                            title = title,
                            startAt = primary,
                            endAt = "",
                            location = loc,
                            source = "ai_image",
                            sourceTodoId = todoId,
                            createdAt = nowIso,
                            description = desc
                        )
                    )
                    // 外部系统（日历）写入统一走 CalendarSync.calendarBody() 清洗网关
                    if (config.autoSyncCalendar && hasCalendarPermission()) {
                        try {
                            CalendarSync.deleteByTitle(this, "【提前准备】$title")
                            CalendarSync.autoInsert(
                                this, title, primary,
                                CalendarSync.calendarBody(title, primary, loc, desc),
                                location = loc, replaceExisting = true
                            )
                        } catch (e: Exception) { /* 日历失败不影响本地入库 */ }
                    }
                }
                // v8.14.17：AI 识图发现作业含互评环节 → 自动生成互评待办，时间放在作业截止之后（截止+1天 23:59）
                if (currentCategory == TaskType.HOMEWORK && ai.hasPeerReview && primary.isNotBlank()) {
                    try {
                        val base = TimeUtil.parse(primary)
                        if (base != null) {
                            val peerCal = Calendar.getInstance().apply {
                                time = base
                                add(Calendar.DAY_OF_MONTH, 1)
                                set(Calendar.HOUR_OF_DAY, 23)
                                set(Calendar.MINUTE, 59)
                                set(Calendar.SECOND, 0)
                            }
                            val peerIso = TimeUtil.iso(peerCal.time)
                            val peerTitle = "${title}·互评"
                            val peerId = db.insertTodo(
                                TodoRecord(
                                    title = peerTitle,
                                    priority = ai.priority,
                                    dueAt = peerIso,
                                    source = "ai_image",
                                    createdAt = nowIso,
                                    taskType = TaskType.PEER_REVIEW,
                                    note = "由「$title」的互评环节自动生成（作业截止后）"
                                )
                            )
                            db.insertSchedule(
                                ScheduleRecord(
                                    title = peerTitle,
                                    startAt = peerIso,
                                    endAt = "",
                                    location = loc,
                                    source = "ai_image",
                                    sourceTodoId = peerId,
                                    createdAt = nowIso,
                                    description = "由「$title」的互评环节自动生成"
                                )
                            )
                            db.addLearnedTodo(
                                peerTitle, peerTitle, TaskType.PEER_REVIEW, ai.priority, peerIso,
                                source = "ai"
                            )
                            db.addNbSample(peerTitle, label = true)
                            toast("已自动生成互评待办：${TimeUtil.displayShort(peerIso)}")
                        }
                    } catch (_: Exception) {
                        // 互评派生失败不影响主作业待办落库
                    }
                }
                onDone(true)
            }
        if (total > 1) {
            dialogBuilder.setNegativeButton("跳过本项") { _, _ -> onDone(false) }
            dialogBuilder.setNeutralButton("全部取消") { _, _ ->
                visionQueue.clear()
                refreshAll()
                toast("已取消剩余识别项")
            }
        } else {
            dialogBuilder.setNegativeButton("取消", null)
        }
        val dialog = UiKit.softDialog(dialogBuilder.create())
        dialog.setOnCancelListener { visionDialog = null }
        dialog.show()
        return dialog
    }

    /** v8.14.12：多事项确认队列——递归逐个弹窗，确认/跳过后写库并弹下一项 */
    private fun showVisionConfirmQueue(items: List<AiVisionItem>) {
        visionQueue.clear()
        visionQueue.addAll(items)
        visionTotal = items.size
        visionWritten = 0
        showNextVisionItem()
    }

    private fun showNextVisionItem() {
        if (isFinishing || isDestroyed) return
        if (visionQueue.isEmpty()) {
            visionDialog = null
            ReminderScheduler.rescheduleAll(this)
            DayLeadReminder.scan(this, db)
            refreshAll()
            toast("已加入 $visionWritten / $visionTotal 项待办")
            return
        }
        val item = visionQueue.first()      // peek：确认/跳过后才 removeFirst
        val index = visionTotal - visionQueue.size + 1
        visionDialog = showImagePreviewDialog(item, index, visionTotal) { committed ->
            if (committed) visionWritten++
            visionQueue.removeFirst()
            showNextVisionItem()
        }
    }

    // ==================================================================
    // v8.11：日程完成键 + 日程 ✨AI 编辑（手动 AI 不限流）
    // ==================================================================

    /** 首页 / 日程页共用的日程完成切换；已完成的日程不再提醒 */
    private fun toggleScheduleDone(s: ScheduleRecord) =
        ScheduleActions.toggleDone(this, db, s, { msg -> toast(msg) }) { refreshAll() }

    /** 日程条目上的 ✨AI 编辑：AI 整理结果回填到可编辑表单，用户确认后才保存 */
    private fun aiEditSchedule(s: ScheduleRecord, onDone: () -> Unit) =
        ScheduleActions.aiEdit(
            this, db, config, aiConfig, aiClient, p, s,
            { hasCalendarPermission() }, { msg -> toast(msg) }, onDone
        )

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val TYPE_TODO = "todo"
        const val TYPE_SCHEDULE = "schedule"
        const val TYPE_NOTIFY = "notify"
        /** v8.14.0：通知卡片「＋新建任务」点进来时直接打开新增待办弹窗 */
        const val EXTRA_OPEN_ADD_TODO = "open_add_todo"
        /** v8.14.20：「今天该干的事」窗口「＋手动添加日程」点进来时直接打开新增日程弹窗 */
        const val EXTRA_OPEN_ADD_SCHEDULE = "open_add_schedule"
        // v4.0：系统日历权限申请码
        private const val REQ_CALENDAR = 1002
        // v8.11：相册选图（AI 识图）
        private const val REQ_PICK_IMAGE = 1003
        // v8.14.2：通知权限申请码（旧版硬编码 1001 且回调无人处理，卡片因此永久缺失）
        private const val REQ_NOTIFICATIONS = 1001
    }
}
