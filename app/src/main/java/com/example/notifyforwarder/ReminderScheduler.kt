package com.example.notifyforwarder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import java.util.Calendar
import java.util.Locale

/**
 * 定时调度器（纯本地）。
 *
 * 两类闹钟：
 * 1. 提醒检查：按配置间隔（默认 1 分钟）循环扫描到点的待办与日程；
 * 2. 每日复盘：每天在用户设定的时间（默认 22:30）精确触发一次，
 *    触发后由 AlarmReceiver 再排下一天，避免 repeating 在低电耗模式下被合并。
 */
object ReminderScheduler {

    const val ACTION_REMIND_CHECK = "com.example.notifyforwarder.REMIND_CHECK"
    const val ACTION_DAILY_REVIEW = "com.example.notifyforwarder.DAILY_REVIEW"

    /**
     * App 启动 / 开机 / 配置变更后调用，重建全部闹钟。
     * v7.5：编辑器保存、待办时间同步与日程级联删除后也从 UI 线程直接调用，内部均为同步轻量操作，无逻辑变更。
     */
    fun rescheduleAll(context: Context) {
        NotificationHelper.ensureChannels(context)
        scheduleRemindLoop(context)
        scheduleNextReview(context)
        // v8.14.0：全局 Mutation 收敛点——新增 / 完成 / 删除都会走到这里，顺带同步常驻卡片。
        // 注意：TodoCardNotifier.refresh 内部绝不回调 rescheduleAll，防止相互递归。
        TodoCardNotifier.refresh(context)
        // v8.14.11：磨砂卡转正后，所有 mutation（完成/批量完成/日程完成）也必须刷新它，
        // 否则标准卡让位后通知栏会停留在旧状态。refreshIfShown 内部看持久化开关，未启用时 no-op。
        FancyCardTrial.refreshIfShown(context)
    }

    /**
     * v8.14.18：周期性提醒扫描（到点提醒 + 天级提前提醒共用这一条闹钟）。
     * 修复两处导致「提前N天提醒不好使」的根因：
     *   ① 旧代码只要 reminderEnabled=false 就 cancel 整条闹钟，而 DayLeadReminder.scan
     *      就挂在这条闹钟的 ACTION_REMIND_CHECK 分支上——用户关掉「到点提醒」会连带
     *      把独立的「提前N天提醒」一起关掉。现在两个开关任一为真就保持闹钟存活。
     *   ② setInexactRepeating 的 1 分钟粒度在 vivo/国产 ROM 省电策略下会被合并、
     *      延迟几十分钟甚至 Doze 冻结。改用精确闹钟 + AlarmReceiver 处理完自调度下一次，
     *      setExactAndAllowWhileIdle 在低电耗待机下也能唤醒。
     */
    fun scheduleRemindLoop(context: Context) {
        val config = LocalConfig(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!config.reminderEnabled && !config.dayLeadEnabled) {
            am.cancel(pi(context, ACTION_REMIND_CHECK))
            return
        }
        val interval = config.reminderIntervalMinutes.coerceAtLeast(1) * 60_000L
        val next = SystemClock.elapsedRealtime() + interval
        val pending = pi(context, ACTION_REMIND_CHECK)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, pending)
            } else {
                @Suppress("DEPRECATION")
                am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, pending)
            }
        } catch (e: SecurityException) {
            // 极端 ROM 拒绝精确闹钟时降级为不精确重复，至少不会完全丢失扫描
            am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, next, interval, pending)
        }
    }

    /** 下一次每日复盘（精确闹钟；权限不足时优雅降级为不精确重复） */
    fun scheduleNextReview(context: Context) {
        val config = LocalConfig(context)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!config.reviewEnabled) {
            am.cancel(pi(context, ACTION_DAILY_REVIEW))
            return
        }

        val parts = config.reviewTime.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 22
        val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0

        val cal = Calendar.getInstance(Locale.CHINA).apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }

        val pending = pi(context, ACTION_DAILY_REVIEW)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pending)
            } else {
                @Suppress("DEPRECATION")
                am.setExact(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pending)
            }
        } catch (e: SecurityException) {
            // Android 12+ 未授予精确闹钟权限时降级：仍会在当天触发，只是时间略有浮动
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                cal.timeInMillis,
                24 * 60 * 60 * 1000L,
                pending
            )
        }
    }

    fun cancel(context: Context, action: String) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pi(context, action))
    }

    private fun pi(context: Context, action: String): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply { this.action = action }
        return PendingIntent.getBroadcast(
            context,
            action.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or NotificationHelper.immutableFlag()
        )
    }
}
