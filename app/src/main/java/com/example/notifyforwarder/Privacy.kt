package com.example.notifyforwarder

/**
 * v7.4 隐私加固：logcat 脱敏工具。
 *
 * 通知标题/正文、待办标题、AI 整理结果都属于用户隐私。系统日志（adb logcat、
 * 部分抓日志工具、某些手机的日志/app）可以读到这些字符串，因此统一不在 logcat 里
 * 打印原文，只保留长度用于排查。
 *
 * 注意：APP 自己的「识别日志」数据库仍完整保留原文，点待办溯源功能不受影响——
 * 脱敏只作用于安卓系统日志，不动用户可见的本地数据。
 */
object Privacy {
    /** 把敏感文本替换成不含内容的占位符（仅保留长度便于定位问题） */
    fun mask(text: String?): String =
        if (text.isNullOrEmpty()) "" else "[已脱敏·${text.length}字]"
}
