package com.example.notifyforwarder

/**
 * v8.5 发送前数据脱敏工具。
 *
 * 目标：通知原文可能夹带手机号、证件号、银行卡号、邮箱、账号口令等敏感信息，
 * 在把内容交给云端 AI 之前必须替换成占位符，降低隐私泄露风险。
 *
 * 与识别准确率共存的设计原则：
 * 1. 只替换「结构上确定是敏感信息」的片段，绝不改写中文语义、日期、时间、地点、课程信息；
 * 2. 不引入会误伤 8 位日期（如 20261225）、4 位年份、学号（如 20241234）、
 *    教室号（如「三教301」中的 301）的规则——这些短数字是时间/地点识别的关键线索；
 * 3. 长模式优先：键值型、URL 参数型、邮箱先处理，避免其中的长数字被账号规则截断；
 *    账号规则（16~19 位）必须排在手机号（11 位）与身份证（18 位）之后，
 *    否则 18 位身份证会先被截成账号，丢失「证件号」语义。
 *
 * 纯 Kotlin 标准库 + 正则实现，零第三方依赖。
 */
object DataSanitizer {

    /** 键值型敏感信息：密码/口令/账号/用户名/验证码/卡号 后面的值整体隐藏 */
    private val KEY_VALUE = Regex("(密码|口令|账号|用户名|验证码|卡号)\\s*[:：=]\\s*\\S+")

    /** URL 查询参数里的 token/key/secret/password，参数名忽略大小写 */
    private val URL_PARAM = Regex("(?i)(token|key|secret|password)=[^&\\s]+")

    /** 邮箱：必须先于手机号/账号规则，否则邮箱 local part 里的长数字会被误伤 */
    private val EMAIL = Regex("[\\w.+-]+@[\\w-]+\\.[\\w.-]+")

    /** 身份证号：18 位，末位可为数字或 X/x；必须先于手机号与账号规则 */
    private val ID_CARD = Regex("\\d{17}[\\dXx]")

    /**
     * 手机号：1[3-9] 开头共 11 位。
     * 加数字边界（前后都不是数字），防止把 18 位身份证里的 11 位子串误判成手机号。
     */
    private val PHONE = Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)")

    /** 银行卡 / 长数字账号：16~19 位；同样加边界，避免匹配更长数字的子串 */
    private val ACCOUNT = Regex("(?<!\\d)\\d{16,19}(?!\\d)")

    /**
     * 把文本中的敏感信息替换为占位符。
     *
     * 处理顺序即上方注释的优先级顺序；每一步只动匹配到的那一段，
     * 「明天19点」「三教301」「交高等数学作业」等识别线索原样保留。
     */
    fun sanitize(text: String): String {
        var result = text

        // 1) 键值型：形如「验证码: 882311」整体替换为「验证码:[已隐藏]」。
        //    这类值通常是 ASCII 数字/字母且后面跟空白或标点，不触碰中文句子主干。
        result = KEY_VALUE.replace(result) { match ->
            "${match.groupValues[1]}:[已隐藏]"
        }

        // 2) URL 参数：遮掉 ?token=xxx&key=yyy 的值，保留参数名便于排查。
        result = URL_PARAM.replace(result) { match ->
            "${match.groupValues[1]}=[已隐藏]"
        }

        // 3) 邮箱：放在数字类规则之前，保住 @ 两侧结构不被拆散。
        result = EMAIL.replace(result, "[邮箱]")

        // 4) 身份证：18 位（末位可 X），必须先于手机号处理。
        //    否则 18 位证件号里可能藏着一段符合 11 位手机号模式的子串，被截成手机号而丢失语义。
        result = ID_CARD.replace(result, "[证件号]")

        // 5) 手机号：11 位带数字边界，不会碰到 8 位日期、4 位年份或证件号残段。
        result = PHONE.replace(result, "[手机号]")

        // 6) 账号：16~19 位长数字最后处理，避免先截断证件号/手机号。
        //    少于 16 位的日期、年份、学号、教室号一律不匹配，识别线索完整保留。
        result = ACCOUNT.replace(result, "[账号]")

        return result
    }
}
