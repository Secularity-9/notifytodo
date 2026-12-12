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
 * v7.5：待办编辑弹窗（主页待办卡 / 详情页待办共用单例）。
 *
 * 设计要点：
 * 1. 只维护一份编辑 UI，所有入口调用 [open] 即自动获得编辑 + AI 回填能力；
 * 2. AI 采用「无损回填表单」语义——只 setText / setSelection，用户点保存才写库；
 *    忽略 AiTodoResult.isSchedule，待办编辑后仍然是待办（AC8）；
 * 3. 保存时用 `t.copy(...)` 只覆盖可编辑字段，source / sourceNotificationId / status /
 *    createdAt / completedAt / remindStage / deleted / id 等内部字段原样保留（AC4）；
 * 4. 地点沿用既有约定拼入 `note`（`地点：X` + 换行 + 说明），预填时用正则提取并剥离该行，
 *    避免反复编辑导致「地点：」行重复堆叠；
 * 5. Q5（P0）：截止时间变化后遍历关联日程，先清旧日历事件，再按新时间覆盖写入系统日历；
 *    无截止时间则清空日程时间并删掉日历事件。
 */
object TodoEditor {

    private val TYPE_LABELS = arrayOf("一般", "作业", "考试", "签到打卡", "需要回复")
    private val TYPE_VALUES = arrayOf(
        TaskType.GENERAL, TaskType.HOMEWORK, TaskType.EXAM, TaskType.CHECKIN, TaskType.REPLY
    )
    private val PRIORITY_LABELS = arrayOf("低", "中", "高")
    private val PRIORITY_VALUES = arrayOf(Priority.LOW, Priority.MID, Priority.HIGH)

    /** v8.14.15：提前 N 天每天提醒选项（0=跟随类型默认，-1=关闭，1..7=自定义天数） */
    private val LEAD_DAY_LABELS = arrayOf(
        "跟随类型默认", "关闭提醒", "提前1天", "提前2天", "提前3天", "提前5天", "提前7天"
    )
    private val LEAD_DAY_VALUES = intArrayOf(
        LeadDaysConfig.UNSET, LeadDaysConfig.OFF, 1, 2, 3, 5, 7
    )

    /** 从 note 中提取「地点：XXX」；读取预填后会把该行从说明中剥离 */
    private val LOCATION_REGEX = Regex("地点：([^\\n]+)")

    /** 表单引用集合：作为私有辅助函数的显式参数，避免 object 持有跨弹窗的共享可变状态 */
    private class Form(
        val etTitle: EditText,
        val spType: Spinner,
        val spPriority: Spinner,
        val etLocation: EditText,
        val etNote: EditText,
        val cbNoDue: CheckBox,
        val spLeadDays: Spinner,
        val refreshTimeButton: () -> Unit,
        val getPickedDue: () -> String,
        val setPickedDue: (String) -> Unit
    )

    /**
     * 打开待办编辑弹窗。
     *
     * @param t 当前待办（列表里传入的快照；保存时基于它 copy，绝不新建 TodoRecord）
     * @param canWriteCalendar 是否具备系统日历读写权限，由 Activity 统一提供
     * @param onSaved 保存成功后的刷新回调
     * @param toast 提示回调，由 Activity 提供，避免编辑器持有 Context Toast
     */
    fun open(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        aiConfig: AiConfig,
        aiClient: AiClient,
        p: Theme.Palette,
        t: TodoRecord,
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

        box.addView(UiKit.text(activity,
            "修改后点保存；若此待办已关联日程，截止时间会同步到日程与系统日历。",
            12f, p.textSecondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = activity.dp(8) }
        })

        val etTitle = field("待办标题", 15f).apply { setText(t.title) }
        box.addView(etTitle)

        val spType = Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(
                activity, android.R.layout.simple_spinner_item, TYPE_LABELS
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(TYPE_VALUES.indexOf(t.taskType).coerceAtLeast(0))
        }
        val spPriority = Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(
                activity, android.R.layout.simple_spinner_item, PRIORITY_LABELS
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(PRIORITY_VALUES.indexOf(t.priority).coerceAtLeast(0))
        }
        val spinners = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        spinners.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = activity.dp(6) }
            addView(UiKit.text(activity, "类型", 11f, p.textMuted))
            addView(spType)
        })
        spinners.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(UiKit.text(activity, "优先级", 11f, p.textMuted))
            addView(spPriority)
        })
        box.addView(spinners.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        })

        var pickedDue: String = t.dueAt
        var timeButton: TextView? = null
        lateinit var cbNoDue: CheckBox

        fun refreshTimeButton() {
            timeButton?.text = if (!cbNoDue.isChecked && pickedDue.isNotBlank())
                "🕒 ${TimeUtil.display(pickedDue)}" else "🕒 设置截止时间（可选）"
        }

        val btnTime = UiKit.ghostButton(activity, "", p, {
            val c = (if (pickedDue.isNotBlank()) TimeUtil.parse(pickedDue)?.let { d ->
                Calendar.getInstance().apply { time = d }
            } else null) ?: Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
            DatePickerDialog(
                activity,
                { _, year, month, day ->
                    TimePickerDialog(
                        activity,
                        { _, hour, minute ->
                            val s = Calendar.getInstance().apply { set(year, month, day, hour, minute, 0) }
                            pickedDue = TimeUtil.iso(s)
                            cbNoDue.isChecked = false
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

        cbNoDue = CheckBox(activity).apply {
            text = "无截止时间（纯待办，不参与提醒）"
            setTextColor(Color.parseColor(p.textSecondary))
            textSize = 12f
            isChecked = t.dueAt.isBlank()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(2) }
            setOnCheckedChangeListener { _, _ -> refreshTimeButton() }
        }
        refreshTimeButton()

        // 地点约定：拼在 note 中，预填时提取并剥离，避免重复堆叠
        val extractedLocation = LOCATION_REGEX.find(t.note)?.groupValues?.getOrNull(1)?.trim() ?: ""
        val plainNote = t.note.lines()
            .filterNot { it.trim().startsWith("地点：") }
            .joinToString("\n")
            .trim()

        val etLocation = field("📍 地点（可不填），例如：三教 301", 14f).apply {
            setText(extractedLocation)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(6) }
        }
        val etNote = field("补充说明（可不填）：做什么 / 带什么 / 注意什么", 14f).apply {
            setText(plainNote)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        }

        // v8.14.15：提前 N 天每天提醒（从提前第 N 天起每天通知栏提醒，最后一天显示「最后期限/截止」）
        val savedLead = LeadDaysConfig.getTodoLeadDays(activity, t.id)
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

        box.addView(btnTime)
        box.addView(cbNoDue)
        box.addView(etLocation)
        box.addView(etNote)
        box.addView(leadRow.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = activity.dp(8) }
        })

        val form = Form(
            etTitle, spType, spPriority, etLocation, etNote, cbNoDue, spLeadDays, { refreshTimeButton() },
            { pickedDue }, { pickedDue = it }
        )

        var dialog: AlertDialog? = null
        var aiButton: TextView? = null
        aiButton = UiKit.ghostButton(activity, "✨AI整理回填", p, {
            val raw = buildAiInput(etTitle, etLocation, etNote)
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

        dialog = UiKit.softDialog(AlertDialog.Builder(activity)
            .setTitle("✏️ 编辑待办")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val title = form.etTitle.text.toString().trim()
                if (title.isEmpty()) {
                    toast("请输入待办标题")
                    return@setPositiveButton
                }
                val updated = collectTodoForm(t, form).copy(title = title)
                // copy 保留全部内部字段，仅覆盖可编辑项（AC4）
                db.updateTodo(updated)
                // v8.14.15：保存每条事项的「提前 N 天每天提醒」配置（零 DB 变更）
                val leadDays = LEAD_DAY_VALUES[form.spLeadDays.selectedItemPosition.coerceIn(LEAD_DAY_VALUES.indices)]
                LeadDaysConfig.setTodoLeadDays(activity, updated.id, leadDays)
                // Q5：截止时间变化后同步关联日程时间 + 系统日历（无时间则清空并删事件）
                syncLinkedSchedulesAfterDueChange(
                    activity, db, config, updated, updated.dueAt, canWriteCalendar()
                )
                ReminderScheduler.rescheduleAll(activity)
                onSaved()
                toast(if (updated.dueAt.isBlank()) "待办已更新" else "待办已更新，关联日程与日历已同步")
            }
            .setNegativeButton("取消", null)
            .show())
    }

    /** AI 输入：只取标题 / 地点 / 说明的非空项，用「。」拼接（与 v7.1 手动添加一致） */
    private fun buildAiInput(etTitle: EditText, etLocation: EditText, etNote: EditText): String =
        AiFormInput.join(
            etTitle.text.toString(), etLocation.text.toString(), etNote.text.toString()
        )

    /**
     * AI 结果无损回填表单：只改用户可编辑的字段，忽略 isSchedule，绝不写库。
     * 失败场景由调用方先拦截，本方法只在 ai 有效时被调用。
     */
    private fun applyAiResult(ai: AiTodoResult, form: Form) {
        if (ai.title.isNotBlank()) form.etTitle.setText(ai.title)
        if (ai.dueAt.isNotBlank()) {
            form.setPickedDue(ai.dueAt)
            form.cbNoDue.isChecked = false
        } else {
            form.setPickedDue("")
            form.cbNoDue.isChecked = true
        }
        form.refreshTimeButton()

        val typeIndex = when (ai.taskType) {
            TaskType.HOMEWORK, "作业", "作业截止" -> 1
            TaskType.EXAM, "考试", "考试任务" -> 2
            TaskType.CHECKIN, "签到打卡", "打卡", "打卡任务" -> 3
            TaskType.REPLY, "需要回复", "回复", "消息回复" -> 4
            else -> 0
        }
        form.spType.setSelection(typeIndex)
        form.spPriority.setSelection(when (ai.priority) {
            Priority.HIGH, "高" -> 2
            Priority.MID, "中" -> 1
            else -> 0
        })
        if (ai.location.isNotBlank()) form.etLocation.setText(ai.location)
        if (ai.description.isNotBlank()) form.etNote.setText(ai.description)
        // ai.isSchedule 被刻意忽略：待办编辑窗回填后仍是待办
    }

    /** 地点 + 说明按既有约定拼入 note；无地点时不产生空行 */
    private fun buildNote(location: String, extra: String): String = buildString {
        if (location.isNotBlank()) append("地点：$location")
        if (extra.isNotBlank()) {
            if (isNotBlank()) append("\n")
            append(extra)
        }
    }

    /** 只装配可编辑字段；其余字段全部通过 t.copy 原样保留 */
    private fun collectTodoForm(t: TodoRecord, form: Form): TodoRecord = t.copy(
        taskType = TYPE_VALUES[form.spType.selectedItemPosition.coerceIn(TYPE_VALUES.indices)],
        priority = PRIORITY_VALUES[form.spPriority.selectedItemPosition.coerceIn(PRIORITY_VALUES.indices)],
        dueAt = if (form.cbNoDue.isChecked) "" else form.getPickedDue(),
        note = buildNote(
            form.etLocation.text.toString().trim(), form.etNote.text.toString().trim()
        )
    )

    /**
     * Q5（P0）：待办截止时间变化后，把关联日程的时间与系统日历一起对齐。
     *
     * 分两遍处理：第一遍统一清全部关联日程的旧日历事件（含【提前准备】历史变体），
     * 第二遍再按新时间覆盖写入——避免同名兄弟日程在"删一条写一条"的交错中误删刚写好的事件。
     * 无截止时间时清空日程时间、关闭提醒与同步标记，并已在上一步删掉系统日历事件。
     * 所有日历异常静默降级，绝不影响本地保存主流程。
     */
    private fun syncLinkedSchedulesAfterDueChange(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        todo: TodoRecord,
        newDueAt: String,
        canWrite: Boolean
    ) {
        val linked = db.querySchedulesByTodoId(todo.id)
        if (linked.isEmpty()) return

        if (canWrite) {
            try {
                // v8.12.0 边界说明：本方法属于「更新/替换」路径——截止时间变更后必须删掉
                // 旧时间的日历事件，再按新时间写回（下面 autoInsert 会写新事件）。
                // 若这里也保留旧事件，系统日历会同时出现「旧时间 + 新时间」两条重复日程。
                // 用户主动删除（删待办/删日程/清空数据/过期清理）已在别处改用 *KeepCalendar 变体，
                // 那些路径才是「日历永久保留」的适用范围。
                linked.forEach { s -> CalendarSync.deleteScheduleEvents(activity, s.title) }
            } catch (e: Exception) { /* 日历异常静默降级 */ }
        }

        val hasDue = newDueAt.isNotBlank()
        val endIso = TimeUtil.iso(Date(
            (TimeUtil.parse(newDueAt)?.time ?: System.currentTimeMillis()) + 60L * 60L * 1000L
        ))
        linked.forEach { s ->
            if (!hasDue) {
                db.updateSchedule(s.copy(
                    startAt = "", endAt = "", remindEnabled = false, calendarSynced = false
                ))
                return@forEach
            }
            var synced = false
            if (canWrite) {
                try {
                    val body = CalendarSync.calendarBody(s.title, newDueAt, s.location, s.description)
                    val prepMinutes = if (config.prepReminderEnabled)
                        CalendarSync.prepReminderMinutes(
                            newDueAt, config.prepReminderDays, config.prepReminderTime
                        ) else -1
                    val eventId = CalendarSync.autoInsert(
                        activity, s.title, newDueAt, body,
                        location = s.location,
                        prepReminderMinutesBefore = prepMinutes,
                        replaceExisting = true
                    )
                    synced = eventId > 0L
                } catch (e: Exception) { /* 日历异常静默降级 */ }
            }
            db.updateSchedule(s.copy(
                startAt = newDueAt,
                endAt = endIso,
                remindEnabled = true,
                calendarSynced = synced
            ))
        }
    }
}
