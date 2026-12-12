package com.example.notifyforwarder

/**
 * v7.2 班级边界过滤（纯本地、零联网、零 token）。
 *
 * 用户身份：26 届 15 班，简写「2615」。
 * 只有明确写了别的届 / 别的班级号的消息才拦下；本班消息与不含班级号的
 * 普通通知（作业 / 考试 / 快递 / 慕课）照常处理，避免为了过滤别的班而误伤提醒。
 *
 * 本班写法：26届15班 / 26级15班 / 26届十五班 / 2615班群 / 2615： / 15班 / 十五班 …
 * 别班写法：25届15班 / 26届14班 / 2515班 / 2614班 / 14班 / 十六班 …
 * 不识别：班会、班主任、全班、班级、取件码 2615（无班级语境，不当班级）。
 */
object ClassFilter {

    /** 用户所在届别与班级；简写 = 届别 + 班级。改班只改这三个常量。 */
    const val MY_GRADE = "26"
    const val MY_CLASS = "15"
    const val MY_CODE = "2615"

    enum class Verdict { MINE, OTHER_CLASS, NONE }

    data class Result(
        val verdict: Verdict,
        val reason: String,
        val found: List<String> = emptyList()
    )

    /** 1) 明确的「届 + 班」：26届15班 / 26级15班 / 25届15班 */
    private val GRADE_CLASS_REGEX =
        Regex("""(?<!\d)(\d{2})\s*[届级]\s*[（(]?(\d{1,2}|[一二三四五六七八九十]{1,3})[）)]?\s*班""")

    /** 2) 四位简写：2615班群 / 2615： —— 必须带班级语境词或冒号，防止把取件码当班级 */
    private val CODE_REGEX =
        Regex("""(?<!\d)(\d{2})(\d{2})\s*(?:班|群|届|级|家|[:：])""")

    /** 3) 普通班级号：15班 / 十四班 / 高一(3)班 */
    private val CLASS_REGEX =
        Regex("""(?<!\d)[（(]?(\d{1,3}|[一二三四五六七八九十]{1,3})[）)]?\s*班""")

    private val CN_DIGITS = mapOf(
        '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
        '六' to 6, '七' to 7, '八' to 8, '九' to 9
    )

    /** 对通知文本做班级判定。text 建议传「发送者 + 正文」，便于识别群名里的班级号。 */
    fun check(text: String): Result {
        if (text.isBlank()) return Result(Verdict.NONE, "空文本，按原逻辑处理")

        // 1) 届别 + 班级优先级最高：25 届 15 班不是我们 26 届 15 班，必须拦
        val gradeClasses = GRADE_CLASS_REGEX.findAll(text)
            .map { "${it.groupValues[1]}-${normalize(it.groupValues[2])}" }
            .toList()
        if (gradeClasses.isNotEmpty()) {
            val mine = "$MY_GRADE-$MY_CLASS"
            if (gradeClasses.all { it == mine }) {
                return Result(
                    Verdict.MINE,
                    "识别到 $MY_GRADE 届 $MY_CLASS 班（本班）消息，正常生成待办/日程",
                    gradeClasses
                )
            }
            return Result(
                Verdict.OTHER_CLASS,
                "识别到别的届/班级（${gradeClasses.joinToString("、")}），不是 $MY_GRADE 届 $MY_CLASS 班 → 不生成待办/日程",
                gradeClasses
            )
        }

        // 2) 四位简写（2615），仅在带「班/群/届/级/冒号」等班级语境时生效
        val codes = CODE_REGEX.findAll(text)
            .map { "${it.groupValues[1]}${it.groupValues[2]}" }
            .toList()
        if (codes.isNotEmpty()) {
            if (codes.all { it == MY_CODE }) {
                return Result(Verdict.MINE, "识别到本班简写 $MY_CODE，正常生成待办/日程", codes)
            }
            return Result(
                Verdict.OTHER_CLASS,
                "识别到别的班级简写（${codes.joinToString("、")}）→ 不生成待办/日程",
                codes
            )
        }

        // 3) 不带届别的普通班级号（兼容老写法与无届别通知）
        val numbers = CLASS_REGEX.findAll(text)
            .map { normalize(it.groupValues[1]) }
            .toList()
        if (numbers.isEmpty()) {
            return Result(Verdict.NONE, "未识别到班级号，按原逻辑处理")
        }
        if (numbers.any { it == MY_CLASS }) {
            return Result(Verdict.MINE, "识别到 $MY_CLASS 班消息，正常生成待办/日程", numbers)
        }
        return Result(
            Verdict.OTHER_CLASS,
            "识别到别的班级（${numbers.joinToString("、")}）→ 不生成待办/日程",
            numbers
        )
    }

    /** 班级号归一化：阿拉伯数字直接用，中文数字（十五班/二十班）转成数字字符串。 */
    private fun normalize(raw: String): String {
        val s = raw.trim()
        if (s.firstOrNull()?.isDigit() == true) {
            return s.toIntOrNull()?.toString() ?: s
        }
        return when {
            s == "十" -> "10"
            s.startsWith("十") -> (10 + (CN_DIGITS[s.getOrNull(1)] ?: 0)).toString()
            s.contains("十") -> {
                val parts = s.split("十")
                val tens = CN_DIGITS[parts[0].firstOrNull()] ?: 0
                val ones = if (parts.size > 1 && parts[1].isNotEmpty()) {
                    CN_DIGITS[parts[1][0]] ?: 0
                } else 0
                (tens * 10 + ones).toString()
            }
            else -> (CN_DIGITS[s.firstOrNull()] ?: 0).toString()
        }
    }
}
