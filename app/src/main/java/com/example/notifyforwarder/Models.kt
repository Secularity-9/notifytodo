package com.example.notifyforwarder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地数据模型与常量（v3.0 Dashboard 版）。
 *
 * 纯本地版说明：所有数据只保存在手机本地 SQLite，不上传、不联网、不依赖电脑。
 * 枚举用 object 常量类表示（Kotlin 与 Java 混编下比 enum 更轻量）。
 */

/** 主题模式常量 */
object ThemeMode {
    const val LIGHT = Theme.MODE_LIGHT
    const val DARK = Theme.MODE_DARK
}

/**
 * 用户手动新增的 APP 元数据。
 * 用 \u0001 分隔序列化后存入 SharedPreferences（StringSet），不依赖第三方序列化库。
 */
data class AppMeta(
    val key: String,
    val label: String,
    val badge: String,
    val color: String,
    val lightColor: String,
    val isEdu: Boolean = false,
    val packageHint: String = "",
    /** 自定义解析关键词：命中任意一个即视为需要处理的事务并生成待办 */
    val keywords: List<String> = emptyList()
) {
    fun serialize(): String = listOf(
        key, label, badge, color, lightColor, isEdu.toString(), packageHint,
        keywords.joinToString(",")
    ).joinToString("\u0001")

    companion object {
        fun deserialize(s: String): AppMeta? = try {
            val p = s.split("\u0001")
            if (p.size >= 6) {
                AppMeta(
                    key = p[0],
                    label = p[1],
                    badge = p[2],
                    color = p[3],
                    lightColor = p[4],
                    isEdu = p[5].toBoolean(),
                    packageHint = p.getOrNull(6) ?: "",
                    keywords = (p.getOrNull(7) ?: "")
                        .split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                )
            } else null
        } catch (e: Exception) {
            null
        }
    }
}

/** 运行时 APP 注册表：内置 16 项 + 用户手动新增项 */
object AppRegistry {
    private val extra = linkedMapOf<String, AppMeta>()

    fun register(meta: AppMeta) { extra[meta.key] = meta }
    fun clear() = extra.clear()
    fun meta(key: String): AppMeta? = extra[key]
    fun extraKeys(): List<String> = extra.keys.toList()
    fun allKeys(builtin: List<String>): List<String> = builtin + extra.keys.toList()
}

/**
 * APP 来源：内置 16 项（微信 / QQ / 短信 / 多闪 / 中国大学MOOC / 知到 /
 * 钉钉 / 飞书 / 企业微信 / B站 / 小红书 / 淘宝 / 京东 / 美团 / 教务系统APP / 学习通）
 * 加一个 OTHER 兜底。每项提供徽章文字 + 品牌色，供 UI 直观标注来源。
 */
object AppSource {
    const val WECHAT = "wechat"
    const val QQ = "qq"
    const val SMS = "sms"
    const val DUOSHAN = "duoshan"       // 多闪
    const val MOOC = "mooc"             // 中国大学MOOC
    const val ZHIDAO = "zhidao"         // 知到
    const val DINGTALK = "dingtalk"     // 钉钉
    const val FEISHU = "feishu"         // 飞书
    const val WECOM = "wecom"           // 企业微信
    const val BILIBILI = "bilibili"     // B站
    const val XIAOHONGSHU = "xiaohongshu" // 小红书
    const val TAOBAO = "taobao"         // 淘宝
    const val JD = "jd"                 // 京东
    const val MEITUAN = "meituan"       // 美团
    const val JIAOWU = "jiaowu"         // 教务系统APP
    const val XUEXITONG = "xuexitong"   // 学习通
    const val OTHER = "other"

    /** 内置可监听 APP（16 项，不含 OTHER） */
    val BUILTIN = listOf(
        WECHAT, QQ, SMS, DUOSHAN, MOOC, ZHIDAO, DINGTALK, FEISHU,
        WECOM, BILIBILI, XIAOHONGSHU, TAOBAO, JD, MEITUAN, JIAOWU, XUEXITONG
    )

    /** 兼容旧调用；动态列表请用 AppRegistry.allKeys(BUILTIN) */
    val ALL: List<String> get() = BUILTIN

    /** 教育类来源：作业 / 签到 / 考试优先高优先级 */
    val EDU = setOf(MOOC, ZHIDAO, JIAOWU, XUEXITONG)

    fun label(v: String): String = AppRegistry.meta(v)?.label ?: when (v) {
        WECHAT -> "微信"
        QQ -> "QQ"
        SMS -> "短信"
        DUOSHAN -> "多闪"
        MOOC -> "中国大学MOOC"
        ZHIDAO -> "知到"
        DINGTALK -> "钉钉"
        FEISHU -> "飞书"
        WECOM -> "企业微信"
        BILIBILI -> "B站"
        XIAOHONGSHU -> "小红书"
        TAOBAO -> "淘宝"
        JD -> "京东"
        MEITUAN -> "美团"
        JIAOWU -> "教务APP"
        XUEXITONG -> "学习通"
        else -> "其他"
    }

    /** 图标徽章文字（离线可用，不依赖图片资源） */
    fun badge(v: String): String = AppRegistry.meta(v)?.badge ?: when (v) {
        WECHAT -> "微"
        QQ -> "Q"
        SMS -> "短"
        DUOSHAN -> "闪"
        MOOC -> "慕"
        ZHIDAO -> "知"
        DINGTALK -> "钉"
        FEISHU -> "飞"
        WECOM -> "企"
        BILIBILI -> "B"
        XIAOHONGSHU -> "红"
        TAOBAO -> "淘"
        JD -> "京"
        MEITUAN -> "美"
        JIAOWU -> "教"
        XUEXITONG -> "学"
        else -> "其"
    }

    /** 品牌主色（徽章背景） */
    fun colorHex(v: String): String = AppRegistry.meta(v)?.color ?: when (v) {
        WECHAT -> "#09BB07"
        QQ -> "#12B7F5"
        SMS -> "#607D8B"
        DUOSHAN -> "#FF4081"
        MOOC -> "#D32F2F"
        ZHIDAO -> "#1976D2"
        DINGTALK -> "#3296FA"
        FEISHU -> "#3370FF"
        WECOM -> "#2EAB49"
        BILIBILI -> "#FB7299"
        XIAOHONGSHU -> "#FF2442"
        TAOBAO -> "#FF5000"
        JD -> "#E1251B"
        MEITUAN -> "#F0B400"
        JIAOWU -> "#00897B"
        XUEXITONG -> "#E53935"
        else -> "#9E9E9E"
    }

    /** 浅色卡片背景（用于待办来源区分） */
    fun lightColorHex(v: String): String = AppRegistry.meta(v)?.lightColor ?: when (v) {
        WECHAT -> "#E8F5E9"
        QQ -> "#E3F2FD"
        SMS -> "#ECEFF1"
        DUOSHAN -> "#FCE4EC"
        MOOC -> "#F3E5F5"
        ZHIDAO -> "#EDE7F6"
        DINGTALK -> "#E3F2FD"
        FEISHU -> "#E8EAFD"
        WECOM -> "#E8F5E9"
        BILIBILI -> "#FCE4EC"
        XIAOHONGSHU -> "#FFEBEE"
        TAOBAO -> "#FFF3E0"
        JD -> "#FFEBEE"
        MEITUAN -> "#FFF8E1"
        JIAOWU -> "#E0F2F1"
        XUEXITONG -> "#FFEBEE"
        else -> "#F5F5F5"
    }

    /** 待办来源标识色：教育类用深紫，与社交类明显区分 */
    fun todoColorHex(v: String): String = when (v) {
        MOOC, ZHIDAO, JIAOWU, XUEXITONG -> "#7B1FA2"
        else -> colorHex(v)
    }

    /** 深色主题下的来源底色（替代浅色 lightColorHex） */
    fun darkSurfaceHex(v: String): String = if (isEdu(v)) "#4A148C" else "#37474F"

    /** 是否教育类（作业 / 打卡 / 考试重点适配） */
    fun isEdu(v: String): Boolean = v in EDU || AppRegistry.meta(v)?.isEdu == true
}

/** 优先级 */
object Priority {
    const val HIGH = "high"
    const val MID = "mid"
    const val LOW = "low"
    fun label(v: String): String = when (v) {
        HIGH -> "高"
        MID -> "中"
        else -> "低"
    }
}

/** 解析分类（互斥） */
object ParseCategory {
    const val FILTERED = "filtered" // 广告 / 噪声，已过滤
    const val C = "C"               // 带时间的事件：待办 + 建议日程
    const val B = "B"               // 需要处理事务：待办
    const val A = "A"               // 纯闲聊：仅进通知流
    const val PENDING = "pending"   // 未解析
}

/** 任务标签（一眼看懂任务类型） */
object TaskType {
    const val CHECKIN = "checkin"   // 打卡任务
    const val HOMEWORK = "homework" // 作业截止
    const val EXAM = "exam"         // 考试任务
    const val REPLY = "reply"       // 消息回复
    const val GENERAL = "general"   // 普通提醒
    const val PEER_REVIEW = "peer_review" // v8.14.12：作业互评环节（慕课互评，独立事项）

    fun label(v: String): String = when (v) {
        CHECKIN -> "打卡任务"
        HOMEWORK -> "作业截止"
        EXAM -> "考试任务"
        REPLY -> "消息回复"
        PEER_REVIEW -> "互评"
        else -> "普通提醒"
    }

    /** 仪表盘卡片上的短标签 */
    fun shortLabel(v: String): String = when (v) {
        CHECKIN -> "打卡"
        HOMEWORK -> "作业"
        EXAM -> "考试"
        REPLY -> "消息"
        PEER_REVIEW -> "互评"
        else -> "提醒"
    }

    fun colorHex(v: String): String = when (v) {
        CHECKIN -> "#EF6C00"     // 橙
        HOMEWORK -> "#C62828"    // 红
        EXAM -> "#AD1457"        // 玫红
        REPLY -> "#1565C0"       // 蓝
        PEER_REVIEW -> "#6A1B9A" // 紫（互评）
        else -> "#757575"        // 灰
    }

    /** v4.3 UI：浅底深字标签底色的规范色值（文案与配色强绑定） */
    /** v8.1 提亮：任务类型标签底色更亮更清爽，冷灰雾色系，保留语义辨识度 */
    fun chipBgHex(v: String): String = when (v) {
        CHECKIN -> "#DFF3EC"     // 亮雾青绿
        HOMEWORK -> "#FBF1DF"    // 亮雾琥珀
        EXAM -> "#FCE8E8"        // 亮雾红
        REPLY -> "#E8EBFA"       // 亮雾蓝紫（无纯蓝）
        PEER_REVIEW -> "#F3E8FA" // 亮雾紫（互评）
        else -> "#EDF3F7"        // 冷灰
    }

    /** v8.1：浅底深字标签的文字色（提亮后仍保证对比清晰） */
    fun chipFgHex(v: String): String = when (v) {
        CHECKIN -> "#248F7C"
        HOMEWORK -> "#A8742F"
        EXAM -> "#C45460"
        REPLY -> "#6667AE"
        PEER_REVIEW -> "#7B4A9E"
        else -> "#5A6E7A"
    }
}

/** 待办状态 */
object TodoStatus {
    const val PENDING = "pending"
    const val DONE = "done"
    const val IGNORED = "ignored"
}

/** 日程状态常量：v8.11 恢复日程完成键（首页/日程页/详情页 + 通知栏快捷完成），DB v13 列沿用不动 */
object ScheduleStatus {
    const val PENDING = "pending"
    const val DONE = "done"
}

/** 一条通知记录 */
data class NotificationRecord(
    var id: Long = 0,
    var sourceApp: String = AppSource.OTHER,
    var appRaw: String = "",
    var sender: String = "",
    var content: String = "",
    var receivedAt: String = "",       // yyyy-MM-dd'T'HH:mm:ss
    var parseCategory: String = ParseCategory.PENDING,
    var isFiltered: Boolean = false,
    var priority: String = Priority.LOW,
    var extractedTime: String = "",
    var relatedTodoId: Long = 0,
    var taskType: String = TaskType.GENERAL,
    /** v3.8 可解释判定理由：命中的词 / 时间识别情况 / 任务类型，供「识别日志」展示 */
    var parseReason: String = "",
    /** v3.8 是否由 AI 兜底最终判为待办（区别于本地规则判定） */
    var aiUsed: Boolean = false,
    /** v5.5 AI 复核留痕：无论捞回与否都记录 AI 的结论，让用户看得见 AI 是否工作 */
    var aiNote: String = "",
)

/** 一条待办 */
data class TodoRecord(
    var id: Long = 0,
    var title: String = "",
    var priority: String = Priority.LOW,
    var dueAt: String = "",            // 空串表示无截止时间
    var source: String = "manual",     // manual / notification
    var sourceNotificationId: Long = 0,
    var status: String = TodoStatus.PENDING,
    var createdAt: String = "",
    var completedAt: String = "",
    var remindEnabled: Boolean = true,
    var lastRemindedAt: String = "",
    /** v5.8 分级提醒已进入的档位（9999=未提醒；值越小越临近，见 ReminderPolicy） */
    var remindStage: Int = 9999,
    var note: String = "",
    var taskType: String = TaskType.GENERAL,
    var sourceApp: String = AppSource.OTHER,
)

/** 一条日程 */
data class ScheduleRecord(
    var id: Long = 0,
    var title: String = "",
    var startAt: String = "",
    var endAt: String = "",
    var location: String = "",
    var source: String = "manual",
    var sourceTodoId: Long = 0,
    var sourceNotificationId: Long = 0,
    var remindEnabled: Boolean = true,
    var calendarSynced: Boolean = false,
    var lastRemindedAt: String = "",
    /** v5.8 分级提醒已进入的档位（9999=未提醒；值越小越临近，见 ReminderPolicy） */
    var remindStage: Int = 9999,
    var createdAt: String = "",
    var description: String = "",
    /** v8.8：日程完成状态（pending / done），默认 pending 保证老数据与新插入均为未完成 */
    var status: String = ScheduleStatus.PENDING,
    /** v8.8：完成时间 ISO 串，未完成为空 */
    var completedAt: String = "",
)

/** AI 解析结果 */
data class ParseResult(
    var category: String = ParseCategory.A,
    var isFiltered: Boolean = false,
    var priority: String = Priority.LOW,
    var extractedTime: String = "",
    var title: String = "",
    /** v5.4：从通知里提取的地点，用于写入日程与系统日历的地点字段 */
    var location: String = "",
    var suggestSchedule: Boolean = false,
    var filterReason: String = "",
    var taskType: String = TaskType.GENERAL,
    /** v3.8 解析器生成的可解释判定理由，由通知入库主流程写入 NotificationRecord */
    var parseReason: String = "",
    /** v4.1：社交闲聊被本地规则直接过滤时置 true，跳过 AI 兜底（避免又把闲聊捡回待办） */
    var skipAi: Boolean = false,
)

/** 统一时间工具（ISO 字符串字典序 == 时间序，便于数据库比较） */
object TimeUtil {
    fun iso(date: Date): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.CHINA).format(date)
    fun iso(cal: java.util.Calendar): String = iso(cal.time)
    fun dateStr(date: Date): String = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(date)
    fun parse(iso: String): Date? = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.CHINA).parse(iso)
    } catch (e: Exception) {
        null
    }

    /** 展示用：2026-11-20 15:00 */
    fun display(iso: String): String {
        if (iso.isBlank()) return ""
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(parse(iso) ?: return iso)
        } catch (e: Exception) {
            iso
        }
    }

    /** 简短展示：11-20 15:00 */
    fun displayShort(iso: String): String {
        if (iso.isBlank()) return ""
        return try {
            SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(parse(iso) ?: return iso)
        } catch (e: Exception) {
            iso
        }
    }
}
