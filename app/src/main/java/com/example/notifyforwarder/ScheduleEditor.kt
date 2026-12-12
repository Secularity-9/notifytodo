package com.example.notifyforwarder

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Color
import android.text.InputType
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import java.util.Calendar
import java.util.Date

/**
 * v6.2：日程编辑弹窗（主页 / 详情页共用）。
 * 预填一条已有日程的标题/时间/地点/描述，保存后：
 * 1) 更新本地日程；
 * 2) 按勾选情况同步系统日历——先删旧事件（含历史【提前准备】），再覆盖写入整理后事件；
 *    取消勾选或清空时间时，删掉旧的日历事件，避免 APP 改了日历还留旧的。
 *
 * 只维护一份编辑 UI，避免主页与详情页两套渲染重复实现。
 *
 * v7.5：在保留原 [open] 签名（项目既有教训：尾随 lambda 参数不能插参）的前提下，
 * 新增 [openWithAi]——内嵌「✨AI整理回填」按钮；所有改调 openWithAi 的入口自动获得 AI 能力。
 * AI 结果只回填表单、用户点保存才生效，且忽略 isSchedule（日程仍是日程）。
 */
object ScheduleEditor {

    /** v8.14.15：提前 N 天每天提醒选项（0=跟随默认，-1=关闭，1..7=自定义天数） */
    private val LEAD_DAY_LABELS = arrayOf(
        "跟随类型默认", "关闭提醒", "提前1天", "提前2天", "提前3天", "提前5天", "提前7天"
    )
    private val LEAD_DAY_VALUES = intArrayOf(
        LeadDaysConfig.UNSET, LeadDaysConfig.OFF, 1, 2, 3, 5, 7
    )

    /** v6.2 原签名：原样保留，供尚未迁移的调用点兼容 */
    fun open(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        p: Theme.Palette,
        s: ScheduleRecord,
        canWriteCalendar: () -> Boolean,
        onSaved: () -> Unit,
        toast: (String) -> Unit
    ) {
        openImpl(activity, db, config, null, null, p, s, canWriteCalendar, onSaved, toast)
    }

    /** v7.5：带 AI 回填能力；主页日程卡与日程 Tab、详情页日程卡改用此签名 */
    fun openWithAi(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        aiConfig: AiConfig,
        aiClient: AiClient,
        p: Theme.Palette,
        s: ScheduleRecord,
        canWriteCalendar: () -> Boolean,
        onSaved: () -> Unit,
        toast: (String) -> Unit
    ) {
        openImpl(activity, db, config, aiConfig, aiClient, p, s, canWriteCalendar, onSaved, toast)
    }

    /** 表单引用集合：显式传给私有辅助函数，避免 object 持有跨弹窗共享状态 */
    private class Form(
        val etTitle: EditText,
        val etLocation: EditText,
        val etDesc: EditText,
        val cbNoTime: CheckBox,
        val spLeadDays: Spinner,
        val setPickedTime: (String) -> Unit
    )

    private fun openImpl(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        aiConfig: AiConfig?,
        aiClient: AiClient?,
        p: Theme.Palette,
        s: ScheduleRecord,
        canWriteCalendar: () -> Boolean,
        onSaved: () -> Unit,
        toast: (String) -> Unit
    ) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(12), activity.dp(20), activity.dp(4))
        }

        fun field(hint: String, size: Float): EditText = EditText(activity).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = size
            setTextColor(Color.parseColor(p.textPrimary))
            setHintTextColor(Color.parseColor(p.textMuted))
            background = Theme.rounded(p.cardSoft, 10, p.divider)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val etTitle = field("日程标题", 15f).apply { setText(s.title) }

        var hasTime = s.startAt.isNotBlank()
        var pickedStart: String = s.startAt
        var pickedEnd: String = s.endAt
        var timeButton: TextView? = null
        lateinit var cbNoTime: CheckBox

        fun refreshTimeButton() {
            timeButton?.text = if (hasTime && pickedStart.isNotBlank())
                "🕒 ${TimeUtil.display(pickedStart)}" else "🕒 无具体时间（点击设置）"
        }

        /** 供 AI 回填统一设置开始时间（默认时长 1 小时） */
        fun setPickedTime(startIso: String) {
            pickedStart = startIso
            val millis = TimeUtil.parse(startIso)?.time ?: System.currentTimeMillis()
            pickedEnd = TimeUtil.iso(Date(millis + 60L * 60L * 1000L))
            hasTime = true
            cbNoTime.isChecked = false
            refreshTimeButton()
        }

        val btnTime = UiKit.ghostButton(activity, "", p, {
            val c = (if (pickedStart.isNotBlank()) TimeUtil.parse(pickedStart)?.let { d ->
                Calendar.getInstance().apply { time = d }
            } else null) ?: Calendar.getInstance()
            DatePickerDialog(
                activity,
                { _, year, month, day ->
                    TimePickerDialog(
                        activity,
                        { _, hour, minute ->
                            val st = Calendar.getInstance().apply { set(year, month, day, hour, minute, 0) }
                            val en = Calendar.getInstance().apply {
                                set(year, month, day, hour, minute, 0)
                                add(Calendar.HOUR_OF_DAY, 1)
                            }
                            pickedStart = TimeUtil.iso(st)
                            pickedEnd = TimeUtil.iso(en)
                            hasTime = true
                            cbNoTime.isChecked = false
                            refreshTimeButton()
                        },
                        c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true
                    ).show()
                },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)
            ).show()
        }).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(44)
            ).apply { topMargin = activity.dp(8) }
        }
        timeButton = btnTime
        refreshTimeButton()

        cbNoTime = CheckBox(activity).apply {
            text = "无具体时间（仅存在 APP 内，不写系统日历）"
            setTextColor(Color.parseColor(p.textSecondary))
            textSize = 12f
            isChecked = !hasTime
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(2) }
            setOnCheckedChangeListener { _, checked ->
                hasTime = !checked
                refreshTimeButton()
            }
        }

        val etLocation = field("📍 地点（可不填）", 14f).apply {
            setText(s.location)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        }

        val etDesc = field("📝 说明（可不填）", 14f).apply {
            setText(s.description)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        }

        val cbSyncCal = CheckBox(activity).apply {
            text = "同步到手机系统日历（时间 + 地点）"
            setTextColor(Color.parseColor(p.textPrimary))
            textSize = 13f
            isChecked = s.calendarSynced || config.autoSyncCalendar
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(10) }
        }

        // v8.14.15：提前 N 天每天提醒（从提前第 N 天起每天通知栏提醒，最后一天显示「最后期限/截止」）
        val savedLead = LeadDaysConfig.getScheduleLeadDays(activity, s.id)
        val spLeadDays = Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(
                activity, android.R.layout.simple_spinner_item, LEAD_DAY_LABELS
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val picked = LEAD_DAY_VALUES.indexOf(savedLead)
            setSelection(if (picked >= 0) picked else 0)
        }
        val leadRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        leadRow.addView(UiKit.text(activity, "提前提醒", 12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        })
        leadRow.addView(spLeadDays.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { leftMargin = activity.dp(8) }
        })

        box.addView(UiKit.text(activity,
            "修改后保存，日程会同步更新；系统日历里的旧事件会被新内容覆盖。",
            12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(8) }
        })
        box.addView(etTitle)
        box.addView(btnTime)
        box.addView(cbNoTime)
        box.addView(etLocation)
        box.addView(etDesc)
        box.addView(cbSyncCal)
        box.addView(leadRow.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        })

        var dialog: AlertDialog? = null
        if (aiConfig != null && aiClient != null) {
            val form = Form(etTitle, etLocation, etDesc, cbNoTime, spLeadDays, { start -> setPickedTime(start) })
            var aiButton: TextView? = null
            aiButton = UiKit.ghostButton(activity, "✨AI整理回填", p, {
                val raw = buildAiInput(etTitle, etLocation, etDesc)
                when {
                    raw.isBlank() -> toast("先写点内容，再让 AI 整理")
                    !aiConfig.isReady() ->
                        toast("AI 未开启：请到「我的 → AI 识别设置」开启并填入 Key")
                    else -> {
                        aiButton?.isEnabled = false
                        aiButton?.text = "整理中…"
                        aiClient.organizeSchedule(raw) { ai ->
                            activity.runOnUiThread {
                                if (dialog?.isShowing != true) return@runOnUiThread
                                aiButton?.isEnabled = true
                                aiButton?.text = "✨AI整理回填"
                                if (ai == null || !ai.hasTodo || ai.title.isBlank()) {
                                    toast("AI 整理失败（网络 / Key / 额度），原内容不变")
                                    return@runOnUiThread
                                }
                                // 只回填表单，不改对象类型、不写库（忽略 ai.isSchedule）
                                applyAiResult(ai, form)
                                toast("AI 已回填，确认后点保存")
                            }
                        }
                    }
                }
            }).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, activity.dp(44)
                ).apply { topMargin = activity.dp(10) }
            }
            box.addView(aiButton)
        }

        dialog = UiKit.softDialog(AlertDialog.Builder(activity)
            .setTitle("✏️ 编辑日程")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val title = etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast("请输入日程标题")
                    return@setPositiveButton
                }
                val location = etLocation.text.toString().trim()
                val desc = etDesc.text.toString().trim()
                val startIso = if (hasTime) pickedStart else ""
                val endIso = if (hasTime) pickedEnd else ""

                // 1) 更新本地日程（保留不可编辑字段）
                val updated = s.copy(
                    title = title,
                    startAt = startIso,
                    endAt = endIso,
                    location = location,
                    description = desc,
                    remindEnabled = hasTime
                )
                db.updateSchedule(updated)

                // v8.14.15：保存每条日程的「提前 N 天每天提醒」配置（零 DB 变更）
                val leadDays = LEAD_DAY_VALUES[spLeadDays.selectedItemPosition.coerceIn(LEAD_DAY_VALUES.indices)]
                LeadDaysConfig.setScheduleLeadDays(activity, updated.id, leadDays)

                // 2) 系统日历：先删旧事件（含历史【提前准备】），再按勾选覆盖写入
                val oldTitle = s.title
                val wantSync = cbSyncCal.isChecked && hasTime
                var synced = false
                if (canWriteCalendar()) {
                    try {
                        CalendarSync.deleteByTitle(activity, oldTitle)
                        CalendarSync.deleteByTitle(activity, "【提前准备】$oldTitle")
                        // 标题改过时也要清掉新标题的旧事件，避免残留
                        if (title != oldTitle) CalendarSync.deleteByTitle(activity, title)
                        if (wantSync) {
                            val body = CalendarSync.calendarBody(title, startIso, location, desc)
                            val prepMinutes = if (config.prepReminderEnabled)
                                CalendarSync.prepReminderMinutes(
                                    startIso, config.prepReminderDays, config.prepReminderTime
                                ) else -1
                            val eventId = CalendarSync.autoInsert(
                                activity, title, startIso, body, location = location,
                                prepReminderMinutesBefore = prepMinutes, replaceExisting = true
                            )
                            synced = eventId > 0L
                        }
                    } catch (e: Exception) { /* 日历异常不影响本地保存 */ }
                }
                // 同步勾选结果与本地库一致
                db.updateSchedule(updated.copy(calendarSynced = synced))
                ReminderScheduler.rescheduleAll(activity)
                onSaved()
                toast(
                    when {
                        synced -> "日程已更新，并已覆盖写入系统日历"
                        wantSync -> "日程已更新，请在系统日历中确认"
                        else -> "日程已更新"
                    }
                )
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** AI 输入：只取标题 / 地点 / 说明的非空项，用「。」拼接 */
    private fun buildAiInput(etTitle: EditText, etLocation: EditText, etDesc: EditText): String =
        AiFormInput.join(
            etTitle.text.toString(), etLocation.text.toString(), etDesc.text.toString()
        )

    /**
     * AI 结果无损回填日程表单：标题 / 时间 / 地点 / 说明；
     * taskType / priority / isSchedule 一律忽略——日程仍是日程。
     */
    private fun applyAiResult(ai: AiTodoResult, form: Form) {
        if (ai.title.isNotBlank()) form.etTitle.setText(ai.title)
        if (ai.dueAt.isNotBlank()) {
            form.setPickedTime(ai.dueAt)
        } else {
            form.cbNoTime.isChecked = true
        }
        if (ai.location.isNotBlank()) form.etLocation.setText(ai.location)
        if (ai.description.isNotBlank()) form.etDesc.setText(ai.description)
    }
}
