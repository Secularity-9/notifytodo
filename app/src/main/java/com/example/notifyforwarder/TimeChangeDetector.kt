package com.example.notifyforwarder

import java.util.Locale
import kotlin.math.min

/**
 * v8.7 通知时间变更——【纯本地严格候选筛选】。
 *
 * 用户场景：同一来源先发「高等数学作业周三8点截止」，后又发一条内容几乎相同、
 * 只是时间改成「周四8点」的通知。本类负责在第一阶段用极保守的本地规则筛出
 * 唯一候选；随后由 AiClient.confirmTimeChange 做第二阶段 AI 二次确认，
 * 两者都同意才允许 TimeChangeApplier 真正改动待办/日程/系统日历。
 *
 * 【绝不重蹈 v8.6 覆辙的核心约束】
 * 1. 区分性实体（科目 / 单元章节号 / 具体地点）只要一边给出且互斥，立即否决，
 *    绝不合并、绝不改时间——「大学英语第3单元测验」与「线性代数第3、4单元测验」
 *    在这里就被拦死。
 * 2. 复用 LearningEngine 的实体门禁 + 共同 bigram 门禁 + 相似度口径，
 *    不另写一套判定逻辑，避免两套规则漂移。
 * 3. 只认 pending 且未删除、且带 dueAt 的待办；已完成 / 闲聊 / 无时间一律不处理。
 * 4. 本类只输出「是不是同一件事 + 旧/新时间」判断，标题永远取新通知解析结果，
 *    绝不返回旧标题去覆盖新通知内容。
 */
object TimeChangeDetector {

    /**
     * 本地筛选命中的时间变更候选。前四个字段与系统设计一致；
     * 后四个字段仅用于「AI 不可用时的高置信降级」与可解释日志。
     */
    data class TimeChangeMatch(
        val todo: TodoRecord,
        val oldTime: String,
        val newTime: String,
        val newTitle: String,
        /** 旧标题（仅用于撤销回写与留痕，绝不用于覆盖新通知标题） */
        val oldTitle: String = "",
        /** 本地严格判定的相似度（0..1） */
        val score: Float = 0f,
        /** 来源是否精确一致（APP + 人/群） */
        val sourceExact: Boolean = true,
        /** 去掉时间表述后核心事件文本是否完全一致 */
        val coreExact: Boolean = false
    ) {
        /**
         * AI 未配置 / 调用失败时是否允许「本地高置信单独决策」。
         * 条件刻意极严：相似度必须再高一档，且来源精确一致、核心事件文本完全一致。
         */
        val canLocalDecide: Boolean
            get() = score >= LOCAL_ONLY_THRESHOLD && sourceExact && coreExact
    }

    /** 常规本地候选门槛：通过实体/bigram 门禁后再要求这个加权覆盖率 */
    private const val SAME_EVENT_THRESHOLD = 0.50f
    /** AI 不可用时的降级门槛，明显高于常规门槛（保守优先，宁可新建也不误合并） */
    private const val LOCAL_ONLY_THRESHOLD = 0.78f
    /** 两个候选分数差小于该值视为「分不清」，直接放弃（不猜） */
    private const val AMBIGUOUS_GAP = 0.03f

    /**
     * 从本地待办里筛出唯一的时间变更候选。
     *
     * @param content 新通知正文（用于核心事件比对，带原始时间表述）
     * @param sourceApp 新通知来源 APP（与 TodoRecord.sourceApp 精确比较）
     * @param newTime 新通知解析出的 ISO 时间
     * @param newTitle 新通知解析出的标题（含新时间），始终作为变更后的标题
     * @param db 本地数据库
     * @param sender 新通知的发送人/群名；两边都已知时必须一致（可选参数，兼容 5 参调用）
     */
    fun detect(
        content: String,
        sourceApp: String,
        newTime: String,
        newTitle: String,
        db: AppDatabase,
        sender: String = ""
    ): TimeChangeMatch? {
        // 硬门槛：新通知必须有明确时间，且标题非空；无时间的变更一律不动
        if (newTime.isBlank() || newTitle.isBlank() || content.isBlank()) return null
        if (sourceApp.isBlank()) return null

        val newCore = coreEvent(content)
        val newTitleCore = coreEvent(newTitle)
        if (newCore.isBlank() && newTitleCore.isBlank()) return null

        // 只取 pending + 未删除（queryTodos 已过滤 deleted=0）+ 有 dueAt 的待办
        val candidates = db.queryTodos(TodoStatus.PENDING, limit = 300)
            .filter { it.dueAt.isNotBlank() && it.sourceApp == sourceApp }

        var best: TimeChangeMatch? = null
        var secondScore = -1f

        for (todo in candidates) {
            // 时间没变就不是改期（同一条通知重复 post 也走这里被挡掉）
            if (todo.dueAt == newTime) continue

            // 取原通知正文比对更纯粹：待办标题是精简版，容易丢失核心修饰词。
            val sourceNotification = if (todo.sourceNotificationId > 0L) {
                db.queryNotificationById(todo.sourceNotificationId)
            } else null
            val oldText = sourceNotification?.content?.takeIf { it.isNotBlank() } ?: todo.title
            val oldSender = sourceNotification?.sender.orEmpty()

            // 同一来源的人/群：两边都已知时必须一致，未知时保守放行（靠 APP 来源兜底）
            val senderExact = oldSender.isNotBlank() && sender.isNotBlank() && oldSender != sender
            if (senderExact) continue

            // 门禁①：区分性实体冲突（科目 / 单元号 / 地点）——v8.6 严重 bug 的第一道防线。
            // 正文与标题两侧都查，任何一侧冲突都直接否决。
            if (LearningEngine.hasEntityConflict(oldText, content)) continue
            if (LearningEngine.hasEntityConflict(todo.title, newTitle)) continue

            // 门禁②/③：共同 bigram 数量与占比 + 严格相似度（复用 LearningEngine 同款口径）。
            // 必须「正文对正文」和「标题对标题」都过，防止只有一侧像就误合并。
            val verdictContent = LearningEngine.isSameEventDetailed(oldText, content)
            val verdictTitle = LearningEngine.isSameEventDetailed(todo.title, newTitle)
            if (!verdictContent.same || !verdictTitle.same) continue
            val score = min(verdictContent.score, verdictTitle.score)

            // 旧时间 / 新时间都必须非空且不同（前面已由 dueAt 过滤 + 入参校验保证）
            val match = TimeChangeMatch(
                todo = todo,
                oldTime = todo.dueAt,
                newTime = newTime,
                newTitle = newTitle,
                oldTitle = todo.title,
                score = score,
                sourceExact = todo.sourceApp == sourceApp && !senderExact,
                coreExact = normalizeCore(newCore) == normalizeCore(coreEvent(oldText)) ||
                    normalizeCore(newTitleCore) == normalizeCore(coreEvent(todo.title))
            )

            if (best == null || score > best.score + 1e-6f) {
                if (best != null) secondScore = best.score
                best = match
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        // 多个候选都像 → 分不清是谁改期，宁可不改（保守，绝不猜）
        if (best != null && secondScore >= 0f && best.score - secondScore < AMBIGUOUS_GAP) return null
        return best
    }

    /**
     * 去掉时间表述，只留「核心事件」，用于严格比对。
     * 注意：这里只删时间，不删科目/单元号/地点——那些是区分性实体，
     * 必须原样留给 LearningEngine 的实体门禁去判冲突。
     */
    private fun coreEvent(text: String): String {
        var s = text.trim()
        // 标题里的「🕒 时间 · 📍 地点」后缀：地点是区分性实体，不能用 substring 全砍，
        // 因此先从 🕒 处截断时间部分，再把 📍 及以后作为普通文本留下参与实体比对。
        val timeMark = s.indexOf("🕒")
        if (timeMark >= 0) s = s.substring(0, timeMark)
        // ISO / 绝对时间串
        s = s.replace(Regex("""\d{4}-\d{1,2}-\d{1,2}([T ]\d{1,2}:\d{2}(:\d{2})?)?"""), " ")
        s = s.replace(Regex("""\d{1,2}-\d{1,2}\s+\d{1,2}:\d{2}"""), " ")
        s = s.replace(Regex("""\d{1,2}[:：]\d{2}(:\d{2})?"""), " ")
        s = s.replace(Regex("""\d{1,2}月\d{1,2}[日号]"""), " ")
        // 中文相对日 / 星期 / 上下午 / 钟点
        s = s.replace(Regex("""(星期|周)[一二三四五六日天1-7]"""), " ")
        s = s.replace(Regex("""\d{1,2}\s*[点時时](半|整)?"""), " ")
        s = s.replace(
            Regex("""(今天|明天|后天|大后天|下周|本周|上周|上午|下午|晚上|中午|早上|傍晚|夜间)"""),
            " "
        )
        // 第几节课属于时间，删掉；「第N单元/章」是区分性实体，绝不能删
        s = s.replace(Regex("""第[0-9一二三四五六七八九十]+([、,][0-9一二三四五六七八九十]+)*节(课)?"""), " ")
        // 标点与空白归一（保留汉字/字母/数字本体）
        s = s.replace(Regex("""[，。！？、；：,.\s\-.·…“”"'()（）\[\]【】🕒📍]+"""), "")
        return s.trim()
    }

    /** 核心事件文本归一：仅去大小写与空白，供「完全一致」降级判定使用 */
    private fun normalizeCore(text: String): String =
        coreEvent(text).lowercase(Locale.CHINA).replace(Regex("""\s+"""), "")
}
