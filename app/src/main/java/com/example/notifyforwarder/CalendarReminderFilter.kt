package com.example.notifyforwarder

import java.util.Locale

/**
 * v7.3：系统日历提醒通知过滤器 —— 专治「日历提醒 → 又被 APP 收成日程 → 再写回日历」的循环卡死。
 *
 * 用户反馈的现象：APP 把识别出的日程写进系统日历后，到点系统日历会发一条“该去干这件事”的提醒通知。
 * 由于日历 App 不在内置来源映射表里（会落到 OTHER），只要白名单放行了 OTHER，
 * 监听器就会把这条日历提醒当成一条普通新通知重新解析，再生成一条 APP 日程 + 再写回系统日历。
 * 结果同一件事在系统日历和 APP 里各有一份，时间/内容还可能被反复改写，表现为“俩日程卡上 bug”。
 *
 * 解决策略：只按【通知来源包名】识别日历应用，命中即在入口处直接丢弃——
 * 不入库、不解析、不生成待办/日程、不写回系统日历、也不进 AI 兜底。
 * 刻意不按“日程/提醒/日历”等文案关键词判断，避免误伤用户正常通知里出现的这些词。
 * 纯本地判断，零联网、零 token。
 */
object CalendarReminderFilter {

    /**
     * 日历类应用包名特征。
     * “calendar” 一条即可覆盖绝大多数来源：
     * - AOSP 日历        com.android.calendar
     * - Google 日历      com.google.android.calendar
     * - 日历数据提供者   com.android.providers.calendar
     * - 厂商日历         com.xiaomi.calendar / com.huawei.calendar / com.coloros.calendar
     *                    com.vivo.calendar / com.samsung.android.calendar / com.meizu.calendar 等
     * - 第三方日历       各类包名中含 calendar 的日历 App
     */
    private val CALENDAR_PKG_KEYWORDS = listOf("calendar")

    /**
     * 这条通知是不是系统日历（或日历类 App）发出的提醒？
     *
     * @param pkg 通知来源包名，即 StatusBarNotification.packageName
     * @return true 表示应在入口处直接跳过，不进入任何解析与入库流程
     */
    fun isCalendarReminder(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val lower = pkg.lowercase(Locale.ROOT)
        return CALENDAR_PKG_KEYWORDS.any { keyword -> lower.contains(keyword) }
    }
}
