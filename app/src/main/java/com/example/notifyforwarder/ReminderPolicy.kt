package com.example.notifyforwarder

/**
 * v5.8 分级提醒策略（纯逻辑，无 Android 依赖，便于脚本忠实验算）。
 *
 * 解决用户诉求：
 * 1) 考试课不能到点才提醒 → 提前 30 分钟就开始提醒；
 * 2) 临近截止、还没完成的作业 → 一小时内多次重复提醒。
 *
 * 设计：每条任务按类型得到一组「提前 N 分钟」档位（降序）。随着剩余时间递减，
 * 每跨过一个档位提醒一次；remind_stage 记录已进入的档位（值越小越临近），
 * 单调递增去重，避免每 1 分钟扫描都重复弹同一档。任务标记完成后不再进入扫描，
 * 提醒自然停止。
 */
object ReminderPolicy {

    /** 尚未提醒过任何档位时的初始 stage（大于所有档位值） */
    const val STAGE_NONE = 9999

    /** 普通待办/作业：提前 2h / 1h / 30min / 10min / 到点（最后一小时多次提醒） */
    private val NORMAL_STAGES = intArrayOf(120, 60, 30, 10, 0)
    /** 考试：提前 30min / 到点（用户明确要求「提前半小时」） */
    private val EXAM_STAGES = intArrayOf(30, 0)

    /** 是否考试类：显式 exam 类型或标题含考试/测验/监考，但排除成绩播报 */
    fun isExam(taskType: String, title: String): Boolean {
        if (taskType == TaskType.EXAM) return true
        val examWord = listOf("考试", "测验", "监考", "考场", "期末考", "期中考试")
        if (examWord.none { it in title }) return false
        // 「期中考试成绩统计/成绩已公布」是结果告知，不当考试提醒
        val resultWord = listOf("成绩", "分数", "排名", "已公布", "查收")
        return resultWord.none { it in title }
    }

    /** 该任务适用的提醒档位（降序，单位分钟） */
    fun stages(taskType: String, title: String): IntArray =
        if (isExam(taskType, title)) EXAM_STAGES else NORMAL_STAGES

    /**
     * 当前剩余时间所落入的档位（满足 remaining<=lead 的最小档，即最临近的档）。
     * remaining 单位分钟，可为负（已逾期）。
     * 例（普通档 120/60/30/10/0）：remaining=45 → 60；remaining=5 → 10；remaining=-2 → 0。
     * 返回 null 表示还没进入任何档位（离截止还早）。
     */
    fun currentLead(remainingMinutes: Int, taskType: String, title: String): Int? {
        // stages 是降序；从最小档（数组末尾）往大找第一个满足 remaining<=lead 的，
        // 即「剩余时间所落入的那个区间」的上界档位。
        val s = stages(taskType, title)
        for (i in s.indices.reversed()) {
            if (remainingMinutes <= s[i]) return s[i]
        }
        return null
    }

    /**
     * 判断是否要推进到新档位并提醒。
     * @param currentStage 已提醒过的档位（初始 STAGE_NONE）
     * @return 需要提醒的新档位（同时作为新 stage 写回）；无需提醒返回 null
     */
    fun advance(remainingMinutes: Int, currentStage: Int, taskType: String, title: String): Int? {
        val hit = currentLead(remainingMinutes, taskType, title) ?: return null
        // hit 越小越临近；只有当跨入比已提醒档更早（更小）的档位时才提醒
        return if (hit < currentStage) hit else null
    }

    /** 提醒文案：档位对应的口语化提示 */
    fun leadLabel(lead: Int, taskType: String, title: String): String {
        if (isExam(taskType, title)) {
            return when (lead) {
                30 -> "距考试还有 30 分钟"
                0 -> "考试现在开始"
                else -> "考试临近"
            }
        }
        return when (lead) {
            120 -> "还有约 2 小时截止"
            60 -> "还有 1 小时截止"
            30 -> "还有 30 分钟截止"
            10 -> "还有 10 分钟截止"
            0 -> "已到截止时间，仍未完成"
            else -> "即将截止"
        }
    }
}
