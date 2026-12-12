package com.example.notifyforwarder

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Dashboard 顶部四项统计数据 */
data class DashboardStats(
    val todayNotifications: Int = 0,
    val totalTodos: Int = 0,
    val doneTodos: Int = 0,
    val accuracyPercent: Int = 0
)

/** v5.2 正样本库：用户教过 APP 的「这类是待办」，下次同类直接照此生成 */
data class LearnedTodo(
    val title: String,
    val taskType: String,
    val priority: String,
    val dueAt: String,
    // v6.5：命中后据此强化置信度
    val fingerprint: String = "",
    val hits: Int = 0,
    val weight: Int = 1
)

/** v5.9 学习库可视化：一条样本（正/负样本通用，负样本的业务字段为空） */
data class LearningSample(
    val fingerprint: String,
    val sample: String,
    val createdAt: String,
    val title: String = "",
    val taskType: String = "",
    val priority: String = "",
    val dueAt: String = "",
    // v6.5：命中次数 + 用户确认权重（越用越准的核心依据）
    val hits: Int = 0,
    val weight: Int = 1
)

/**
 * v8.11 学习库数据体检结果——把「看起来丢了」的真实条数摆出来。
 * label=2 是 v8.9/v8.10 三分类时期写进 nb_samples 的历史日程样本，
 * 回退版读不到界面上看不见，但三张表从未 DROP，数据仍在。
 */
data class LearningLibraryHealth(
    val learnedTodos: Int = 0,
    val falsePositives: Int = 0,
    val nbSamples: Int = 0,
    val nbLabel2: Int = 0,
    val nbModelTokens: Int = 0
)

/** v6.6：本地二分类标注样本（用户【是待办/忽略】喂进 NB 增量学习） */
data class NbSample(
    val id: Long = 0,
    val content: String,
    val label: Boolean,          // true=待办 false=忽略
    val fingerprint: String = "",
    val trained: Boolean = false,
    val createdAt: String = ""
)

/** v6.6：复核队列项（概率落在中间区间、等用户标记的通知） */
data class ReviewItem(
    val id: Long = 0,
    val content: String,
    val sourceApp: String = "",
    val prob: Float = 0.5f,
    val createdAt: String = ""
)

/**
 * 全局数据库单例，避免重复打开 SQLiteOpenHelper。
 * 所有访问都通过 applicationContext，防止持有 Activity 导致泄漏。
 */
object DbProvider {
    @Volatile
    private var instance: AppDatabase? = null

    fun get(context: Context): AppDatabase = instance ?: synchronized(this) {
        instance ?: AppDatabase(context.applicationContext).also { instance = it }
    }
}

/**
 * 本地 SQLite 数据库。
 *
 * 表结构对齐电脑端版本：notifications / todos / schedules / review_logs。
 * 时间统一用 ISO 字符串 yyyy-MM-dd'T'HH:mm:ss 存储，字典序即时间序，
 * 因此可以直接用 SQL 的 < / > / BETWEEN 做时间比较。
 *
 * 注意：Android 的 SQLite 操作可能耗时，调用方应放在子线程（通知服务里
 * 已用单线程池串行执行），UI 线程只做轻量查询（数据量小，实测无卡顿）。
 */
class AppDatabase(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "notify_todo_local.db"
        // v2：task_type / todos.source_app；v3：notifications.parse_reason / ai_used（识别日志）
        // v4.5：todos.deleted 软删除标记（SummaryGenerator.getVisibleTodos 从源头剔除已删除项）
        // v5.1：false_positives 误判样本表（用户在识别日志里「这不是待办」一键纠正，本地学习）
        // v5.2：learned_todos 正样本库（用户「恢复为待办」时记住，双向库越用越准）
        // v5.5：notifications.ai_note —— AI 复核留痕，无论捞回与否都记结论，用户看得见 AI 是否工作
        // v5.8：todos / schedules.remind_stage —— 分级提醒档位（考试提前30分、作业临近重复提醒）
        // v6.5：false_positives / learned_todos 增加 hits/weight —— 相似度学习引擎的置信度（越用越准）
        // v6.6：nb_model / nb_samples / review_queue —— 本地 TF-IDF+NB 增量二分类模块
        // v8.2：schedules.deleted 软删除标记（过期自动清理，可恢复）——必须追加在表末尾，不动既有列索引
        // v8.8：schedules.status / completed_at 日程完成态——同样追加在表末尾，不动既有列索引
        // v8.9：新增 learned_schedules 日程样本表；nb_samples.label 列沿用 INTEGER
        // v8.7 回退版：保持 DB_VERSION=13 与全部表结构不变，避免覆盖安装时 onDowngrade 崩溃；
        // 但识别/训练链路不再读写 learned_schedules，NB 只按 0=忽略 / 1=待办 解释 label。
        // 历史 2=日程 样本一律按「忽略」处理，绝不参与日程判定。
        const val DB_VERSION = 13
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS notifications (
                id                INTEGER PRIMARY KEY AUTOINCREMENT,
                source_app        TEXT NOT NULL,
                app_raw           TEXT,
                sender            TEXT,
                content           TEXT NOT NULL,
                received_at       TEXT NOT NULL,
                parse_category    TEXT NOT NULL DEFAULT 'pending',
                is_filtered       INTEGER NOT NULL DEFAULT 0,
                priority          TEXT,
                extracted_time    TEXT,
                related_todo_id   INTEGER,
                is_ignored        INTEGER NOT NULL DEFAULT 0,
                task_type         TEXT NOT NULL DEFAULT 'general',
                parse_reason      TEXT NOT NULL DEFAULT '',
                ai_used           INTEGER NOT NULL DEFAULT 0,
                ai_note           TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_notifications_time ON notifications(received_at DESC)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS todos (
                id                     INTEGER PRIMARY KEY AUTOINCREMENT,
                title                  TEXT NOT NULL,
                priority               TEXT NOT NULL DEFAULT 'low',
                due_at                 TEXT,
                source                 TEXT NOT NULL DEFAULT 'manual',
                source_notification_id INTEGER,
                status                 TEXT NOT NULL DEFAULT 'pending',
                created_at             TEXT NOT NULL,
                completed_at           TEXT,
                remind_enabled         INTEGER NOT NULL DEFAULT 1,
                last_reminded_at       TEXT,
                remind_stage           INTEGER NOT NULL DEFAULT 9999,
                note                   TEXT,
                task_type              TEXT NOT NULL DEFAULT 'general',
                source_app             TEXT NOT NULL DEFAULT 'other',
                deleted                INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_todos_status ON todos(status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_todos_due ON todos(due_at)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS schedules (
                id                     INTEGER PRIMARY KEY AUTOINCREMENT,
                title                  TEXT NOT NULL,
                start_at               TEXT NOT NULL,
                end_at                 TEXT,
                location               TEXT,
                source                 TEXT NOT NULL DEFAULT 'manual',
                source_todo_id         INTEGER,
                source_notification_id INTEGER,
                remind_enabled         INTEGER NOT NULL DEFAULT 1,
                calendar_synced        INTEGER NOT NULL DEFAULT 0,
                last_reminded_at       TEXT,
                remind_stage           INTEGER NOT NULL DEFAULT 9999,
                created_at             TEXT NOT NULL,
                description            TEXT,
                deleted                INTEGER NOT NULL DEFAULT 0,
                status                 TEXT NOT NULL DEFAULT 'pending',
                completed_at           TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_schedules_start ON schedules(start_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_schedules_status ON schedules(status)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS review_logs (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                review_date  TEXT NOT NULL UNIQUE,
                content      TEXT NOT NULL,
                generated_at TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS false_positives (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                fingerprint  TEXT NOT NULL UNIQUE,
                sample       TEXT NOT NULL,
                created_at   TEXT NOT NULL,
                hits         INTEGER NOT NULL DEFAULT 1,
                weight       INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        // v5.2：正样本库——用户手动恢复为待办时记住，同类通知下次直接生成待办
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS learned_todos (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                fingerprint  TEXT NOT NULL UNIQUE,
                sample       TEXT NOT NULL,
                title        TEXT NOT NULL,
                task_type    TEXT NOT NULL DEFAULT 'general',
                priority     TEXT NOT NULL DEFAULT 'low',
                due_at       TEXT NOT NULL DEFAULT '',
                created_at   TEXT NOT NULL,
                hits         INTEGER NOT NULL DEFAULT 1,
                weight       INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        // v8.9：日程正样本库——用户标记「这是日程」后记住，同类通知判为日程（待办+日程都建）
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS learned_schedules (
                id           INTEGER PRIMARY KEY AUTOINCREMENT,
                fingerprint  TEXT NOT NULL UNIQUE,
                sample       TEXT NOT NULL,
                title        TEXT NOT NULL,
                task_type    TEXT NOT NULL DEFAULT 'general',
                priority     TEXT NOT NULL DEFAULT 'low',
                due_at       TEXT NOT NULL DEFAULT '',
                location     TEXT NOT NULL DEFAULT '',
                created_at   TEXT NOT NULL,
                hits         INTEGER NOT NULL DEFAULT 1,
                weight       INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        createNbTables(db)
    }

    /** v6.6：本地二分类模块的三张表（增量模型 / 标注样本 / 复核队列） */
    private fun createNbTables(db: SQLiteDatabase) {
        // 模型词频：每个 token 在两类下的累计 tf-idf 权重（增量学习的落点）
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS nb_model (
                token      TEXT NOT NULL,
                cls        INTEGER NOT NULL,
                weight     REAL NOT NULL DEFAULT 0,
                seen       INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (token, cls)
            )
            """.trimIndent()
        )
        // 类别文档计数（先验）：cls 1=待办 0=忽略
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS nb_prior (
                cls        INTEGER PRIMARY KEY,
                doc_count  INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        // 标注样本：用户【是待办/忽略】喂进来的原始文本，trained=1 表示已并入模型
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS nb_samples (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                content     TEXT NOT NULL,
                label       INTEGER NOT NULL,
                fingerprint TEXT NOT NULL,
                trained     INTEGER NOT NULL DEFAULT 0,
                created_at  TEXT NOT NULL
            )
            """.trimIndent()
        )
        // 复核队列：概率落在中间区间的通知，等用户标记
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS review_queue (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                content     TEXT NOT NULL,
                source_app  TEXT NOT NULL DEFAULT '',
                prob        REAL NOT NULL DEFAULT 0.5,
                created_at  TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 → v2：为已有安装补新增字段（覆盖安装旧版时数据不丢失）
        if (oldVersion < 2) {
            try { db.execSQL("ALTER TABLE notifications ADD COLUMN task_type TEXT NOT NULL DEFAULT 'general'") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE todos ADD COLUMN task_type TEXT NOT NULL DEFAULT 'general'") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE todos ADD COLUMN source_app TEXT NOT NULL DEFAULT 'other'") } catch (e: Exception) {}
        }
        // v2 → v3：识别日志字段；覆盖安装老数据时逐列 try/catch，列已存在则安全跳过
        if (oldVersion < 3) {
            try { db.execSQL("ALTER TABLE notifications ADD COLUMN parse_reason TEXT NOT NULL DEFAULT ''") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE notifications ADD COLUMN ai_used INTEGER NOT NULL DEFAULT 0") } catch (e: Exception) {}
        }
        // v3 → v4.5：软删除标记；覆盖安装时旧数据默认 deleted=0，全部视为可见
        if (oldVersion < 4) {
            try { db.execSQL("ALTER TABLE todos ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0") } catch (e: Exception) {}
        }
        // v4 → v5.1：误判样本表（一键纠错本地学习）
        if (oldVersion < 5) {
            try {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS false_positives (
                        id           INTEGER PRIMARY KEY AUTOINCREMENT,
                        fingerprint  TEXT NOT NULL UNIQUE,
                        sample       TEXT NOT NULL,
                        created_at   TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            } catch (e: Exception) {}
        }
        // v5 → v5.2：正样本库
        if (oldVersion < 6) {
            try {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS learned_todos (
                        id           INTEGER PRIMARY KEY AUTOINCREMENT,
                        fingerprint  TEXT NOT NULL UNIQUE,
                        sample       TEXT NOT NULL,
                        title        TEXT NOT NULL,
                        task_type    TEXT NOT NULL DEFAULT 'general',
                        priority     TEXT NOT NULL DEFAULT 'low',
                        due_at       TEXT NOT NULL DEFAULT '',
                        created_at   TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            } catch (e: Exception) {}
        }
        // v6 → v5.5：AI 复核留痕字段；覆盖安装旧库逐列 try/catch，避免升级崩溃
        if (oldVersion < 7) {
            try { db.execSQL("ALTER TABLE notifications ADD COLUMN ai_note TEXT NOT NULL DEFAULT ''") } catch (e: Exception) {}
        }
        // v7 → v5.8：分级提醒档位。老记录默认 9999（未提醒），升级后会按新策略重新走分级提醒
        if (oldVersion < 8) {
            try { db.execSQL("ALTER TABLE todos ADD COLUMN remind_stage INTEGER NOT NULL DEFAULT 9999") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE schedules ADD COLUMN remind_stage INTEGER NOT NULL DEFAULT 9999") } catch (e: Exception) {}
        }
        // v8 → v6.5：相似度学习引擎的置信度字段，老样本默认 hits=1 / weight=1
        if (oldVersion < 9) {
            try { db.execSQL("ALTER TABLE false_positives ADD COLUMN hits INTEGER NOT NULL DEFAULT 1") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE false_positives ADD COLUMN weight INTEGER NOT NULL DEFAULT 1") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE learned_todos ADD COLUMN hits INTEGER NOT NULL DEFAULT 1") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE learned_todos ADD COLUMN weight INTEGER NOT NULL DEFAULT 1") } catch (e: Exception) {}
        }
        // v9 → v6.6：本地二分类模块三张表；老用户升级后从零开始学（冷启动自动回退关键词规则）
        if (oldVersion < 10) {
            try { createNbTables(db) } catch (e: Exception) {}
        }
        // v10 → v8.2：日程软删除标记（过期自动清理，可恢复）。追加在表末尾，老数据默认 deleted=0 全部可见
        if (oldVersion < 11) {
            try { db.execSQL("ALTER TABLE schedules ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0") } catch (e: Exception) {}
        }
        // v11 → v8.8：日程完成态。追加在表末尾（deleted 之后），老数据默认 pending 全部视为未完成
        if (oldVersion < 12) {
            try { db.execSQL("ALTER TABLE schedules ADD COLUMN status TEXT NOT NULL DEFAULT 'pending'") } catch (e: Exception) {}
            try { db.execSQL("ALTER TABLE schedules ADD COLUMN completed_at TEXT") } catch (e: Exception) {}
        }
        // v12 → v8.9：三分类日程样本表。nb_samples/cls 沿用 INTEGER 存 0/1/2，无需 ALTER
        if (oldVersion < 13) {
            try { db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS learned_schedules (
                    id           INTEGER PRIMARY KEY AUTOINCREMENT,
                    fingerprint  TEXT NOT NULL UNIQUE,
                    sample       TEXT NOT NULL,
                    title        TEXT NOT NULL,
                    task_type    TEXT NOT NULL DEFAULT 'general',
                    priority     TEXT NOT NULL DEFAULT 'low',
                    due_at       TEXT NOT NULL DEFAULT '',
                    location     TEXT NOT NULL DEFAULT '',
                    created_at   TEXT NOT NULL,
                    hits         INTEGER NOT NULL DEFAULT 1,
                    weight       INTEGER NOT NULL DEFAULT 1
                )
                """.trimIndent()
            ) } catch (e: Exception) {}
        }
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------
    fun insertNotification(n: NotificationRecord): Long = writableDatabase.insert(
        "notifications", null, ContentValues().apply {
            put("source_app", n.sourceApp)
            put("app_raw", n.appRaw)
            put("sender", n.sender)
            put("content", n.content)
            put("received_at", n.receivedAt)
            put("parse_category", n.parseCategory)
            put("is_filtered", if (n.isFiltered) 1 else 0)
            put("priority", n.priority)
            put("extracted_time", n.extractedTime)
            put("related_todo_id", n.relatedTodoId)
            put("task_type", n.taskType)
            put("parse_reason", n.parseReason)
            put("ai_used", if (n.aiUsed) 1 else 0)
            put("ai_note", n.aiNote)
        }
    )

    /** v5.1：用户纠错后把通知标为已过滤（含 is_filtered 位），保证列表与统计口径一致 */
    fun markNotificationFiltered(id: Long) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply {
                put("parse_category", ParseCategory.FILTERED)
                put("is_filtered", 1)
                put("related_todo_id", 0L)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /** 回填解析分类与关联的待办 id */
    fun updateNotificationParse(id: Long, category: String, todoId: Long) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply {
                put("parse_category", category)
                put("related_todo_id", todoId)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v5.2：把一条「仅记录 / 已过滤」的通知恢复为待办（手动恢复或 AI 复核捞回共用）。
     * 必须同时清掉 is_filtered，否则发出去的通知仍被当成噪声、复盘统计也不认。
     */
    fun restoreNotificationAsTodo(id: Long, category: String, todoId: Long, reason: String) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply {
                put("parse_category", category)
                put("is_filtered", 0)
                put("related_todo_id", todoId)
                put("parse_reason", reason)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * AI 兜底命中后回填标记与最终判定理由（v3.8 识别日志）。
     * 只在 AI 成功生成待办时调用，因此本地规则判定的记录 ai_used 始终为 0。
     */
    fun updateNotificationAiUsed(id: Long, reason: String) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply {
                put("ai_used", 1)
                put("parse_reason", reason)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v5.5：AI 复核留痕——无论是否捞回，都把 AI 这次的结论写进识别日志。
     * 这样用户在卡片上能直接看到「AI 到底有没有工作、判了什么」，不再是一个黑盒。
     */
    fun updateNotificationAiNote(id: Long, note: String) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply { put("ai_note", note) },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v5.5：撤销过滤后——把通知从 FILTERED 复位为本地重新识别的结论。
     * category 传 A（仅记录）或 B/C（已重建待办）；同步清掉 is_filtered、旧待办关联、AI 标记，
     * 让识别日志的 chip、统计口径与用户看到的结果一致，避免出现「卡片说已过滤但按钮还在」的假象。
     */
    fun resetNotificationAfterRecheck(id: Long, category: String, todoId: Long, reason: String) {
        writableDatabase.update(
            "notifications",
            ContentValues().apply {
                put("parse_category", category)
                put("is_filtered", 0)
                put("related_todo_id", todoId)
                put("parse_reason", reason)
                put("ai_used", 0)
                put("ai_note", "")
            },
            "id=?", arrayOf(id.toString())
        )
    }

    fun queryNotifications(limit: Int = 100): List<NotificationRecord> {
        val list = mutableListOf<NotificationRecord>()
        val c = readableDatabase.rawQuery(
            "SELECT * FROM notifications ORDER BY received_at DESC, id DESC LIMIT ?",
            arrayOf(limit.toString())
        )
        c.use {
            // 用列名取新增字段：兼容未走 onUpgrade 的旧库 / 部分升级场景
            val reasonIdx = it.getColumnIndex("parse_reason")
            val aiUsedIdx = it.getColumnIndex("ai_used")
            val aiNoteIdx = it.getColumnIndex("ai_note")
            while (it.moveToNext()) {
                list.add(
                    NotificationRecord(
                        id = it.getLong(0),
                        sourceApp = it.getString(1) ?: AppSource.OTHER,
                        appRaw = it.getString(2) ?: "",
                        sender = it.getString(3) ?: "",
                        content = it.getString(4) ?: "",
                        receivedAt = it.getString(5) ?: "",
                        parseCategory = it.getString(6) ?: ParseCategory.PENDING,
                        isFiltered = it.getInt(7) == 1,
                        priority = it.getString(8) ?: Priority.LOW,
                        extractedTime = it.getString(9) ?: "",
                        relatedTodoId = it.getLong(10),
                        taskType = if (it.getColumnCount() > 12) (it.getString(12) ?: TaskType.GENERAL) else TaskType.GENERAL,
                        parseReason = if (reasonIdx >= 0) (it.getString(reasonIdx) ?: "") else "",
                        aiUsed = aiUsedIdx >= 0 && it.getInt(aiUsedIdx) == 1,
                        aiNote = if (aiNoteIdx >= 0) (it.getString(aiNoteIdx) ?: "") else ""
                    )
                )
            }
        }
        return list
    }

    /** v4.1：按 id 精确取一条通知，供待办详情回溯「原通知栏消息」 */
    fun queryNotificationById(id: Long): NotificationRecord? {
        val c = readableDatabase.rawQuery("SELECT * FROM notifications WHERE id=?", arrayOf(id.toString()))
        c.use {
            if (!it.moveToFirst()) return null
            val reasonIdx = it.getColumnIndex("parse_reason")
            val aiUsedIdx = it.getColumnIndex("ai_used")
            val aiNoteIdx = it.getColumnIndex("ai_note")
            return NotificationRecord(
                id = it.getLong(0),
                sourceApp = it.getString(1) ?: AppSource.OTHER,
                appRaw = it.getString(2) ?: "",
                sender = it.getString(3) ?: "",
                content = it.getString(4) ?: "",
                receivedAt = it.getString(5) ?: "",
                parseCategory = it.getString(6) ?: ParseCategory.PENDING,
                isFiltered = it.getInt(7) == 1,
                priority = it.getString(8) ?: Priority.LOW,
                extractedTime = it.getString(9) ?: "",
                relatedTodoId = it.getLong(10),
                taskType = if (it.getColumnCount() > 12) (it.getString(12) ?: TaskType.GENERAL) else TaskType.GENERAL,
                parseReason = if (reasonIdx >= 0) (it.getString(reasonIdx) ?: "") else "",
                aiUsed = aiUsedIdx >= 0 && it.getInt(aiUsedIdx) == 1,
                aiNote = if (aiNoteIdx >= 0) (it.getString(aiNoteIdx) ?: "") else ""
            )
        }
    }

    /** 删除单条通知（通知流支持删除） */
    fun deleteNotification(id: Long) {
        writableDatabase.delete("notifications", "id=?", arrayOf(id.toString()))
    }

    /** 清空通知流（历史检索保留待办/日程，仅清通知） */
    fun clearNotifications() {
        writableDatabase.execSQL("DELETE FROM notifications")
    }

    // ------------------------------------------------------------------
    // 待办
    // ------------------------------------------------------------------
    fun insertTodo(t: TodoRecord): Long = writableDatabase.insert("todos", null, todoValues(t))

    private fun todoValues(t: TodoRecord) = ContentValues().apply {
        put("title", t.title)
        put("priority", t.priority)
        put("due_at", t.dueAt)
        put("source", t.source)
        put("source_notification_id", t.sourceNotificationId)
        put("status", t.status)
        put("created_at", t.createdAt)
        put("completed_at", t.completedAt)
        put("remind_enabled", if (t.remindEnabled) 1 else 0)
        put("last_reminded_at", t.lastRemindedAt)
        put("remind_stage", t.remindStage)
        put("note", t.note)
        put("task_type", t.taskType)
        put("source_app", t.sourceApp)
    }

    fun updateTodo(t: TodoRecord) {
        writableDatabase.update("todos", todoValues(t), "id=?", arrayOf(t.id.toString()))
    }

    /**
     * 删除待办（级联清理）。
     *
     * 重要：原实现只删 todos 表，导致由该待办生成的日程仍留在 schedules 表，
     * 而复盘「明天任务」会读取日程 → 已删除的待办又出现在总结里。
     * 这里同时删除关联日程，并清理通知的 todo 引用，保证删除后彻底消失。
     *
     * v7.5 语义补充（无 SQL / 签名变更）：
     * - ①级联物理删全部 `source_todo_id=?` 的日程（所以一条待办挂多条日程时删其中一条会连带清掉兄弟日程）；
     * - ②清 `notifications.related_todo_id=0`；③软删 `todos.deleted=1`；
     * - **不按 status 过滤**，已完成的待办同样会被删除；
     * - 调用方须先按 `querySchedulesByTodoId` 收集标题并清系统日历事件，否则日程记录被级联删后无从清日历。
     */
    fun deleteTodo(id: Long) {
        val key = id.toString()
        // 级联清理关联日程与通知引用，保持原有「删除后彻底消失」的体验
        writableDatabase.delete("schedules", "source_todo_id=?", arrayOf(key))
        writableDatabase.update(
            "notifications",
            ContentValues().apply { put("related_todo_id", 0) },
            "related_todo_id=?", arrayOf(key)
        )
        // v4.5：改为软删除（标记 deleted=1，不再物理删除）。
        // 所有读取入口统一走 getVisibleTodos()/deleted=0 过滤，
        // 从源头保证已删除待办不会混入总结、统计、提醒与晚间播报。
        writableDatabase.update(
            "todos",
            ContentValues().apply { put("deleted", 1) },
            "id=?", arrayOf(key)
        )
    }

    fun markTodoDone(id: Long, completedAt: String) {
        writableDatabase.update(
            "todos",
            ContentValues().apply {
                put("status", TodoStatus.DONE)
                put("completed_at", completedAt)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v8.14.23：撤销待办完成态（与 markScheduleUndone 对称）。
     * 除恢复 status/completed_at 外，必须把 remind_stage 重置为 STAGE_NONE(9999) 并清空
     * last_reminded_at——否则完成后写入的 9999 会被当成「已提醒过」，撤销后分级提醒不再触发。
     * 纯 UPDATE、不改表结构，DB_VERSION 保持 13。
     */
    fun markTodoUndone(id: Long) {
        writableDatabase.update(
            "todos",
            ContentValues().apply {
                put("status", TodoStatus.PENDING)
                put("completed_at", "")
                put("remind_stage", ReminderPolicy.STAGE_NONE)
                put("last_reminded_at", "")
            },
            "id=?", arrayOf(id.toString())
        )
    }

    fun setTodoReminded(id: Long, remindedAt: String) {
        writableDatabase.update(
            "todos",
            ContentValues().apply { put("last_reminded_at", remindedAt) },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v5.8：记录分级提醒已进入的档位（值越小越临近） */
    fun setTodoRemindStage(id: Long, stage: Int, remindedAt: String) {
        writableDatabase.update(
            "todos",
            ContentValues().apply {
                put("remind_stage", stage)
                put("last_reminded_at", remindedAt)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    fun queryTodos(status: String? = null, limit: Int = 300): List<TodoRecord> {
        val sql = StringBuilder("SELECT * FROM todos WHERE deleted=0")
        val args = mutableListOf<String>()
        if (status != null) {
            sql.append(" AND status=?"); args.add(status)
        }
        sql.append(" ORDER BY CASE WHEN status='done' THEN 1 ELSE 0 END,")
        sql.append(" (due_at IS NULL OR due_at=''), due_at ASC, id DESC LIMIT ?")
        args.add(limit.toString())
        return queryTodosRaw(sql.toString(), args.toTypedArray())
    }

    /** 逾期待办：未完成 + 有截止时间 + 截止时间已过 */
    fun queryOverdueTodos(nowIso: String): List<TodoRecord> = queryTodosRaw(
        "SELECT * FROM todos WHERE deleted=0 AND status=? AND due_at IS NOT NULL AND due_at<>'' AND due_at<? ORDER BY due_at ASC",
        arrayOf(TodoStatus.PENDING, nowIso)
    )

    /** 截止落在 [start, end) 的未完成待办（用于「明天任务」） */
    fun queryTodosDueBetween(startIso: String, endIso: String): List<TodoRecord> = queryTodosRaw(
        "SELECT * FROM todos WHERE deleted=0 AND status=? AND due_at>=? AND due_at<? ORDER BY due_at ASC",
        arrayOf(TodoStatus.PENDING, startIso, endIso)
    )

    /** 已完成且完成日期 = dateStr（yyyy-MM-dd） */
    fun queryDoneTodosOn(dateStr: String): List<TodoRecord> = queryTodosRaw(
        "SELECT * FROM todos WHERE deleted=0 AND status=? AND completed_at LIKE ? ORDER BY completed_at DESC",
        arrayOf(TodoStatus.DONE, "$dateStr%")
    )

    /**
     * v8.11.4：完成时间早于 cutoffIso 的已完成待办（用于「完成 N 天后自动清理」）。
     * 限定 status=done + completed_at 非空 + deleted=0；
     * 老数据里完成时间为空的不纳入，避免误删。只软删待办本体，不连带日程/日历。
     */
    fun queryDoneTodosCompletedBefore(cutoffIso: String): List<TodoRecord> = queryTodosRaw(
        "SELECT * FROM todos WHERE deleted=0 AND status=? AND completed_at IS NOT NULL AND completed_at<>'' AND completed_at<? ORDER BY completed_at ASC",
        arrayOf(TodoStatus.DONE, cutoffIso)
    )

    /**
     * v5.8 分级提醒候选：未完成 + 有截止 + 开启提醒 + 截止落在扫描窗口内。
     * @param fromIso 窗口下界（调用方传 now-24h，避免升级后老过期任务一次性轰炸）
     * @param upToIso 窗口上界（调用方传 now+120min，覆盖最早档位「提前2小时」）
     * 具体在哪一档提醒由 ReminderPolicy 决定，每档只提醒一次靠 remind_stage 去重。
     */
    fun queryTodosToRemind(fromIso: String, upToIso: String): List<TodoRecord> = queryTodosRaw(
        """SELECT * FROM todos WHERE deleted=0 AND status=? AND due_at IS NOT NULL AND due_at<>''
           AND remind_enabled=1 AND due_at>=? AND due_at<=? ORDER BY due_at ASC""".trimIndent(),
        arrayOf(TodoStatus.PENDING, fromIso, upToIso)
    )

    /**
     * v4.5：只返回未删除的待办。
     * SummaryGenerator 生成总结、统计、晚间播报统一走这里，
     * 从源头杜绝「已删除待办仍出现在总结」的 bug。
     */
    fun getVisibleTodos(): List<TodoRecord> = queryTodosRaw(
        """SELECT * FROM todos WHERE deleted=0
           ORDER BY CASE WHEN status='done' THEN 1 ELSE 0 END,
           (due_at IS NULL OR due_at=''), due_at ASC, id DESC LIMIT 500""".trimIndent(),
        emptyArray()
    )

    /** v4.5：已删除待办数量（仅用于总结里展示「已自动剔除 N 条」） */
    fun countDeletedTodos(): Int = countWhere("todos", "deleted=1", emptyArray())

    /** v4.5：统一的可视日程入口（v8.2 起随软删过滤 deleted=0） */
    fun getVisibleSchedules(): List<ScheduleRecord> = querySchedules()

    private fun queryTodosRaw(sql: String, args: Array<String> = emptyArray()): List<TodoRecord> {
        val list = mutableListOf<TodoRecord>()
        val c = readableDatabase.rawQuery(sql, args)
        c.use {
            val stageIdx = it.getColumnIndex("remind_stage")
            while (it.moveToNext()) {
                list.add(
                    TodoRecord(
                        id = it.getLong(0),
                        title = it.getString(1) ?: "",
                        priority = it.getString(2) ?: Priority.LOW,
                        dueAt = it.getString(3) ?: "",
                        source = it.getString(4) ?: "manual",
                        sourceNotificationId = it.getLong(5),
                        status = it.getString(6) ?: TodoStatus.PENDING,
                        createdAt = it.getString(7) ?: "",
                        completedAt = it.getString(8) ?: "",
                        remindEnabled = it.getInt(9) == 1,
                        lastRemindedAt = it.getString(10) ?: "",
                        remindStage = if (stageIdx >= 0) it.getInt(stageIdx) else 9999,
                        note = it.getString(11) ?: "",
                        taskType = if (it.getColumnCount() > 12) (it.getString(12) ?: TaskType.GENERAL) else TaskType.GENERAL,
                        sourceApp = if (it.getColumnCount() > 13) (it.getString(13) ?: AppSource.OTHER) else AppSource.OTHER
                    )
                )
            }
        }
        return list
    }

    // ------------------------------------------------------------------
    // 日程
    // ------------------------------------------------------------------
    fun insertSchedule(s: ScheduleRecord): Long = writableDatabase.insert(
        "schedules", null, ContentValues().apply {
            put("title", s.title)
            put("start_at", s.startAt)
            put("end_at", s.endAt)
            put("location", s.location)
            put("source", s.source)
            put("source_todo_id", s.sourceTodoId)
            put("source_notification_id", s.sourceNotificationId)
            put("remind_enabled", if (s.remindEnabled) 1 else 0)
            put("calendar_synced", if (s.calendarSynced) 1 else 0)
            put("last_reminded_at", s.lastRemindedAt)
            put("remind_stage", s.remindStage)
            put("created_at", s.createdAt)
            put("description", s.description)
            put("status", s.status)
            put("completed_at", s.completedAt)
        }
    )

    /**
     * v6.2：按 id 更新日程的可编辑字段（标题/时间/地点/描述/提醒开关/已同步标记）。
     * 保留 source、source_todo_id、created_at、remind_stage 等不可编辑字段不动。
     */
    fun updateSchedule(s: ScheduleRecord) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply {
                put("title", s.title)
                put("start_at", s.startAt)
                put("end_at", s.endAt)
                put("location", s.location)
                put("description", s.description)
                put("remind_enabled", if (s.remindEnabled) 1 else 0)
                put("calendar_synced", if (s.calendarSynced) 1 else 0)
            },
            "id=?", arrayOf(s.id.toString())
        )
    }

    /**
     * 删除日程（v8.2 改为软删除，可恢复）。所有面向 UI/提醒/复盘的读取已过滤 deleted=0，
     * 因此软删后行为与旧的物理删除一致，但可在回收站恢复。
     */
    fun deleteSchedule(id: Long) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply { put("deleted", 1) },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v8.2：仅软删日程本身（不级联、不删系统日历事件）。
     * v8.12.0 更新说明：过期清理器现在完全不删系统日历事件（日历作为长期档案），
     * 本方法只负责把 APP 内日程打上软删标记，保证日程可单独恢复。
     */
    fun softDeleteScheduleOnly(id: Long) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply { put("deleted", 1) },
            "id=?", arrayOf(id.toString())
        )
    }

    /**
     * v8.2：仅软删待办本身（不级联删关联日程、不清通知引用）。
     * 与 [deleteTodo] 的本质区别：后者会物理删掉所有 source_todo_id 关联的日程，
     * 使日程无法恢复；v8.12.0 起过期清理只做软删，系统日历事件由日历侧长期保留。
     */
    fun softDeleteTodoOnly(id: Long) {
        writableDatabase.update(
            "todos",
            ContentValues().apply { put("deleted", 1) },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v8.2：恢复被软删的日程 */
    fun restoreSchedule(id: Long) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply { put("deleted", 0) },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v8.2：回收站——已软删的日程（按开始时间倒序） */
    fun queryDeletedSchedules(): List<ScheduleRecord> = querySchedulesRaw(
        "SELECT * FROM schedules WHERE deleted=1 ORDER BY start_at DESC, id DESC"
    )

    /** v8.2：回收站——已软删的待办 */
    fun queryDeletedTodos(): List<TodoRecord> = queryTodosRaw(
        "SELECT * FROM todos WHERE deleted=1 ORDER BY due_at DESC, id DESC"
    )

    /** v8.2：过期日程候选——开始时间已过、未软删（清理器用，配合宽限期由调用方传 cutoff） */
    fun queryExpiredSchedules(beforeIso: String): List<ScheduleRecord> = querySchedulesRaw(
        "SELECT * FROM schedules WHERE deleted=0 AND start_at<>'' AND start_at<? ORDER BY start_at ASC",
        arrayOf(beforeIso)
    )

    /** v8.2：恢复被软删的待办 */
    fun restoreTodo(id: Long) {
        writableDatabase.update(
            "todos",
            ContentValues().apply { put("deleted", 0) },
            "id=?", arrayOf(id.toString())
        )
    }

    fun querySchedules(limit: Int = 200): List<ScheduleRecord> = querySchedulesRaw(
        // v8.8：已完成的日程排到末尾，未完成仍按时间升序——与待办列表口径一致
        "SELECT * FROM schedules WHERE deleted=0 ORDER BY CASE WHEN status='done' THEN 1 ELSE 0 END, start_at ASC, id DESC LIMIT ?",
        arrayOf(limit.toString())
    )

    /** v6.4：查某待办关联的全部日程（删待办时用于先清理系统日历事件） */
    fun querySchedulesByTodoId(todoId: Long): List<ScheduleRecord> = querySchedulesRaw(
        "SELECT * FROM schedules WHERE source_todo_id=?", arrayOf(todoId.toString())
    )

    /** v6.4：查某通知生成的全部日程（AI 复核前用于清理旧系统日历事件） */
    fun querySchedulesByNotificationId(nid: Long): List<ScheduleRecord> = querySchedulesRaw(
        "SELECT * FROM schedules WHERE source_notification_id=?", arrayOf(nid.toString())
    )

    /** v6.4：按 id 查单条日程（批量删除前拿标题清日历事件） */
    fun queryScheduleById(id: Long): ScheduleRecord? = querySchedulesRaw(
        "SELECT * FROM schedules WHERE id=?", arrayOf(id.toString())
    ).firstOrNull()

    /** v6.4：按 id 查单条待办（批量删除前清关联日历事件） */
    fun queryTodoById(id: Long): TodoRecord? = queryTodosRaw(
        "SELECT * FROM todos WHERE id=?", arrayOf(id.toString())
    ).firstOrNull()

    /**
     * v8.13.0：快捷操作前确认条目仍可见。
     * queryTodoById / queryScheduleById 故意不过滤 deleted（供历史清理链路使用），
     * 通知栏快捷操作必须另走本方法，避免已删除条目被「完成 / 稍后 / 加日历」重新写回。
     */
    fun isTodoVisible(id: Long): Boolean = queryTodosRaw(
        "SELECT * FROM todos WHERE id=? AND deleted=0", arrayOf(id.toString())
    ).isNotEmpty()

    /** v8.13.0：快捷操作前确认日程仍可见，语义同 [isTodoVisible]。 */
    fun isScheduleVisible(id: Long): Boolean = querySchedulesRaw(
        "SELECT * FROM schedules WHERE id=? AND deleted=0", arrayOf(id.toString())
    ).isNotEmpty()

    fun querySchedulesBetween(startIso: String, endIso: String): List<ScheduleRecord> = querySchedulesRaw(
        "SELECT * FROM schedules WHERE deleted=0 AND start_at>=? AND start_at<? ORDER BY start_at ASC",
        arrayOf(startIso, endIso)
    )

    /** v5.8 分级提醒候选：开始时间落在扫描窗口内 + 开启提醒；已完成的历史日程不参与提醒 */
    fun querySchedulesToRemind(fromIso: String, upToIso: String): List<ScheduleRecord> = querySchedulesRaw(
        """SELECT * FROM schedules WHERE deleted=0 AND status='pending' AND start_at>=? AND start_at<=? AND remind_enabled=1
           ORDER BY start_at ASC""".trimIndent(),
        arrayOf(fromIso, upToIso)
    )

    fun setScheduleReminded(id: Long, remindedAt: String) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply { put("last_reminded_at", remindedAt) },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v5.8：记录日程分级提醒已进入的档位 */
    fun setScheduleRemindStage(id: Long, stage: Int, remindedAt: String) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply {
                put("remind_stage", stage)
                put("last_reminded_at", remindedAt)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    fun markScheduleSynced(id: Long) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply { put("calendar_synced", 1) },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v8.11：恢复 v8.8 日程完成态——只改 status/completed_at，表结构不动（DB_VERSION 保持 13） */
    fun markScheduleDone(id: Long, completedAt: String) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply {
                put("status", ScheduleStatus.DONE)
                put("completed_at", completedAt)
            },
            "id=?", arrayOf(id.toString())
        )
    }

    /** v8.11：撤销日程完成态 */
    fun markScheduleUndone(id: Long) {
        writableDatabase.update(
            "schedules",
            ContentValues().apply {
                put("status", ScheduleStatus.PENDING)
                put("completed_at", "")
            },
            "id=?", arrayOf(id.toString())
        )
    }

    private fun querySchedulesRaw(sql: String, args: Array<String> = emptyArray()): List<ScheduleRecord> {
        val list = mutableListOf<ScheduleRecord>()
        val c = readableDatabase.rawQuery(sql, args)
        c.use {
            val stageIdx = it.getColumnIndex("remind_stage")
            val statusIdx = it.getColumnIndex("status")
            val completedIdx = it.getColumnIndex("completed_at")
            while (it.moveToNext()) {
                list.add(
                    ScheduleRecord(
                        id = it.getLong(0),
                        title = it.getString(1) ?: "",
                        startAt = it.getString(2) ?: "",
                        endAt = it.getString(3) ?: "",
                        location = it.getString(4) ?: "",
                        source = it.getString(5) ?: "manual",
                        sourceTodoId = it.getLong(6),
                        sourceNotificationId = it.getLong(7),
                        remindEnabled = it.getInt(8) == 1,
                        calendarSynced = it.getInt(9) == 1,
                        lastRemindedAt = it.getString(10) ?: "",
                        remindStage = if (stageIdx >= 0) it.getInt(stageIdx) else 9999,
                        createdAt = it.getString(11) ?: "",
                        description = it.getString(12) ?: "",
                        status = if (statusIdx >= 0) (it.getString(statusIdx) ?: ScheduleStatus.PENDING) else ScheduleStatus.PENDING,
                        completedAt = if (completedIdx >= 0) (it.getString(completedIdx) ?: "") else ""
                    )
                )
            }
        }
        return list
    }

    // ------------------------------------------------------------------
    // 复盘日志（review_date UNIQUE → 同一天只生成一次）
    // ------------------------------------------------------------------
    fun insertReviewLog(date: String, content: String): Boolean {
        val row = writableDatabase.insertWithOnConflict(
            "review_logs", null, ContentValues().apply {
                put("review_date", date)
                put("content", content)
                put("generated_at", TimeUtil.iso(java.util.Date()))
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
        return row != -1L
    }

    fun getReviewLog(date: String): String? {
        val c = readableDatabase.rawQuery(
            "SELECT content FROM review_logs WHERE review_date=?", arrayOf(date)
        )
        c.use { return if (it.moveToFirst()) it.getString(0) else null }
    }

    /** 手动实时总结：用最新数据覆盖当天记录（review_date UNIQUE → REPLACE） */
    fun saveReviewLog(date: String, content: String) {
        writableDatabase.insertWithOnConflict(
            "review_logs", null, ContentValues().apply {
                put("review_date", date)
                put("content", content)
                put("generated_at", TimeUtil.iso(java.util.Date()))
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    // ------------------------------------------------------------------
    // 统计 / 调试（Dashboard 数据卡片）
    // ------------------------------------------------------------------
    fun countNotifications(): Int = count("notifications")
    /** v4.5：统计口径同样剔除已删除待办 */
    fun countTodos(): Int = countWhere("todos", "deleted=0", emptyArray())
    fun countSchedules(): Int = count("schedules")

    /** 今日通知总数（received_at 以 yyyy-MM-dd 开头） */
    fun countNotificationsOn(dateStr: String): Int = countWhere(
        "notifications", "received_at LIKE ?", arrayOf("$dateStr%")
    )

    /** 已完成任务总数 */
    fun countDoneTodos(): Int = countWhere(
        "todos", "deleted=0 AND status=?", arrayOf(TodoStatus.DONE)
    )

    /** 今日已完成 */
    fun countDoneTodosOn(dateStr: String): Int = countWhere(
        "todos", "deleted=0 AND status=? AND completed_at LIKE ?", arrayOf(TodoStatus.DONE, "$dateStr%")
    )

    /** 未完成待办总数 */
    fun countPendingTodos(): Int = countWhere(
        "todos", "deleted=0 AND status=?", arrayOf(TodoStatus.PENDING)
    )

    /** Dashboard 四项统计：今日通知 / 待办总数 / 已完成 / 完成率 */
    fun dashboardStats(today: String): DashboardStats {
        val notifications = countNotificationsOn(today)
        val todos = countTodos()
        val done = countDoneTodos()
        val accuracy = if (todos == 0) 0 else ((done * 100) / todos)
        return DashboardStats(notifications, todos, done, accuracy)
    }

    private fun count(table: String): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null)
        c.use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    private fun countWhere(table: String, where: String, args: Array<String>): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE $where", args)
        c.use { return if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    /** 清空业务数据（保留结构），供「清空测试数据」按钮使用。
     *  v8.5：review_queue 中保存着通知原文，同属业务数据，一并清空。
     *  误判/正样本等「用户教给 APP 的规则」仍保留，彻底清空请用 clearEverythingIncludingLearning()。
     */
    fun clearAllBusinessData() {
        writableDatabase.execSQL("DELETE FROM notifications")
        writableDatabase.execSQL("DELETE FROM todos")
        writableDatabase.execSQL("DELETE FROM schedules")
        writableDatabase.execSQL("DELETE FROM review_logs")
        writableDatabase.execSQL("DELETE FROM review_queue")
    }

    // ------------------------------------------------------------------
    // v5.1：误判样本（本地纠错学习）
    // ------------------------------------------------------------------

    /**
     * 生成通知内容指纹：去掉数字/时间/标点/空白，只留中文与字母骨架。
     * 目的：同一类通知即使日期、分数不同，也能命中同一条纠错规则。
     * 例：「11月25日 期中考试成绩统计已出」→「月日期中考试成绩统计已出」
     */
    fun fingerprintOf(content: String): String =
        content.lowercase(java.util.Locale.CHINA)
            .replace(Regex("[0-9０-９]"), "")
            .replace(Regex("[^\\u4e00-\\u9fff a-z]"), "")
            .replace(Regex("\\s+"), "")

    /**
     * 记录一条误判样本（用户点了「这不是待办」/ AI 判无需处理）。
     * v6.5 upsert：已存在同指纹不再静默跳过，而是 hits+1、weight+delta——
     * 同一类被反复确认，置信度越攒越高，这就是「越用越准」的落点。
     * @param source 来源：user=用户手动，ai=AI 判定。AI 判定给更高权重（它看过完整语境）。
     */
    fun addFalsePositive(content: String, source: String = "user"): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        val db = writableDatabase
        val delta = if (source == "ai") 2 else 1
        val exists = db.rawQuery(
            "SELECT COUNT(*) FROM false_positives WHERE fingerprint=?", arrayOf(fp)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
        if (exists) {
            db.execSQL(
                "UPDATE false_positives SET hits=hits+1, weight=weight+?, sample=?, created_at=? WHERE fingerprint=?",
                arrayOf(delta.toString(), content.take(200), TimeUtil.iso(java.util.Date()), fp)
            )
            return true
        }
        val values = ContentValues().apply {
            put("fingerprint", fp)
            put("sample", content.take(200))
            put("created_at", TimeUtil.iso(java.util.Date()))
            put("hits", 1)
            put("weight", delta)
        }
        return db.insert("false_positives", null, values) >= 0
    }

    /** 纯查询（无副作用）：内容是否命中误判指纹。UI 展示判断用它，避免刷新页面误加 hits。 */
    fun hasFalsePositive(content: String): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM false_positives WHERE fingerprint=?", arrayOf(fp)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
    }

    /** 内容是否命中用户标记过的误判指纹（精确命中）。命中同时强化该样本 hits。 */
    fun isFalsePositive(content: String): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        val db = writableDatabase
        val found = db.rawQuery(
            "SELECT COUNT(*) FROM false_positives WHERE fingerprint=?", arrayOf(fp)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
        if (found) db.execSQL("UPDATE false_positives SET hits=hits+1 WHERE fingerprint=?", arrayOf(fp))
        return found
    }

    /** v6.5：相似度引擎按指纹命中某条负样本后强化其 hits（不新增） */
    fun bumpFalsePositive(fp: String) {
        try { writableDatabase.execSQL("UPDATE false_positives SET hits=hits+1 WHERE fingerprint=?", arrayOf(fp)) } catch (e: Exception) {}
    }

    /** 删除某条内容对应的误判样本（撤销过滤用） */
    fun clearFalsePositivesFor(content: String) {
        val fp = fingerprintOf(content)
        writableDatabase.delete("false_positives", "fingerprint=?", arrayOf(fp))
    }

    /** 误判样本数量（设置页展示用） */
    fun countFalsePositives(): Int = count("false_positives")

    /** 删除全部误判样本（用户想重新学时用） */
    fun clearFalsePositives() {
        writableDatabase.execSQL("DELETE FROM false_positives")
    }

    // ------------------------------------------------------------------
    // v5.2：正样本库（双向学习——用户手动恢复为待办后，同类直接照此生成）
    // ------------------------------------------------------------------

    /**
     * 记住一条「这类是待办」；同时清掉可能存在的负样本，避免两库冲突。
     * v6.5 upsert + 来源权重：AI 复核捞回的同类再次被确认时置信度持续上升。
     * @param source user=用户手动恢复，ai=AI 复核判定（AI 看过完整语境，给更高权重）
     */
    fun addLearnedTodo(
        content: String, title: String, taskType: String, priority: String, dueAt: String,
        source: String = "user"
    ): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        val db = writableDatabase
        db.delete("false_positives", "fingerprint=?", arrayOf(fp))
        val delta = if (source == "ai") 2 else 1
        val exists = db.rawQuery(
            "SELECT COUNT(*) FROM learned_todos WHERE fingerprint=?", arrayOf(fp)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
        if (exists) {
            db.execSQL(
                "UPDATE learned_todos SET hits=hits+1, weight=weight+?, title=?, task_type=?, priority=?, due_at=?, created_at=? WHERE fingerprint=?",
                arrayOf(delta.toString(), title.take(60), taskType, priority, dueAt, TimeUtil.iso(java.util.Date()), fp)
            )
            return true
        }
        val values = ContentValues().apply {
            put("fingerprint", fp)
            put("sample", content.take(200))
            put("title", title.take(60))
            put("task_type", taskType)
            put("priority", priority)
            put("due_at", dueAt)
            put("created_at", TimeUtil.iso(java.util.Date()))
            put("hits", 1)
            put("weight", delta)
        }
        return db.insert("learned_todos", null, values) >= 0
    }

    /** 纯查询（无副作用）：内容是否已命中正样本库。用于去重豁免等只读判断，避免误加 hits。 */
    fun hasLearnedTodo(content: String): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM learned_todos WHERE fingerprint=?", arrayOf(fp)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
    }

    /** 内容是否命中用户教过的正样本；命中则直接复用记住的标题/类型/优先级，并强化 hits */
    fun learnedTodoFor(content: String): LearnedTodo? {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return null
        val db = writableDatabase
        val c = db.rawQuery(
            "SELECT title, task_type, priority, due_at, fingerprint, hits, weight FROM learned_todos WHERE fingerprint=?",
            arrayOf(fp)
        )
        val found = c.use {
            if (it.moveToFirst()) LearnedTodo(
                title = it.getString(0),
                taskType = it.getString(1),
                priority = it.getString(2),
                dueAt = it.getString(3),
                fingerprint = it.getString(4) ?: fp,
                hits = it.getInt(5),
                weight = it.getInt(6)
            ) else null
        }
        if (found != null) db.execSQL("UPDATE learned_todos SET hits=hits+1 WHERE fingerprint=?", arrayOf(fp))
        return found
    }

    /** v6.5：相似度引擎按指纹命中某条正样本后强化其 hits（不新增） */
    fun bumpLearnedTodo(fp: String) {
        try { writableDatabase.execSQL("UPDATE learned_todos SET hits=hits+1 WHERE fingerprint=?", arrayOf(fp)) } catch (e: Exception) {}
    }

    /** 删除某条内容对应的正样本（撤销用） */
    fun clearLearnedTodoFor(content: String) {
        val fp = fingerprintOf(content)
        writableDatabase.delete("learned_todos", "fingerprint=?", arrayOf(fp))
    }

    /** 正样本数量（设置页展示用） */
    fun countLearnedTodos(): Int = count("learned_todos")

    /** 删除全部正样本 */
    fun clearLearnedTodos() {
        writableDatabase.execSQL("DELETE FROM learned_todos")
    }

    // ------------------------------------------------------------------
    // v8.9：日程正样本库（三分类第 3 路——用户标「这是日程」后记住）
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // v5.9：学习库可视化——列出各库明细 + 按指纹单条删除（全部本地）
    // ------------------------------------------------------------------

    /** 列出误判样本（忽略库），按最近优先 */
    fun listFalsePositives(): List<LearningSample> {
        val list = mutableListOf<LearningSample>()
        val c = readableDatabase.rawQuery(
            "SELECT fingerprint, sample, created_at, hits, weight FROM false_positives ORDER BY hits DESC, created_at DESC",
            emptyArray()
        )
        c.use {
            while (it.moveToNext()) {
                list.add(LearningSample(
                    fingerprint = it.getString(0) ?: "",
                    sample = it.getString(1) ?: "",
                    createdAt = it.getString(2) ?: "",
                    hits = if (it.columnCount > 3) it.getInt(3) else 1,
                    weight = if (it.columnCount > 4) it.getInt(4) else 1
                ))
            }
        }
        return list
    }

    /** 列出正样本（待办库），按最近优先 */
    fun listLearnedTodos(): List<LearningSample> {
        val list = mutableListOf<LearningSample>()
        val c = readableDatabase.rawQuery(
            "SELECT fingerprint, sample, title, task_type, priority, due_at, created_at, hits, weight " +
                "FROM learned_todos ORDER BY hits DESC, created_at DESC",
            emptyArray()
        )
        c.use {
            while (it.moveToNext()) {
                list.add(LearningSample(
                    fingerprint = it.getString(0) ?: "",
                    sample = it.getString(1) ?: "",
                    title = it.getString(2) ?: "",
                    taskType = it.getString(3) ?: "",
                    priority = it.getString(4) ?: "",
                    dueAt = it.getString(5) ?: "",
                    createdAt = it.getString(6) ?: "",
                    hits = if (it.columnCount > 7) it.getInt(7) else 1,
                    weight = if (it.columnCount > 8) it.getInt(8) else 1
                ))
            }
        }
        return list
    }

    /** 按指纹删除单条误判样本 */
    fun deleteFalsePositiveByFingerprint(fp: String) {
        writableDatabase.delete("false_positives", "fingerprint=?", arrayOf(fp))
    }

    /** 按指纹删除单条正样本 */
    fun deleteLearnedTodoByFingerprint(fp: String) {
        writableDatabase.delete("learned_todos", "fingerprint=?", arrayOf(fp))
    }

    // ==================================================================
    // v6.6：本地 TF-IDF + 增量朴素贝叶斯二分类模块
    // ==================================================================

    /**
     * 记录一条标注样本（用户【是待办/忽略】/ 复核列表标记 / AI 兜底顺带标记），
     * 等充电空闲时增量并入本地二分类模型。label 列沿用 INTEGER：1=待办 0=忽略。
     * v8.7 回退版恢复 Boolean 唯一签名；老库里 v8.9 遗留的 2(日程) 会在读取时归入忽略。
     */
    fun addNbSample(content: String, label: Boolean): Boolean {
        val fp = fingerprintOf(content)
        if (fp.length < 4) return false
        val values = ContentValues().apply {
            put("content", content.take(300))
            put("label", if (label) 1 else 0)
            put("fingerprint", fp)
            put("trained", 0)
            put("created_at", TimeUtil.iso(java.util.Date()))
        }
        return writableDatabase.insert("nb_samples", null, values) >= 0
    }

    /** 取所有未训练的标注样本（增量训练器用） */
    fun pendingNbSamples(): List<NbSample> {
        val list = mutableListOf<NbSample>()
        val c = readableDatabase.rawQuery(
            "SELECT id, content, label, fingerprint, created_at FROM nb_samples WHERE trained=0 ORDER BY id ASC",
            emptyArray()
        )
        c.use {
            while (it.moveToNext()) {
                // 历史 2=日程 样本按忽略处理，绝不参与 v8.7 二分类判定
                val lv = it.getInt(2)
                list.add(NbSample(
                    id = it.getLong(0), content = it.getString(1) ?: "",
                    label = lv == 1, fingerprint = it.getString(3) ?: "",
                    createdAt = it.getString(4) ?: ""
                ))
            }
        }
        return list
    }

    /** 取全部已标注样本的文本+标签（重算 IDF / 全量重建模型用） */
    fun allNbSamples(): List<NbSample> {
        val list = mutableListOf<NbSample>()
        val c = readableDatabase.rawQuery(
            "SELECT id, content, label, fingerprint, trained, created_at FROM nb_samples ORDER BY id ASC",
            emptyArray()
        )
        c.use {
            while (it.moveToNext()) {
                // 历史 2=日程 样本按忽略处理，绝不参与 v8.7 二分类判定
                val lv = it.getInt(2)
                list.add(NbSample(
                    id = it.getLong(0), content = it.getString(1) ?: "",
                    label = lv == 1, fingerprint = it.getString(3) ?: "",
                    trained = it.getInt(4) == 1, createdAt = it.getString(5) ?: ""
                ))
            }
        }
        return list
    }

    /** 标记样本已并入模型 */
    fun markNbSamplesTrained(ids: List<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.execSQL("UPDATE nb_samples SET trained=1 WHERE id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** 从 DB 恢复模型：词频 + 类别文档计数 */
    fun loadNbModel(): NbClassifier.Model {
        val model = NbClassifier.Model()
        val c = readableDatabase.rawQuery("SELECT cls, doc_count FROM nb_prior", emptyArray())
        c.use {
            while (it.moveToNext()) {
                // 历史 cls=2(日程) 并入忽略统计，不再恢复第三类模型
                if (it.getInt(0) == 1) model.todo.docCount = it.getInt(1)
                else model.ignore.docCount = it.getInt(1)
            }
        }
        val c2 = readableDatabase.rawQuery("SELECT token, cls, weight, seen FROM nb_model", emptyArray())
        c2.use {
            while (it.moveToNext()) {
                val token = it.getString(0) ?: continue
                val cls = it.getInt(1)
                val weight = it.getDouble(2)
                // 历史 cls=2(日程) 权重并入忽略类，绝不参与待办判定
                val target = if (cls == 1) model.todo else model.ignore
                target.tokenWeight[token] = weight
            }
        }
        return model
    }

    /** 原子替换模型（增量训练完成后一次性写回，避免写一半被读） */
    fun saveNbModel(model: NbClassifier.Model) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM nb_model")
            db.execSQL("DELETE FROM nb_prior")
            for ((token, w) in model.todo.tokenWeight) {
                db.execSQL("INSERT INTO nb_model(token,cls,weight) VALUES(?,1,?)", arrayOf(token, w.toString()))
            }
            for ((token, w) in model.ignore.tokenWeight) {
                db.execSQL("INSERT INTO nb_model(token,cls,weight) VALUES(?,0,?)", arrayOf(token, w.toString()))
            }
            db.execSQL("INSERT INTO nb_prior(cls,doc_count) VALUES(1,?)", arrayOf(model.todo.docCount.toString()))
            db.execSQL("INSERT INTO nb_prior(cls,doc_count) VALUES(0,?)", arrayOf(model.ignore.docCount.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** 待训练样本数（UI 展示「还有 N 条待学习」） */
    fun countPendingNbSamples(): Int = rawCount("SELECT COUNT(*) FROM nb_samples WHERE trained=0")

    /** 已训练样本数 */
    fun countTrainedNbSamples(): Int = rawCount("SELECT COUNT(*) FROM nb_samples WHERE trained=1")

    fun countNbSamples(): Int = rawCount("SELECT COUNT(*) FROM nb_samples")

    private fun rawCount(sql: String): Int = readableDatabase.rawQuery(sql, emptyArray()).use {
        if (it.moveToFirst()) it.getInt(0) else 0
    }

    // ==================================================================
    // v8.11：学习库数据体检 + label=2 历史日程样本迁移
    // ==================================================================

    /** 历史 label=2（v8.9/v8.10 三分类「日程」）样本条数，只读 */
    fun countNbLabel2(): Int = rawCount("SELECT COUNT(*) FROM nb_samples WHERE label=2")

    /** 两库真实条数一眼看清；不读取 learned_schedules（表结构保留但不再使用） */
    fun learningLibraryHealth(): LearningLibraryHealth = LearningLibraryHealth(
        learnedTodos = count("learned_todos"),
        falsePositives = count("false_positives"),
        nbSamples = countNbSamples(),
        nbLabel2 = countNbLabel2(),
        nbModelTokens = rawCount("SELECT COUNT(*) FROM nb_model")
    )

    /**
     * v8.11：把历史 label=2 样本迁回待办库。
     * 事务内：label=2 → 1（待办）、trained=0，并按 addLearnedTodo 口径指纹去重写入 learned_todos；
     * 提交后再整体重训 NB 模型。可重复执行：第二次没有 label=2 记录，不会重复写入。
     * @return Pair(迁移条数, 写入/强化正样本条数)
     */
    fun migrateLabel2ToTodo(): Pair<Int, Int> {
        val db = writableDatabase
        val items = mutableListOf<Pair<Long, String>>()
        db.rawQuery("SELECT id, content FROM nb_samples WHERE label=2 ORDER BY id ASC", emptyArray())
            .use { c ->
                while (c.moveToNext()) {
                    items.add(c.getLong(0) to (c.getString(1) ?: ""))
                }
            }
        var migrated = 0
        var learned = 0
        if (items.isNotEmpty()) {
            db.beginTransaction()
            try {
                for ((id, content) in items) {
                    db.execSQL(
                        "UPDATE nb_samples SET label=1, trained=0 WHERE id=? AND label=2",
                        arrayOf(id.toString())
                    )
                    // execSQL 无返回值，用 changes() 精确统计本次真实迁移条数
                    val changed = db.rawQuery("SELECT changes()", null).use {
                        if (it.moveToFirst()) it.getInt(0) else 0
                    }
                    migrated += changed
                    if (changed > 0) {
                        // addLearnedTodo 自带指纹去重 / 冲突清理 / hits 累加，口径与用户手动恢复一致
                        if (addLearnedTodo(
                                content, content.take(40), TaskType.GENERAL, Priority.LOW, "",
                                source = "user"
                            )) learned++
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        if (migrated > 0) retrainNbModelFull()
        return migrated to learned
    }

    /**
     * 从现有全部样本整体重建二分类模型（迁移后调用一次，也供设置页手动重建）。
     * 用全新 Model 作为起点，避免旧模型里历史 cls=2 归入忽略类的残留权重继续影响判定。
     */
    fun retrainNbModelFull(): Int {
        val all = allNbSamples()
        val idf = NbClassifier.computeIdf(
            all.filter { it.label }.map { it.content },
            all.filter { !it.label }.map { it.content }
        )
        val rebuilt = NbClassifier.learn(NbClassifier.Model(), all.map { it.content to it.label }, idf)
        saveNbModel(rebuilt)
        markNbSamplesTrained(all.map { it.id })
        return all.size
    }

    // ---- 复核队列 ----

    /** 概率落在中间区间的通知进复核列表（去重：同内容不重复入队） */
    fun enqueueReview(content: String, sourceApp: String, prob: Float): Boolean {
        if (content.isBlank()) return false
        val exists = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM review_queue WHERE content=?", arrayOf(content)
        ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
        if (exists) return false
        val values = ContentValues().apply {
            put("content", content.take(300))
            put("source_app", sourceApp)
            put("prob", prob.toDouble())
            put("created_at", TimeUtil.iso(java.util.Date()))
        }
        return writableDatabase.insert("review_queue", null, values) >= 0
    }

    fun listReviewQueue(): List<ReviewItem> {
        val list = mutableListOf<ReviewItem>()
        val c = readableDatabase.rawQuery(
            "SELECT id, content, source_app, prob, created_at FROM review_queue ORDER BY id DESC",
            emptyArray()
        )
        c.use {
            while (it.moveToNext()) list.add(ReviewItem(
                id = it.getLong(0), content = it.getString(1) ?: "",
                sourceApp = it.getString(2) ?: "", prob = it.getDouble(3).toFloat(),
                createdAt = it.getString(4) ?: ""
            ))
        }
        return list
    }

    fun removeReview(id: Long) {
        writableDatabase.delete("review_queue", "id=?", arrayOf(id.toString()))
    }

    fun countReviewQueue(): Int = rawCount("SELECT COUNT(*) FROM review_queue")

    // ------------------------------------------------------------------
    // v8.5：数据生命周期管理（隐私安全升级）
    // ------------------------------------------------------------------

    /**
     * v8.5：彻底清空全部数据（业务数据 + 学习数据），供隐私页「清空全部数据」使用。
     * 事务包裹保证原子性：中途异常时全部回滚，不留半清状态。
     */
    fun clearEverythingIncludingLearning() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            // 业务数据
            db.execSQL("DELETE FROM notifications")
            db.execSQL("DELETE FROM todos")
            db.execSQL("DELETE FROM schedules")
            db.execSQL("DELETE FROM review_logs")
            db.execSQL("DELETE FROM review_queue")
            // 学习数据：误判/正样本、朴素贝叶斯模型与样本
            db.execSQL("DELETE FROM false_positives")
            db.execSQL("DELETE FROM learned_todos")
            // v8.7 回退：learned_schedules 是 v8.9 遗留空壳表，代码不再读写；
            // 保留表结构仅为兼容 v13 数据库，不参与清空/识别/训练任何链路。
            db.execSQL("DELETE FROM nb_model")
            db.execSQL("DELETE FROM nb_prior")
            db.execSQL("DELETE FROM nb_samples")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * v8.5：删除单条通知，并同步清除它在学习样本表中的原文残留。
     * 不复用 deleteNotification()，避免重复删除；事务保证通知与样本同进同退。
     *
     * 注意：学习表落库时会把原文截断（false_positives / learned_todos 取前 200 字，
     * nb_samples 的字段名是 content、取前 300 字），因此全文和截断前缀两种形式都要匹配，
     * 否则删掉通知后仍会留下原文片段。
     */
    fun deleteNotificationWithSamples(id: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val content = db.rawQuery(
                "SELECT content FROM notifications WHERE id=?", arrayOf(id.toString())
            ).use { cursor -> if (cursor.moveToFirst()) (cursor.getString(0) ?: "") else "" }

            db.delete("notifications", "id=?", arrayOf(id.toString()))

            if (content.isNotEmpty()) {
                val sample200 = content.take(200)
                val sample300 = content.take(300)
                db.delete("false_positives", "sample=? OR sample=?", arrayOf(content, sample200))
                db.delete("learned_todos", "sample=? OR sample=?", arrayOf(content, sample200))
                // v8.7 回退后不再读写日程样本表（表结构保留兼容 v13）。
                // nb_samples 的原文列名是 content（不是 sample），以实际表结构为准
                db.delete("nb_samples", "content=? OR content=?", arrayOf(content, sample300))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * v8.5：把超过保留期的通知正文替换为占位文本，保留元数据用于统计和溯源。
     * 使用 SQLite 字符串拼接保留原正文长度：'[已按隐私设置清理·N字]'。
     *
     * 返回实际被更新的行数：UPDATE 后立刻在同一连接上查询 SQLite 的 changes()，
     * 全程包在事务里，确保 changes() 对应的正是本次 UPDATE（不受其他语句干扰）。
     */
    fun clearExpiredNoticeContents(cutoffIso: String): Int {
        val sql = "UPDATE notifications SET content='[已按隐私设置清理·' || length(content) || '字]' " +
            "WHERE received_at < ?"
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(sql, arrayOf(cutoffIso))
            val cleared = db.rawQuery("SELECT changes()", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
            db.setTransactionSuccessful()
            return cleared
        } finally {
            db.endTransaction()
        }
    }
}
