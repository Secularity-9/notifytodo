package com.example.notifyforwarder

import java.util.Calendar
import java.util.Locale

/**
 * 本地规则引擎解析器（由电脑端 ai_parser.py 移植并扩展）。
 *
 * 完全离线、不调用大模型、不联网。分类互斥，优先级 C > B > A：
 * - filtered：命中广告/噪声词，或短文本 + 链接 + 无动作意图；
 * - C：有动作/事件意图 且 命中时间表达 → 待办 + 建议日程；
 * - B：有动作意图但无明确时间 → 待办；
 * - A：纯闲聊 → 只进通知流，不建待办。
 *
 * 本次扩展：
 * - 新增四类任务标签：打卡任务 / 作业截止 / 消息回复 / 普通提醒；
 * - 针对知到、中国大学MOOC 优先抓取作业截止、考试时间、打卡、签到，
 *   这类通知统一标记为「高优先级」待办。
 */
class AIParser {

    private val timeParser = TimeParser()

    /** 自定义 APP 的解析关键词：key=APP key，value=关键词列表 */
    private val customKeywords = mutableMapOf<String, List<String>>()

    /** 由通知服务从本地配置注入；命中任意关键词即视为需要处理的事务 */
    fun setCustomKeywords(map: Map<String, List<String>>) {
        customKeywords.clear()
        customKeywords.putAll(map)
    }

    // ---------------- 原有关键词表 ----------------
    private val keywordsAction = listOf(
        "收到", "请回复", "回复", "需要", "麻烦", "交作业", "提交",
        "准备", "报名", "记得", "别忘了", "填写", "确认", "下载", "上传",
        // v3.5 新增：正式通知里的强制要求词
        "务必", "请及时", "请提前", "须", "请于",
        // v5.4 大幅扩充：学生场景高频动作词（宁可多识别，让用户删）
        "上交", "递交", "报送", "补交", "补签", "补卡", "领取", "领取", "领取资料",
        "请查阅", "请查看", "请完成", "请参加", "请到场", "请务必", "请携带", "请准备",
        "速来", "速交", "尽快交", "记得带", "记得交", "带上", "携带", "到场", "出席",
        "参加", "参与", "报到", "签退", "登记", "申领", "预约", "预订", "缴纳", "缴费",
        "返校", "到校", "集合", "候场", "候考", "检录", "签到入场"
    )
    private val keywordsEvent = listOf(
        "开会", "会议", "预约", "面试", "交作业", "提交", "截止", "培训", "活动", "考试",
        // 新增教育类事件意图，保证「记得打卡」「签到」也能生成待办
        "打卡", "签到", "作业", "测验", "考试",
        // v3.5 新增：校园事务 / 集体活动 / 生活通知，解决「寝室卫生检查」这类通知被误判为闲聊
        "检查", "查寝", "组织", "安排", "开展", "举行", "举办", "集合",
        "寝室", "宿舍", "卫生", "离校", "请假", "断电", "讲座", "通知",
        // v5.4 大幅扩充：日程类事件词（带这些词 + 时间 → 稳定生成日程）
        "月考", "期中", "期末", "周测", "随堂测", "小测", "测验", "考查", "考查课",
        "答辩", "开题", "中期检查", "论文", "实习", "实训", "见习", "实验", "实验课",
        "班会", "团日", "党日", "主题活动", "运动会", "比赛", "竞赛",
        "彩排", "排练", "宣讲", "宣讲会", "招聘会", "双选会",
        "见面会", "说明会", "分享会", "研讨会", "例会", "集体", "合影", "体检",
        "接种", "消防演练", "疏散演练", "演练", "劳动", "值日", "值周"
    )

    /**
     * v3.6 新增：无时间也应纳入待办的学习 / 事务词（纯本地规则，不消耗 token）。
     * 覆盖「不带时间的考试相关事项 / 资料整理 / 任务备注 / 待阅读」四类。
     * 命中后走 B 类（有动作、无时间）→ 生成待办，不会因缺时间被丢弃。
     */
    private val keywordsNoTimeTodo = listOf(
        // 考试相关：无时间也记
        "复习", "预习", "背诵", "刷题", "真题", "考纲", "模拟考", "模拟题",
        "背单词", "刷题", "订正", "改错", "错题", "绩点", "学分", "重修", "补考",
        // 资料整理 / 任务备注
        "资料", "整理", "汇总", "归纳", "笔记", "课件", "文档", "打印",
        "备注", "待办", "事项", "记一下", "记下", "安排一下",
        // 待阅读
        "阅读", "查阅", "浏览", "待阅读", "看一下", "看下", "读一下",
        // v5.4 扩充：作业/报告/任务类无时间词
        "小论文", "课程论文", "实验报告", "实训报告", "读书报告", "周记", "日志",
        "方程式", "习题", "练习题", "作业题", "思考题", "预习报告", "实验预习",
        "小组作业", "分组", "组队", "课题", "项目", "task", "作业提交"
    )
    private val keywordsRemind = listOf("提醒", "记得", "别忘了", "记得回复")
    private val keywordsNoise = listOf(
        "广告", "推广", "优惠券", "点击领取", "退订", "限时抢购", "双十一", "免运费",
        // v3.9：驾车 / 导航 / 出行类——学生场景不需要，避免误生成待办
        "驾车", "导航", "路况", "限速", "摄像头", "违章", "拥堵", "行驶", "车速",
        "已到达", "到达目的地", "继续行驶", "前方", "出口", "收费站", "停车", "加油",
        "高德地图", "百度地图", "腾讯地图", "打车", "接驾", "司机已", "订单已接单",
        // v3.9：音乐 / 影音播放类——切歌连续推送，直接过滤避免重复刷新
        "正在播放", "歌曲", "歌词", "单曲循环", "随机播放", "播放列表", "下一首",
        "已暂停播放", "音乐播放", "亿元补贴", "听歌",
        // v4.0：设备 / 系统反馈类——充电完成、连接成功、下载完成、安全拦截等。
        // 这类通知本质上不是学生待办；例如「充电已完成，请及时拔电源」虽含「请及时」，
        // 但属于设备反馈，必须在噪声阶段直接过滤，不能因动作词命中而生成待办。
        "充电已完成", "充电完成", "已充满", "电量已", "拔电源", "电池",
        "WiFi已连接", "WIFI已连接", "wifi已连接", "蓝牙已连接",
        "下载完成", "防护", "骚扰拦截", "密码已", "登录提醒"
    )
    /**
     * v5.2 保险模式：噪声词的「救援信号」。
     * 当文本同时命中噪声词和学习/事务强信号时，很可能是正经待办被误伤
     * （例：「请大家下载完成后提交学习资料」含噪声词「下载完成」，但其实是作业），
     * 此时不直接过滤，交给后续规则 + AI 复核判定，宁可多判也不漏。
     */
    private val noiseRescueSignals = listOf(
        "作业", "考试", "测验", "签到", "打卡", "复习", "预习", "背诵", "刷题",
        "截止", "提交", "上交", "交作业", "上传", "填写", "填报", "录入",
        "报名", "课件", "资料", "笔记", "文档", "打印", "选课", "课表", "教务",
        "讲座", "请回复", "务必"
    )
    private val keywordsPriorityHigh = listOf("截止", "今天", "紧急", "马上", "尽快", "立刻", "急")
    private val keywordsPriorityMid = listOf("会议", "预约", "明天", "面试", "开会", "务必", "检查", "组织")

    /**
     * v5.1：结果播报类通知词表——「已经发生、只需知晓、无需行动」的信息通知。
     *
     * 典型如「期中考试成绩统计」「成绩已公布」「四六级成绩查询结果」「竞赛获奖名单公示」。
     * 这类通知即使含「考试/成绩/分数」等教育词，也不该生成待办：
     * 之前 isGradeEntry 只认「填/录入/上报」动作，导致「成绩统计」因为没有动作词，
     * 被 judgeTaskType 里的「期中考」命中 → 误标成考试待办，且反复出现。
     * 这里在噪声过滤阶段统一拦下，归为 FILTERED 仅进识别日志。
     *
     * 注意与「填报成绩」区分：填/录入/上报/提交/登记 + 成绩 是要做事的待办，
     * 由下方 isGradeEntry 覆盖；本表只拦「统计/公布/查询」等结果播报，不会误伤填报。
     */
    private val resultNoticeWords = listOf(
        "成绩统计", "成绩汇总", "成绩公布", "成绩已公布", "成绩发布", "成绩已发布",
        "成绩查询", "成绩可查", "成绩已出", "成绩单", "成绩报表", "成绩报告",
        "分数统计", "分数汇总", "分数公布", "分数查询",
        "排名公布", "排名查询", "排行榜", "获奖名单", "名单公示", "结果公示",
        "录取结果", "查询成绩", "查看成绩", "成绩出炉"
    )

    /**
     * v5.1：是否为「结果播报类」通知（已有结果、无需行动）。
     * 命中结果词，且**没有**填报/提交动作时才判 true——避免误伤「请填写期中成绩」这类真待办。
     * 「成绩已出，请填一下系统」这种同时含动作词的，按待办处理更稳妥，故这里返回 false。
     */
    private fun isResultNotice(text: String): Boolean {
        if (resultNoticeWords.none { it in text }) return false
        // v5.2：动作词补全——「签字交回 / 签署盖章 / 领取成绩单」这类仍需行动，
        // 不能因为含「成绩单/成绩查询」就被当成纯结果播报仅记录。
        val hasAction = listOf(
            "填", "录入", "上报", "提交", "登记", "上交", "填写", "填报",
            "签字", "签署", "签章", "盖章", "交回", "领取", "确认", "核对", "复核",
            "下载", "打印", "查看并"
        ).any { it in text }
        return !hasAction
    }

    /**
     * v4.1：社交私信过滤。
     *
     * 微信 / QQ / 短信 / 多闪是「别人给我发私信」的主要来源。用户明确要求：
     * 跟学习无关的私信（闲聊、让回复某个人等）不要进待办，否则显得很乱。
     * 因此对这些来源，只有命中下面这份「学习 / 校园事务」强信号词表才继续正常解析；
     * 纯社交对话直接判为 A 类（仅记录），不生成待办，也不走 AI 兜底。
     *
     * 教育类 APP（MOOC / 知到 / 学习通 / 教务）不在此列，它们的通知一律照常解析。
     */
    private val socialSources = setOf(
        AppSource.WECHAT, AppSource.QQ, AppSource.SMS, AppSource.DUOSHAN
    )
    private val socialStudySignals = listOf(
        // 学习核心
        "作业", "考试", "期末", "期中", "月考", "测验", "试卷", "笔试", "复习", "预习",
        "背诵", "刷题", "真题", "考纲", "模拟考", "模拟题", "签到", "打卡", "补卡",
        "课件", "笔记", "资料", "整理", "汇总", "归纳", "打印", "阅读", "查阅", "浏览",
        "课表", "选课", "成绩", "分数", "学分", "论文", "答辩", "实习", "实训", "实验",
        "报告", "慕课", "知到", "学习通", "超星", "雨课堂", "教务", "mooc", "智慧树",
        // 校园事务 / 集体通知
        "班会", "会议", "开会", "讲座", "培训", "检查", "查寝", "寝室", "宿舍", "卫生",
        "离校", "请假", "断电", "集合", "组织", "开展", "举行", "举办", "报名",
        "通知", "务必", "请于", "请及时", "请提前", "截止", "提交", "上交", "填写", "填报",
        // 正式通知的全体提及
        "@所有人", "@全体成员", "全体成员", "@all"
    )

    // ---------------- 新增：四类任务标签关键词 ----------------
    /** 打卡任务：打卡 / 签到 / 签到提醒 / 人脸签到 等 */
    private val keywordsCheckin = listOf(
        "打卡", "签到", "签到提醒", "打卡提醒", "每日打卡", "健康打卡",
        "定位打卡", "人脸签到", "签到成功", "补卡"
    )
    /** 作业截止：作业 / 截止 / 提交 等 */
    private val keywordsHomework = listOf(
        "作业", "截止", "小测", "交作业", "提交作业",
        "作业提交", "答卷", "截止时间", "deadline", "练习题"
    )

    /** 考试任务：考试 / 期末考 / 测验 / 试卷（单独标签，教育类高优先级） */
    private val keywordsExam = listOf(
        "考试", "期末考", "期中考", "月考", "测验", "试卷", "笔试", "上机考",
        "考试时间", "考场", "准考证", "补考",
        // v3.6：无时间的考试相关事项也打「考试」标签
        "复习", "预习", "真题", "考纲", "模拟考", "刷题"
    )
    /** 消息回复：请回复 / 收到 / 速回 等 */
    private val keywordsReply = listOf(
        "请回复", "回复", "收到", "速回", "回消息", "回复一下", "请查看", "请及时回复"
    )
    /** 教育类来源/内容特征（用于提升优先级） */
    private val keywordsEdu = listOf(
        "知到", "慕课", "mooc", "中国大学mooc", "智慧树", "学习通",
        "超星", "雨课堂", "教务", "教务系统", "成绩", "选课", "课表",
        "作业", "签到", "打卡", "考试", "测验"
    )

    private val timeHintRegex = Regex(
        // v5.4 大幅扩充：相对日 + 时段 + 钟点 + 绝对日期 + 期限词，宁可多识别
        "今天|今日|当日|今晚|今早|本周|这周|明天|明日|明晚|明早|后天|大后天|昨日|昨天|" +
            "下周|下个星期|这周|周[一二三四五六日天]|星期[一二三四五六日天]|礼拜[一二三四五六日天]|" +
            "周末|周中|工作日|" +
            "凌晨|早上|早晨|上午|中午|午后|下午|傍晚|晚上|夜里|晚间|" +
            "\\d{1,2}\\s*[:：点]|\\d{1,2}\\s*时|半|刻|" +
            "\\d{1,2}\\s*月\\s*\\d{1,2}\\s*[日号]?|\\d{1,2}\\s*[-/]\\s*\\d{1,2}|" +
            "\\d{1,2}\\s*[日号]|" +
            "截止|截至|之前|以前|以内|deadline|限时|期限|最后|剩余|倒计时|" +
            "准时|届时|即刻|马上|立即|稍后|待会|一会儿"
    )
    private val urlRegex = Regex("""https?://|www\.""", RegexOption.IGNORE_CASE)

    /**
     * v5.4：地点词库 + 地点提取。
     * 学生场景常见的教室 / 场馆 / 线上会议地点，用于填到日程与系统日历的地点字段。
     * 「地点 + 时间」是本次用户明确要求要拎出来、分别加进日历的核心信息。
     */
    private val locationKeywords = listOf(
        // 通用场地
        "教室", "教学楼", "阶梯教室", "多媒体教室", "报告厅", "礼堂", "会议室", "会议室",
        "图书馆", "阅览室", "自习室", "食堂", "餐厅", "宿舍", "寝室", "操场", "体育馆",
        "体育场", "篮球场", "足球场", "羽毛球馆", "乒乓球室", "游泳馆", "实验室", "实训室",
        "机房", "计算机房", "语音室", "画室", "琴房", "舞蹈室", "活动室", "活动中心",
        "学生活动中心", "大学生活动中心", "办公楼", "行政楼", "校门口", "校门", "东门",
        "西门", "南门", "北门", "广场", "停车场", "医务室", "心理咨询室", "体育馆",
        // 教学楼简写：一教 / 三教 / 五号楼 / A栋 / 教三
        "一教", "二教", "三教", "四教", "五教", "教一", "教二", "教三", "教四", "教五",
        // 线上地点
        "线上", "腾讯会议", "钉钉", "钉钉会议", "zoom", "腾讯课堂", "学习通直播",
        "直播间", "线上会议", "云会议", "微信群", "QQ群"
    )
    /** 「XX楼301 / 三教301 / A栋205 / 图书馆二楼」这类 地点+房间号 的整体表达 */
    private val locationWithRoomRegex = Regex(
        """(?:[一二三四五六七八九十\d]+教|第?[一二三四五六七八九十\d]+教学楼|[A-Za-z]栋|[一二三四五六七八九十\d]+号楼|图书馆|教学楼|办公楼|行政楼|实训楼|实验楼|报告厅|会议室|活动中心)"""
            + """\s*[一二三四五六七八九十\d]{0,3}\s*(?:楼|层|室|号|房间)?\s*\d{2,4}\s*(?:室|房间)?"""
    )
    /** 「在XX教室 / 地点：XX / 于XX举行的地点部分」——取「在」或「地点」后的连续名词 */
    private val locationAfterMarkerRegex = Regex(
        """(?:地点|位置|场地|教室|会议室|在)[:：为是]?\s*([\u4e00-\u9fffA-Za-z0-9]{2,16})"""
    )

    /**
     * 从通知正文里提取地点；提取不到返回空串。
     * 优先级：带房间号的完整地点 > 「地点：/在」标记后的名词 > 词库命中。
     * 宁可多提，提错用户也能在日程里改；总比地点空着强。
     */
    private fun extractLocation(text: String): String {
        locationWithRoomRegex.find(text)?.value?.trim()?.let { if (it.length in 2..24) return it }
        locationAfterMarkerRegex.find(text)?.let { m ->
            val candidate = m.groupValues[1].trim()
            // 标记后若直接跟一个地点词库里的词，或长度合理，取之
            if (candidate.length in 2..16 &&
                (locationKeywords.any { it in candidate } || candidate.length <= 10)
            ) return candidate
        }
        // 词库命中：优先长词（报告厅 > 厅），返回第一个
        val hit = locationKeywords
            .filter { it.length >= 2 && it in text }
            .maxByOrNull { it.length }
        return hit ?: ""
    }

    /**
     * 解析通知原文。
     * @param app 来源 APP（用于教育类识别）；不传时仅按内容判断。
     */
    fun parse(
        content: String,
        receivedAt: Calendar,
        app: String = AppSource.OTHER
    ): ParseResult {
        val text = content.trim()
        val lower = text.lowercase(Locale.CHINA)

        // v6.8：取快递专用解析前置（用户明确要求取快递生成待办、默认晚上6点）。
        // 放在噪声过滤之前，避免「快递已到达」被噪声词「已到达」误杀。
        // 与 listener 主流程的取快递前置保持一致，让 recheckNotification 等直接调用
        // parser.parse 的入口也能正确识别取件通知。
        ExpressParser.parse(text, receivedAt)?.let { return ExpressParser.toResult(it) }

        // 第一步：噪声过滤
        val noise = hitNoise(text)
        if (noise.isNotEmpty()) {
            return ParseResult(
                category = ParseCategory.FILTERED,
                isFiltered = true,
                priority = Priority.LOW,
                title = text.take(40),
                filterReason = noise,
                // 过滤类的判定理由直接复用噪声原因，保证与旧字段口径一致
                parseReason = noise,
                taskType = judgeTaskType(text, lower, app)
            )
        }

        // 第一步半（v5.1）：结果播报类通知（成绩统计/公布/查询/排名公示等）只告知结果、无需行动，
        // 归为 A 类仅进识别日志，不生成待办。必须在社交过滤与分类之前拦下，
        // 否则「期中考试成绩统计」会因含「考试」被误标成考试待办。
        if (isResultNotice(text)) {
            return ParseResult(
                category = ParseCategory.A,
                isFiltered = false,
                priority = Priority.LOW,
                title = text.take(40),
                parseReason = "结果播报类通知（成绩统计/公布/查询等）→ 仅记录不生成待办",
                taskType = TaskType.GENERAL,
                skipAi = true
            )
        }

        // 第一步半（v4.1）：社交私信里跟学习无关的闲聊不进待办。
        // 只作用于微信 / QQ / 短信 / 多闪这类「别人发私信」的来源，且必须完全没命中
        // 学习 / 校园事务强信号词（含自定义关键词）；@本人 的通知因含学习词或关键词会照常放行。
        // 归为 A 类仅记录（识别日志可见判定依据），并置 skipAi 防止 AI 兜底又把闲聊捡回来。
        // v5.4：社交私信里若有明确「时间 + 地点」（如「明天下午3点在图书馆见」），
        // 属于约定类事项，宁可多识别也放行；纯闲聊（如含「明天」但无地点）仍拦掉，列表保持干净。
        val socialHasScheduleCue = hitTime(text) && extractLocation(text).isNotEmpty()
        if (app in socialSources && !hasSocialStudySignal(text, lower, app) && !socialHasScheduleCue) {
            return ParseResult(
                category = ParseCategory.A,
                isFiltered = false,
                priority = Priority.LOW,
                title = text.take(40),
                parseReason = "社交私信未命中学习/校园关键词 → 判为闲聊，仅记录不生成待办",
                taskType = TaskType.GENERAL,
                skipAi = true
            )
        }

        // 第一步半（v4.5）：教育类通知专属解析器前置增强。
        // 命中知到 / 中国大学MOOC / 学习通专属规则时锁定高优先级与任务类型；
        // 未命中返回 null，后续完全沿用原有通用规则，已有识别精度不倒退。
        val eduParsed = NotificationParser.parse(app, text)

        // 第二步：时间抽取（原有时间解析器优先，专属规则的时间作为补充）
        val extracted = timeParser.parseRelative(text, receivedAt)
        val extractedTime = if (extracted != null) {
            TimeUtil.iso(extracted)
        } else {
            eduParsed?.dueAtMillis?.let { TimeUtil.iso(java.util.Date(it)) } ?: ""
        }
        // v5.6：区分「宽松时间词命中」与「真正解析出绝对时间」。
        // hasTimeHint 只用于判定理由复述；分类必须用 hasAbsoluteTime，
        // 否则「稍后通知」「技能大赛剩余3天」这类只命中模糊时间词、解析不出日期的通知
        // 会被判成 C 类，但下游只在 extractedTime 非空时才建日程 →
        // 用户看到「判成日程类却没有日程」，正是「时间日期不好使」的典型表现。
        val hasTimeHint = hitTime(text)
        val hasAbsoluteTime = extractedTime.isNotEmpty()

        // v5.4：地点提取（时间地点是用户要求拎出来、分别加进日历的核心信息）
        val location = extractLocation(text)

        // 第三步：三类互斥分类（C > B > A）
        // 自定义 APP 关键词命中也视为动作意图，保证其通知能生成待办；
        // 这里同时保留命中的具体词，供下方 buildReason 复述。
        val customHitWords = matchedCustomWords(app, lower)
        val customHit = customHitWords.isNotEmpty()
        val action = hitAction(text) || customHit
        // v5.4「宁可多识别、让用户删」+ v5.6 时间严格化：
        // - 有「可解析的绝对时间 + (事务意图 或 地点)」→ C 类待办 + 日程。
        // - 有事务意图或地点但时间解析不出 → B 类待办（仍生成，只是没有日程时间）。
        // - 只有时间词、既无事务意图也无地点的纯闲聊（如「明天见」）仍判 A，保持列表干净。
        // 已被前面噪声 / 结果播报 / 社交闲聊三层拦下的不会走到这里，不会把纯噪声捡回。
        val scheduleWorthy = location.isNotEmpty() || action
        val category = when {
            hasAbsoluteTime && scheduleWorthy -> ParseCategory.C
            scheduleWorthy || eduParsed != null -> ParseCategory.B
            else -> ParseCategory.A
        }

        // 第四步：任务类型标签 + 优先级（教育类专属规则命中时直接采用其结果）
        val taskType = eduParsed?.taskType ?: judgeTaskType(text, lower, app)
        val priority = eduParsed?.priority ?: judgePriority(text, lower, app, taskType)

        // 第五步：生成可解释判定理由（只复述依据，绝不改变上面的分类结果）
        val baseReason = buildReason(text, category, hasTimeHint, extractedTime, taskType, customHitWords)
        val reason = if (eduParsed != null) {
            "$baseReason；通知解析器命中「${eduParsed.ruleName}」→ 高优先级"
        } else baseReason

        // v5.4：醒目精简标题——只留核心事件 + 时间 + 地点，剥离发送人/第几条/转发等噪声
        val smartTitle = buildSmartTitle(text, extractedTime, location, taskType)
        return ParseResult(
            category = category,
            isFiltered = false,
            priority = priority,
            extractedTime = extractedTime,
            title = smartTitle,
            location = location,
            suggestSchedule = category == ParseCategory.C,
            filterReason = "",
            parseReason = reason,
            taskType = taskType
        )
    }

    /**
     * v4.1：社交私信是否命中「学习 / 校园事务」强信号。
     * 命中任意一个（含用户为该 APP 配的自定义关键词）即照常解析生成待办；
     * 完全没命中则视为与学习无关的闲聊，不进待办。
     */
    private fun hasSocialStudySignal(text: String, lower: String, app: String): Boolean {
        if (socialStudySignals.any { lower.contains(it.lowercase(Locale.CHINA)) }) return true
        if (matchedCustomWords(app, lower).isNotEmpty()) return true
        return false
    }

    /** 命中噪声原因；未命中返回空串 */
    private fun hitNoise(text: String): String {
        for (kw in keywordsNoise) {
            if (kw !in text) continue
            // v5.2：噪声词命中但同句含学习/事务强信号 → 可能是正经待办被误伤，放行交后续判定
            if (noiseRescueSignals.any { it in text }) continue
            return "命中噪声词：$kw"
        }
        if (text.length <= 20 && urlRegex.containsMatchIn(text) && !hitAction(text)) {
            return "疑似刷屏短链接"
        }
        return ""
    }

    /** 是否含动作/事件/提醒意图（v3.6 纳入无时间的学习/事务词） */
    private fun hitAction(text: String): Boolean =
        keywordsAction.any { it in text } || keywordsEvent.any { it in text } ||
            keywordsRemind.any { it in text } || keywordsNoTimeTodo.any { it in text } ||
            // v4.0：成绩填报（"填一下期中成绩"）也是待办动作，
            // 否则"填/录入"不在旧动作词表里会被当成闲聊不生成待办。
            // 它只负责"生成待办"，标签仍由 judgeTaskType 排除 exam（标 general）。
            isGradeEntry(text)

    /** 是否命中时间表达 */
    private fun hitTime(text: String): Boolean =
        timeHintRegex.containsMatchIn(text) || timeParser.hasTimeExpression(text)

    // ---------------- v3.8：判定理由（可解释日志） ----------------

    /** 返回 text 中命中的关键词（去重，最多前 3 个），用于生成人类可读理由 */
    private fun matchedWords(text: String, keywords: List<String>): List<String> =
        keywords.filter { it in text }.distinct().take(3)

    /** 自定义 APP 关键词命中列表；大小写不敏感，与分类判定条件完全一致 */
    private fun matchedCustomWords(app: String, lower: String): List<String> =
        (customKeywords[app] ?: emptyList())
            .filter { lower.contains(it.lowercase(Locale.CHINA)) }
            .distinct()
            .take(3)

    /** 命中的时间词（如「明天」「20:30」），未命中返回空串 */
    private fun matchedTimeHint(text: String): String =
        timeHintRegex.find(text)?.value?.trim() ?: ""

    /**
     * 生成判定理由：真实复述命中的关键词、时间识别情况与任务类型标签。
     * 本函数只负责「解释」已有判定，不参与也不修改 category 的计算。
     */
    private fun buildReason(
        text: String,
        category: String,
        hasTime: Boolean,
        extractedTime: String,
        taskType: String,
        customHitWords: List<String>
    ): String {
        val typeLabel = TaskType.label(taskType)
        val localHits = (matchedWords(text, keywordsAction) +
            matchedWords(text, keywordsEvent) +
            matchedWords(text, keywordsRemind) +
            matchedWords(text, keywordsNoTimeTodo))
            .distinct()
            .take(3)

        val hitParts = mutableListOf<String>()
        if (localHits.isNotEmpty()) {
            hitParts.add("命中词「${localHits.joinToString("、")}」")
        }
        if (customHitWords.isNotEmpty()) {
            hitParts.add("命中自定义关键词「${customHitWords.joinToString("、")}」")
        }
        val hitDesc = hitParts.joinToString(" + ").ifEmpty { "未命中动作/事务词" }

        val timeHint = matchedTimeHint(text)
        val timeDesc = when {
            extractedTime.isNotEmpty() && timeHint.isNotEmpty() ->
                "命中时间词「$timeHint」（${TimeUtil.displayShort(extractedTime)}）"
            extractedTime.isNotEmpty() -> "识别到时间「${TimeUtil.displayShort(extractedTime)}」"
            timeHint.isNotEmpty() -> "命中时间词「$timeHint」"
            hasTime -> "识别到时间表达"
            else -> "无明确时间"
        }

        return when (category) {
            ParseCategory.C -> "$hitDesc，$timeDesc → 生成待办与日程（任务类型：$typeLabel）"
            ParseCategory.B -> "$hitDesc，$timeDesc → 生成待办（任务类型：$typeLabel）"
            ParseCategory.A -> "$hitDesc，$timeDesc → 判为普通消息，仅记录不生成待办（任务类型：$typeLabel）"
            else -> "$hitDesc，$timeDesc → 仅记录（任务类型：$typeLabel）"
        }
    }

    /**
     * v4.0：成绩填报动作判定。
     * 「填成绩 / 填写成绩 / 录入成绩 / 上报成绩 / 提交成绩 / 登记分数」属于事务提醒，
     * 但与「参加考试」完全不同：前者是把已有分数录入系统，后者才是考试任务。
     * 返回 true 时，judgeTaskType() 会跳过 EXAM 分支，避免「填期中成绩」被误标为「期中考试」。
     */
    private fun isGradeEntry(text: String): Boolean {
        val hasGrade = text.contains("成绩") || text.contains("分数")
        val hasEntryAction = listOf("填", "录入", "上报", "提交", "登记").any { it in text }
        return hasGrade && hasEntryAction
    }

    /**
     * 判定任务标签（优先级：打卡 > 考试 > 作业截止 > 消息回复 > 普通提醒）。
     * 教育类 APP（MOOC / 知到 / 学习通 / 教务系统）的内容优先按教育关键词判定。
     */
    private fun judgeTaskType(text: String, lower: String, app: String): String {
        if (keywordsCheckin.any { it in text }) return TaskType.CHECKIN
        // v4.0 修复误判：成绩填报（填/录入/上报/提交/登记 + 成绩/分数）不是考试，
        // 跳过 EXAM 分支后继续按 作业 > 回复 > 普通 的优先级判定。
        // 例：「要求我们填一下期中成绩」不再被标成「期中考试」，而是普通提醒。
        if (!isGradeEntry(text) &&
            keywordsExam.any { lower.contains(it.lowercase(Locale.CHINA)) }
        ) return TaskType.EXAM
        if (keywordsHomework.any { lower.contains(it.lowercase(Locale.CHINA)) }) return TaskType.HOMEWORK
        if (keywordsReply.any { it in text }) return TaskType.REPLY
        return TaskType.GENERAL
    }

    /**
     * 优先级判定：知到/MOOC（或内容含教育关键词）的打卡/作业/考试 → 高；
     * 其余沿用原规则。
     */
    private fun judgePriority(text: String, lower: String, app: String, taskType: String): String {
        val isEduApp = AppSource.isEdu(app)
        val isEduContent = keywordsEdu.any { lower.contains(it.lowercase(Locale.CHINA)) }
        if ((isEduApp || isEduContent) &&
            (taskType == TaskType.CHECKIN || taskType == TaskType.HOMEWORK || taskType == TaskType.EXAM)
        ) {
            return Priority.HIGH
        }
        if (keywordsPriorityHigh.any { it in text }) return Priority.HIGH
        if (keywordsPriorityMid.any { it in text }) return Priority.MID
        return Priority.LOW
    }

    /** 抽取待办标题：去掉时间词与引导词，压缩空白，截断到 40 字 */
    private fun extractTitle(text: String): String {
        if (text.isBlank()) return ""
        var cleaned = text
        val timePatterns = listOf(
            Regex("""\d{1,2}\s*月\s*\d{1,2}\s*[日号]?"""),
            Regex("""(?:今天|今日|明天|明日|后天|大后天|昨天|昨日)"""),
            Regex("""下?\s*(?:周|星期|礼拜)\s*[一二三四五六日天]"""),
            Regex("""(?:凌晨|上午|中午|下午|傍晚|晚上|夜里)?\s*\d{1,2}\s*[:：点时]\s*\d{0,2}\s*[半分]?"""),
            Regex("""截止|之前""")
        )
        for (p in timePatterns) cleaned = p.replace(cleaned, "")
        for (lead in listOf("请", "麻烦", "记得", "别忘了", "提醒我", "记得回复", "收到", "帮忙", "帮我")) {
            cleaned = cleaned.replace(lead, "")
        }
        cleaned = Regex("""[\s，,。.！!；;：:]+""").replace(cleaned, " ").trim()
        return (cleaned.ifEmpty { text }).take(40)
    }

    /**
     * v3.5 新增：抽取核心事件标题（用于待办与日程）。
     * 正式通知整段很长，直接当标题会让日程条目难以辨认。
     * 优先抓「将组织 / 组织 / 开展 / 举行 XXX」中的事件名，
     * 例如「年级会生活部将组织寝室卫生检查」→「寝室卫生检查」。
     */
    private fun extractEventTitle(text: String): String {
        // 1) 动作动词 + 事件名：将组织寝室卫生检查 / 开展消防演练 / 召开班会
        val eventVerbRegex = Regex(
            """(?:将|将要|准备|计划)?\s*(?:组织|开展|举行|举办|进行|安排|召开|检查)\s*([^，。；！？、\s（）()]+)"""
        )
        eventVerbRegex.find(text)?.let { m ->
            val event = m.groupValues[1].trim()
            if (event.length in 2..24) return event
        }
        // 2) 事件名词短语：寝室卫生检查 / 期末考试 / 签到打卡
        val eventNounRegex = Regex(
            """([\u4e00-\u9fff]{2,12}(?:检查|会议|考试|讲座|活动|培训|签到|打卡|作业|面试|演练|班会))"""
        )
        eventNounRegex.find(text)?.let { m ->
            val event = m.groupValues[1].trim()
            if (event.length in 2..24) return event
        }
        // 3) 兜底：沿用原有清洗逻辑
        return extractTitle(text)
    }

    /**
     * v5.4：生成「醒目精简标题」。
     * 用户明确要求：不要把整条通知塞进待办（如「谁发的 / 第几条消息 / 转发」），
     * 只把最重要的「核心事件 + 时间 + 地点」提取出来放在最显眼的位置。
     *
     * 结构：核心事件 · 🕒时间 · 📍地点
     * - 核心事件：优先动作/事件名，剥离发送人、序号、群标签等前缀噪声；
     * - 时间、地点：从正文解析出的绝对时间（展示为 月-日 时:分）与地点；
     * - 三者用「 · 」分隔，缺失的字段不出现，避免标题冗长。
     */
    private fun buildSmartTitle(
        text: String, extractedTime: String, location: String, taskType: String
    ): String {
        // 1) 核心事件：先尝试结构化事件名，不行就用清洗后的正文
        var core = extractEventTitle(text)
        // 2) 剥离前缀噪声：发送人「张三：」「李四:」、群标签【xx】/【xx】、序号「第3条」「3条消息」
        //    转发/回复前缀、@提及、表情占位、方括号标签
        core = Regex("""^\s*(?:\[\d+条?\]|【[^】]{0,12}】|\[[^\]]{0,12}\]|@[\u4e00-\u9fffA-Za-z0-9_]+\s*)""")
            .replace(core, "")
        core = Regex("""(?:第?\s*\d+\s*条(?:消息|新消息)?|\d+\s*条(?:消息|新消息)|转发[:：]?|回复[:：]?|原消息[:：]?)\s*""")
            .replace(core, "")
        core = Regex("""^[\u4e00-\u9fffA-Za-z0-9_\-]{1,10}\s*[:：]\s*""").replace(core, "")
        // 3) 事件名太短或太泛时，退回正文清洗（仍去掉时间/引导词）
        if (core.length < 2) core = extractTitle(text)
        // 4) 任务类型前缀：让列表一眼看出是考试 / 作业 / 打卡
        val typePrefix = when (taskType) {
            TaskType.EXAM -> "📝 "
            TaskType.HOMEWORK -> "📚 "
            TaskType.CHECKIN -> "✅ "
            TaskType.REPLY -> "💬 "
            else -> ""
        }
        // 5) 时间、地点放醒目位置
        val parts = mutableListOf<String>()
        parts.add(core.ifBlank { text.take(20) })
        if (extractedTime.isNotBlank()) {
            val shown = TimeUtil.displayShort(extractedTime)
            if (shown.isNotBlank()) parts.add("🕒 $shown")
        }
        if (location.isNotBlank()) parts.add("📍 $location")
        return (typePrefix + parts.joinToString(" · ")).take(80)
    }
}
