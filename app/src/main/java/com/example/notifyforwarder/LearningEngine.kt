package com.example.notifyforwarder

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * v6.5 本地相似度学习引擎——替代「骨架字符串完全相等」的粗暴匹配，做到「越用越准」。
 *
 * v8.6 重大修复（用户反馈的严重信息丢失）：
 * 1. 学习库只回答「这是不是待办」，绝不输出库样本的 title/dueAt 供调用方直接采用。
 *    Verdict.title / Verdict.dueAt 因此恒为空——标题、时间、地点一律由调用方用
 *    AIParser.parse(content, ...) 从**当前通知**重新解析，杜绝「线性代数第3、4单元测验」
 *    被库里的「大学英语第3单元测验」覆盖这一信息丢失问题。
 * 2. 旧口径用 containment + k:任务词(2.0) 打分，两条完全不同的通知只要共享
 *    「测验」+ 少量通用 bigram 就能过 0.44；v8.6 增加两道内容门禁：
 *    ① 区分性实体冲突（不同科目 / 不同单元号 / 不同地点）直接判 NONE；
 *    ② 共同 bigram 绝对数量与占短文本比例必须达标，防止「一个任务词定生死」。
 * 3. 任务词 k: 权重由 2.0 降为 1.0，不再作为命中主信号；为兼容 v6.5 的
 *    成绩播报负样本（旧分 0.455，新口径 0.405），阈值同步校准为 0.40 / 0.36，
 *    但新增的两道门禁使**实际判定更严格**，噪声与闲聊仍绝不误命中。
 *
 * 全程纯本地计算，不联网、不依赖第三方库、不消耗 token。
 */
class LearningEngine {

    /** 判别结果 */
    data class Verdict(
        val kind: Kind,
        val verdictCategory: String = "",   // v8.6 起恒为空：类别由当前通知的解析结果决定，不用库样本
        val title: String = "",             // v8.6 起恒为空：绝不输出库样本标题（防信息丢失）
        val taskType: String = "",
        val priority: String = "",
        val dueAt: String = "",             // v8.6 起恒为空：绝不输出库样本时间（防信息丢失）
        val matchedFingerprint: String = "",  // 命中样本的指纹，供调用方强化 hits
        val similarity: Float = 0f,           // 0..1
        val confidence: Int = 0,              // 命中样本的 hits×weight
        val reason: String = ""
    ) {
        enum class Kind { POSITIVE, NEGATIVE, NONE }
    }

    /**
     * v8.6：区分性实体——科目 / 课程名、单元章节号集合、具体地点。
     * 两条文本若各自含有互斥的实体，说明是不同事项，不允许按「同类」命中。
     */
    data class Entities(
        val subjects: Set<String> = emptySet(),
        val unitNums: Set<String> = emptySet(),
        val locations: Set<String> = emptySet()
    )

    companion object {
        // 相似度阈值（加权覆盖率口径）。k: 由 2.0 降为 1.0 后按 v6.5 真实样例重新校准：
        // 成绩播报负样本新得分 0.405，故基础阈值取 0.40；高置信再放宽到 0.36。
        // 更严格的判定由 MIN_SHARED_BIGRAMS / MIN_BIGRAM_COVERAGE / 实体冲突三道门禁承担。
        private const val POS_THRESHOLD = 0.40f
        private const val NEG_THRESHOLD = 0.40f
        // 置信度达到该值才允许「高置信放宽命中」——确认越多越敢认措辞差异大的同类。
        private const val CONF_CONFIDENT = 3
        private const val POS_THRESHOLD_CONFIDENT = 0.36f
        private const val NEG_THRESHOLD_CONFIDENT = 0.36f
        // v8.6 内容门禁：共同 bigram 至少 4 个，且占较短一方 bigram 数 >= 30%。
        // 用户原案例只有 3 个共同 bigram（单元/元测/测验），会被此门禁直接拦下。
        private const val MIN_SHARED_BIGRAMS = 4
        private const val MIN_BIGRAM_COVERAGE = 0.30f
        // v8.6：任务词由强信号(2.0)降为普通信号(1.0)，「测验」这种通用词不再一锤定音
        private const val TASK_WORD_WEIGHT = 1.0f
        private const val WORD_WEIGHT = 1.2f
        private const val BIGRAM_WEIGHT = 1.0f

        // 正样本业务词（有这些词才可能是待办），用于避免纯数字/纯噪声被误判成正样本
        private val TASK_WORDS = listOf(
            "作业", "考试", "测验", "签到", "打卡", "截止", "提交", "上交", "复习", "预习",
            "背诵", "刷题", "资料", "课件", "笔记", "选课", "报名", "填写", "填报", "录入",
            "成绩", "会议", "开会", "讲座", "通知", "务必", "请及时", "请于", "记得", "完成",
            "参加", "领取", "下载", "上传", "报告", "论文", "答辩", "检查", "实验", "实训"
        )

        /** 常见科目/课程名——用于没有「第N单元」时也识别区分性实体（长词优先去重） */
        private val SUBJECT_WORDS = listOf(
            "大学英语", "高等数学", "线性代数", "大学物理", "概率论", "数理统计",
            "数据结构", "操作系统", "计算机网络", "编译原理", "数据库原理",
            "有机化学", "无机化学", "生物化学", "大学语文", "马克思主义原理",
            "中国近代史", "思想道德修养", "线性规划", "离散数学", "大学计算机",
            "毛概", "马原", "思修", "高数", "线代", "英语", "数学", "物理", "化学",
            "语文", "政治", "历史", "生物", "地理", "体育", "计算机", "c语言", "python"
        )

        /** 「第3单元」「第3、4章」这类数字编号（数字已在 normalize 中转成阿拉伯数字） */
        private val UNIT_RE = Regex("""第([0-9]+(?:[、,，/][0-9]+)*)(单元|章|节|讲|部分|模块|次|周)""")
        /** 具体教室：三教301→3教301、一教A203→1教a203（lowercase + normalize 后，故兼容小写字母） */
        private val ROOM_RE = Regex("""[0-9]{1,2}教[A-Za-z]?[0-9]{2,4}""")
        /** 泛地点词：两边都出现同名地点不算冲突，出现不同具体教室才算冲突 */
        private val PLACE_WORDS = listOf("图书馆", "报告厅", "会议室", "操场", "体育馆", "教学楼", "实验楼")

        /** 中文数字→阿拉伯数字，消除「第三章」vs「第3章」这类字面差异（越用越准的一环） */
        private val CN_DIGITS = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9
        )

        /**
         * v8.6.1 修复：中文数字串按「数值」解析，而非逐字符替换。
         * 旧实现逐字符替换会把「第三十单元」变成「第31单元」（三→3、十→1），
         * 导致它与「第30单元」被实体门禁判为互斥、本应同类却漏判。
         * 这里把「第X单元/章/周」里的 X 整体解析成整数（十几/几十/几百几十/顿号分隔均可）。
         */
        private fun cnDigitsToInt(s: String): Int? {
            if (s.isEmpty()) return null
            var section = 0
            var num = 0
            for (ch in s) {
                when {
                    ch in CN_DIGITS -> num = CN_DIGITS[ch]!!
                    ch == '十' -> { section += (if (num > 0) num else 1) * 10; num = 0 }
                    ch == '百' -> { section += (if (num > 0) num else 1) * 100; num = 0 }
                    ch == '千' -> { section += (if (num > 0) num else 1) * 1000; num = 0 }
                    else -> return null
                }
            }
            return section + num
        }

        /** 「第X单元/章/…」中的中文数字串（可含顿号），如「第三、四」 */
        private val CN_UNIT_NO = Regex("第([零一二三四五六七八九十百千、,，/]+)(?=(单元|章|节|讲|部分|模块|次|周))")

        /** 归一化：中文数字转阿拉伯数字（「第三章」→「第3章」，「第三十单元」→「第30单元」） */
        private fun normalize(text: String): String {
            // 先按数值解析「第X量词」里的中文数字串（含顿号分隔），再逐字符兜底其余中文数字。
            val withUnitNo = CN_UNIT_NO.replace(text) { m ->
                val seg = m.groupValues[1]
                val fixed = seg.split(Regex("[、,，/]")).joinToString("、") { part ->
                    cnDigitsToInt(part)?.toString() ?: part
                }
                "第$fixed"
            }
            var out = withUnitNo
            for ((cn, ar) in CN_DIGITS) out = out.replace(cn.toString(), ar.toString())
            return out
        }

        /**
         * 文本切特征：中文 bigram（相邻两字）+ 连续字母数字串 + 任务关键词。
         * - 不收中文单字：单字数量爆炸会严重稀释相似度（验算：加单字使同类分数从 0.67 掉到 0.48）。
         * - bigram 让「词序略变」「多几个套话」仍高度相似；
         * - 任务关键词 k: 保留但权重降为 1.0（v8.6），仅作辅助信号，不再一锤定音。
         */
        fun tokenize(text: String): Set<String> {
            val t = normalize(text.lowercase(Locale.CHINA))
            val tokens = HashSet<String>()
            // 连续 ASCII 字母/数字整体作为 token（如 mooc / deadline / 18 / 00）
            Regex("[a-z0-9]{2,}").findAll(t).forEach { tokens.add("w:" + it.value) }
            // 抽取中文串，做 bigram（不留单字）
            val sb = StringBuilder()
            fun flushCjk() {
                if (sb.length >= 2) {
                    for (i in 0 until sb.length - 1) tokens.add("b:" + sb.substring(i, i + 2))
                }
                sb.setLength(0)
            }
            for (ch in t) {
                if (ch in '\u4e00'..'\u9fff') sb.append(ch) else flushCjk()
            }
            flushCjk()
            // 任务关键词作为辅助特征（权重在打分时不再放大）
            for (w in TASK_WORDS) if (w in t) tokens.add("k:" + w)
            return tokens
        }

        /**
         * 加权覆盖率(containment)相似度：共同 token 权重 / 较短一方的权重。
         * 用覆盖率而非对称 Dice——「长原文 vs 精简标题/同类新通知」时长文包含核心即可高分，
         * 不会被两端各自的套话稀释（场景验算：Dice 0.48 → 覆盖率 0.67）。
         * 返回 0..1。
         */
        fun similarity(a: Set<String>, b: Set<String>): Float {
            if (a.isEmpty() || b.isEmpty()) return 0f
            val inter = a intersect b
            if (inter.isEmpty()) return 0f
            var interW = 0f
            for (x in inter) interW += weightOf(x)
            var sumA = 0f
            for (x in a) sumA += weightOf(x)
            var sumB = 0f
            for (x in b) sumB += weightOf(x)
            val smaller = min(sumA, sumB)
            if (smaller <= 0f) return 0f
            return (interW / smaller).coerceIn(0f, 1f)
        }

        private fun weightOf(token: String): Float = when {
            token.startsWith("k:") -> TASK_WORD_WEIGHT  // v8.6：通用任务词不再放大
            token.startsWith("w:") -> WORD_WEIGHT
            else -> BIGRAM_WEIGHT
        }

        /** 置信度：命中次数 + 来源权重。反复被确认的样本说话更有分量。 */
        fun confidenceOf(hits: Int, weight: Int): Int = max(1, hits) * max(1, weight)

        /**
         * v8.6：抽取区分性实体。
         * - 单元号：第3单元 / 第3、4章 → {"3"} / {"3","4"}；
         * - 科目：单元号前的紧邻中文串（如「大学英语第3单元」→「大学英语」），
         *   再并入常见课程词表，长词优先去重；
         * - 地点：具体教室号 + 泛地点词。
         */
        fun extractEntities(text: String): Entities {
            val t = normalize(text.lowercase(Locale.CHINA))
            val unitNums = LinkedHashSet<String>()
            val subjects = LinkedHashSet<String>()
            for (m in UNIT_RE.findAll(t)) {
                m.groupValues[1].split(Regex("[、,，/]"))
                    .filter { it.isNotBlank() }
                    .forEach { unitNums.add(it) }
                // 单元号前紧邻的最多 6 个汉字作为科目候选
                var end = m.range.first
                while (end > 0 && end > m.range.first - 6 && t[end - 1] in '\u4e00'..'\u9fff') end--
                val tail = t.substring(end, m.range.first)
                if (tail.length >= 2) subjects.add(tail)
            }
            // 课程词表：去掉被更长词包含的短词（如「数学」被「高等数学」吸收）
            val hits = SUBJECT_WORDS.filter { it in t }
            hits.filterNot { a -> hits.any { b -> b != a && b.length > a.length && a in b } }
                .forEach { subjects.add(it) }

            val locations = LinkedHashSet<String>()
            ROOM_RE.findAll(t).forEach { locations.add(it.value) }
            PLACE_WORDS.filter { it in t }.forEach { locations.add(it) }
            return Entities(subjects, unitNums, locations)
        }

        /**
         * v8.6：实体冲突判定。只有两边都给出了实体且互不相交/不相等才算冲突；
         * 一边没写细节（如精简标题省略了科目）时不算冲突，保住 v6.5 的措辞宽容度。
         */
        private fun hasConflict(a: Entities, b: Entities): Boolean {
            if (a.subjects.isNotEmpty() && b.subjects.isNotEmpty() &&
                a.subjects.none { it in b.subjects }
            ) return true
            if (a.unitNums.isNotEmpty() && b.unitNums.isNotEmpty() && a.unitNums != b.unitNums) return true
            if (a.locations.isNotEmpty() && b.locations.isNotEmpty() &&
                a.locations.none { it in b.locations }
            ) return true
            return false
        }

        /** v8.6：共同 bigram 的绝对数量与占短文本比例必须达标，防止只有 1~2 个通用词就命中 */
        private fun passesContentGate(query: Set<String>, ref: Set<String>): Boolean {
            val qb = query.filter { it.startsWith("b:") }.toSet()
            val rb = ref.filter { it.startsWith("b:") }.toSet()
            val shared = qb intersect rb
            if (shared.size < MIN_SHARED_BIGRAMS) return false
            val smaller = min(qb.size, rb.size)
            return smaller > 0 && shared.size.toFloat() / smaller.toFloat() >= MIN_BIGRAM_COVERAGE
        }

        // ==================================================================
        // v8.7：时间变更识别复用的公开入口。复用与 v8.6 完全相同的实体门禁、
        // bigram 门禁与相似度口径，绝不另写一套判定（避免两套规则漂移）。
        // 注意：这里只回答「是不是同一件事」，不回答「是不是待办」，
        // 也绝不输出任何标题/时间——标题与时间永远以当前通知解析结果为准。
        // ==================================================================

        /** v8.7：两条文本是否为同一件事的判定结果（含可解释分数与原因） */
        data class SameEventVerdict(
            val same: Boolean,
            val score: Float = 0f,
            val reason: String = ""
        )

        /**
         * v8.7：对外公开的「同一件事」严格判定入口。
         * 依次经过：实体冲突门禁 → 共同 bigram 门禁 → 相似度阈值。
         * 任一门禁不过即为 false，分数保持 0，避免「只有通用词相似」被误当同一件事。
         */
        fun isSameEventDetailed(a: String, b: String): SameEventVerdict {
            if (a.isBlank() || b.isBlank()) {
                return SameEventVerdict(false, 0f, "存在空文本")
            }
            val aTokens = tokenize(a)
            val bTokens = tokenize(b)
            if (aTokens.isEmpty() || bTokens.isEmpty()) {
                return SameEventVerdict(false, 0f, "无有效特征")
            }
            if (hasConflict(extractEntities(a), extractEntities(b))) {
                return SameEventVerdict(false, 0f, "区分性实体冲突（科目/单元号/地点不同）")
            }
            if (!passesContentGate(aTokens, bTokens)) {
                return SameEventVerdict(false, 0f, "共同内容不足（bigram 数量/占比未达标）")
            }
            val score = similarity(aTokens, bTokens)
            if (score < SAME_EVENT_THRESHOLD) {
                return SameEventVerdict(false, score, "相似度未达严格阈值")
            }
            return SameEventVerdict(true, score, "同一件事（相似度 ${(score * 100).toInt()}%）")
        }

        /** v8.7：简洁版同一件事判定（供其他模块复用） */
        fun isSameEvent(a: String, b: String): Boolean = isSameEventDetailed(a, b).same

        /** v8.7：只做区分性实体冲突检测（时间变更识别的第一道防线） */
        fun hasEntityConflict(a: String, b: String): Boolean =
            hasConflict(extractEntities(a), extractEntities(b))

        /** v8.7 严格同一件事阈值：高于 v8.6 普通同类判定（0.40），更保守 */
        private const val SAME_EVENT_THRESHOLD = 0.50f
    }

    /**
     * 对一条通知分类：返回本地库的高置信命中，否则 NONE 交给本地规则/AI 兜底。
     * v8.7 恢复二分类：只回答「是不是待办」，正样本库 + 忽略样本库两路并联；
     * 用户要求的「不要日程库」回退后，不再有第三库与三分类字段。
     * v8.6：即使命中正样本，Verdict 也不再携带库样本的标题/时间——
     * 调用方必须用当前通知重新解析，学习库只贡献「是不是待办」+ taskType/priority 信号。
     *
     * @param content 通知正文
     * @param positives 正样本库（要做的·待办）
     * @param negatives 负样本库（不用做的）
     */
    fun classify(
        content: String,
        positives: List<LearningSample>,
        negatives: List<LearningSample>
    ): Verdict {
        val qTokens = tokenize(content)
        if (qTokens.isEmpty()) return Verdict(Verdict.Kind.NONE)
        val qEntities = extractEntities(content)

        val posBest = bestMatch(qTokens, qEntities, positives)
        val negBest = bestMatch(qTokens, qEntities, negatives)
        // 置信度达标时降低相似度门槛（越用越准：确认多了就敢在措辞差异大时命中）
        val posTh = if ((posBest?.confidence ?: 0) >= CONF_CONFIDENT) POS_THRESHOLD_CONFIDENT else POS_THRESHOLD
        val negTh = if ((negBest?.confidence ?: 0) >= CONF_CONFIDENT) NEG_THRESHOLD_CONFIDENT else NEG_THRESHOLD

        val posHit = posBest != null && posBest.score >= posTh
        val negHit = negBest != null && negBest.score >= negTh

        return when {
            // 正样本胜出：负样本没命中，或正样本分明显更高
            posHit && (!negHit || posBest!!.score >= negBest!!.score + 0.03f) -> {
                val p = posBest!!
                Verdict(
                    kind = Verdict.Kind.POSITIVE,
                    verdictCategory = "",   // v8.6：分类由当前通知解析决定，不用库样本的 dueAt 推断
                    title = "",             // v8.6：绝不输出库样本标题（核心信息丢失修复）
                    taskType = p.sample.taskType.ifBlank { TaskType.GENERAL },
                    priority = p.sample.priority.ifBlank { Priority.LOW },
                    dueAt = "",             // v8.6：绝不输出库样本时间
                    matchedFingerprint = p.sample.fingerprint,
                    similarity = p.score,
                    confidence = p.confidence,
                    reason = "本地学习库命中同类待办（相似度 ${(p.score * 100).toInt()}%、已确认 ${p.confidence} 次）" +
                        "→ 仅判定为待办，标题/时间/地点按当前通知重新解析"
                )
            }
            // 负样本胜出
            negHit && (!posHit || negBest!!.score > posBest!!.score + 0.03f) -> {
                val n = negBest!!
                Verdict(
                    kind = Verdict.Kind.NEGATIVE,
                    matchedFingerprint = n.sample.fingerprint,
                    similarity = n.score,
                    confidence = n.confidence,
                    reason = "本地学习库命中忽略样本（相似度 ${(n.score * 100).toInt()}%、已确认 ${n.confidence} 次）" +
                        "→ 仅记录不生成待办"
                )
            }
            // 多库都命中但难分高下 / 都不达标 → 不拦截，交本地规则兜底（保守，避免误伤）
            else -> Verdict(
                kind = Verdict.Kind.NONE,
                reason = if (posHit && negHit) "正负样本判定接近（正 ${(posBest!!.score * 100).toInt()}%" +
                    " / 负 ${(negBest!!.score * 100).toInt()}%）→ 本地库不敢定，交规则复核"
                else "本地学习库无高置信命中 → 走本地规则识别"
            )
        }
    }

    private data class Match(val sample: LearningSample, val score: Float, val confidence: Int)

    /** 在库里找与该通知最相似的一条（分数相同取置信度更高的） */
    private fun bestMatch(
        qTokens: Set<String>, qEntities: Entities, samples: List<LearningSample>
    ): Match? {
        var best: Match? = null
        for (s in samples) {
            // v6.5：正样本优先用 AI 整理后的精简 title 比对——它已是核心事件，
            // 用它比原文套话更少、信号更纯（场景1相似度 0.48→0.67 的关键）。
            val refText = s.title.ifBlank { s.sample }
            val refTokens = tokenize(refText)
            // v8.6 门禁①：互斥的区分性实体（科目/单元号/地点）→ 直接跳过，不许判同类
            if (hasConflict(qEntities, extractEntities(refText))) continue
            // v8.6 门禁②：共同 bigram 太少 / 覆盖率太低 → 只有通用任务词不能定案
            if (!passesContentGate(qTokens, refTokens)) continue
            val score = similarity(qTokens, refTokens)
            if (score <= 0f) continue
            val conf = confidenceOf(s.hits, s.weight)
            if (best == null || score > best.score + 1e-6f ||
                (abs(score - best.score) <= 1e-6f && conf > best.confidence)
            ) {
                best = Match(s, score, conf)
            }
        }
        return best
    }

    private fun abs(v: Float): Float = if (v < 0) -v else v
}
