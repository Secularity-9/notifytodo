package com.example.notifyforwarder

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.widget.Toast
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 系统日历同步，提供两条合法合规的路径：
 * 1. openInsert()：通过标准 Intent 打开系统日历「新建事件」界面，由用户手动确认（无需权限，保留为兜底）；
 * 2. autoInsert()：v4.0 新增，使用安卓**官方 CalendarContract API** 在用户授权后直接写入系统日历。
 *
 * CalendarContract 是 Android 公开 SDK（非隐藏/私有 API），配合 Manifest 中声明的
 * READ_CALENDAR / WRITE_CALENDAR 运行时权限与用户在「个人设置」里的主动开启，
 * 属于系统允许的标准接入方式（与 vivo Today 等系统能力对接的合规部分）。
 * 无权限、无可用日历账户或任何异常一律静默返回 -1，绝不崩溃、绝不影响 APP 内待办主流程。
 */
object CalendarSync {

    /** v6.1：是否具备读写系统日历权限（供各入口统一判断，避免重复导入 Manifest） */
    fun canWrite(context: Context): Boolean {
        val hasWrite = context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        val hasRead = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        return hasWrite && hasRead
    }

    /**
     * v6.0：写进系统日历的正文一律用「整理后内容」，绝不带原始通知原文。
     *
     * - 新记录（AI 复核 / 本地识别整理后）：description 已是干净文案，原样使用；
     * - 老记录或漏网路径：description 可能形如「原通知：...」「由通知自动生成：...」，
     *   识别到这些原始文本就丢弃，改用标题 + 时间 + 地点重新拼出干净正文。
     *
     * 这样用户从 APP 点「加日历」或自动同步进系统日历时，看到的都是整理后的事项/时间/地点。
     */
    fun calendarBody(title: String, startIso: String, location: String, stored: String): String {
        val rawMarkers = listOf("原通知", "由通知自动生成：", "撤销过滤后重新识别：")
        val looksRaw = stored.isBlank() || rawMarkers.any { stored.contains(it) }
        if (!looksRaw) return stored
        val parts = mutableListOf<String>()
        parts.add(title.ifBlank { "日程安排" })
        if (startIso.isNotBlank() && !title.contains("🕒")) {
            parts.add("时间：${TimeUtil.display(startIso)}")
        }
        if (location.isNotBlank() && !title.contains(location)) {
            parts.add("地点：$location")
        }
        return parts.joinToString("\n")
    }

    /**
     * 打开系统日历的「新建事件」界面并预填信息。
     * @param startIso 开始时间（ISO，yyyy-MM-dd'T'HH:mm:ss）
     * @param endIso 结束时间；为空则默认开始后 1 小时
     * @param location v5.3：地点，预填到系统日历的事件地点字段；为空则不填
     */
    fun openInsert(
        context: Context, title: String, startIso: String, endIso: String, desc: String,
        location: String = ""
    ) {
        val startMillis = TimeUtil.parse(startIso)?.time ?: System.currentTimeMillis()
        val endMillis = if (endIso.isBlank()) startMillis + 60 * 60 * 1000L
        else TimeUtil.parse(endIso)?.time ?: (startMillis + 60 * 60 * 1000L)

        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
            // v6.0：写进系统日历的正文统一走整理后内容，绝不带原通知原文
            putExtra(CalendarContract.Events.DESCRIPTION, calendarBody(title, startIso, location, desc))
            // v5.3：把地点一并带到系统日历，实现「时间 + 地点」双字段对接
            putExtra(CalendarContract.Events.EVENT_LOCATION, location)
        }

        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "未找到系统日历应用，无法导入", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "打开日历失败：${Privacy.mask(e.message)}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * v4.0：把带时间的日程直接写入系统官方日历（CalendarContract）。
     *
     * 前置条件：用户已在「个人设置」中开启自动同步，且已授予 READ/WRITE_CALENDAR。
     * 未授权时直接返回 -1（由 MainActivity 在保存设置时申请权限），不抛异常。
     *
     * 去重策略：插入前按「标题 + 开始时间」查询，已存在则直接返回既有事件 id，
     * 避免同一条通知重复 post 时在系统日历里产生多条重复日程。
     *
     * @param startIso 开始时间（ISO，yyyy-MM-dd'T'HH:mm:ss）；为空直接失败
     * @param desc 事件描述（原始通知内容，便于回溯来源）
     * @param reminderMinutesBefore v4.2：是否给这条日程加系统日历提醒；>=0 表示提前 N 分钟响铃，默认 -1 不加
     * @param location v5.3：地点，写入系统日历事件地点字段；为空则不填
     * @return 系统日历事件 id；失败 / 未授权 / 无可用日历账户返回 -1
     */
    fun autoInsert(
        context: Context, title: String, startIso: String, desc: String,
        reminderMinutesBefore: Int = -1, location: String = "",
        prepReminderMinutesBefore: Int = -1, replaceExisting: Boolean = false
    ): Long {
        if (startIso.isBlank() || title.isBlank()) return -1L

        // 危险权限：未授权时静默失败，绝不在服务线程抛 SecurityException
        val hasWrite = context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        val hasRead = context.checkSelfPermission(Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasWrite || !hasRead) return -1L

        val startMillis = TimeUtil.parse(startIso)?.time ?: return -1L
        val endMillis = startMillis + 60L * 60L * 1000L // 默认 1 小时
        val cr = context.contentResolver

        return try {
            // 1) 去重：同一标题 + 同一开始时间视为同一日程，不重复插入
            val eventSelection =
                "${CalendarContract.Events.TITLE}=? AND ${CalendarContract.Events.DTSTART}=?"
            val eventArgs = arrayOf(title, startMillis.toString())
            val existing = cr.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID),
                eventSelection,
                eventArgs,
                null
            )
            existing?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(CalendarContract.Events._ID)
                    if (idx >= 0) {
                        val id = cursor.getLong(idx)
                        if (id > 0L) {
                            if (replaceExisting) {
                                // v6.1：覆盖模式——先删旧事件（含其提醒），再重新写入整理后内容，
                                // 保证系统日历里「同一事项只有一个事件」，不会出现新旧两条。
                                try {
                                    cr.delete(
                                        CalendarContract.Events.CONTENT_URI,
                                        "${CalendarContract.Events._ID}=?", arrayOf(id.toString())
                                    )
                                } catch (e: Exception) { /* 删除失败则沿用旧事件 id */ return id }
                            } else {
                                return id
                            }
                        }
                    }
                }
            }

            // 2) 选择可写日历账户：优先第一个 ACCOUNT_TYPE 非空的日历（通常是本地日历），
            //    找不到则退化为任意可用日历；一个都没有则返回 -1。
            val calProjection = arrayOf(Calendars._ID, Calendars.ACCOUNT_TYPE)
            var calendarId = -1L
            var fallbackId = -1L
            val calendars = cr.query(Calendars.CONTENT_URI, calProjection, null, null, null)
            calendars?.use { cursor ->
                val idIdx = cursor.getColumnIndex(Calendars._ID)
                val typeIdx = cursor.getColumnIndex(Calendars.ACCOUNT_TYPE)
                while (cursor.moveToNext()) {
                    if (idIdx < 0) continue
                    val id = cursor.getLong(idIdx)
                    if (fallbackId < 0L) fallbackId = id
                    val accountType = if (typeIdx >= 0) cursor.getString(typeIdx) ?: "" else ""
                    if (calendarId < 0L && accountType.isNotBlank()) calendarId = id
                }
            }
            if (calendarId < 0L) calendarId = fallbackId
            if (calendarId < 0L) return -1L

            // 3) 官方 API 写入事件；时区显式指定为设备当前时区，避免跨时区解析歧义
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DTSTART, startMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                // v6.0：写进系统日历的正文统一走整理后内容，绝不带原通知原文
                put(CalendarContract.Events.DESCRIPTION, calendarBody(title, startIso, location, desc))
                // v5.3：地点写入系统日历事件，实现「时间 + 地点」双字段对接
                if (location.isNotBlank()) {
                    put(CalendarContract.Events.EVENT_LOCATION, location)
                }
            }
            val uri = cr.insert(CalendarContract.Events.CONTENT_URI, values)
            val eventId = uri?.lastPathSegment?.toLongOrNull() ?: -1L
            // v4.2：给「提前准备」这类日程挂系统日历提醒，到点由系统日历响铃 / 弹通知
            if (eventId > 0L && reminderMinutesBefore >= 0) {
                addReminder(cr, eventId, reminderMinutesBefore)
            }
            // v6.1：提前准备不再单独建事件，而是作为「同一事件」上的一条提前提醒。
            // 这样系统日历里一个事项只有一个事件（带 提前准备 + 到点 两条提醒），
            // 从根上消除「正式日程 + 【提前准备】日程」两条并存的重复问题。
            if (eventId > 0L && prepReminderMinutesBefore > 0) {
                addReminder(cr, eventId, prepReminderMinutesBefore)
            }
            eventId
        } catch (e: Exception) {
            // 静默降级：不弹 Toast 打扰用户，服务侧仅记录日志
            -1L
        }
    }

    /** v4.2：给指定系统日历事件添加提醒；失败静默，不影响事件本身 */
    private fun addReminder(cr: ContentResolver, eventId: Long, minutesBefore: Int) {
        try {
            val values = ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, minutesBefore)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            }
            cr.insert(CalendarContract.Reminders.CONTENT_URI, values)
        } catch (e: Exception) {
            // 部分厂商 ROM 不允许写提醒表；事件已写入即可，不因提醒失败而回滚
        }
    }

    /**
     * v6.1：提前准备从「独立事件」改为「同一事件上的一条提前提醒」，
     * 彻底解决一个事项在系统日历里出现两条（正式 +【提前准备】）的重复问题。
     *
     * 计算方式：取截止日期当天设为固定时间点（默认 20:00），再往前推 N 天得到提醒时刻，
     * 与正式开始时间之差即为要挂在事件上的「提前多少分钟提醒」。
     * 若提醒时刻已过去（通知来得太晚），返回 -1 跳过。
     *
     * @return 提前提醒的分钟数（正数）；不需要 / 已过期返回 -1
     */
    fun prepReminderMinutes(dueIso: String, daysBefore: Int, fixedTime: String): Int {
        if (dueIso.isBlank()) return -1
        val dueDate = TimeUtil.parse(dueIso) ?: return -1

        val parts = fixedTime.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 20
        val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0

        val prepMillis = Calendar.getInstance(Locale.CHINA).apply {
            time = dueDate
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DATE, -daysBefore.coerceIn(1, 3))
        }.timeInMillis
        // 已过或不足 5 分钟：不设置，避免「一创建就过期」的提醒
        if (prepMillis <= System.currentTimeMillis() + 5L * 60L * 1000L) return -1
        val diffMinutes = ((dueDate.time - prepMillis) / 60000L).toInt()
        return if (diffMinutes > 0) diffMinutes else -1
    }

    // ==================================================================
    // 删除类方法边界（v8.12.0，务必遵守）
    // ------------------------------------------------------------------
    // 下列 deleteByTitle / deleteScheduleEvents / deleteScheduleFully /
    // deleteTodoCalendarEvents / deleteTodoFully / deleteScheduleCascadeTodo
    // 只服务于「替换」语义：改期、编辑改标题、AI 复核重写入日程等。
    // 用户主动删除（单条/批量清空/彻底清空/过期清理/删待办）一律改走本文件末尾的
    // *KeepCalendar 变体——系统日历是长期档案，用户删除 APP 数据时绝不删日历。
    // ==================================================================

    /**
     * v6.1：按标题删除系统日历事件（含其提醒），用于覆盖模式下清理历史遗留的
     * 【提前准备】独立事件，确保升级后老用户也不会再看到两条重复日程。
     * 无权限 / 异常一律静默。
     *
     * v8.12.0：仅更新/替换路径可调用；用户删除路径请使用 *KeepCalendar 变体。
     */
    fun deleteByTitle(context: Context, title: String) {
        if (title.isBlank()) return
        val hasWrite = context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasWrite) return
        try {
            context.contentResolver.delete(
                CalendarContract.Events.CONTENT_URI,
                "${CalendarContract.Events.TITLE}=?", arrayOf(title)
            )
        } catch (e: Exception) { /* 静默降级 */ }
    }

    /**
     * v6.4：删除一条日程对应的全部系统日历事件——双向同步的核心。
     *
     * 由于数据库未存事件 id，这里用「标题」作为身份标识做删除（与写入时的标题一致）：
     * - 删正式事件（原标题）；
     * - 删历史【提前准备】独立事件（老版本遗留）；
     * - 若传了 altTitle（如 AI 整理后的新标题），连同新标题事件一起删——
     *   解决「AI 复核改标题后旧事件用旧标题写入、按新标题删不掉」的残留问题。
     *
     * 无权限 / 异常一律静默，绝不影响 APP 内删除主流程。
     *
     * @param title 日程当前标题
     * @param altTitle 该日程曾用过的另一个标题（可选，AI 复核前后标题不同时传入）
     */
    fun deleteScheduleEvents(context: Context, title: String, altTitle: String = "") {
        deleteByTitle(context, title)
        deleteByTitle(context, "【提前准备】$title")
        if (altTitle.isNotBlank() && altTitle != title) {
            deleteByTitle(context, altTitle)
            deleteByTitle(context, "【提前准备】$altTitle")
        }
    }

    /**
     * v6.4：从待办标题构造「本地规则可能生成的日程标题」，用于删待办时清理其关联日程事件。
     * 本地 C 类日程标题由 AIParser.buildSmartTitle 生成（事件+时间+地点），
     * 这里无法完全复刻，但可以用待办标题本身 + 【提前准备】变体兜底；
     * 更精准的做法是调用方直接传入关联 ScheduleRecord 的标题。
     */
    fun deleteScheduleByRecord(context: Context, s: ScheduleRecord) {
        deleteScheduleEvents(context, s.title)
    }

    /**
     * v6.4：删除一条日程——先清系统日历事件，再删本地记录。所有删除入口统一走这里，
     * 杜绝「APP 里删了、系统日历还在」的不同步。
     */
    fun deleteScheduleFully(context: Context, db: AppDatabase, s: ScheduleRecord) {
        deleteScheduleEvents(context, s.title)
        db.deleteSchedule(s.id)
    }

    /**
     * v6.4：清掉一个待办及其关联日程在系统日历里的所有事件（只清日历，不删本地数据）。
     * 既按待办标题兜底，也按关联日程的真实标题精准删（本地 C 类日程标题可能与待办标题不同）。
     */
    fun deleteTodoCalendarEvents(context: Context, db: AppDatabase, todo: TodoRecord) {
        deleteScheduleEvents(context, todo.title)
        db.querySchedulesByTodoId(todo.id).forEach { s -> deleteScheduleEvents(context, s.title) }
    }

    /**
     * v6.4：删除一个待办——先清掉它关联日程的系统日历事件，再删待办（级联删本地日程）。
     * 解决「删了待办，但当初自动生成的日程仍留在系统日历」的问题。
     */
    fun deleteTodoFully(context: Context, db: AppDatabase, todo: TodoRecord) {
        deleteTodoCalendarEvents(context, db, todo)
        db.deleteTodo(todo.id)
    }

    /**
     * v7.5：删除一条「由待办派生」的日程 → 连带软删其来源待办（含全部兄弟日程）+ 清全部系统日历事件。
     *
     * - `s.sourceTodoId <= 0`（手动日程）或来源待办已不存在 → 退化为 [deleteScheduleFully]，行为与旧版一致。
     * - 顺序不可颠倒：先按 [AppDatabase.querySchedulesByTodoId] 遍历清全部日历事件（含历史【提前准备】变体），
     *   再 [AppDatabase.deleteTodo]（软删待办 + 级联物理删全部关联日程 + 清通知引用，且不按 status 过滤），
     *   最后 [ReminderScheduler.rescheduleAll] 重排提醒。
     * - 不要再手动 `db.deleteSchedule(s.id)`：`db.deleteTodo` 已级联删掉全部 `source_todo_id=?` 的日程（含 s 本身）。
     * - 日历异常一律静默降级，绝不影响 APP 内删除主流程。
     */
    fun deleteScheduleCascadeTodo(context: Context, db: AppDatabase, s: ScheduleRecord) {
        val todo = if (s.sourceTodoId > 0L) db.queryTodoById(s.sourceTodoId) else null
        if (todo == null) {
            deleteScheduleFully(context, db, s)
            return
        }
        try {
            deleteTodoCalendarEvents(context, db, todo)
        } catch (e: Exception) { /* 日历异常静默降级，不影响本地删除 */ }
        db.deleteTodo(todo.id)
        ReminderScheduler.rescheduleAll(context)
    }

    /**
     * v6.4：清掉某条通知此前生成的全部日程——本地记录 + 系统日历事件。
     *
     * 用于 AI 复核 / 批量审核 / 撤销过滤重识别前：先取消这条通知当初由本地规则生成的旧日程
     * （标题往往与 AI 整理后的新标题不同），再让 AI 写入新日程，从根上杜绝「AI 复核后
     * 系统日历里新旧两条并存」。
     */
    fun clearSchedulesForNotification(context: Context, db: AppDatabase, nid: Long) {
        if (nid <= 0L) return
        db.querySchedulesByNotificationId(nid).forEach { s ->
            // v8.12.0：这是「AI 复核替换旧日程」的更新路径，不是用户删除路径，
            // 必须删旧日历事件，否则系统日历里会新旧两条并存。
            deleteScheduleEvents(context, s.title)
            db.deleteSchedule(s.id)
        }
    }

    // ==================================================================
    // v8.12.0：用户主动删除专用——系统日历永远保留为长期档案
    // ------------------------------------------------------------------
    // 以下方法内**不得**出现任何 CalendarContract / deleteByTitle /
    // deleteScheduleEvents 调用：只做本地软删 / 级联软删 + 取消 APP 提醒
    // （ReminderScheduler.rescheduleAll），系统日历事件原样不动。
    // ==================================================================

    /** 删除一条日程：本地软删 + 清常驻通知 + 重排 APP 提醒，系统日历事件保留。 */
    fun deleteScheduleFullyKeepCalendar(context: Context, db: AppDatabase, s: ScheduleRecord) {
        db.deleteSchedule(s.id)
        // v8.13.0：提醒改为 setOngoing(true) 常驻，用户划不掉；删除时必须主动清通知
        NotificationHelper.cancelReminder(context, s.id)
        ReminderScheduler.rescheduleAll(context)
    }

    /** 删除一个待办：本地软删待办 + 级联软删关联日程 + 清常驻通知，系统日历事件保留。 */
    fun deleteTodoFullyKeepCalendar(context: Context, db: AppDatabase, todo: TodoRecord) {
        // 级联删除会把关联日程一并物理删掉，它们的常驻通知也要一起清
        NotificationHelper.cancelReminder(context, todo.id)
        db.querySchedulesByTodoId(todo.id).forEach { child ->
            NotificationHelper.cancelReminder(context, child.id)
        }
        db.deleteTodo(todo.id)
        ReminderScheduler.rescheduleAll(context)
    }

    /**
     * 删除一条「由待办派生」的日程：连带软删来源待办及其全部兄弟日程，
     * 清掉这些条目的常驻通知，系统日历事件完整保留。
     * 与 [deleteScheduleCascadeTodo] 的唯一差别就是完全不触碰 CalendarContract。
     */
    fun deleteScheduleCascadeTodoKeepCalendar(context: Context, db: AppDatabase, s: ScheduleRecord) {
        val todo = if (s.sourceTodoId > 0L) db.queryTodoById(s.sourceTodoId) else null
        if (todo == null) {
            deleteScheduleFullyKeepCalendar(context, db, s)
            return
        }
        NotificationHelper.cancelReminder(context, todo.id)
        db.querySchedulesByTodoId(todo.id).forEach { child ->
            NotificationHelper.cancelReminder(context, child.id)
        }
        db.deleteTodo(todo.id)
        ReminderScheduler.rescheduleAll(context)
    }
}
