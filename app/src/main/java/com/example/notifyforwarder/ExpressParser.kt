package com.example.notifyforwarder

import java.util.Calendar

/**
 * v6.8 取快递专用本地解析器。
 *
 * 用户诉求：
 * - 以后取快递的通知要生成待办（不再被当成噪声过滤）；
 * - 默认给一个「晚上 6 点」的取件时间（当天 18 点前→今天 18:00，已过→次日 18:00）；
 * - 丰巢快递：标题里把取件码也写上；
 * - 菜鸟驿站：标题直接写「菜鸟驿站」；
 * - 其他取件：标题写「取快递」。
 *
 * 纯本地、零联网、零 token。所有判定均为纯函数，便于 Python 复刻验算。
 */
object ExpressParser {

    /** 取快递解析结果 */
    data class ExpressInfo(
        val title: String,
        val location: String,
        val timeIso: String,
        val channel: String,     // fengchao / cainiao / general
        val code: String,
        val reason: String
    )

    /** 广告/促销词：命中则不当作取快递（交给原有噪声规则过滤） */
    private val AD_WORDS = listOf(
        "优惠券", "促销", "抢购", "红包", "广告", "补贴", "限时", "秒杀",
        "下单立减", "返现", "免运费", "双十一"
    )

    /** 取件强信号：命中任一即认为是「要去取」的事务 */
    private val PICKUP_SIGNALS = listOf(
        "取件", "取快递", "拿快递", "取包裹", "取货", "丰巢", "菜鸟驿站", "菜鸟",
        "驿站", "快递柜", "包裹已到", "快递已到", "快递到了", "包裹到了",
        "请取件", "请及时取件", "尽快取件", "取件码", "取货码", "提取码",
        "待取件", "待取", "到柜", "到站"
    )

    /** 取件码正则：取件码/取货码/提取码/取件密码/取件验证码 后跟 4~10 位字母数字 */
    private val CODE_REGEX = Regex(
        """(?:取件码|取货码|提取码|取件密码|取件验证码)[^0-9A-Za-z]{0,6}([0-9A-Za-z]{4,10})"""
    )

    enum class Channel { FENGCHAO, CAINIAO, GENERAL }

    /** 是否为取快递通知（排除广告） */
    fun isExpress(content: String): Boolean {
        if (AD_WORDS.any { it in content }) return false
        return PICKUP_SIGNALS.any { it in content }
    }

    /** 提取取件码；提取不到返回空串 */
    fun extractCode(content: String): String =
        CODE_REGEX.find(content)?.groupValues?.get(1)?.trim() ?: ""

    /** 识别渠道 */
    fun detectChannel(content: String): Channel = when {
        "丰巢" in content || "快递柜" in content -> Channel.FENGCHAO
        "菜鸟驿站" in content || "菜鸟" in content || "驿站" in content -> Channel.CAINIAO
        else -> Channel.GENERAL
    }

    /**
     * 默认取件时间：下一个晚上 6 点。
     * 当天 18:00 之前 → 今天 18:00；已到/过 18:00 → 次日 18:00。
     */
    fun defaultPickupIso(base: Calendar): String {
        val due = base.clone() as Calendar
        due.set(Calendar.HOUR_OF_DAY, 18)
        due.set(Calendar.MINUTE, 0)
        due.set(Calendar.SECOND, 0)
        due.set(Calendar.MILLISECOND, 0)
        if (!due.after(base)) due.add(Calendar.DATE, 1)
        return TimeUtil.iso(due)
    }

    /** 解析取快递通知；非取件通知返回 null */
    fun parse(content: String, base: Calendar): ExpressInfo? {
        if (!isExpress(content)) return null
        val iso = defaultPickupIso(base)
        val shown = TimeUtil.displayShort(iso)
        val channel = detectChannel(content)
        val code = extractCode(content)
        val (title, location, reason) = when (channel) {
            Channel.FENGCHAO -> {
                val t = if (code.isNotBlank()) "丰巢取件 · 取件码 $code · 🕒 $shown"
                        else "丰巢取件 · 🕒 $shown"
                Triple(
                    t, "丰巢快递柜",
                    "丰巢取件${if (code.isNotBlank()) "（取件码 $code）" else ""}，默认晚上6点前取件"
                )
            }
            Channel.CAINIAO -> Triple(
                "菜鸟驿站 · 🕒 $shown", "菜鸟驿站", "菜鸟驿站取件，默认晚上6点前取件"
            )
            Channel.GENERAL -> Triple(
                "取快递 · 🕒 $shown", "", "取快递，默认晚上6点前取件"
            )
        }
        return ExpressInfo(title, location, iso, channel.name.lowercase(), code, reason)
    }

    /** 转成待办用的 ParseResult（C 类：待办 + 日程，时间进系统日历） */
    fun toResult(info: ExpressInfo): ParseResult = ParseResult(
        category = ParseCategory.C,
        isFiltered = false,
        priority = Priority.LOW,
        extractedTime = info.timeIso,
        title = info.title,
        location = info.location,
        suggestSchedule = true,
        parseReason = info.reason,
        taskType = TaskType.GENERAL,
        skipAi = true
    )
}
