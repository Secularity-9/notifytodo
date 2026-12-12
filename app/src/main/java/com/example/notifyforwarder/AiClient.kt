package com.example.notifyforwarder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * v7.5：编辑器 AI 输入的统一拼接工具。
 * 只取非空项，用中文句号连接，与 v7.1 手动添加待办的「✨AI整理」口径一致；
 * 不改动 AiTodoResult 与 organizeSchedule 的提示词 / 返回结构。
 */
object AiFormInput {
    fun join(vararg fields: String): String =
        fields.map { it.trim() }.filter { it.isNotBlank() }.joinToString("。")
}

/** AI 兜底识别结果 */
data class AiTodoResult(
    val hasTodo: Boolean,
    val title: String = "",
    val taskType: String = TaskType.GENERAL,
    val priority: String = Priority.LOW,
    val dueAt: String = "",
    /** v6.0：AI 整理后的地点（教室 / 会议室 / 具体地址），写入日程与系统日历的地点字段 */
    val location: String = "",
    /** v6.0：AI 整理后的一句话说明（用自己的话概括，不是原通知原文） */
    val description: String = "",
    /**
     * v6.3：AI 整理后的归属判断——有明确时间 → true（写成日程），
     * 没有时间 → false（写成待办）。仅整理模式使用；复核/批量模式保持默认 true 不影响旧逻辑。
     */
    val isSchedule: Boolean = true
) {
    /**
     * v6.0：写进 APP 日程与系统日历的「整理后描述」。
     * 只由 AI 整理后的字段拼成，任何情况下都不带回原通知原文——
     * 解决「AI 复核后进日历的却是原始乱糟糟通知」的问题。
     */
    fun organizedDescription(): String {
        val parts = mutableListOf<String>()
        parts.add(description.ifBlank { title })
        if (dueAt.isNotBlank()) parts.add("时间：${TimeUtil.display(dueAt)}")
        if (location.isNotBlank()) parts.add("地点：$location")
        return parts.joinToString("\n")
    }
}

/**
 * v8.14.12：识图多事项条目。与 AiTodoResult 完全独立，文字单条链路字节级不动。
 * category 由 AI 输出：exam/homework/peer_review/general，不用本地硬规则。
 */
data class AiVisionItem(
    val category: String = TaskType.GENERAL,
    val title: String = "",
    val priority: String = Priority.LOW,
    val startAt: String = "",          // 开始时间（考试开考）
    val deadline: String = "",         // 截止时间（作业/互评 deadline）
    val location: String = "",
    val description: String = "",
    val isPeerReview: Boolean = false,
    /** v8.14.17：这条作业内部含互评环节（慕课常见），APP 在作业截止后自动生成互评待办 */
    val hasPeerReview: Boolean = false,
    val isSchedule: Boolean = false
) {
    /** 统一时间语义出口：考试取开始时间，其余取截止时间 */
    fun primaryTime(): String = when (category) {
        TaskType.EXAM -> startAt.ifBlank { deadline }
        else -> deadline.ifBlank { startAt }
    }

    fun organizedDescription(): String = buildString {
        append(description.ifBlank { title })
        if (startAt.isNotBlank()) append("\n开始时间：${TimeUtil.display(startAt)}")
        if (deadline.isNotBlank()) append("\n截止时间：${TimeUtil.display(deadline)}")
        if (location.isNotBlank()) append("\n地点：$location")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("category", category)
        put("title", title)
        put("priority", priority)
        put("startAt", startAt)
        put("deadline", deadline)
        put("location", location)
        put("description", description)
        put("isPeerReview", isPeerReview)
        put("hasPeerReview", hasPeerReview)
        put("isSchedule", isSchedule)
    }

    companion object {
        fun fromJson(o: JSONObject): AiVisionItem {
            val cat = o.optString("category", TaskType.GENERAL)
            return AiVisionItem(
                category = cat,
                title = o.optString("title", ""),
                priority = o.optString("priority", Priority.LOW),
                startAt = o.optString("startAt", ""),
                deadline = o.optString("deadline", ""),
                location = o.optString("location", ""),
                description = o.optString("description", ""),
                isPeerReview = cat == TaskType.PEER_REVIEW || o.optBoolean("isPeerReview", false),
                hasPeerReview = o.optBoolean("hasPeerReview", false),
                isSchedule = o.optBoolean("isSchedule", false)
            )
        }
    }
}

/**
 * v3.6 轻量 AI 兜底客户端。
 *
 * 只在用户开启兜底且填好 Key 后才会联网；本地识别成功时根本不会走到这里。
 * 网络异常、Key 错误、额度不足等一律静默降级（回调 null），不影响本地主流程。
 * 使用系统自带 HttpURLConnection + org.json，不引入任何第三方库。
 */
class AiClient(private val config: AiConfig) {

    private val executor = Executors.newSingleThreadExecutor()

    /**
     * v8.11.2：最近一次 AI 调用失败的「故障类型」（绝不含通知原文 / Key / 图片）。
     * 只用于诊断展示：识别日志 / 自检弹窗告诉用户到底是 Key、网络还是限流的问题。
     * 用 @Volatile 保证异步线程写入后 UI 线程可见。
     */
    @Volatile
    var lastError: String = ""
        private set

    private fun fail(reason: String): String {
        // v8.14.13：统一收口——诊断字符串先遮蔽 Key 并限长，
        // 从源头杜绝 Key 或大段服务端回显进入 lastError(诊断面板) 与 logcat。
        val safe = maskSecret(reason).take(300)
        lastError = safe
        Log.w(TAG, "AI 调用失败诊断：$safe")
        return safe
    }

    /**
     * 异步识别（单条复核用）；结果通过 callback 回传，失败回调 null。
     *
     * v8.6：enforceQuota 默认 false——用户手动点的复核不限次；
     * 只有通知监听器里的**后台自动兜底**才传 true 并受配额/间隔/熔断约束。
     * 参数放在 callback 之前，保证原有 `recognize(content) { ... }` 调用点源码兼容。
     */
    fun recognize(
        content: String, enforceQuota: Boolean = false, callback: (AiTodoResult?) -> Unit
    ) = recognizeInternal(content, callback, batchMode = false, enforceQuota = enforceQuota)

    /** v5.7 批量审核：用中性归类提示词，避免「复核嫌疑」语境影响批量判定（手动入口，不限次） */
    fun recognizeBatch(
        content: String, enforceQuota: Boolean = false, callback: (AiTodoResult?) -> Unit
    ) = recognizeInternal(content, callback, batchMode = true, enforceQuota = enforceQuota)

    /**
     * v6.1：把一条已存在的待办/日程「整理」。v6.3 起升级为智能分流：
     * AI 判断有具体时间 → isSchedule=true（写日程），没有时间 → isSchedule=false（写待办）。
     * 与复核不同——这里不判断是不是待办，只管把时间/地点/说明整理干净并决定归属。
     * 方法名保留 organizeSchedule 以兼容旧调用点。
     */
    fun organizeSchedule(
        content: String, enforceQuota: Boolean = false, callback: (AiTodoResult?) -> Unit
    ) {
        if (!config.isReady()) {
            callback(null)
            return
        }
        executor.execute {
            try {
                callback(callApi(content, batchMode = false, organizeMode = true, enforceQuota = enforceQuota))
            } catch (e: Exception) {
                callback(null)
            }
        }
    }

    // ==================================================================
    // v8.11 AI 识图（手动 AI 路径）
    // ==================================================================

    /**
     * v8.11：识别相册图片里的待办/日程信息（兼容旧签名，错误原因写入 [lastError]）。
     * v8.12.0：内部统一走 [recognizeImageDetailed]，每条失败路径都会 fail(reason)。
     */
    fun recognizeImage(bitmap: Bitmap, callback: (AiTodoResult?) -> Unit) {
        recognizeImageDetailed(bitmap) { result, _ -> callback(result) }
    }

    /**
     * v8.12.0：带精确错误原因的识图入口。
     *
     * - `result != null`：调用成功；其中 `hasTodo=false` 表示「模型看过了，图片里没有待办」，
     *   `error` 为空串；
     * - `result == null && error.isNotBlank()`：调用失败（前置检查 / 压缩 / HTTP / 解析 / 网络），
     *   `error` 已同时写入 [lastError]，可直接展示给用户；
     * - 归属「手动 AI」路径：只要求 API Key 可用（不要求「AI 兜底主开关」enabled），不受后台每日配额 / 间隔 / 熔断限制；
     * - 请求链路（端点 / 视觉模型 / 图片 data URL / 提示词）与 v8.11.4 完全一致，未做任何改动。
     */
    fun recognizeImageDetailed(bitmap: Bitmap, callback: (AiTodoResult?, String) -> Unit) {
        // v8.12.0 修正：识图只要求 Key 可用，绝不要求「AI 兜底主开关」enabled
        val precheck = config.imageKeyReadyReason()
        if (precheck.isNotBlank()) {
            val reason = fail("识图前置检查：$precheck")
            callback(null, reason)
            return
        }
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val bytes = try {
                    compressForUpload(bitmap)
                } catch (e: Exception) {
                    val reason = fail("图片压缩/编码失败：${e.javaClass.simpleName}")
                    callback(null, reason)
                    return@execute
                }
                if (bytes.isEmpty()) {
                    val reason = fail("图片压缩结果为空，无法上传（请换一张图片）")
                    callback(null, reason)
                    return@execute
                }
                val base64 = try {
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                } catch (e: Exception) {
                    val reason = fail("图片 Base64 编码失败：${e.javaClass.simpleName}")
                    callback(null, reason)
                    return@execute
                }
                val contentArray = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", buildVisionPrompt()))
                    .put(
                        JSONObject().put("type", "image_url").put(
                            "image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64")
                        )
                    )
                val body = JSONObject().apply {
                    put("model", config.visionRequestModel())
                    put("messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", contentArray)
                    ))
                    put("temperature", 0.1)
                    // v8.12.1：DeepSeek V4.1 Flash 默认开启思考，思考 token 计入 max_tokens。
                    // 原来 500 会被思考吃光，导致 HTTP 200 但 content 为空。显式关思考 + 提高上限。
                    applyOutputBudget(this)
                }.toString()

                val connection = URL(config.visionEndpoint()).openConnection() as HttpURLConnection
                conn = connection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                connection.doOutput = true
                connection.connectTimeout = 8000
                connection.readTimeout = 20000
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = connection.responseCode
                if (code !in 200..299) {
                    val errorBody = try {
                        connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    } catch (_: Exception) {
                        ""
                    }
                    val reason = fail(describeVisionHttpError(code, errorBody))
                    callback(null, reason)
                    return@execute
                }
                val resp = connection.inputStream.bufferedReader().use { it.readText() }
                val json = try {
                    JSONObject(resp)
                } catch (e: JSONException) {
                    val reason = fail("识图返回不是合法 JSON：${e.javaClass.simpleName}")
                    callback(null, reason)
                    return@execute
                }
                val choices = json.optJSONArray("choices") ?: run {
                    val reason = fail("识图返回缺少 choices（端点或视觉模型名可能不匹配）")
                    callback(null, reason)
                    return@execute
                }
                if (choices.length() == 0) {
                    val reason = fail("识图返回 choices 为空（服务端未给出识别结果）")
                    callback(null, reason)
                    return@execute
                }
                val choice0 = choices.getJSONObject(0)
                val text = choice0.optJSONObject("message")?.optString("content")
                if (text.isNullOrBlank()) {
                    // v8.12.1：把 finish_reason 一起报出来——若是 length 说明输出被额度截断，
                    // 能直接区分「思考吃光额度」与「模型真的没输出」，避免再次盲猜。
                    val finish = choice0.optString("finish_reason", "")
                    val detail = if (finish == "length")
                        "（finish_reason=length，输出被 token 上限截断；通常是思考耗尽额度，已在本版关闭思考并提高上限）"
                    else if (finish.isNotBlank()) "（finish_reason=$finish）" else ""
                    val reason = fail("识图返回 content 为空（模型未输出内容）$detail")
                    callback(null, reason)
                    return@execute
                }
                val result = try {
                    parseModelOutput(text)
                } catch (e: Exception) {
                    null
                }
                if (result == null) {
                    // v8.14.13：绝不回显模型原始输出——识图结果可能含图片里的待办正文，属于隐私。
                    val reason = fail("识图返回不是预期的 JSON 结构（模型输出格式不符，请检查提示词/模型）")
                    callback(null, reason)
                    return@execute
                }
                // 调用成功：hasTodo=false 也是成功（图片里没有待办），绝不与失败混为一谈
                lastError = ""
                callback(result, "")
            } catch (e: Exception) {
                val reason = fail(classifyVisionException(e))
                callback(null, reason)
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * v8.14.12：识图「多事项」链路——一张图拆成多条待办/日程，由 AI 逐条分类。
     * 与 recognizeImageDetailed 完全并行：请求骨架相同，仅提示词换成数组版、解析换成数组版。
     * 仍只要求 Key 可用（手动识图不限流），失败静默降级回调 null，不抛异常。
     */
    fun recognizeImageMulti(bitmap: Bitmap, callback: (List<AiVisionItem>?, String) -> Unit) {
        val precheck = config.imageKeyReadyReason()
        if (precheck.isNotBlank()) {
            callback(null, fail("识图前置检查：$precheck"))
            return
        }
        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val bytes = try {
                    compressForUpload(bitmap)
                } catch (e: Exception) {
                    callback(null, fail("图片压缩/编码失败：${e.javaClass.simpleName}")); return@execute
                }
                if (bytes.isEmpty()) {
                    callback(null, fail("图片压缩结果为空，无法上传（请换一张图片）")); return@execute
                }
                val base64 = try {
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                } catch (e: Exception) {
                    callback(null, fail("图片 Base64 编码失败：${e.javaClass.simpleName}")); return@execute
                }
                val contentArray = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", buildVisionMultiPrompt()))
                    .put(JSONObject().put("type", "image_url").put(
                        "image_url", JSONObject().put("url", "data:image/jpeg;base64,$base64")))
                val body = JSONObject().apply {
                    put("model", config.visionRequestModel())
                    put("messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", contentArray)))
                    put("temperature", 0.1)
                    applyOutputBudget(this)
                }.toString()

                val connection = URL(config.visionEndpoint()).openConnection() as HttpURLConnection
                conn = connection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                connection.doOutput = true
                connection.connectTimeout = 8000
                connection.readTimeout = 20000
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = connection.responseCode
                if (code !in 200..299) {
                    val errorBody = try {
                        connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    } catch (_: Exception) { "" }
                    callback(null, fail(describeVisionHttpError(code, errorBody)))
                    return@execute
                }
                val resp = connection.inputStream.bufferedReader().use { it.readText() }
                val json = try {
                    JSONObject(resp)
                } catch (e: JSONException) {
                    callback(null, fail("识图返回不是合法 JSON：${e.javaClass.simpleName}")); return@execute
                }
                val choices = json.optJSONArray("choices") ?: run {
                    callback(null, fail("识图返回缺少 choices（端点或视觉模型名可能不匹配）")); return@execute
                }
                if (choices.length() == 0) {
                    callback(null, fail("识图返回 choices 为空（服务端未给出识别结果）")); return@execute
                }
                val choice0 = choices.getJSONObject(0)
                val text = choice0.optJSONObject("message")?.optString("content")
                if (text.isNullOrBlank()) {
                    val finish = choice0.optString("finish_reason", "")
                    val detail = if (finish == "length")
                        "（finish_reason=length，输出被 token 上限截断）"
                    else if (finish.isNotBlank()) "（finish_reason=$finish）" else ""
                    callback(null, fail("识图返回 content 为空（模型未输出内容）$detail"))
                    return@execute
                }
                val items = try {
                    parseMultiModelOutput(text)
                } catch (e: Exception) {
                    callback(null, fail("识图结果解析失败：${e.javaClass.simpleName}")); return@execute
                }
                lastError = ""
                callback(items, "")
            } catch (e: Exception) {
                callback(null, fail(classifyVisionException(e)))
            } finally {
                conn?.disconnect()
            }
        }
    }

    /**
     * v8.12.1：统一设置输出预算，修复「HTTP 200 但 content 为空（模型未输出内容）」。
     *
     * 根因：DeepSeek V4.1 Flash（deepseek-flash，也承载 deepseek-chat）**默认开启思考模式**，
     * 思考 token 计入 max_tokens。原请求写死 500，思考过程就把它吃光，模型来不及输出正文，
     * 于是返回 200 + 空 content——既不是 Key / 网络问题，也不是模型名错。
     * 官方给的两个解法：① 显式关思考 `"thinking":{"type":"disabled"}`；② 提高输出上限。
     * 这里两条都做：
     * - 只给 DeepSeek 加 thinking 字段（豆包方舟的 OpenAI 兼容接口不认这个字段，加了可能 400）；
     * - max_tokens 从 500 提到 1200，即使模型仍残留少量思考也够输出一段 JSON。
     */
    private fun applyOutputBudget(body: JSONObject) {
        body.put("max_tokens", 1200)
        if (config.provider == AiConfig.PROVIDER_DEEPSEEK) {
            body.put("thinking", JSONObject().put("type", "disabled"))
        }
    }

    // ==================================================================
    // v8.14 AI 精简待办标题（只用于通知卡片展示，绝不改数据库）
    // ==================================================================

    /**
     * 把通知卡片里显示的待办标题压缩成不超过 12 字的短语，保留事项、时间和地点。
     *
     * 严格口径：
     * - 只用于通知展示，调用方不得把结果写回数据库（原文仍在库里）；
     * - 用户手动决定的 AI 路径：不受后台每日 55 次 / 间隔 / 熔断限制；
     * - 无 Key（!config.isReady()）直接 callback(emptyMap())，绝不联网；
     * - 外发前逐条 [DataSanitizer.sanitize]，返回时按输入原 raw 标题映射；
     * - 任何失败都 callback(emptyMap())，原因写入 [lastError]，日志用 [Privacy.mask] 脱敏。
     */
    fun shortenTitles(titles: List<String>, callback: (Map<String, String>) -> Unit) {
        if (!config.isReady()) {
            callback(emptyMap())
            return
        }
        // 去重、最多 8 条；缓存 key 用原文标题，外发内容单独脱敏，保证能映射回调用方
        val rawList = titles.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(8)
        if (rawList.isEmpty()) {
            callback(emptyMap())
            return
        }
        val safeList = rawList.map { DataSanitizer.sanitize(it) }

        executor.execute {
            var conn: HttpURLConnection? = null
            try {
                val numbered = safeList.mapIndexed { index, text -> "${index + 1}. $text" }
                    .joinToString("\n")
                val prompt = """
把每条待办标题压缩成不超过12个字的短语，保留事项、时间和地点，只输出 JSON 数组，顺序与输入一致，不要解释。
$numbered
                """.trimIndent()
                val body = JSONObject().apply {
                    put("model", config.requestModel())
                    put("messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", prompt)
                    ))
                    put("temperature", 0.0)
                    // v8.12.1 血泪坑：DeepSeek 默认思考会吃光 max_tokens，导致 HTTP 200 但 content 为空。
                    // 必须走这里关思考 + 提高上限，否则精简结果永远拿不到。
                    applyOutputBudget(this)
                }.toString()

                val connection = URL(config.endpoint()).openConnection() as HttpURLConnection
                conn = connection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                connection.doOutput = true
                connection.connectTimeout = 8000
                connection.readTimeout = 15000
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = connection.responseCode
                if (code !in 200..299) {
                    fail("精简标题接口返回 $code：请检查服务商、Key 与模型配置")
                    callback(emptyMap())
                    return@execute
                }
                val resp = connection.inputStream.bufferedReader().use { it.readText() }
                val choices = JSONObject(resp).optJSONArray("choices")
                if (choices == null || choices.length() == 0) {
                    fail("精简标题返回缺少 choices")
                    callback(emptyMap())
                    return@execute
                }
                var text = choices.getJSONObject(0).optJSONObject("message")?.optString("content").orEmpty()
                if (text.isBlank()) {
                    fail("精简标题返回 content 为空（模型未输出内容）")
                    callback(emptyMap())
                    return@execute
                }
                if (text.startsWith("```")) {
                    text = text.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("\\s*```$"), "")
                        .trim()
                }
                val arr = try {
                    JSONArray(text)
                } catch (e: Exception) {
                    fail("精简标题返回不是 JSON 数组：${e.javaClass.simpleName}")
                    callback(emptyMap())
                    return@execute
                }
                val result = LinkedHashMap<String, String>()
                for (i in rawList.indices) {
                    val short = if (i < arr.length()) arr.optString(i).trim().take(12) else ""
                    if (short.isNotEmpty()) result[rawList[i]] = short
                }
                lastError = ""
                if (result.isEmpty()) {
                    fail("精简标题返回为空映射")
                    callback(emptyMap())
                } else {
                    callback(result)
                }
            } catch (e: Exception) {
                fail("精简标题调用异常：${e.javaClass.simpleName}")
                Log.w(TAG, "精简标题失败：${Privacy.mask(e.message.orEmpty())}")
                callback(emptyMap())
            } finally {
                conn?.disconnect()
            }
        }
    }

    /** HTTP 非 2xx：401/402/404/429 给具体语义；错误 body 脱敏后截断到 300 字以内 */
    private fun describeVisionHttpError(code: Int, rawBody: String): String {
        val prefix = when (code) {
            401 -> "接口返回 401：API Key 无效或已过期（请重新粘贴 Key）"
            402 -> "接口返回 402：账户余额不足或套餐额度用尽"
            404 -> "接口返回 404：视觉模型名 / 接入点不存在（检查服务商与视觉模型配置）"
            429 -> "接口返回 429：请求过于频繁或额度用尽（稍后重试）"
            else -> "接口返回 $code：请检查服务商、Key 与视觉模型配置"
        }
        // v8.14.13：服务端错误体可能回显用户上传的待办正文，只保留长度用于诊断，绝不回显原文。
        val hint = if (rawBody.isBlank()) "" else "（服务端返回 ${rawBody.length} 字，已脱敏）"
        return prefix + hint
    }

    /** 任何要展示给用户或写日志的服务端文本都先脱敏，绝不回显 Key */
    private fun maskSecret(text: String): String {
        var out = text
        val key = config.apiKey
        if (key.length >= 4) out = out.replace(key, "sk-***")
        return out.replace(
            Regex("(sk-[A-Za-z0-9_-]{4})[A-Za-z0-9_-]+", RegexOption.IGNORE_CASE), "$1***"
        )
    }

    /** 网络 / JSON 异常按用户可操作的方式分类 */
    private fun classifyVisionException(e: Exception): String = when (e) {
        is SocketTimeoutException -> "网络超时：连接或读取超时（检查网络后重试）"
        is UnknownHostException -> "网络异常：域名解析失败（检查网络 / DNS）"
        is JSONException -> "识图返回解析失败：服务端返回不是合法 JSON"
        is IOException -> "网络 I/O 异常：${e.javaClass.simpleName}（检查网络或代理）"
        else -> {
            val detail = Privacy.mask(e.message)
            "识图调用异常：${e.javaClass.simpleName}（$detail）"
        }
    }

    /**
     * v8.12.0：识图一键自检。用代码画一张内置样图（含事务/时间/地点），
     * 走与真实识图**完全相同**的请求链路：同一端点、同一视觉模型、同一 data URL、
     * 同一提示词、同一失败诊断。模型正常返回即算「接口连通」（哪怕判 hasTodo=false）。
     * 结论文本绝不含 Key，只含 [AiConfig.visionSummary] 的描述。
     * 手动路径不受后台额度 / 间隔 / 熔断限制。
     */
    fun testVisionConnection(callback: (String) -> Unit) {
        // v8.12.0 修正：识图只要求 Key 可用，绝不要求「AI 兜底主开关」enabled
        val precheck = config.imageKeyReadyReason()
        val summary = config.visionSummary()
        if (precheck.isNotBlank()) {
            callback("❌ 识图自检未开始：$precheck（当前链路：$summary）")
            return
        }
        val sample = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sample)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            textSize = 36f
        }
        canvas.drawText("12月3日 19:00", 40f, 90f, paint)
        canvas.drawText("高数期末考试", 40f, 160f, paint)
        canvas.drawText("地点：三教301", 40f, 230f, paint)
        recognizeImageDetailed(sample) { result, error ->
            val text = if (error.isBlank() && result != null) {
                if (result.hasTodo) {
                    "✅ 识图接口连通（$summary）。内置样图已识别到「${result.title}」，说明图片理解与 JSON 解析都正常。"
                } else {
                    "✅ 识图接口连通（$summary）。内置样图本次被模型判为「无待办」，但接口调用与解析正常，识图功能可用。"
                }
            } else {
                "❌ 识图自检失败（$summary）：$error"
            }
            callback(text)
        }
    }

    /** 压缩到最长边 1280 / JPEG 80，控制上传体积（原图不被修改） */
    private fun compressForUpload(source: Bitmap): ByteArray {
        val maxSide = 1280
        val w = source.width
        val h = source.height
        val ratio = if (max(w, h) <= maxSide) 1f else maxSide.toFloat() / max(w, h).toFloat()
        val scaled = if (ratio == 1f) source else Bitmap.createScaledBitmap(
            source, max(1, (w * ratio).toInt()), max(1, (h * ratio).toInt()), true
        )
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }

    /** 识图提示词：输出字段与 AiTodoResult 完全对齐，供预览弹窗直接回填 */
    private fun buildVisionPrompt(): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
        return """
你是大学生事务识图助手。请从图片中找出需要去做的事项（海报/通知/截图/白板/课表均可），整理成规范结构。
当前日期：$today（所有相对时间以这天为锚点换算成具体日期）。
只返回严格 JSON，不要解释文字：
{"hasTodo":true,"title":"简短事项标题","taskType":"general","priority":"low","dueAt":"","location":"","description":"","isSchedule":true}
字段规则：
- hasTodo：图片里没有任何要做的事（纯风景/人像/广告无事务）时返回 false；有考试/作业/会议/签到/报名/截止/日程安排等事务时返回 true。
- title：不超过 20 字的简短标题；图片文字照原意概括，不要臆造。
- dueAt：ISO8601（yyyy-MM-ddTHH:mm:ss）；只给日期用 09:00，写「截止X日」用 23:59；没有时间填空字符串，绝不编造。
- isSchedule：dueAt 非空填 true，否则 false。
- location：教室/会议室/图书馆/线上会议号等，没有填空字符串。
- description：一句话说明（做什么、带什么、注意什么），用自己的话，不照抄长段原文。
- taskType：checkin / homework / exam / reply / general；priority：high / mid / low。
        """.trimIndent()
    }

    /**
     * v8.14.12：识图「多事项」提示词——一张图里的事项拆成数组，逐条由 AI 分类。
     * 分类与时间语义完全由模型判断，禁止本地硬规则。旧单条提示词 buildVisionPrompt 不动。
     */
    private fun buildVisionMultiPrompt(): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
        return """
你是大学生事务识图助手。图片里可能有多个要做的事项（海报/通知/截图/白板/课表/作业清单均可），请逐一找出来，整理成数组。
当前日期：$today（所有相对时间以这天为锚点换算成具体日期）。
只返回严格 JSON 数组，不要解释文字，不要 markdown 代码块：
[
  {"category":"exam","title":"高数期末考试","priority":"high","startAt":"2026-12-10T09:00:00","deadline":"","location":"三教301","description":"带上准考证和计算器","isSchedule":true},
  {"category":"homework","title":"线代第3次作业","priority":"mid","startAt":"","deadline":"2026-12-12T23:59:00","location":"","description":"完成课后习题1-10并提交到学习通","hasPeerReview":true,"isSchedule":true},
  {"category":"peer_review","title":"线代作业互评","priority":"mid","startAt":"","deadline":"2026-12-14T23:59:00","location":"","description":"这是《线性代数》第3次作业的互评环节，需点评2位同学","isSchedule":true}
]
字段规则：
- 图片里没有任何要做的事（纯风景/人像/无事务广告）返回 []；最多输出 10 条。
- title：每条不超过 20 字，照图片原意概括，不要臆造。
- category（必须由你判断，四选一）：
  · exam=考试/测验/期中期末/监考；标题是「成绩/分数/排名/已公布」的查分通知不算考试，归 general；
  · homework=作业/论文/报告/实验/练习/复习等有截止时间的学习任务；
  · peer_review=互评/同伴评审环节（大学慕课常见）；description 必须写清是哪个作业/课程的互评；
  · general=会议/签到/报名/讲座/其他事务。
- startAt：开始时间（考试开考时间），ISO8601 yyyy-MM-ddTHH:mm:ss；考试必填，其他可空。
- deadline：截止时间（作业/互评的 deadline），ISO8601；作业/互评必填；只给日期用 23:59；可空。
- isSchedule：startAt 或 deadline 任一非空填 true，都空填 false。
- location：教室/会议室/图书馆/线上会议号等，没有填空字符串。
- description：一句话说明，用自己的话；peer_review 务必写清来源作业。
- hasPeerReview：仅 homework 用。若这条作业本身还包含互评/同伴评审环节（大学慕课常见，如"提交后需点评2位同学"），填 true，APP 会在该作业截止后自动生成一条互评待办；不要再为这个互评环节单独输出一条 peer_review。只有图片里独立列出、单独截止的互评任务才按 peer_review 输出。其余 homework 填 false。
- priority：high / mid / low。
        """.trimIndent()
    }

    private fun recognizeInternal(
        content: String,
        callback: (AiTodoResult?) -> Unit,
        batchMode: Boolean,
        enforceQuota: Boolean
    ) {
        if (!config.isReady()) {
            callback(null)
            return
        }
        executor.execute {
            try {
                callback(callApi(content, batchMode, enforceQuota = enforceQuota))
            } catch (e: Exception) {
                callback(null)
            }
        }
    }

    private fun callApi(
        content: String,
        batchMode: Boolean = false,
        organizeMode: Boolean = false,
        enforceQuota: Boolean = false
    ): AiTodoResult? {
        // v8.5：发给 AI 前先脱敏。buildPrompt 本身与提示词文本一字不改，
        // 仅把入参换成脱敏结果，「明天19点 / 三教301 / 交高等数学作业」等识别线索原样保留。
        // v8.6：手动 / 自动两条路径都必须脱敏，此处无条件执行，绝不受 enforceQuota 影响。
        val safeContent = DataSanitizer.sanitize(content)

        // v8.6：只有**后台自动兜底**才检查配额 / 间隔 / 熔断；用户手动点的
        // AI 整理 / 复核 / 批量审核 enforceQuota=false，可无限次使用。
        // 不允许时静默返回 null，不抛异常、不回调错误，也不计入失败（避免被无权调用拖进熔断）。
        if (enforceQuota) {
            val (allowed, why) = config.aiCallAllowed()
            if (!allowed) {
                fail("调用受限：$why")
                return null
            }
        }

        var conn: HttpURLConnection? = null
        var success = false
        try {
            val body = JSONObject().apply {
                put("model", config.requestModel())
                put("messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", buildPrompt(safeContent, batchMode, organizeMode))
                ))
                put("temperature", 0.1)
                // v8.12.1：同识图——DeepSeek 默认思考会吃光 500 token，导致 200 但 content 为空。
                applyOutputBudget(this)
            }.toString()

            val connection = URL(config.endpoint()).openConnection() as HttpURLConnection
            conn = connection
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
            connection.doOutput = true
            connection.connectTimeout = 8000
            connection.readTimeout = 15000
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code !in 200..299) {
                fail(when (code) {
                    401 -> "接口返回 401：API Key 无效或已过期（请重新粘贴 Key）"
                    402 -> "接口返回 402：账户余额不足"
                    404 -> "接口返回 404：模型名不存在（请检查模型 ID / 接入点）"
                    429 -> "接口返回 429：请求过于频繁或额度用尽"
                    else -> "接口返回 $code：请检查服务商、Key 与模型配置"
                })
                return null
            }
            val resp = connection.inputStream.bufferedReader().use { it.readText() }

            val choices = JSONObject(resp).optJSONArray("choices") ?: run {
                fail("返回内容不含结果（模型名或接口可能不匹配）"); return null
            }
            if (choices.length() == 0) {
                fail("返回结果为空"); return null
            }
            val text = choices.getJSONObject(0).optJSONObject("message")?.optString("content")
            if (text.isNullOrBlank()) {
                fail("返回结果内容为空"); return null
            }
            val result = parseModelOutput(text) ?: run {
                fail("返回结果不是预期的 JSON 格式"); return null
            }

            success = true
            lastError = ""
            return result
        } catch (e: Exception) {
            // 网络异常 / JSON 解析失败统一走 finally 里的失败记账
            fail("网络或连接异常：${e.javaClass.simpleName}")
            return null
        } finally {
            conn?.disconnect()
            // v8.6：配额记账只属于自动兜底路径；手动无限次调用既不消耗额度，也不触发熔断。
            // 成功/失败统一收口，任何失败路径（非 2xx、空串、解析失败、异常）都不会漏记。
            if (enforceQuota) {
                if (success) config.noteAiSuccess() else config.noteAiFailure()
            }
        }
    }

    /** 提示词：要求模型只返回严格 JSON，避免解析失败产生费用却拿不到结果 */
    private fun buildPrompt(content: String, batchMode: Boolean = false, organizeMode: Boolean = false): String {
        // v6.0：告诉模型「今天」是哪天，才能把「明天 / 下周三」等相对时间换算成准确的 ISO 日期
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
        // v6.1：整理模式——输入已是一条待办/日程，不判断要不要做，只把字段整理规范。
        // v6.3：加入「周几第几节」换算、地点识别、有/无时间自动分流到日程/待办。
        if (organizeMode) {
            val weekdayName = SimpleDateFormat("EEEE", Locale.CHINA).format(Date())
            return """
你是大学生事务整理助手。下面是一条已确认要做的事项（可能来自课程群/通知/待办），请把它整理成规范结构。
不要判断是否要做（它已确定要做），hasTodo 固定返回 true。
当前日期：$today（$weekdayName）。所有相对时间都以这天为锚点换算，绝不要把「明天/周二」这类原话直接写进 dueAt。
仅返回 JSON，不要任何解释文字，格式：
{"hasTodo":true,"title":"简短事项标题","taskType":"general","priority":"low","dueAt":"","location":"","description":"","isSchedule":true}
字段规则：
- title：概括成简短清楚的标题（不超过 20 字），例如「高等数学期末考试」「线代课调课到周一」。若原文是调课/改时间（如「周二的课改到周一」），标题要体现调整后的安排。
- dueAt：整理成 ISO8601（yyyy-MM-ddTHH:mm:ss），换算规则见下方【时间换算】。原文没有任何可用时间线索时填空字符串，绝不编造。
- isSchedule：dueAt 非空（有明确时间）填 true → 生成日程；dueAt 为空（没有时间）填 false → 生成待办。二者必须一致。
- location：整理后的简短地点（教学楼+教室号/会议室/图书馆/线上会议号），没有就填空字符串。例如「三教301」「一教A203」「腾讯会议 123-456」。
- description：把内容整理成一句话说明（做什么、带什么、注意什么），用你自己的话，简短清楚，不照抄原文、不重复 title。
- taskType：checkin / homework / exam / reply / general；调课/上课/签到归 checkin，考试归 exam，交作业归 homework，其余 general。
- priority：high / mid / low；考试、明天就截止的作业为 high，其余 mid/low。

【时间换算】（学生场景，务必换算成具体日期时间）
1. 相对日：今天/明天/后天/大后天，以当前日期为准加对应天数。
2. 周几：周一~周日、下周三。以当前日期所在周为基准取最近的那个周几；若写明「下周」则取下一周的周几。例如当前是 2026-11-22(周日)，「周一」= 2026-11-23，「下周三」= 2026-12-02。
3. 第几节课（按国内高校通用节拍换算为开始时间；若原文给了具体钟点，以原文为准）：
   - 第1-2节 → 08:00；第3-4节 → 10:00；第5-6节 → 14:00；第7-8节 → 16:00；第9-10节 → 19:00
   - 单个节次也按其所属节拍：第5节→14:00，第6节→14:00（与第5节同一大节）。（第6节严格是14:50，但作为日程开始时间取所在大节的 14:00 即可）
   - 「第五、六节」「5-6节」「第5、6节」都表示 14:00 开始的大节。
4. 调课/改时间：如「把周二的第五六节改到周一」→ 取调整后的时间，即周一的 14:00，换算成具体日期时间；标题也要反映调课后的安排。若有「原时间/改到/调到/换成」多个时间，一律取「改到/调到/换成」之后的那个。
5. 具体钟点：晚上7点→19:00，下午3点半→15:30，上午10点→10:00；「19:00」「周三 19:00-21:00」取开始时间。
6. 若只给了日期没给钟点，dueAt 用当天 09:00；若给了「截止XX日」用该日期 23:59。

待整理的内容：
$content
        """.trimIndent()
        }
        val opening = if (batchMode) {
            """
你是手机通知批量归类助手。下面是一批历史通知中的一条，请判断它是否是一件需要用户去做的事。
关键：不要只看关键词，要结合整句语境判断它到底是不是真要去做的事。纯闲聊、广告、结果告知、设备反馈要判 false。
"""
        } else {
            """
你是手机通知待办识别助手。本地规则发现这条通知【含学习/事务关键词，但按语境判为不用做】，拿不准，请你复核。
关键：不要只看关键词，要结合关键词前后的整句语境判断它到底是不是真要去做的事。
"""
        }
        return """
$opening
当前日期：$today（换算相对时间时以这天为准，周一起算按中国习惯）
- 例：「期中考试成绩统计」「成绩已公布，请查收」含「考试/成绩」，但只是结果告知，hasTodo=false。
- 例：「请于明天提交作业」「明天下午考试，记得复习」是真实待办，hasTodo=true。
${if (batchMode) "- 批量归类按通知本身判断，宁可保守：拿不准的闲聊判 false，明确的待办判 true。\n" else "- 拿不准时宁可判 true 让用户看到，也别漏掉重要事项；但纯结果告知/闲聊/广告/设备反馈要判 false。\n"}
仅返回 JSON，不要任何解释文字，格式：
{"hasTodo":true,"title":"简短事项标题","taskType":"general","priority":"low","dueAt":"","location":"","description":"","isSchedule":true}
字段规则：
- hasTodo：闲聊/广告/纯资讯为 false；考试、作业、签到、复习、资料整理、待阅读、需要回复等为 true
- taskType：checkin / homework / exam / reply / general
- priority：high / mid / low
- dueAt：有明确时间填 ISO8601（yyyy-MM-ddTHH:mm:ss），没有填空字符串。相对时间（明天/后天/周几/下周X）要结合当前日期换算成具体日期时间，不要把「明天」这种原话直接写进 dueAt
- location：整理后的简短地点（教学楼/教室/会议室/图书馆/线上会议号等），没有明确地点填空字符串。把零散的地址信息归纳成一句干净地点，不要把整条通知原文塞进来
- description：把这条通知**整理后**的一句话内容说明（做什么、注意什么、要带什么），用你自己的话概括，简短清楚；不要照抄原通知原文，不要重复 title。例如原文「请大家于12月25日19点在三教301参加高数期末复习，带好计算器」→ description 填「参加高数期末复习，需带计算器」
- isSchedule：dueAt 非空（有明确时间）填 true，dueAt 为空填 false

【时间换算补充】（学生场景）
- 第几节课换算开始时间：第1-2节→08:00，第3-4节→10:00，第5-6节→14:00，第7-8节→16:00，第9-10节→19:00；「第五、六节」「5-6节」=14:00。
- 调课/改时间（「周二的课改到周一」「调到周三第3节」）取调整后的时间；周几以当前日期所在周换算成具体日期，写明「下周」取下一周。
- 有具体钟点以原文为准（晚上7点→19:00，下午3点半→15:30）；只给日期没钟点用 09:00，「截止X日」用 23:59。

严格防误判规则（务必遵守）：
1. 「填成绩/录入成绩/上报成绩/提交成绩」是填报事务，不是考试：hasTodo 可为 true，但 taskType 必须是 general，绝不能标 exam。只有明确「参加考试/考试时间/考场/监考/期末考/测验」才算 exam。
2. 设备或系统自动反馈（充电完成、请及时拔电源、电量充满、蓝牙/WiFi已连接、下载完成、骚扰拦截等）不算待办：hasTodo 必须为 false，即使里面有「请及时/记得」等字眼。
3. 群聊里 @ 了别人但没有 @用户本人（你本人）的消息不要生成待办：hasTodo 为 false；@全体成员/@所有人 或明确 @你本人 的才按内容判断。
通知内容：
$content
    """.trimIndent()
    }

    /** 容错解析：剥掉模型可能带的 ```json 代码块标记 */
    private fun parseModelOutput(text: String): AiTodoResult? {
        var s = text.trim()
        if (s.startsWith("```")) {
            s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*```$"), "")
                .trim()
        }
        val obj = try {
            JSONObject(s)
        } catch (e: Exception) {
            return null
        }
        if (!obj.optBoolean("hasTodo", false)) return AiTodoResult(false)

        val title = obj.optString("title", "").trim().take(40)
        if (title.isEmpty()) return null

        val rawType = obj.optString("taskType", "general")
        val taskType = if (rawType in setOf(
                TaskType.CHECKIN, TaskType.HOMEWORK, TaskType.EXAM, TaskType.REPLY
            )) rawType else TaskType.GENERAL

        val rawPriority = obj.optString("priority", "low")
        val priority = if (rawPriority in setOf(Priority.HIGH, Priority.MID))
            rawPriority else Priority.LOW

        // v6.0：AI 整理后的地点与说明，写进日程 / 系统日历，取代原通知原文
        val location = obj.optString("location", "").trim().take(80)
        val description = obj.optString("description", "").trim().take(160)

        // v6.3：整理模式的日程/待办分流。只有 dueAt 非空才允许 isSchedule=true，
        // 避免模型漏判导致「没时间却写成日程」。
        val dueAt = obj.optString("dueAt", "").trim()
        val isSchedule = obj.optBoolean("isSchedule", dueAt.isNotBlank()) && dueAt.isNotBlank()
        return AiTodoResult(
            true, title, taskType, priority, dueAt,
            location, description, isSchedule
        )
    }

    /**
     * v8.14.12：容错解析多事项数组。兼容三种模型习惯：JSON 数组 / 单对象（包装成1条）/ 带 ```json 代码块。
     * 过滤无效项、category 白名单兜底、最多 10 条。返回空列表表示「成功但无事项」。
     */
    private fun parseMultiModelOutput(text: String): List<AiVisionItem> {
        var s = text.trim()
        if (s.startsWith("```")) {
            s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*```$"), "")
                .trim()
        }
        val array = try {
            JSONArray(s)
        } catch (e: Exception) {
            // 模型偶尔仍返回单个对象（旧习惯）→ 包装成单元素数组，不报错
            try {
                JSONArray().put(JSONObject(s))
            } catch (e2: Exception) {
                return emptyList()
            }
        }
        val allowed = setOf(TaskType.EXAM, TaskType.HOMEWORK, TaskType.PEER_REVIEW, TaskType.GENERAL)
        val result = mutableListOf<AiVisionItem>()
        for (i in 0 until array.length()) {
            if (result.size >= 10) break
            val o = try {
                array.optJSONObject(i) ?: continue
            } catch (e: Exception) {
                continue
            }
            // 兼容旧字段：hasTodo=false 过滤（新协议无 hasTodo 时默认视为 true）
            if (o.has("hasTodo") && !o.optBoolean("hasTodo", false)) continue
            val title = o.optString("title", "").trim().take(40)
            if (title.isEmpty()) continue
            var category = o.optString("category", "").trim().lowercase(Locale.CHINA)
            if (category.isEmpty()) {
                // 兼容模型只给旧 taskType 字段的情况
                category = o.optString("taskType", "").trim().lowercase(Locale.CHINA)
            }
            // 互评别名兼容
            if (category == "peer" || category == "peerreview" || category == "互评") {
                category = TaskType.PEER_REVIEW
            }
            if (category !in allowed) category = TaskType.GENERAL
            val rawPriority = o.optString("priority", Priority.LOW).trim().lowercase(Locale.CHINA)
            val priority = if (rawPriority in setOf(Priority.HIGH, Priority.MID)) rawPriority else Priority.LOW
            val startAt = o.optString("startAt", "").trim()
            val deadline = o.optString("deadline", "").trim()
            val startISO = if (startAt.isEmpty()) "" else startAt
            val deadlineISO = if (deadline.isEmpty()) "" else deadline
            result.add(AiVisionItem(
                category = category,
                title = title,
                priority = priority,
                startAt = startISO,
                deadline = deadlineISO,
                location = o.optString("location", "").trim().take(80),
                description = o.optString("description", "").trim().take(160),
                isPeerReview = category == TaskType.PEER_REVIEW,
                hasPeerReview = o.optBoolean("hasPeerReview", false),
                isSchedule = o.optBoolean("isSchedule", startISO.isNotBlank() || deadlineISO.isNotBlank())
                    && (startISO.isNotBlank() || deadlineISO.isNotBlank())
            ))
        }
        return result
    }

    // ==================================================================
    // v8.7 时间变更——AI 二次确认
    // ==================================================================

    /**
     * v8.7：让 AI 只回答一个问题——「新通知是不是旧事项的同一件事、只是时间改期」。
     *
     * 设计约束（严格遵守用户拍板的双确认路线）：
     * - 只在 TimeChangeDetector 本地严格筛出唯一候选后才调用，AI 不做大海捞针；
     * - 走与兜底识别完全相同的脱敏 / 每日配额 / 间隔 / 熔断链路，后台自动行为必须限流；
     * - 提示词要求「严格、倾向否」，且只返回布尔，绝不让 AI 输出或改写标题——
     *   标题与时间一律以新通知的本地解析结果为准；
     * - 网络/Key/额度/解析异常统一回调 null，由调用方按「本地高置信降级」处理。
     *
     * @return true=AI 确认是同一件事的改期；false=AI 明确否定；null=无法判断
     */
    fun confirmTimeChange(
        oldTitle: String, oldTime: String, newContent: String, newTime: String,
        callback: (Boolean?) -> Unit
    ) {
        if (!config.isReady()) {
            callback(null)
            return
        }
        val payload = listOf(
            "旧事项标题：$oldTitle",
            "旧时间：${TimeUtil.display(oldTime).ifBlank { oldTime }}",
            "新通知内容：$newContent",
            "新时间：${TimeUtil.display(newTime).ifBlank { newTime }}"
        ).joinToString("\n")

        executor.execute {
            // 与 callApi 同一条脱敏网关：手机号/证件号/邮箱/账号/密码等先剔除再外发
            val safePayload = DataSanitizer.sanitize(payload)
            // 后台自动确认属于自动 AI 行为：受每日配额 / 间隔 / 熔断保护。
            // 准入检查必须在 try 之外：被拒时 labeled return 不会进入 finally，
            // 与 callApi「不允许时不计入失败」的契约保持一致（否则间隔/上限/熔断拒绝
            // 会被误记一次失败，连续 3 次反而真触发熔断并改写 last_call_ms 拖延恢复）。
            val (allowed, _) = config.aiCallAllowed()
            if (!allowed) {
                callback(null)
                return@execute
            }
            var conn: HttpURLConnection? = null
            var success = false
            try {
                val body = JSONObject().apply {
                    put("model", config.requestModel())
                    put("messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", buildConfirmPrompt(safePayload))
                    ))
                    put("temperature", 0.0)
                    put("max_tokens", 64)
                }.toString()

                val connection = URL(config.endpoint()).openConnection() as HttpURLConnection
                conn = connection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
                connection.doOutput = true
                connection.connectTimeout = 8000
                connection.readTimeout = 15000
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = connection.responseCode
                if (code !in 200..299) return@execute
                val resp = connection.inputStream.bufferedReader().use { it.readText() }
                val choices = JSONObject(resp).optJSONArray("choices") ?: return@execute
                if (choices.length() == 0) return@execute
                val text = choices.getJSONObject(0).optJSONObject("message")?.optString("content")
                    ?: return@execute
                if (text.isBlank()) return@execute

                val answer = parseConfirmOutput(text)
                success = answer != null
                callback(answer)
            } catch (e: Exception) {
                callback(null)
            } finally {
                conn?.disconnect()
                // 成功/失败统一记账，规则与 callApi 的自动兜底路径一致
                if (success) config.noteAiSuccess() else config.noteAiFailure()
            }
        }
    }

    /** 专用提示词：只判「是不是同一件事的改期」，严格倾向否，绝不返回标题 */
    private fun buildConfirmPrompt(safePayload: String): String = """
你是「通知时间变更」二次确认助手。只判断【新通知】是不是【旧事项】的同一件事、只是时间改期。
严格规则（任一条不满足就回答 false）：
1. 科目/课程名、单元章节号、地点、任务类型、具体对象必须完全一致；换科目、换单元号、换地点一律 false。
2. 除时间表述外，核心事件必须一致；新增了另一个不同事项、或内容与旧事项无关一律 false。
3. 只回答 JSON，不解释、不输出标题、不输出时间：{"same":true} 或 {"same":false}
4. 拿不准一律回答 false。

$safePayload
    """.trimIndent()

    /** 容错解析：剥代码块标记 → 优先 JSON → 再退化为正则，失败返回 null */
    private fun parseConfirmOutput(text: String): Boolean? {
        var s = text.trim()
        if (s.startsWith("```")) {
            s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*```$"), "")
                .trim()
        }
        val obj = try {
            JSONObject(s)
        } catch (e: Exception) {
            null
        }
        if (obj != null && obj.has("same")) return obj.optBoolean("same")
        val m = Regex("\"same\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE).find(s)
            ?: return null
        return m.groupValues[1].equals("true", ignoreCase = true)
    }

    companion object {
        private const val TAG = "AiClient"
    }
}
