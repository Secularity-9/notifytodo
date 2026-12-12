package com.example.notifyforwarder

import android.content.Context

/**
 * 本地偏好设置（v3.0）。
 *
 * 与旧版「转发配置」的本质区别：
 * - 不再保存电脑 IP、端口、token（这些字段已彻底删除）；
 * - 只保存手机本地的运行偏好：复盘时间、提醒开关、过滤开关、主题、自定义 APP。
 *
 * init 时把自定义 APP 注册进 AppRegistry，使 AppSource.label/color 等方法
 * 无需 Context 即可解析用户新增的来源。
 */
class LocalConfig(context: Context) {

    private val prefs = context.getSharedPreferences("local_config", Context.MODE_PRIVATE)

    init {
        AppRegistry.clear()
        for (meta in customApps) AppRegistry.register(meta)
    }

    /** 每日复盘时间，格式 HH:mm，默认 22:30（用户已设定的时间保持优先） */
    var reviewTime: String
        get() = prefs.getString(KEY_REVIEW_TIME, "22:30") ?: "22:30"
        set(value) = prefs.edit().putString(KEY_REVIEW_TIME, value).apply()

    /** 提醒检查间隔（分钟），默认 1 分钟 */
    var reminderIntervalMinutes: Int
        get() = prefs.getInt(KEY_REMIND_INTERVAL, 1)
        set(value) = prefs.edit().putInt(KEY_REMIND_INTERVAL, value).apply()

    /** 是否启用到点提醒 */
    var reminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_REMIND_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_REMIND_ENABLED, value).apply()

    /** 是否启用每晚自动复盘 */
    var reviewEnabled: Boolean
        get() = prefs.getBoolean(KEY_REVIEW_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_REVIEW_ENABLED, value).apply()

    /**
     * v4.1：晚间播报开关（默认开启）。
     * 每晚复盘触发时，额外把「明天日程 + 今天未做完」正文直接推到通知栏，
     * 用户不点进 APP 也能看到每天该干的事。依赖 reviewEnabled 与通知权限。
     */
    var nightlyBriefEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHTLY_BRIEF_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NIGHTLY_BRIEF_ENABLED, value).apply()

    /**
     * v8.14.0：通知栏「今日待办」卡片是否常驻（默认开启，即图里的「常驻中」）。
     * 关掉后通知可被用户手动划掉；再打开时下次 refresh 恢复常驻。
     */
    var cardOngoing: Boolean
        get() = prefs.getBoolean(KEY_CARD_ONGOING, true)
        set(value) = prefs.edit().putBoolean(KEY_CARD_ONGOING, value).apply()

    /** v8.14.0：v8.13.0 旧单条常驻通知是否已迁移清理（首次 refresh 只清一次） */
    var cardMigrated: Boolean
        get() = prefs.getBoolean(KEY_CARD_MIGRATED, false)
        set(value) = prefs.edit().putBoolean(KEY_CARD_MIGRATED, value).apply()

    /**
     * v8.14.4：通知栏自检提示是否已弹过。
     * 权限开着但卡片没进通知栏时弹一次诊断窗，之后不再打扰（用户可随时在「我的」页自检）。
     */
    var cardSelfCheckShown: Boolean
        get() = prefs.getBoolean(KEY_CARD_SELF_CHECK_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_CARD_SELF_CHECK_SHOWN, value).apply()

    /**
     * v8.14.11：深蓝紫磨砂卡是否作为唯一常驻卡启用（默认关，用户手动开启）。
     * 开启后标准卡 4003 让位、所有完成路径统一刷新磨砂卡；关闭后自动恢复标准卡。
     * 用 SharedPreferences 持久化，进程重启不丢失。
     */
    var fancyCardEnabled: Boolean
        get() = prefs.getBoolean(KEY_FANCY_CARD_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_FANCY_CARD_ENABLED, value).apply()

    /** 是否过滤广告 / 营销通知 */
    var filterNoise: Boolean
        get() = prefs.getBoolean(KEY_FILTER_NOISE, true)
        set(value) = prefs.edit().putBoolean(KEY_FILTER_NOISE, value).apply()

    /** 主题模式：light / dark */
    var themeMode: String
        get() = prefs.getString(KEY_THEME, ThemeMode.LIGHT) ?: ThemeMode.LIGHT
        set(value) = prefs.edit().putString(KEY_THEME, value).apply()

    /**
     * v4.0：我的名字，用于群聊 @ 提及过滤。
     * 群里 @ 了别人但没有 @ 本人（也没有 @所有人 / @全体成员）时，不生成待办。
     * 默认「你本人」，可在「个人设置」弹窗中修改；@提及过滤默认即生效，无需开启开关。
     */
    var myName: String
        get() = prefs.getString(KEY_MY_NAME, "你本人") ?: "你本人"
        set(value) = prefs.edit().putString(KEY_MY_NAME, value).apply()

    /**
     * v4.0：有明确时间的日程是否自动写入手机系统官方日历（默认开启）。
     * 无时间的待办仍留在 APP 内。日历权限未授予时写入会静默失败，不影响主流程。
     */
    var autoSyncCalendar: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_CALENDAR, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SYNC_CALENDAR, value).apply()

    /**
     * v4.2：识别到带截止日期的任务（作业、考试、复习等）后，
     * 是否在系统日历里额外插入一条「提前准备」日程。
     * 默认开启；依赖 autoSyncCalendar 与日历读写权限。
     */
    var prepReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_PREP_REMINDER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PREP_REMINDER_ENABLED, value).apply()

    /** v4.2：提前几天生成准备日程，默认 1 天（可选 1 / 2 / 3） */
    var prepReminderDays: Int
        get() = prefs.getInt(KEY_PREP_REMINDER_DAYS, 1).coerceIn(1, 3)
        set(value) = prefs.edit().putInt(KEY_PREP_REMINDER_DAYS, value.coerceIn(1, 3)).apply()

    /** v4.2：提前准备日程固定在当天的哪个时间点，格式 HH:mm，默认 20:00 */
    var prepReminderTime: String
        get() = prefs.getString(KEY_PREP_REMINDER_TIME, "20:00") ?: "20:00"
        set(value) = prefs.edit().putString(KEY_PREP_REMINDER_TIME, value).apply()

    /**
     * v8.14.12：APP 通知栏天级提前提醒开关（默认开）。
     * 考试提前 1 天、作业/互评提前 2 天和 1 天，由本 APP 弹通知，不依赖系统日历。
     */
    var dayLeadEnabled: Boolean
        get() = prefs.getBoolean(KEY_DAY_LEAD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_DAY_LEAD_ENABLED, value).apply()

    /**
     * v8.14.13：锁屏通知隐私（默认隐藏内容）。true=锁屏只显示「你有新提醒」，
     * 不泄露待办/日程正文；用户可在「我的」页改回「锁屏显示内容」。
     */
    var lockScreenPrivate: Boolean
        get() = prefs.getBoolean(KEY_LOCK_SCREEN_PRIVATE, true)
        set(value) = prefs.edit().putBoolean(KEY_LOCK_SCREEN_PRIVATE, value).apply()

    /**
     * v8.2：过期自动清理开关（默认开启）。
     * 打开时，截止/开始时间已过的未完成待办与日程会在 App 打开时自动软删除（可到回收站恢复），
     * 并清理对应的系统日历事件。已完成的待办不受影响（保留给复盘/历史）。
     */
    var autoCleanExpired: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLEAN_EXPIRED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CLEAN_EXPIRED, value).apply()

    /**
     * v8.2：过期宽限小时数（默认 0）。过期超过该小时数才清理，避免刚好过时间就被移走。
     * 取值范围 0~168（一周）。
     */
    var expiryGraceHours: Int
        get() = prefs.getInt(KEY_EXPIRY_GRACE_HOURS, 0).coerceIn(0, 168)
        set(value) = prefs.edit().putInt(KEY_EXPIRY_GRACE_HOURS, value.coerceIn(0, 168)).apply()

    /** v8.2：上次执行过期清理的日期 yyyy-MM-dd（每天最多自动清一次，避免反复扫日历） */
    var lastExpiryCleanDate: String
        get() = prefs.getString(KEY_LAST_EXPIRY_CLEAN_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_EXPIRY_CLEAN_DATE, value).apply()

    /**
     * v8.11.4：已完成待办自动清理开关（默认开启）。
     * 完成时间超过 [doneTodoRetentionDays] 天的待办会在打开 App 时软删到回收站，
     * 但系统日历事件与 APP 日程记录原样保留（用户明确要求「日历中保存着」）。
     */
    var autoCleanDoneTodos: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLEAN_DONE_TODOS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CLEAN_DONE_TODOS, value).apply()

    /** v8.11.4：已完成待办的保留天数，默认 3，范围 1..365 */
    var doneTodoRetentionDays: Int
        get() = prefs.getInt(KEY_DONE_TODO_RETENTION_DAYS, 3).coerceIn(1, 365)
        set(value) = prefs.edit().putInt(KEY_DONE_TODO_RETENTION_DAYS, value.coerceIn(1, 365)).apply()

    /** v8.11.4：上次执行完成待办清理的日期 yyyy-MM-dd（每天最多一次） */
    var lastDoneCleanDate: String
        get() = prefs.getString(KEY_LAST_DONE_CLEAN_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_DONE_CLEAN_DATE, value).apply()

    /**
     * v8.5：通知原始正文保留天数，默认 30 天，范围 1..365。
     * 超过该天数的通知只保留元数据，正文由 NoticeRetentionCleaner 替换为占位文本。
     */
    var noticeRetentionDays: Int
        get() = prefs.getInt(KEY_NOTICE_RETENTION_DAYS, 30).coerceIn(1, 365)
        set(value) = prefs.edit().putInt(KEY_NOTICE_RETENTION_DAYS, value.coerceIn(1, 365)).apply()

    /**
     * v8.5：AI 生成的日程是否需要用户确认后才写入系统日历，默认 true。
     * true 时只进 APP 内待确认列表，不直接改系统日历；false 时才按旧版行为自动写入。
     */
    var aiCalendarNeedsConfirm: Boolean
        get() = prefs.getBoolean(KEY_AI_CALENDAR_NEEDS_CONFIRM, true)
        set(value) = prefs.edit().putBoolean(KEY_AI_CALENDAR_NEEDS_CONFIRM, value).apply()

    /** v8.5：上次执行通知正文保留清理的日期 yyyy-MM-dd（每天最多自动清一次） */
    var lastNoticeCleanDate: String
        get() = prefs.getString(KEY_LAST_NOTICE_CLEAN_DATE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_NOTICE_CLEAN_DATE, value).apply()

    /**
     * v8.7：通知时间变更智能识别开关（默认开启）。
     * 关闭后完全不启用本地候选筛选 / AI 二次确认 / 自动改期，通知走原有新建流程。
     */
    var timeChangeEnabled: Boolean
        get() = prefs.getBoolean(KEY_TIME_CHANGE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_TIME_CHANGE_ENABLED, value).apply()

    // ------------------------------------------------------------------
    // APP 白名单：每个来源独立开关。
    // v8.5 起默认全部关闭：不读取任何 App 通知，只有用户手动勾选才采集。
    // ------------------------------------------------------------------
    /** 某个 APP 的通知监听是否开启（v8.5 起默认 false，用户手动勾选后才为 true） */
    fun isAppEnabled(app: String): Boolean = prefs.getBoolean("$KEY_APP_ENABLED$app", false)

    /** 设置某个 APP 的监听开关 */
    fun setAppEnabled(app: String, enabled: Boolean) {
        prefs.edit().putBoolean("$KEY_APP_ENABLED$app", enabled).apply()
    }

    /** 取全部白名单状态（内置 16 项 + 自定义项） */
    fun whitelist(): Map<String, Boolean> =
        AppRegistry.allKeys(AppSource.BUILTIN).associateWith { isAppEnabled(it) }

    // ------------------------------------------------------------------
    // 自定义 APP：名称 / 徽章 / 颜色 / 是否教育类 / 包名关键字
    // ------------------------------------------------------------------
    var customApps: List<AppMeta>
        get() = (prefs.getStringSet(KEY_CUSTOM_APPS, emptySet()) ?: emptySet())
            .mapNotNull { AppMeta.deserialize(it) }
        set(value) = prefs.edit()
            .putStringSet(KEY_CUSTOM_APPS, value.map { it.serialize() }.toSet())
            .apply()

    /** 新增一个自定义 APP，返回其 key（用于白名单开关） */
    fun addCustomApp(
        label: String,
        color: String,
        isEdu: Boolean,
        packageHint: String,
        keywords: List<String> = emptyList()
    ): AppMeta {
        val key = "custom_${System.currentTimeMillis()}"
        val meta = AppMeta(
            key = key,
            label = label.trim().ifEmpty { "自定义APP" },
            badge = label.trim().take(1).ifEmpty { "自" },
            color = color.ifEmpty { "#6366F1" },
            lightColor = "#EEF2FF",
            isEdu = isEdu,
            packageHint = packageHint.trim(),
            keywords = keywords
        )
        customApps = customApps + meta
        AppRegistry.register(meta)
        // 新增默认开启监听
        setAppEnabled(key, true)
        return meta
    }

    /** 删除自定义 APP，同时移除其白名单开关 */
    fun removeCustomApp(key: String) {
        customApps = customApps.filterNot { it.key == key }
        AppRegistry.clear()
        for (meta in customApps) AppRegistry.register(meta)
        prefs.edit().remove("$KEY_APP_ENABLED$key").apply()
    }

    /** 已从白名单列表移除的内置 APP（用户主动删除后不再显示，重启后依然生效） */
    var removedBuiltinApps: Set<String>
        get() = prefs.getStringSet(KEY_REMOVED_BUILTIN, emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_REMOVED_BUILTIN, value).apply()

    /** 当前白名单实际可见的 APP：未被移除的内置项 + 全部自定义项 */
    fun visibleApps(): List<String> =
        AppRegistry.allKeys(AppSource.BUILTIN).filterNot { it in removedBuiltinApps }

    /**
     * 是否正在监听该 APP。
     * 取消勾选仅表示「暂停监听」（开关状态保留）；从列表删除则彻底移除。
     */
    fun isMonitored(app: String): Boolean =
        app !in removedBuiltinApps && isAppEnabled(app)

    /** 统一删除入口：内置 APP 记入移除集合，自定义 APP 直接删除 */
    fun removeApp(key: String) {
        if (key.startsWith("custom_")) removeCustomApp(key)
        else removedBuiltinApps = removedBuiltinApps + key
    }

    companion object {
        private const val KEY_REVIEW_TIME = "review_time"
        private const val KEY_REMIND_INTERVAL = "remind_interval"
        private const val KEY_REMIND_ENABLED = "remind_enabled"
        private const val KEY_REVIEW_ENABLED = "review_enabled"
        private const val KEY_NIGHTLY_BRIEF_ENABLED = "nightly_brief_enabled"
        // v8.14.0：常驻卡片开关 / 旧通知迁移标志
        private const val KEY_CARD_ONGOING = "card_ongoing"
        private const val KEY_CARD_MIGRATED = "card_migrated"
        private const val KEY_CARD_SELF_CHECK_SHOWN = "card_self_check_shown"
        private const val KEY_FANCY_CARD_ENABLED = "fancy_card_enabled"
        private const val KEY_FILTER_NOISE = "filter_noise"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_APP_ENABLED = "app_enabled_"
        private const val KEY_CUSTOM_APPS = "custom_apps"
        private const val KEY_REMOVED_BUILTIN = "removed_builtin_apps"
        private const val KEY_MY_NAME = "my_name"
        private const val KEY_AUTO_SYNC_CALENDAR = "auto_sync_calendar"
        private const val KEY_PREP_REMINDER_ENABLED = "prep_reminder_enabled"
        private const val KEY_PREP_REMINDER_DAYS = "prep_reminder_days"
        private const val KEY_PREP_REMINDER_TIME = "prep_reminder_time"
        private const val KEY_DAY_LEAD_ENABLED = "day_lead_enabled"
        private const val KEY_LOCK_SCREEN_PRIVATE = "lock_screen_private"
        private const val KEY_AUTO_CLEAN_EXPIRED = "auto_clean_expired"
        private const val KEY_EXPIRY_GRACE_HOURS = "expiry_grace_hours"
        private const val KEY_LAST_EXPIRY_CLEAN_DATE = "last_expiry_clean_date"
        // v8.11.4：已完成待办自动清理
        private const val KEY_AUTO_CLEAN_DONE_TODOS = "auto_clean_done_todos"
        private const val KEY_DONE_TODO_RETENTION_DAYS = "done_todo_retention_days"
        private const val KEY_LAST_DONE_CLEAN_DATE = "last_done_clean_date"
        // v8.5：数据生命周期 / 隐私安全升级
        private const val KEY_NOTICE_RETENTION_DAYS = "notice_retention_days"
        private const val KEY_AI_CALENDAR_NEEDS_CONFIRM = "ai_calendar_needs_confirm"
        private const val KEY_LAST_NOTICE_CLEAN_DATE = "last_notice_clean_date"
        // v8.7：时间变更智能识别开关
        private const val KEY_TIME_CHANGE_ENABLED = "time_change_enabled"
    }
}
