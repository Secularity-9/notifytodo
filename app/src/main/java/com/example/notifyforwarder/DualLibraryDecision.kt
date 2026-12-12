package com.example.notifyforwarder

/**
 * v8.11「俩库判断」纯决策模块。
 *
 * 用户明确定义的两库（各自独立存数据、各自独立判同一条通知）：
 * - 库A = 本地相似度学习库（learned_todos 正样本 + false_positives 忽略样本），
 *   由 [LearningEngine.classify] 给出 POSITIVE / NEGATIVE / NONE；
 * - 库B = NB 二分类库（nb_model / nb_prior / nb_samples），
 *   由 [NbClassifier.predict] 给出「待办 / 忽略 / 拿不准」。
 *
 * 判定规则（不要理解成四库投票、三分类或串行短路）：
 * 1. 两库一致 → 直接按结论处理，不进 AI：
 *    都判待办 → 直接建待办/日程；都判忽略 → 直接忽略。
 * 2. 两库分歧（含任意一方 NONE / 拿不准）→ 直接进 AI 复核，由 AI 裁决。
 * 3. AI 不可用（无 Key / 网络失败 / 限流熔断）→ 本地兜底，绝不丢消息：
 *    按「任一库判待办则建待办」的宽松口径决定；两库都没说要做的，通知仍完整留在通知流。
 *
 * 本对象不访问数据库、不联网、不输出任何标题/时间——
 * 标题/时间/地点永远由 AIParser 从当前通知重新解析（v8.6 血泪教训）。
 */
object DualLibraryDecision {

    /** 库A（相似度学习库）的结论 */
    enum class LibraryAnswer {
        POSITIVE,   // 正样本库判「是待办」
        NEGATIVE,   // 忽略样本库判「不是待办」
        NONE        // 没高置信命中 / 拿不准
    }

    /** 库B（NB 二分类库）的结论 */
    enum class NbAnswer {
        TODO,       // 高置信待办（HIGH）
        IGNORE,     // 高置信忽略（LOW）
        UNKNOWN     // 中间概率 / 冷启动未就绪 / 无可识别特征
    }

    /**
     * 决策结果。
     * @param directTodo 两库一致判待办 → 直接建，不进 AI
     * @param directIgnore 两库一致判忽略 → 直接忽略，不进 AI
     * @param needAi 分歧或一方拿不准 → 进 AI 复核
     * @param fallbackTodo AI 不可用时的本地兜底是否建待办
     * @param reason 可解释理由（不含通知原文，可直接写入识别日志）
     */
    data class Decision(
        val directTodo: Boolean,
        val directIgnore: Boolean,
        val needAi: Boolean,
        val fallbackTodo: Boolean,
        val reason: String
    )

    /**
     * 对同一条通知的两库结论做裁决。
     * @param a 库A 结论
     * @param b 库B 结论
     * @param aiAvailable AI 是否可用（Key/配额/熔断的入口判断；调用失败时调用方再以 false 重算兜底）
     */
    fun decide(a: LibraryAnswer, b: NbAnswer, aiAvailable: Boolean): Decision {
        val summary = "库A(相似度)=${a.name}，库B(NB二分类)=${b.name}"
        return when {
            a == LibraryAnswer.POSITIVE && b == NbAnswer.TODO -> Decision(
                directTodo = true, directIgnore = false, needAi = false, fallbackTodo = true,
                reason = "$summary；两库一致判待办→直接生成，不进 AI"
            )
            a == LibraryAnswer.NEGATIVE && b == NbAnswer.IGNORE -> Decision(
                directTodo = false, directIgnore = true, needAi = false, fallbackTodo = false,
                reason = "$summary；两库一致判忽略→仅记录，不进 AI"
            )
            aiAvailable -> Decision(
                directTodo = false, directIgnore = false, needAi = true, fallbackTodo = false,
                reason = "$summary；两库结论不一致/有拿不准→进 AI 复核裁决"
            )
            else -> {
                val fallback = a == LibraryAnswer.POSITIVE || b == NbAnswer.TODO
                Decision(
                    directTodo = false, directIgnore = false, needAi = false,
                    fallbackTodo = fallback,
                    reason = "$summary；AI 不可用，本地兜底（任一库判待办则建待办=${fallback}），消息不丢弃"
                )
            }
        }
    }
}
