package com.example.notifyforwarder

import android.app.Activity
import java.util.Date

/**
 * v8.11：日程「完成 / 撤销」与「✨AI 编辑」的统一动作实现。
 *
 * 首页、日程 Tab、详情页的日程卡都复用这里，避免三处入口各写一份逻辑后逐渐漂移。
 * 所有方法只做两件事：改本地库 + 重排提醒 / 打开可编辑表单；
 * 系统日历写入仍由 [ScheduleEditor] / [CalendarSync] 统一网关负责。
 */
object ScheduleActions {

    /** 完成 / 撤销：已完成的日程不再进入提醒候选 */
    fun toggleDone(
        activity: Activity,
        db: AppDatabase,
        s: ScheduleRecord,
        toast: (String) -> Unit,
        refresh: () -> Unit
    ) {
        val now = TimeUtil.iso(Date())
        if (s.status == ScheduleStatus.DONE) {
            db.markScheduleUndone(s.id)
            toast("已撤销完成，日程恢复待处理")
        } else {
            db.markScheduleDone(s.id, now)
            db.setScheduleRemindStage(s.id, 9999, now)
            toast("日程已完成，后续不再提醒")
        }
        NotificationHelper.cancelReminder(activity, s.id)
        ReminderScheduler.rescheduleAll(activity)
        refresh()
    }

    /**
     * ✨AI 编辑：手动 AI 路径（organizeSchedule 默认 enforceQuota=false，不受后台限流）。
     * AI 结果只回填可编辑表单，用户确认保存才生效；失败不改动任何数据。
     */
    fun aiEdit(
        activity: Activity,
        db: AppDatabase,
        config: LocalConfig,
        aiConfig: AiConfig,
        aiClient: AiClient,
        p: Theme.Palette,
        s: ScheduleRecord,
        canWriteCalendar: () -> Boolean,
        toast: (String) -> Unit,
        refresh: () -> Unit
    ) {
        if (aiConfig.apiKey.isBlank()) {
            toast("请到「我的 → AI 识别设置」填入 Key")
            return
        }
        val raw = AiFormInput.join(s.title, s.location, s.description)
        if (raw.isBlank()) {
            toast("先补点标题或说明，再让 AI 整理")
            return
        }
        toast("AI 整理中…")
        aiClient.organizeSchedule(raw) { ai ->
            activity.runOnUiThread {
                if (ai == null || ai.title.isBlank()) {
                    toast("AI 编辑失败（网络 / Key），原日程不变")
                    return@runOnUiThread
                }
                val enriched = s.copy(
                    title = ai.title,
                    location = if (ai.location.isNotBlank()) ai.location else s.location,
                    description = if (ai.description.isNotBlank()) ai.description else s.description,
                    startAt = if (ai.dueAt.isNotBlank()) ai.dueAt else s.startAt
                )
                ScheduleEditor.openWithAi(
                    activity, db, config, aiConfig, aiClient, p, enriched,
                    canWriteCalendar, refresh, toast
                )
            }
        }
    }
}
