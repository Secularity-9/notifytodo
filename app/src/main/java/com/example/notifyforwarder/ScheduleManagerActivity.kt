package com.example.notifyforwarder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Calendar
import java.util.Date

/**
 * v8.13.0：独立日程管理页。
 *
 * 用户诉求：「加一个可以将日程进行更改的一个页面，在更改日程进行编辑」。
 * 这里把所有日程集中到一页：改时间 / 地点 / 说明、完成与撤销、加日历、删除。
 *
 * 复用既有能力，不重写业务链：
 * - 编辑：[ScheduleEditor.openWithAi]（保存时按既有「更新/替换」语义删旧日历事件再覆盖写入）；
 * - 完成/撤销：[ScheduleActions.toggleDone]；
 * - 用户主动删除：[CalendarSync.deleteScheduleFullyKeepCalendar]——系统日历事件永远保留。
 */
class ScheduleManagerActivity : Activity() {

    private lateinit var db: AppDatabase
    private lateinit var config: LocalConfig
    private lateinit var aiConfig: AiConfig
    private lateinit var aiClient: AiClient
    private lateinit var p: Theme.Palette
    private lateinit var listContainer: LinearLayout
    private var addDialog: AlertDialog? = null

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

        // 顶部：返回 + 标题 + 口径说明（说明直接写在页面上，避免用户误以为删除会删日历）
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(6))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(UiKit.ghostButton(this, "‹ 返回", p, { finish() }))
        titleRow.addView(UiKit.text(this, "📅 日程管理", 19f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = dp(6) }
        })
        header.addView(titleRow)
        header.addView(UiKit.text(
            this,
            "在这里改时间 / 地点 / 说明，保存后同步系统日历；删除日程会保留系统日历里的事件。",
            12f, p.textSecondary
        ).apply {
            background = GlassKit.pillDrawable(this@ScheduleManagerActivity, p)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        root.addView(header)

        val addBtn = UiKit.primaryButton(this, "＋ 手动添加日程", p, { showAddScheduleDialog() }, 46)
        addBtn.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { leftMargin = dp(16); rightMargin = dp(16); bottomMargin = dp(10) }
        root.addView(addBtn)

        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            UiKit.softList(this)
            setPadding(dp(16), dp(2), dp(16), dp(16))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.bg))
            addView(listContainer)
        }
        // v8.14.22：竖向 LinearLayout 里 weight 只作用于高度，width=0 会让整张卡 0 像素宽 → 内容不可见
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
        refresh()
        JellyAnim.pageInActivity(this)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hasCalendarPermission(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------
    // 列表
    // ------------------------------------------------------------------

    /** 刷新全部日程：未完成的按开始时间升序，无时间的与已完成的排后面 */
    private fun refresh() {
        if (!::listContainer.isInitialized) return
        val transition = listContainer.layoutTransition
        listContainer.layoutTransition = null
        listContainer.removeAllViews()

        val sorted = db.querySchedules(limit = 5000).sortedWith(
            compareBy(
                { s: ScheduleRecord -> if (s.status == ScheduleStatus.DONE) 1 else 0 },
                { s: ScheduleRecord -> if (s.startAt.isBlank()) 1 else 0 },
                { s: ScheduleRecord -> s.startAt }
            )
        )
        if (sorted.isEmpty()) {
            listContainer.addView(UiKit.text(
                this,
                "还没有日程。可以点上方「＋ 手动添加日程」，带时间的通知也会自动生成日程。",
                13f, p.textSecondary
            ).apply {
                setPadding(dp(14), dp(20), dp(14), dp(20))
            })
        } else {
            for (s in sorted) listContainer.addView(scheduleCard(s))
        }
        listContainer.layoutTransition = transition
        UiKit.staggerIn(listContainer)
    }

    /** 单条日程卡片：点卡片进入编辑，按钮分别完成 / 编辑 / 加日历 / 删除 */
    private fun scheduleCard(s: ScheduleRecord): LinearLayout {
        val card = UiKit.card(this, p, radius = 18, pad = 14)
        val timeLine = if (s.startAt.isBlank())
            "🕒 无具体时间"
        else
            "🕒 ${TimeUtil.display(s.startAt)}"

        card.addView(UiKit.text(this, timeLine, 13f, p.textSecondary, bold = true))
        card.addView(UiKit.text(this, s.title.ifBlank { "未命名日程" }, 16f, p.textPrimary, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        if (s.location.isNotBlank()) {
            card.addView(UiKit.text(this, "📍 ${s.location}", 12f, p.textSecondary).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
        }
        card.addView(UiKit.text(
            this,
            if (s.status == ScheduleStatus.DONE) "✅ 已完成" else "○ 待处理",
            11f,
            if (s.status == ScheduleStatus.DONE) p.success else p.textMuted
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        actions.addView(UiKit.tinyButton(
            this,
            if (s.status == ScheduleStatus.DONE) "↩️ 撤销" else "✅ 完成",
            p, "success", { ScheduleActions.toggleDone(this, db, s, ::toast, ::refresh) }
        ))
        actions.addView(UiKit.tinyButton(this, "✏️编辑", p, "soft", { editSchedule(s) }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        card.addView(actions)

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        foot.addView(UiKit.tinyButton(this,
            if (s.calendarSynced) "已加日历" else "加日历", p, "accent", {
                if (s.startAt.isBlank()) {
                    toast("该日程没有具体时间，无法写入系统日历")
                } else {
                    CalendarSync.openInsert(this, s.title, s.startAt, s.endAt, s.description, s.location)
                    db.markScheduleSynced(s.id)
                    refresh()
                    toast("请在系统日历中确认保存")
                }
            }))
        foot.addView(UiKit.tinyButton(this, "删除", p, "danger", {
            confirmDelete(s)
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        })
        card.addView(foot)

        card.setOnClickListener { editSchedule(s) }
        return card
    }

    /** 编辑仍走统一入口：保存时删旧日历事件再覆盖写入，避免新旧重复 */
    private fun editSchedule(s: ScheduleRecord) {
        ScheduleEditor.openWithAi(
            this, db, config, aiConfig, aiClient, p, s,
            { CalendarSync.canWrite(this) }, { refresh() }, { msg -> toast(msg) }
        )
    }

    /** 用户主动删除：只清 APP 内日程，系统日历事件原样保留 */
    private fun confirmDelete(s: ScheduleRecord) {
        // 由待办派生的日程按详情页同口径级联删来源待办；普通日程只删自身。
        // 两条路径都不触碰系统日历，并会清掉对应常驻通知。
        val cascade = s.sourceTodoId > 0L
        UiKit.softDialog(AlertDialog.Builder(this)
            .setTitle("删除日程")
            .setMessage(if (cascade)
                "确定删除「${s.title}」？该日程由待办生成，将一并删除对应待办及其关联的其他日程。系统日历里的事件会原样保留，删除后不可恢复。"
            else
                "确定删除「${s.title}」？APP 内日程将被移除，系统日历里的事件会原样保留，删除后不可恢复。")
            .setPositiveButton("删除") { _, _ ->
                if (cascade) {
                    CalendarSync.deleteScheduleCascadeTodoKeepCalendar(this, db, s)
                } else {
                    CalendarSync.deleteScheduleFullyKeepCalendar(this, db, s)
                }
                refresh()
                toast("日程已删除，系统日历事件已保留")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    // ------------------------------------------------------------------
    // 手动添加日程（等价复用主页 showAddScheduleDialog 的字段与写入逻辑）
    // ------------------------------------------------------------------

    private fun showAddScheduleDialog() {
        addDialog?.dismiss()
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
                            val startCal = Calendar.getInstance().apply {
                                set(year, month, day, hour, minute, 0)
                            }
                            val endCal = Calendar.getInstance().apply {
                                set(year, month, day, hour, minute, 0)
                                add(Calendar.HOUR_OF_DAY, 1)
                            }
                            pickedStart = TimeUtil.iso(startCal)
                            pickedEnd = TimeUtil.iso(endCal)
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

        // 手动 AI 路径：只回填表单，用户点保存才入库，不受后台限流
        var aiButton: TextView? = null
        aiButton = UiKit.ghostButton(this, "✨ AI 整理回填（标题/时间/地点/说明）", p, {
            val raw = AiFormInput.join(
                etTitle.text.toString(), etLocation.text.toString(), etDesc.text.toString()
            )
            when {
                raw.isBlank() -> toast("先写点内容，再让 AI 整理")
                aiConfig.apiKey.isBlank() -> toast("请到「我的 → AI 识别设置」填入 Key")
                else -> {
                    aiButton?.isEnabled = false
                    aiButton?.text = "整理中…"
                    aiClient.organizeSchedule(raw) { ai ->
                        runOnUiThread {
                            if (addDialog?.isShowing != true) return@runOnUiThread
                            aiButton?.isEnabled = true
                            aiButton?.text = "✨ AI 整理回填（标题/时间/地点/说明）"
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
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
            ).apply { topMargin = dp(8) }
        }
        box.addView(aiButton)

        addDialog = UiKit.softDialog(AlertDialog.Builder(this)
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
                        CalendarSync.openInsert(this, title, startIso, endIso, calDesc, location)
                    }
                }
                ReminderScheduler.rescheduleAll(this)
                refresh()
                toast(
                    when {
                        synced -> "日程已保存，并已写入系统日历"
                        cbSyncCal.isChecked && hasTime -> "日程已保存，请在系统日历中确认"
                        else -> "日程已保存到 APP"
                    }
                )
            }
            .setNegativeButton("取消", null)
            .show())
    }
}
