package com.example.notifyforwarder

import android.content.Context

/**
 * v8.14.0：通知卡片「精简标题」的本地缓存。
 *
 * 只作用于通知栏展示，绝不写回数据库——数据库里的待办原文永远保持不变。
 * 无 Key 时用 [NoticeFormatter.compactTitle] 的本地规则结果也算缓存命中，
 * 避免每次刷新都重复计算；有 Key 时 AI 返回的短短语覆盖写入。
 *
 * 容量上限 300 条，超出时整体清空后只保留当前条目（简单可靠，缓存丢失可随时重建）。
 * SharedPreferences 文件名 short_title_cache，与 AI 配置 / 业务数据完全隔离。
 */
object ShortTitleCache {

    private const val PREFS_NAME = "short_title_cache"
    private const val KEY_ORDER = "order"
    private const val KEY_PREFIX = "t_"
    private const val MAX_ENTRIES = 300
    private const val MAX_SHORT_LENGTH = 24

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 读取一条精简标题；未缓存返回 null。
     * @param rawTitle 数据库原文标题（未脱敏、未精简）
     */
    fun get(context: Context, rawTitle: String): String? {
        if (rawTitle.isEmpty()) return null
        return prefs(context).getString(cacheKey(rawTitle), null)
    }

    /**
     * 写入一条精简标题，并维护 LRU 顺序；超过 [MAX_ENTRIES] 时整体清空重建。
     * @param rawTitle 数据库原文标题（作为缓存 key）
     * @param short 精简后的展示短语
     */
    fun set(context: Context, rawTitle: String, short: String) {
        if (rawTitle.isEmpty() || short.isEmpty()) return
        val key = cacheKey(rawTitle)
        val value = short.trim().take(MAX_SHORT_LENGTH)
        if (value.isEmpty()) return

        val sp = prefs(context)
        val order: MutableSet<String> =
            (sp.getStringSet(KEY_ORDER, emptySet()) ?: emptySet()).toMutableSet()
        order.remove(key)
        order.add(key)

        val editor = sp.edit()
        if (order.size > MAX_ENTRIES) {
            editor.clear()
            editor.putString(key, value)
            editor.putStringSet(KEY_ORDER, setOf(key))
        } else {
            editor.putString(key, value)
            editor.putStringSet(KEY_ORDER, order)
        }
        editor.apply()
    }

    /** 用原文标题的 hash 作为 key，避免把用户原文直接暴露在 SharedPreferences 键名里 */
    private fun cacheKey(rawTitle: String): String = KEY_PREFIX + Integer.toHexString(rawTitle.hashCode())

    /** v8.14.13：彻底清空隐私数据时一并清掉精简标题缓存 */
    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
