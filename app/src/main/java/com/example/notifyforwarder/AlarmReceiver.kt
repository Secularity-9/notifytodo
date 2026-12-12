package com.example.notifyforwarder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.Date

/**
 * 闹钟触发接收器：处理「到点提醒」与「每日复盘」两类动作。
 * 用 goAsync() 保证子线程处理数据库时广播进程不会被系统提前回收。
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                when (intent.action) {
                    ReminderScheduler.ACTION_REMIND_CHECK -> {
                        checkReminders(context)
                        // v8.14.12：天级提前提醒（考试提前1天/作业互评2天1天），
                        // 独立于 reminderEnabled，由 dayLeadEnabled 自己判断，不依赖系统日历。
                        DayLeadReminder.scan(context, DbProvider.get(context), Date())
                    }
                    ReminderScheduler.ACTION_DAILY_REVIEW -> doReview(context)
                }
            } catch (e: Exception) {
                Log.e(TAG, "闹钟任务执行失败", e)
            } finally {
                // v8.14.18：精确闹钟是一次性的，必须在这里续上下一次，否则整条提醒链只响一次就断。
                // 放 finally 而非 when 分支内：即使 checkReminders / scan 抛异常也能续链，绝不静默停摆。
                if (intent.action == ReminderScheduler.ACTION_REMIND_CHECK) {
                    try { ReminderScheduler.scheduleRemindLoop(context) } catch (_: Exception) {}
                }
                pending.finish()
            }
        }.start()
    }

    /**
     * v5.8 分级提醒：扫描窗口内未完成的待办/日程，按距截止的剩余时间决定提醒档位。
     * 考试提前 30 分钟 + 到点；普通作业提前 2h/1h/30min/10min/到点（一小时内重复提醒）。
     * 每档只提醒一次（remind_stage 去重），标记 done 后不再进入扫描 → 提醒自然停止。
     */
    private fun checkReminders(context: Context) {
        val config = LocalConfig(context)
        if (!config.reminderEnabled) return

        val db = DbProvider.get(context)
        val now = Date()
        val nowIso = TimeUtil.iso(now)
        // 扫描窗口：下界 now-24h（避免升级后老过期任务一次性轰炸），上界 now+120min（覆盖最早档「提前2小时」）
        val windowStart = TimeUtil.iso(Date(now.time - 24L * 60L * 60L * 1000L))
        val windowEnd = TimeUtil.iso(Date(now.time + 120L * 60L * 1000L))

        // 待办：按 taskType 区分考试/普通；注意考试判定也看标题（见 ReminderPolicy.isExam）
        for (todo in db.queryTodosToRemind(windowStart, windowEnd)) {
            val due = TimeUtil.parse(todo.dueAt) ?: continue
            val remainingMin = ((due.time - now.time) / 60_000L).toInt()
            val title = todo.title.trim().ifEmpty { "未命名待办" }
            val newStage = ReminderPolicy.advance(
                remainingMin, todo.remindStage, todo.taskType, todo.title
            ) ?: continue
            val isExam = ReminderPolicy.isExam(todo.taskType, todo.title)
            // v8.14.0：到点只更新同一张常驻卡（触发项置顶），不再按事项弹多张通知刷屏。
            // 档位推进与 setTodoRemindStage 去重逻辑完全保持原样，数据库标题原样不动。
            TodoCardNotifier.refresh(context, focusKey = title, urgent = isExam)
            db.setTodoRemindStage(todo.id, newStage, nowIso)
        }

        // 日程：无 task_type 字段，按标题判断是否考试（ReminderPolicy.isExam 兼容）
        for (schedule in db.querySchedulesToRemind(windowStart, windowEnd)) {
            val start = TimeUtil.parse(schedule.startAt) ?: continue
            val remainingMin = ((start.time - now.time) / 60_000L).toInt()
            val title = schedule.title.trim().ifEmpty { "未命名日程" }
            val newStage = ReminderPolicy.advance(
                remainingMin, schedule.remindStage, TaskType.GENERAL, schedule.title
            ) ?: continue
            // 日程没有 task_type，考试判定沿用标题口径（见 ReminderPolicy.isExam）
            val isExam = ReminderPolicy.isExam(TaskType.GENERAL, schedule.title)
            // v8.14.0：日程到点同样更新同一张常驻卡，触发项置顶
            TodoCardNotifier.refresh(context, focusKey = title, urgent = isExam)
            db.setScheduleRemindStage(schedule.id, newStage, nowIso)
        }
    }

    /** 生成今日复盘：入库（每日唯一）+ 发通知（点击打开复盘页）+ 排下一次 */
    private fun doReview(context: Context) {
        val config = LocalConfig(context)
        if (!config.reviewEnabled) return

        val db = DbProvider.get(context)
        val now = Date()
        val dateStr = TimeUtil.dateStr(now)
        val text = ReviewGenerator(db).generate(dateStr, TimeUtil.iso(now))

        // review_date 有 UNIQUE 约束，重复触发（如重启补发）不会覆盖当天已有复盘
        db.insertReviewLog(dateStr, text)
        NotificationHelper.showReview(context, text)

        // v4.1 晚间播报：把「明天日程 + 今天未做完」正文直接推到通知栏，
        // 用户不点进 APP 也能在下拉通知栏看到每天该干的事。
        if (config.nightlyBriefEnabled) {
            val brief = ReviewGenerator(db).generateNightlyBrief(dateStr, TimeUtil.iso(now))
            NotificationHelper.showNightlyBrief(context, brief)
        }

        // 排下一天的复盘
        ReminderScheduler.scheduleNextReview(context)
    }

    /** 把数据库 Long id 映射到安全的通知 id 范围 */
    private fun notificationId(id: Long): Int = (id % 100_000L).toInt() + 10_000

    companion object {
        private const val TAG = "AlarmReceiver"
    }
}
