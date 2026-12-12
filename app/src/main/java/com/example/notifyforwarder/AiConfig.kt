package com.example.notifyforwarder

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v3.6 AI 兜底配置。
 *
 * 设计原则：
 * - 默认关闭（enabled = false），不填 Key 时完全不联网、不消耗 token、不产生费用；
 * - 仅在用户手动开启且填入有效 Key 后，才对本地规则判为「闲聊」的通知做兜底识别；
 * - 配置只存本机 SharedPreferences，不随通知内容上传。
 */
class AiConfig(context: Context) {

    private val prefs = context.getSharedPreferences("ai_config", Context.MODE_PRIVATE)

    /** 是否启用 AI 兜底（默认关闭） */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * v5.2：AI 兜底开启时，是否复核「有关键词但被本地判为不用做」的嫌疑通知。
     * 只针对拿不准的少数，纯噪声不送。默认开启。
     * 注意：enabled=false 或没填 Key 时本开关完全无效，不会联网、不产生费用。
     */
    var reviewSuspicious: Boolean
        get() = prefs.getBoolean(KEY_REVIEW_SUSPICIOUS, true)
        set(value) = prefs.edit().putBoolean(KEY_REVIEW_SUSPICIOUS, value).apply()

    /** 服务商：deepseek / doubao */
    var provider: String
        get() = prefs.getString(KEY_PROVIDER, PROVIDER_DEEPSEEK) ?: PROVIDER_DEEPSEEK
        set(value) = prefs.edit().putString(KEY_PROVIDER, value).apply()

    /**
     * API Key（v7.4 起经 Android Keystore 加密后落盘，SharedPreferences 里只有密文）。
     * 兼容老版本：首次读取到明文时自动加密回写，迁移对用户无感。
     */
    var apiKey: String
        get() {
            val stored = prefs.getString(KEY_API_KEY, "") ?: ""
            if (stored.isEmpty()) return ""
            if (SecureStore.isEncrypted(stored)) return SecureStore.decrypt(stored)
            // 老版本明文：先用 Keystore 加密，成功才回写，避免加密失败反而把 Key 抹掉
            val migrated = SecureStore.encrypt(stored)
            if (migrated.isNotEmpty()) prefs.edit().putString(KEY_API_KEY, migrated).apply()
            return stored
        }
        set(value) {
            val trimmed = value.trim()
            prefs.edit().putString(KEY_API_KEY, SecureStore.encrypt(trimmed)).apply()
        }

    /** 模型 ID / 接入点 ID；DeepSeek 可留空用默认，豆包需用户填自己的接入点 ID */
    var model: String
        get() = prefs.getString(KEY_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MODEL, value.trim()).apply()

    /** 接口地址：两家均为 OpenAI 兼容格式，共用一套调用逻辑 */
    fun endpoint(): String = when (provider) {
        PROVIDER_DOUBAO -> "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
        else -> "https://api.deepseek.com/chat/completions"
    }

    /**
     * 实际请求使用的 model 字段。
     * v8.11.2：防止「从豆包切到 DeepSeek」后残留豆包接入点 ID 被发给 DeepSeek 端点导致 400。
     * DeepSeek 只接受自己的模型名（deepseek-chat / deepseek-reasoner），
     * 因此凡是自己填的、看起来像豆包接入点（ep- 开头 / 含 doubao）的值，一律忽略用默认值。
     */
    fun requestModel(): String {
        val m = model.trim()
        if (provider == PROVIDER_DOUBAO) return m.ifBlank { "doubao-pro-32k" }
        // DeepSeek：只在值明显是 DeepSeek 自家模型时采信，其余一律回退默认
        val looksDoubao = m.startsWith("ep-", ignoreCase = true) ||
            m.contains("doubao", ignoreCase = true) ||
            m.contains("ark", ignoreCase = true)
        val looksDeepSeek = m.contains("deepseek", ignoreCase = true)
        return when {
            m.isBlank() || looksDoubao -> "deepseek-chat"
            looksDeepSeek -> m
            else -> m  // 其它自定义值（如未来的新模型名）尊重用户输入
        }
    }

    /**
     * v8.11.1 AI 识图专用视觉模型名（跟随当前服务商，均为 OpenAI 兼容格式）。
     * - DeepSeek：留空默认 deepseek-flash（V4.1 Flash 原生支持图片理解，2026-09 起 API 可用）；
     * - 豆包：留空默认 doubao-1.5-vision-pro；用户也可填自己账号下的视觉接入点 ID。
     * 复用同一个 apiKey（Keystore 加密），不新增明文存储。
     */
    var visionModel: String
        get() = prefs.getString(KEY_VISION_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_VISION_MODEL, value.trim()).apply()

    /** v8.11：识图隐私提示是否已确认（首次点击入口时弹一次） */
    var imagePrivacyAccepted: Boolean
        get() = prefs.getBoolean(KEY_IMAGE_PRIVACY_ACCEPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_IMAGE_PRIVACY_ACCEPTED, value).apply()

    /**
     * v8.11.1：识图端点跟随当前服务商——DeepSeek 与豆包都提供视觉模型，
     * 填哪个服务商的 Key 就走哪个端点，不再强制豆包方舟。
     */
    fun visionEndpoint(): String = when (provider) {
        PROVIDER_DOUBAO -> "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
        else -> "https://api.deepseek.com/chat/completions"
    }

    /**
     * 识图实际请求的 model 字段。
     * - DeepSeek：固定 deepseek-flash（目前唯一视觉模型名，避免用户切服务商时残留豆包接入点 ID
     *   被误用而请求失败）；
     * - 豆包：用户手填接入点优先，留空用默认视觉模型。
     */
    fun visionRequestModel(): String = when (provider) {
        PROVIDER_DOUBAO -> if (visionModel.isNotBlank()) visionModel else DEFAULT_DOUBAO_VISION_MODEL
        else -> DEFAULT_DEEPSEEK_VISION_MODEL
    }

    /** 识图提示文案用：当前服务商的显示名 */
    fun providerLabel(): String = if (provider == PROVIDER_DOUBAO) "豆包" else "DeepSeek"

    /** 配置是否完整可用 */
    fun isReady(): Boolean = enabled && apiKey.isNotBlank() && endpoint().isNotBlank()

    /**
     * v8.11.2：诊断「为什么 AI 不可用」——把每道闸门的状态说清楚，
     * 让识别日志与自检弹窗能给出可执行的提示，而不是笼统一句「AI 不可用」。
     * 按 Web/本地调用顺序判断，返回空串表示一切就绪。
     */
    fun unavailableReason(nowMs: Long = System.currentTimeMillis()): String {
        if (!enabled) return "AI 兜底主开关未开启（我的 → AI 识别设置 → 勾选启用）"
        // Key 为空有两种：真没填 / Keystore 密文解密失败（覆盖安装后密钥变化时可能发生）
        val stored = prefs.getString(KEY_API_KEY, "") ?: ""
        if (stored.isEmpty()) return "未填写 API Key"
        if (SecureStore.isEncrypted(stored) && apiKey.isBlank()) {
            return "API Key 解密失败（多为覆盖安装后系统密钥变化），请到 AI 设置重新粘贴一次 Key 保存"
        }
        if (apiKey.isBlank()) return "API Key 为空"
        if (endpoint().isBlank()) return "接口地址为空"
        val (allowed, why) = aiCallAllowed(nowMs)
        if (!allowed) return "AI 调用受限：$why（可在 AI 设置里调整额度/间隔，或稍后再试）"
        return ""
    }

    /**
     * v8.12.0：识图（手动 AI 路径）专用准入诊断。
     *
     * 与 [unavailableReason] 的关键区别：识图不受后台每日额度 / 间隔 / 熔断限制，
     * 因此这里**绝不调用 aiCallAllowed()**，只检查主开关、Key 是否存在、
     * Keystore 是否还能解出 Key、识图端点是否为空。文案必须可操作。
     */
    @Suppress("UNUSED_PARAMETER")
    fun imageUnavailableReason(nowMs: Long = System.currentTimeMillis()): String {
        if (!enabled) {
            return "AI 兜底主开关未开启（我的 → AI 识别设置 → 勾选启用；识图属于手动 AI 路径）"
        }
        val stored = prefs.getString(KEY_API_KEY, "") ?: ""
        if (stored.isEmpty()) return "未填写 API Key（识图需要先在 AI 设置里粘贴自己的 Key）"
        if (SecureStore.isEncrypted(stored) && apiKey.isBlank()) {
            return "API Key 解密失败（覆盖安装后密钥变化），请重新粘贴保存"
        }
        if (apiKey.isBlank()) return "API Key 为空，请重新粘贴保存"
        if (visionEndpoint().isBlank()) return "识图接口地址为空，请检查服务商配置"
        return ""
    }

    /**
     * v8.12.0 修正：识图**唯一的准入检查**——只要求 Key 可用 + 识图端点非空。
     *
     * 刻意**不检查 enabled 主开关**，也**不调用 aiCallAllowed()**：
     * 识图是用户手动触发的例外路径，用户填了 Key 就应当能用，
     * 不受「AI 兜底复核」开关、每日额度、间隔与熔断约束。
     * [imageUnavailableReason] 只用于设置面板的状态展示，不得用于拦截识图。
     */
    fun imageKeyReadyReason(): String {
        val stored = prefs.getString(KEY_API_KEY, "") ?: ""
        if (stored.isEmpty()) return "未填写 API Key（识图需要先在 AI 设置里粘贴自己的 Key）"
        if (SecureStore.isEncrypted(stored) && apiKey.isBlank()) {
            return "API Key 解密失败（覆盖安装后密钥变化），请重新粘贴保存"
        }
        if (apiKey.isBlank()) return "API Key 为空，请重新粘贴保存"
        if (visionEndpoint().isBlank()) return "识图接口地址为空，请检查服务商配置"
        return ""
    }

    /**
     * v8.12.0：识图自检 / 失败弹窗的链路摘要，供 UI 明确告诉用户「走的是谁、哪个模型、哪个端点」。
     * 绝不包含 Key，只显示服务商显示名、视觉模型名与端点域名。
     * 例：DeepSeek · deepseek-flash · api.deepseek.com
     */
    fun visionSummary(): String {
        val host = visionEndpoint()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
        return "${providerLabel()} · ${visionRequestModel()} · $host"
    }

    /** 一键清除限流/熔断运行状态（改完 Key 或网络恢复后用），不动配置本身 */
    fun resetCallState() {
        prefs.edit()
            .putInt(KEY_AI_DAILY_COUNT, 0)
            .putString(KEY_AI_DAILY_DATE, "")
            .putLong(KEY_AI_LAST_CALL_MS, 0L)
            .putInt(KEY_AI_FAIL_COUNT, 0)
            .putLong(KEY_AI_CIRCUIT_UNTIL_MS, 0L)
            .apply()
    }

    /**
     * v8.14.13：彻底清空隐私数据时抹掉全部 AI 配置（含 Keystore 加密后的 Key、
     * 识图隐私确认标记、限流状态）。调用后本 APP 恢复为「未填 Key、完全本地」状态。
     */
    fun clearAllSecrets() {
        prefs.edit().clear().apply()
    }

    // ==================== v8.5 安全升级：调用限流 / 熔断 ====================

    /** 带上下限约束地读取 Int，避免旧数据或手工改坏配置引发异常行为 */
    private fun readInt(key: String, default: Int, min: Int, max: Int): Int =
        prefs.getInt(key, default).coerceIn(min, max)

    /** 每日调用上限，默认 55（v8.13.0 从 30 提高），范围 1..200 */
    var aiDailyLimit: Int
        get() = readInt(KEY_AI_DAILY_LIMIT, DEFAULT_AI_DAILY_LIMIT, 1, 200)
        set(value) = prefs.edit().putInt(KEY_AI_DAILY_LIMIT, value.coerceIn(1, 200)).apply()

    /** 两次调用最小间隔（秒），默认 3，范围 0..60 */
    var aiMinIntervalSec: Int
        get() = readInt(KEY_AI_MIN_INTERVAL_SEC, DEFAULT_AI_MIN_INTERVAL_SEC, 0, 60)
        set(value) = prefs.edit().putInt(KEY_AI_MIN_INTERVAL_SEC, value.coerceIn(0, 60)).apply()

    /** 连续失败多少次触发熔断，默认 3，范围 1..10 */
    var aiCircuitFailThreshold: Int
        get() = readInt(KEY_AI_CIRCUIT_FAIL_THRESHOLD, DEFAULT_AI_CIRCUIT_FAIL_THRESHOLD, 1, 10)
        set(value) = prefs.edit().putInt(KEY_AI_CIRCUIT_FAIL_THRESHOLD, value.coerceIn(1, 10)).apply()

    /** 熔断持续分钟数，默认 5，范围 1..60 */
    var aiCircuitCooldownMin: Int
        get() = readInt(KEY_AI_CIRCUIT_COOLDOWN_MIN, DEFAULT_AI_CIRCUIT_COOLDOWN_MIN, 1, 60)
        set(value) = prefs.edit().putInt(KEY_AI_CIRCUIT_COOLDOWN_MIN, value.coerceIn(1, 60)).apply()

    /** 按中国时区生成 yyyy-MM-dd 日期标记，用于跨日自动归零 */
    private fun dayTag(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(nowMs))

    /**
     * v8.5：调用准入检查，依次判断熔断、当日上限、最小间隔。
     * 返回 Pair(是否允许, 拒绝原因)；允许时原因为空字符串。
     * 本方法只读 SharedPreferences，不修改任何状态。
     */
    fun aiCallAllowed(nowMs: Long = System.currentTimeMillis()): Pair<Boolean, String> {
        // ① 熔断中：截止时刻仍在未来
        val circuitUntil = prefs.getLong(KEY_AI_CIRCUIT_UNTIL_MS, 0L)
        if (circuitUntil > nowMs) return false to "连续失败过多，已暂时熔断"

        // ② 当日上限：日期变化时按 0 计算，实现换日自动归零
        val today = dayTag(nowMs)
        val savedDay = prefs.getString(KEY_AI_DAILY_DATE, "") ?: ""
        val usedToday = if (savedDay == today) prefs.getInt(KEY_AI_DAILY_COUNT, 0) else 0
        if (usedToday >= aiDailyLimit) return false to "今日调用已达上限"

        // ③ 最小间隔
        val lastCall = prefs.getLong(KEY_AI_LAST_CALL_MS, 0L)
        if (lastCall > 0L && nowMs - lastCall < aiMinIntervalSec * 1000L) {
            return false to "调用过于频繁"
        }
        return true to ""
    }

    /** v8.5：成功一次——连续失败清零、当日计数 +1（跨日先归零）、记录最后调用时间 */
    fun noteAiSuccess() {
        val now = System.currentTimeMillis()
        val today = dayTag(now)
        val savedDay = prefs.getString(KEY_AI_DAILY_DATE, "") ?: ""
        val usedToday = if (savedDay == today) prefs.getInt(KEY_AI_DAILY_COUNT, 0) else 0
        prefs.edit()
            .putInt(KEY_AI_FAIL_COUNT, 0)
            .putLong(KEY_AI_LAST_CALL_MS, now)
            .putString(KEY_AI_DAILY_DATE, today)
            .putInt(KEY_AI_DAILY_COUNT, usedToday + 1)
            .apply()
    }

    /** v8.5：失败一次——连续失败 +1，达到阈值时写入熔断截止时间 */
    fun noteAiFailure() {
        val now = System.currentTimeMillis()
        val failures = prefs.getInt(KEY_AI_FAIL_COUNT, 0) + 1
        val editor = prefs.edit()
            .putInt(KEY_AI_FAIL_COUNT, failures)
            // 失败同样是一次真实请求，写入最后调用时间，避免失败后立刻重试绕过限流
            .putLong(KEY_AI_LAST_CALL_MS, now)
        if (failures >= aiCircuitFailThreshold) {
            editor.putLong(KEY_AI_CIRCUIT_UNTIL_MS, now + aiCircuitCooldownMin * 60_000L)
        }
        editor.apply()
    }

    companion object {
        const val PROVIDER_DEEPSEEK = "deepseek"
        const val PROVIDER_DOUBAO = "doubao"
        private const val KEY_ENABLED = "ai_enabled"
        private const val KEY_REVIEW_SUSPICIOUS = "ai_review_suspicious"
        private const val KEY_PROVIDER = "ai_provider"
        private const val KEY_API_KEY = "ai_api_key"
        private const val KEY_MODEL = "ai_model"
        // v8.11
        private const val KEY_VISION_MODEL = "ai_vision_model"
        private const val KEY_IMAGE_PRIVACY_ACCEPTED = "ai_image_privacy_accepted"
        // v8.11.1：按服务商区分默认视觉模型
        const val DEFAULT_DEEPSEEK_VISION_MODEL = "deepseek-flash"
        const val DEFAULT_DOUBAO_VISION_MODEL = "doubao-1.5-vision-pro"
        // 兼容旧引用
        const val DEFAULT_VISION_MODEL = DEFAULT_DOUBAO_VISION_MODEL

        // v8.5 默认值
        private const val DEFAULT_AI_DAILY_LIMIT = 55
        private const val DEFAULT_AI_MIN_INTERVAL_SEC = 3
        private const val DEFAULT_AI_CIRCUIT_FAIL_THRESHOLD = 3
        private const val DEFAULT_AI_CIRCUIT_COOLDOWN_MIN = 5

        // v8.5 配置 key
        private const val KEY_AI_DAILY_LIMIT = "ai_daily_limit"
        private const val KEY_AI_MIN_INTERVAL_SEC = "ai_min_interval_sec"
        private const val KEY_AI_CIRCUIT_FAIL_THRESHOLD = "ai_circuit_fail_threshold"
        private const val KEY_AI_CIRCUIT_COOLDOWN_MIN = "ai_circuit_cooldown_min"

        // v8.5 运行状态 key（持久化，跨进程重启仍生效）
        private const val KEY_AI_DAILY_COUNT = "ai_daily_count"
        private const val KEY_AI_DAILY_DATE = "ai_daily_date"
        private const val KEY_AI_LAST_CALL_MS = "ai_last_call_ms"
        private const val KEY_AI_FAIL_COUNT = "ai_fail_count"
        private const val KEY_AI_CIRCUIT_UNTIL_MS = "ai_circuit_until_ms"
    }
}
