package com.example.notifyforwarder

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * v6.6 本地增量文本二分类模块 —— TF-IDF + 增量朴素贝叶斯（纯本地、零联网、零 token）。
 *
 * 职责边界（严格遵守用户约定）：
 * - 只回答「这条通知是不是待办候选」这一个二分类问题，输出 0~1 概率。
 * - **不接管** 作业/考试/签到/复习这类标签打标，也不提取时间/地点/优先级——
 *   那些仍由 AIParser / AiClient 负责。本模块判「候选」后由上层继续走原规则打标签。
 *
 * 决策三段（由 probability() 给出 prob，上层按阈值分流）：
 * - prob >= HIGH_THRESHOLD → 待办候选
 * - prob <= LOW_THRESHOLD  → 直接忽略
 * - 中间区间 → 复核列表（上层写 review_queue，用户标记后再喂给本模块学习）
 *
 * 算法要点：
 * 1. 分词复用 LearningEngine.tokenize（中文 bigram + 关键词 + 数字归一化），不引入任何分词库。
 * 2. TF-IDF：idf = ln((1+N)/(1+df)) + 1；词频即 token 命中（bigram 已含重复），tf-idf 作为 NB 特征权重。
 * 3. 多项式朴素贝叶斯：log P(c|doc) = log P(c) + Σ tfidf(t)·log P(t|c)，拉普拉斯平滑；
 *    两段 logit 经 softmax 得 0~1 概率。
 * 4. 增量学习 + 防灾难性遗忘：
 *    - 学习率 LR：每条新样本只以 LR 的幅度修正词频，不覆盖旧知识；
 *    - 弹性约束 EWC-lite：对每个 token 的 log-odds 施加相对旧值的漂移上限 DELTA_CLAMP，
 *      旧样本学得越牢（seen 越多）约束越紧，避免新样本把旧结论冲掉。
 * 5. 强制黑白关键词规则优先级最高（hardRule），先于模型判定；本模块只在上层前置层未命中时才被调用。
 *
 * 冷启动：每类已训练样本数 < MIN_TRAIN_PER_CLASS 时 ready=false，上层自动回退关键词规则。
 */
class NbClassifier {

    /** 二分类预测结果 */
    data class Prediction(
        val prob: Float,                 // 0..1，待办概率
        val band: Band,                  // 分段
        val ready: Boolean,              // 是否过了冷启动
        val topTokens: List<String>,     // 贡献最大的特征（可解释）
        val reason: String
    ) {
        enum class Band { HIGH, MID, LOW, NOT_READY }
    }

    /** 强制关键词硬规则结果（v8.7 二分类：只回答是不是待办） */
    data class HardRule(
        val forced: Boolean,
        val isTodo: Boolean,             // forced 时有效
        val reason: String
    )

    /** 训练统计：一个类别下的词频累加器 + 文档计数 */
    data class ClassStats(
        var docCount: Int = 0,
        val tokenWeight: MutableMap<String, Double> = HashMap() // token -> 累计 tf-idf 权重
    )

    /** 可序列化的模型快照（由 DB 读写） */
    data class Model(
        val todo: ClassStats = ClassStats(),
        val ignore: ClassStats = ClassStats()
    ) {
        /** 二分类就绪（v8.7 口径） */
        fun isReady(): Boolean =
            todo.docCount >= MIN_TRAIN_PER_CLASS && ignore.docCount >= MIN_TRAIN_PER_CLASS

        fun trainedSampleCount(): Int = todo.docCount + ignore.docCount
    }

    companion object {
        // 概率分段阈值（经 verify_nb_v66.py 真实样例校准）
        const val HIGH_THRESHOLD = 0.70f
        const val LOW_THRESHOLD = 0.30f
        // 冷启动：每类至少 N 条已训练样本，否则模型不参与决策
        const val MIN_TRAIN_PER_CLASS = 4
        // 增量学习率：新样本只以该比例修正（防止新样本淹没旧知识）
        const val LR = 0.35
        // 防灾难性遗忘：单 token log-odds 相对旧值的漂移上限（EWC-lite）
        const val DELTA_CLAMP = 1.2
        // 平滑系数：必须匹配 L1 归一化后的 token 权重量级（约 0.01~0.1）。
        // 用 0.5 会淹没信号使概率全挤在 0.5；0.012 经校准能自然分开三段。
        const val ALPHA = 0.012

        /**
         * 强制黑白关键词规则——优先级高于分类模型。
         * 黑名单（明确噪声）先判，命中直接忽略；白名单（明确待办）命中直接候选。
         * 仅做「是不是待办」的硬分流，不打标签。
         */
        val FORCE_IGNORE_WORDS = listOf(
            "音乐播放", "已暂停播放", "正在播放", "切歌", "听歌", "亿元补贴", "听歌识曲",
            "导航已开启", "路况", "限速", "摄像头", "违章", "拥堵", "行驶车速", "驾车",
            "短视频", "刷视频", "抖音", "快手", "充电完成", "电量", "流量不足", "话费",
            // v6.8："快递"移出强制忽略——用户要求取快递生成待办，交给 ExpressParser 处理；
            // 快递广告（优惠券/促销等）仍被本表的广告词拦下，不会误放行。
            "外卖", "促销", "优惠券", "抢购", "红包", "中奖", "垃圾短信"
        )
        val FORCE_TODO_WORDS = listOf(
            "签到", "打卡", "交作业", "提交作业", "上交作业", "截止时间", "截止日期",
            "务必完成", "请于", "请及时提交", "记得提交", "考试安排", "考场", "监考",
            "答辩", "选题", "报名截止", "补考", "重修", "缓考", "调课", "停课"
        )
        fun hardRule(content: String): HardRule {
            val t = content.lowercase(java.util.Locale.CHINA)
            val ig = FORCE_IGNORE_WORDS.firstOrNull { it in t }
            if (ig != null) return HardRule(true, false, "强制忽略规则命中「$ig」→ 直接过滤（优先于模型）")
            val td = FORCE_TODO_WORDS.firstOrNull { it in t }
            if (td != null) return HardRule(true, true, "强制待办规则命中「$td」→ 直接候选（优先于模型）")
            return HardRule(false, false, "")
        }

        /** 分词：复用 v6.5 引擎（bigram+关键词+数字归一化），不重复造轮子 */
        fun tokenize(text: String): Set<String> = LearningEngine.tokenize(text)

        /** 用已训练样本计算 IDF（平滑） */
        fun computeIdf(todoSamples: List<String>, ignoreSamples: List<String>): Map<String, Double> {
            val all = todoSamples + ignoreSamples
            val n = all.size
            if (n == 0) return emptyMap()
            val df = HashMap<String, Int>()
            for (s in all) for (tok in tokenize(s)) df[tok] = (df[tok] ?: 0) + 1
            val idf = HashMap<String, Double>()
            for ((tok, d) in df) idf[tok] = ln((1.0 + n) / (1.0 + d)) + 1.0
            return idf
        }

        /** 文本 → token:tf-idf 权重（L1 归一化，消除文档长度偏置） */
        fun tfidf(text: String, idf: Map<String, Double>): Map<String, Double> {
            val tokens = tokenize(text)
            if (tokens.isEmpty()) return emptyMap()
            val raw = HashMap<String, Double>()
            for (tok in tokens) raw[tok] = idf[tok] ?: 1.0
            val sum = raw.values.sum()
            if (sum <= 0.0) return emptyMap()
            for (k in raw.keys) raw[k] = raw[k]!! / sum
            return raw
        }

        /** softmax 概率（数值稳定） */
        private fun sigmoid(z: Double): Double {
            val zz = z.coerceIn(-30.0, 30.0)
            return 1.0 / (1.0 + exp(-zz))
        }

        /**
         * 推理：算这条通知是待办的概率。
         * @param model 已训练模型（由 DB 恢复）
         * @param idf 当前全局 IDF（用已训练样本算）
         */
        fun predict(content: String, model: Model, idf: Map<String, Double>): Prediction {
            if (!model.isReady()) {
                return Prediction(
                    0.5f, Prediction.Band.NOT_READY, false, emptyList(),
                    "冷启动：正/负样本不足 ${MIN_TRAIN_PER_CLASS} 条，回退关键词规则"
                )
            }
            val doc = tfidf(content, idf)
            if (doc.isEmpty()) {
                return Prediction(0.5f, Prediction.Band.MID, true, emptyList(), "无可识别文本特征")
            }

            val vocabSize = max(1, model.todo.tokenWeight.size + model.ignore.tokenWeight.size)
            val totalTodoW = model.todo.tokenWeight.values.sum() + ALPHA * vocabSize
            val totalIgnoreW = model.ignore.tokenWeight.values.sum() + ALPHA * vocabSize
            // 先验用 ln(1+n) 对数压缩而非线性 n：一类被连续喂很多样本时（如 flood），
            // 线性先验会把所有概率整体推高、冲垮旧知识（验算：旧噪声 0.276→0.529）。
            // 对数先验让先验影响随样本量增长放缓，配合 token 级 EWC-lite 共同防灾难性遗忘
            // （验算：flood 20 条后旧噪声仅 0.276→0.304，仍稳在忽略区）。
            val priorTodo = ln(1.0 + model.todo.docCount)
            val priorIgnore = ln(1.0 + model.ignore.docCount)
            val logPriorTodo = ln((priorTodo + ALPHA) / (priorTodo + priorIgnore + 2 * ALPHA))
            val logPriorIgnore = ln((priorIgnore + ALPHA) / (priorTodo + priorIgnore + 2 * ALPHA))

            var logTodo = logPriorTodo
            var logIgnore = logPriorIgnore
            val contrib = ArrayList<Pair<String, Double>>()
            for ((tok, w) in doc) {
                val tw = model.todo.tokenWeight[tok] ?: 0.0
                val iw = model.ignore.tokenWeight[tok] ?: 0.0
                val logPt = ln(tw + ALPHA) - ln(totalTodoW)
                val logPi = ln(iw + ALPHA) - ln(totalIgnoreW)
                val delta = w * (logPt - logPi) // 该特征对「判待办」的净贡献，可解释
                logTodo += w * logPt
                logIgnore += w * logPi
                contrib.add(tok to delta)
            }
            val prob = sigmoid(logTodo - logIgnore).toFloat()
            val band = when {
                prob >= HIGH_THRESHOLD -> Prediction.Band.HIGH
                prob <= LOW_THRESHOLD -> Prediction.Band.LOW
                else -> Prediction.Band.MID
            }
            val top = contrib.sortedByDescending { kotlin.math.abs(it.second) }
                .take(4).map { it.first }
            val bandText = when (band) {
                Prediction.Band.HIGH -> "待办候选"
                Prediction.Band.LOW -> "直接忽略"
                else -> "拿不准→复核列表"
            }
            return Prediction(
                prob, band, true, top,
                "本地二分类模型：待办概率 ${(prob * 100).toInt()}%（阈值 ${(LOW_THRESHOLD*100).toInt()}/" +
                    "${(HIGH_THRESHOLD*100).toInt()}）→ $bandText"
            )
        }

        /**
         * 增量学习：把新标注样本喂进模型，返回更新后的模型（不改入参）。
         * 防灾难性遗忘两道闸：
         * ① LR 学习率：每条新样本只以 LR 比例累加权重；
         * ② EWC-lite 漂移约束：单 token 的 log-odds 相对旧值变化不超过 DELTA_CLAMP，
         *    已见次数多的 token 约束更紧（seen 越多越难被推翻）。
         */
        fun learn(model: Model, newSamples: List<Pair<String, Boolean>>, idf: Map<String, Double>): Model {
            val todo = ClassStats(model.todo.docCount, HashMap(model.todo.tokenWeight))
            val ignore = ClassStats(model.ignore.docCount, HashMap(model.ignore.tokenWeight))

            // 先记录每个 token 的「旧 log-odds」和「见过的样本数」，作为防遗忘锚点
            val oldLogOdds = HashMap<String, Double>()
            val seen = HashMap<String, Int>()
            val keys = todo.tokenWeight.keys + ignore.tokenWeight.keys
            for (tok in keys) {
                val tw = todo.tokenWeight[tok] ?: 0.0
                val iw = ignore.tokenWeight[tok] ?: 0.0
                oldLogOdds[tok] = ln(tw + ALPHA) - ln(iw + ALPHA)
                seen[tok] = max(1, ((tw + iw) * 10).toInt())
            }

            for ((text, isTodo) in newSamples) {
                val target = if (isTodo) todo else ignore
                target.docCount += 1
                val doc = tfidf(text, idf)
                for ((tok, w) in doc) {
                    target.tokenWeight[tok] = (target.tokenWeight[tok] ?: 0.0) + w * LR
                }
            }

            // EWC-lite：约束每个 token 的漂移，越多见过的越难被新样本带偏
            val allKeys = todo.tokenWeight.keys + ignore.tokenWeight.keys
            for (tok in allKeys) {
                val anchor = oldLogOdds[tok] ?: continue
                val n = seen[tok] ?: 1
                val clamp = DELTA_CLAMP / (1.0 + ln(1.0 + n)) // 见得越多，允许漂移越小
                val tw = todo.tokenWeight[tok] ?: 0.0
                val iw = ignore.tokenWeight[tok] ?: 0.0
                val cur = ln(tw + ALPHA) - ln(iw + ALPHA)
                if (cur > anchor + clamp) {
                    // 往待办偏太多：限制 todo 权重（保持 ignore 不变）
                    val maxTw = (iw + ALPHA) * exp(anchor + clamp) - ALPHA
                    todo.tokenWeight[tok] = max(0.0, maxTw)
                } else if (cur < anchor - clamp) {
                    val maxIw = (tw + ALPHA) / exp(anchor - clamp) - ALPHA
                    ignore.tokenWeight[tok] = max(0.0, maxIw)
                }
            }
            return Model(todo, ignore)
        }

    }
}
