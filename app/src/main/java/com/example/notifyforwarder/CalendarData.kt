package com.example.notifyforwarder

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * v8.0 日历页的数据聚合（纯逻辑，无 UI、无副作用、不写数据库）。
 *
 * 把待办/日程摊到「某一天」的格子里，供日历页展示。设计底线：
 * - 只读取已传入的记录，不碰数据库、不修改任何记录、不改变原有业务数据流；
 * - 普通事项按自身时间落格：日程用 startAt、待办用 dueAt；
 * - 考试 / 作业在截止日之前 N 天起逐日铺开一条「倒计时准备」条目，
 *   让用户每天都能在日历上看到临近的考试与作业（纯展示，不会新增提醒或写日历）；
 * - 无时间的事项不落格（它们本就不属于某一天）。
 */
object CalendarData {

    /** 考试提前铺开天数 */
    const val EXAM_LEAD_DAYS = 3
    /** 作业提前铺开天数 */
    const val HOMEWORK_LEAD_DAYS = 2

    /** 一天格子里的一个条目 */
    data class Entry(
        val title: String,
        val type: String,        // TaskType.*，决定 chip 配色
        val timeText: String,    // 时刻或说明，如 "09:00" / "还有2天"
        val sourceId: Long,      // 来源待办/日程 id（供点击溯源）
        val isCountdown: Boolean,// 是否为提前铺开的倒计时条目
        val detailTime: String = "",   // v8.1：完整时间（如 "2026-11-25 14:00" / 起止区间）
        val location: String = "",     // v8.1：地点
        val description: String = "",  // v8.1：事项说明 / 内容
        val sourceKind: String = ""    // v8.1："日程" / "待办" / "倒计时准备"
    )

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.CHINA)
    private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.CHINA)
    private val fullFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
    /** 与 TodoEditor 约定一致：note 里的地点行 `地点：XXX` */
    private val locationRegex = Regex("地点：([^\\n]+)")

    /** ISO 串转完整可读时间 "yyyy-MM-dd HH:mm"；失败时回退原串 */
    fun fullTimeOf(iso: String?): String {
        if (iso.isNullOrBlank()) return ""
        return try {
            val d = isoFmt.parse(iso) ?: return iso
            fullFmt.format(d)
        } catch (e: Exception) {
            iso
        }
    }

    /** 从 note 拆解 (地点, 说明)：抽走 `地点：X` 行，其余非空行作为说明 */
    fun splitNote(note: String?): Pair<String, String> {
        if (note.isNullOrBlank()) return "" to ""
        val location = locationRegex.find(note)?.groupValues?.getOrNull(1)?.trim() ?: ""
        val desc = note.lines()
            .filterNot { it.trim().startsWith("地点：") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return location to desc
    }

    /** 从 ISO 串里取日期部分 yyyy-MM-dd；解析失败返回空串 */
    fun dateOf(iso: String?): String {
        if (iso.isNullOrBlank()) return ""
        return try {
            val d = isoFmt.parse(iso) ?: return ""
            dayFmt.format(d)
        } catch (e: Exception) {
            // 兼容只有日期的串
            if (iso.length >= 10) iso.substring(0, 10) else ""
        }
    }

    /** 从 ISO 串里取时刻 HH:mm；无时间返回空串 */
    fun timeOf(iso: String?): String {
        if (iso.isNullOrBlank()) return ""
        return try {
            val d = isoFmt.parse(iso) ?: return ""
            timeFmt.format(d)
        } catch (e: Exception) {
            ""
        }
    }

    /** 在 yyyy-MM-dd 上加/减天数，返回 yyyy-MM-dd */
    fun shiftDay(dateStr: String, deltaDays: Int): String {
        return try {
            val d = dayFmt.parse(dateStr) ?: return dateStr
            val c = Calendar.getInstance(Locale.CHINA).apply { time = d }
            c.add(Calendar.DAY_OF_MONTH, deltaDays)
            dayFmt.format(c.time)
        } catch (e: Exception) {
            dateStr
        }
    }

    /** 两个 yyyy-MM-dd 相差天数（end - start） */
    fun daysBetween(startStr: String, endStr: String): Int {
        return try {
            val s = dayFmt.parse(startStr) ?: return 0
            val e = dayFmt.parse(endStr) ?: return 0
            val sc = Calendar.getInstance(Locale.CHINA).apply { time = s }
            val ec = Calendar.getInstance(Locale.CHINA).apply { time = e }
            ((ec.timeInMillis - sc.timeInMillis) / (24L * 60 * 60 * 1000)).toInt()
        } catch (e: Exception) {
            0
        }
    }

    /**
     * 聚合：date -> 该天条目列表。
     * @param todos 未删除的待办（getVisibleTodos）
     * @param schedules 日程（getVisibleSchedules）
     */
    fun build(
        todos: List<TodoRecord>,
        schedules: List<ScheduleRecord>
    ): Map<String, List<Entry>> {
        val map = LinkedHashMap<String, MutableList<Entry>>()
        fun add(date: String, entry: Entry) {
            if (date.isEmpty()) return
            map.getOrPut(date) { mutableListOf() }.add(entry)
        }

        // 1) 日程按开始时间落格
        for (s in schedules) {
            val date = dateOf(s.startAt)
            if (date.isEmpty()) continue
            val t = timeOf(s.startAt)
            val detailTime = buildString {
                append(fullTimeOf(s.startAt))
                val end = fullTimeOf(s.endAt)
                if (end.isNotEmpty()) append("  →  ").append(end)
            }
            add(date, Entry(
                title = s.title, type = TaskType.GENERAL, timeText = t,
                sourceId = s.id, isCountdown = false,
                detailTime = detailTime, location = s.location,
                description = s.description, sourceKind = "日程"
            ))
        }

        // 2) 待办按截止时间落格 + 考试/作业提前铺开
        for (t in todos) {
            val dueDate = dateOf(t.dueAt)
            if (dueDate.isEmpty()) continue
            val time = timeOf(t.dueAt)
            val (loc, desc) = splitNote(t.note)
            // 截止当天一定落格（真实条目，用其原本类型）
            add(dueDate, Entry(
                title = t.title, type = t.taskType, timeText = time,
                sourceId = t.id, isCountdown = false,
                detailTime = fullTimeOf(t.dueAt), location = loc,
                description = desc, sourceKind = "待办"
            ))

            val lead = when (t.taskType) {
                TaskType.EXAM -> EXAM_LEAD_DAYS
                TaskType.HOMEWORK -> HOMEWORK_LEAD_DAYS
                else -> 0
            }
            // 提前 N 天（不含截止当天）逐日铺开倒计时准备条目
            for (d in lead downTo 1) {
                val day = shiftDay(dueDate, -d)
                val label = when (t.taskType) {
                    TaskType.EXAM -> "距考试还有 ${d} 天"
                    else -> "作业还剩 ${d} 天"
                }
                add(day, Entry(
                    title = t.title, type = t.taskType, timeText = label,
                    sourceId = t.id, isCountdown = true,
                    detailTime = "截止 ${fullTimeOf(t.dueAt)} · $label", location = loc,
                    description = desc, sourceKind = "倒计时准备"
                ))
            }
        }

        // 3) 每天条目按「倒计时在前、真实条目按时间」稳定排序
        return map.mapValues { (_, list) ->
            list.sortedWith(
                compareBy<Entry> { !it.isCountdown }.thenBy { it.timeText }.thenBy { it.sourceId }
            )
        }
    }

    /** 某天的条目（无则空列表） */
    fun entriesOn(map: Map<String, List<Entry>>, dateStr: String): List<Entry> =
        map[dateStr] ?: emptyList()
}
