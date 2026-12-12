package com.example.notifyforwarder

import java.util.Date

/**
 * v8.5：通知正文保留期清理器（纯本地，无网络、无第三方库）。
 *
 * 每天最多自动清理一次：超过 [LocalConfig.noticeRetentionDays] 天的通知，
 * 正文被替换成占位文本，通知记录本身（来源、时间、分类等元数据）保留，
 * 这样既缩减了敏感原文留存时间，又不破坏统计与溯源。
 *
 * 调用时机建议：App 启动时（UI 线程轻量调用即可，SQL 为单条 UPDATE）。
 */
object NoticeRetentionCleaner {

    /**
     * 执行一次通知正文清理。
     *
     * @param db 本地数据库
     * @param config 本地配置（保留天数 / 当天去重标记）
     * @param force true 时忽略「当天已清理」的去重标记，强制清理（隐私页手动触发）
     * @param nowMillis 当前时间毫秒，默认系统时间；传入固定值便于测试
     * @return 本次被清理的通知条数；当天已清理且非强制时返回 0
     */
    fun run(
        db: AppDatabase,
        config: LocalConfig,
        force: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val today = TimeUtil.dateStr(Date(nowMillis))
        // 去重：同一天只清理一次，避免重复扫描数据库
        if (!force && config.lastNoticeCleanDate == today) return 0

        val retentionDays = config.noticeRetentionDays
        val cutoffMillis = nowMillis - retentionDays.toLong() * 24L * 60L * 60L * 1000L
        val cutoffIso = TimeUtil.iso(Date(cutoffMillis))
        val cleared = db.clearExpiredNoticeContents(cutoffIso)

        // 只有清理真正执行成功才写去重标记；force 场景同样更新为今天
        config.lastNoticeCleanDate = today
        return cleared
    }
}
