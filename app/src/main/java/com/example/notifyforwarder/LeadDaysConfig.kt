package com.example.notifyforwarder

import android.content.Context

/**
 * v8.14.15：每条待办 / 日程的「提前 N 天每天提醒」自定义配置。
 *
 * 设计要点：
 * - 用 SharedPreferences 按事项 ID 存天数，DB_VERSION 保持 13 不变、不动表结构；
 * - 不写进 note / description（那些字段会进 AI 输入、详情展示、系统日历正文，会污染原文）；
 * - 未设置（[UNSET]）时回落 [DayLeadReminder.leadsFor] 的类别默认（考试 1 天、作业/互评 2 天）；
 * - [OFF] 表示用户明确关闭该条的天级提醒；1..[MAX] 表示从提前第 N 天起每天提醒直到截止。
 */
object LeadDaysConfig {
    /** 未单独设置：回退到类别默认 */
    const val UNSET = 0
    /** 用户明确关闭天级提醒 */
    const val OFF = -1
    /** 最大提前天数 */
    const val MAX = 7

    private const val PREFS = "lead_days_config"
    private const val PREFIX_TODO = "todo:"
    private const val PREFIX_SCHEDULE = "schedule:"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getTodoLeadDays(context: Context, id: Long): Int =
        prefs(context).getInt(PREFIX_TODO + id, UNSET)

    fun setTodoLeadDays(context: Context, id: Long, days: Int) {
        prefs(context).edit().putInt(PREFIX_TODO + id, normalize(days)).apply()
    }

    fun getScheduleLeadDays(context: Context, id: Long): Int =
        prefs(context).getInt(PREFIX_SCHEDULE + id, UNSET)

    fun setScheduleLeadDays(context: Context, id: Long, days: Int) {
        prefs(context).edit().putInt(PREFIX_SCHEDULE + id, normalize(days)).apply()
    }

    /** 彻底清空本地数据时一并清掉，避免残留配置 */
    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun normalize(days: Int): Int = when {
        days <= OFF -> OFF
        days == UNSET -> UNSET
        else -> days.coerceIn(1, MAX)
    }

    /** v8.14.17：给用户看的提前提醒摘要（弹窗/卡片里显示） */
    fun describe(context: Context, kind: String, id: Long, category: String): String {
        val days = if (kind == QuickActionReceiver.KIND_SCHEDULE)
            getScheduleLeadDays(context, id) else getTodoLeadDays(context, id)
        return when {
            days == OFF -> "提前提醒：已关闭"
            days in 1..MAX -> "提前提醒：提前 ${days} 天 · 每天"
            else -> {
                val def = DayLeadReminder.leadsFor(category)
                if (def.isEmpty()) "提前提醒：跟随默认（不提醒）"
                else "提前提醒：跟随默认（提前 ${def.maxOrNull()} 天）"
            }
        }
    }
}
