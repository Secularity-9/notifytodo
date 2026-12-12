package com.example.notifyforwarder

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * v8.4 学习周报（纯本地数据聚合，不改任何业务逻辑）。
 *
 * 统计近 7 天（含今天）已完成待办：
 * - 每天的完成数量（供柱状图）；
 * - 按任务类型的分布（考试/作业/打卡/消息/普通）；
 * - 总数、活跃天数、最多的一天。
 * 数据只来自 getVisibleTodos（已剔除软删项），全部内存计算，零联网。
 */
object WeeklyReport {

    data class Day(val date: String, val label: String, val count: Int)
    data class TypeCount(val type: String, val label: String, val count: Int)

    data class Result(
        val days: List<Day>,
        val types: List<TypeCount>,
        val total: Int,
        val activeDays: Int,
        val maxDay: Day?
    )

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private val labelFmt = SimpleDateFormat("MM-dd", Locale.CHINA)
    private val weekLabel = arrayOf("日", "一", "二", "三", "四", "五", "六")

    /** 生成近 days 天报告（默认 7），now 可注入便于验算 */
    fun build(todos: List<TodoRecord>, now: Date = Date(), days: Int = 7): Result {
        val cal = Calendar.getInstance(Locale.CHINA).apply { time = now }
        // 以今天为最后一天，往前 days-1 天
        val startCal = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, -(days - 1)) }

        val dateList = mutableListOf<String>()
        val labels = mutableListOf<String>()
        for (i in 0 until days) {
            val c = (startCal.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, i) }
            dateList.add(dayFmt.format(c.time))
            labels.add(weekLabel[c.get(Calendar.DAY_OF_WEEK) - 1])
        }

        // 已完成且完成日期落在窗口内的待办
        val done = todos.filter { it.status == TodoStatus.DONE && it.completedAt.isNotBlank() }
        val inWindow = done.filter { d ->
            dateList.any { day -> d.completedAt.startsWith(day) }
        }

        val dayCounts = dateList.mapIndexed { i, day ->
            val cnt = inWindow.count { it.completedAt.startsWith(day) }
            Day(day, labels[i], cnt)
        }
        val typeCounts = inWindow.groupingBy { it.taskType }
            .eachCount()
            .map { (type, cnt) -> TypeCount(type, TaskType.shortLabel(type), cnt) }
            .sortedByDescending { it.count }

        return Result(
            days = dayCounts,
            types = typeCounts,
            total = inWindow.size,
            activeDays = dayCounts.count { it.count > 0 },
            maxDay = dayCounts.maxByOrNull { it.count }?.takeIf { it.count > 0 }
        )
    }
}
