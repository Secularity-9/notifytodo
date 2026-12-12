package com.example.notifyforwarder

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 通知入口服务（源自用户提供的 TodoNotificationListener 设计）。
 *
 * 数据流：通知到达 →【入口白名单过滤】→ 噪声/次数/@过滤 → 本地解析 → 入库 → 提醒。
 * 未勾选 / 已暂停 / 已删除的来源在入口处直接 return：不解析、不入库、不进汇总流。
 *
 * 本类在保留用户提供的「白名单入口过滤」设计的同时，完整继承了原项目的全部能力：
 * 音乐/导航噪声来源过滤、8 秒去重、@提及过滤、通知流、待办/日程、系统日历写入、
 * 提前准备日程、22 点复盘与晚间播报、可选 AI 兜底。
 *
 * 合法性：官方 NotificationListenerService + 用户手动授权；只读标题与正文；
 * 不 root、不模拟点击、不使用私有 API。默认完全本地解析、不联网。
 */
class TodoNotificationListener : NotificationListenerService() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var db: AppDatabase
    private lateinit var parser: AIParser
    private lateinit var config: LocalConfig
    private lateinit var aiConfig: AiConfig
    private lateinit var aiClient: AiClient
    /** v6.5：本地相似度学习引擎——越用越准，替代粗暴的骨架完全相等匹配 */
    private val learningEngine = LearningEngine()
    // v6.6：本地 TF-IDF+NB 二分类模型为无状态 companion 对象，直接用 NbClassifier.xxx 调用

    /**
     * v3.9：非学生场景噪声来源（按包名关键字过滤）。
     * 音乐 / 导航驾车 / 影音娱乐类通知对学生待办无意义，且切歌会反复推送造成重复刷新，
     * 因此在入口处直接丢弃，不入库、不解析、不生成待办，也就不触发界面刷新。
     * 注意：教育类 APP（如中国大学MOOC com.netease.icourse）必须排除在音乐关键字之外，
     * 故这里用更精确的「netease.cloudmusic」而非宽泛的「netease」。
     */
    private val noiseSourcePkgKeywords = listOf(
        // 音乐 / 影音（切歌会连续推送）
        "netease.cloudmusic", "cloudmusic", "qqmusic", "tencent.qqmusic",
        "kugou", "kuwo", "migu", "music.163", "xiami", "baimusic",
        "bilibili.video", "kuaishou", "aweme", "douyin",
        // 导航 / 驾车 / 地图 / 出行
        "autonavi", "amap", "minimap", "baidu.map", "baidumap",
        "tencent.map", "mapbar", "navigation", "didi", "taxi",
        "chuxing", "gjchuxing"
    )

    /** v3.9：去重用——记录最近处理的「来源|内容」及时间，短时重复直接跳过 */
    private val recentSeen = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > 200
    }
    private val seenLock = Any()
    private val dedupeWindowMs = 8_000L

    override fun onCreate() {
        super.onCreate()
        db = DbProvider.get(this)
        config = LocalConfig(this)
        aiConfig = AiConfig(this)
        aiClient = AiClient(aiConfig)
        parser = AIParser().apply {
            setCustomKeywords(config.customApps.associate { it.key to it.keywords })
        }
        // v6.6：注册充电空闲广播——设备充电且息屏时自动增量训练本地二分类模型
        NbTrainer.register(this)
        Log.i(
            TAG,
            "本地通知服务已启动（白名单 / 本地规则 / NB二分类；AI 兜底=${aiConfig.enabled}）"
        )
    }

    override fun onDestroy() {
        NbTrainer.unregister(this)
        executor.shutdown()
        super.onDestroy()
    }

    /** 收到新通知（系统在主线程回调，解析入库切到子线程串行执行） */
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return

        try {
            val pkg = sbn.packageName ?: return

            // 跳过本应用自己的通知，避免自我循环
            if (pkg == packageName) return

            // 跳过持续型通知（音乐、VPN、下载进度等）
            if (sbn.isOngoing) return

            val extras = sbn.notification?.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
            var text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
            if (text.isEmpty()) {
                text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
            }
            if (title.isEmpty() && text.isEmpty()) return

            // v3.9：非学生场景噪声来源（音乐 / 导航驾车 / 短视频）直接丢弃。
            // 从源头不入库、不解析，避免切歌连续推送反复触发刷新与误收待办。
            val pkgLower = pkg.lowercase(Locale.ROOT)
            if (noiseSourcePkgKeywords.any { pkgLower.contains(it) }) {
                Log.i(TAG, "非学生场景来源（音乐/导航/影音），跳过：$pkg - ${Privacy.mask(title)}")
                return
            }

            // v7.3：系统日历的提醒通知直接在入口丢弃，切断
            // 「APP 写进系统日历 → 到点日历发提醒 → 监听器又收成 APP 日程 → 再写回日历」的循环卡死。
            // 只认来源包名，不靠文案关键词，绝不误伤普通通知里的“日程/提醒”字样。
            if (CalendarReminderFilter.isCalendarReminder(pkg)) {
                Log.i(TAG, "系统日历提醒通知，跳过（防止重复写回日历）：$pkg - ${Privacy.mask(title)}")
                return
            }

            // v4.0：群聊 @ 提及过滤——@ 了别人但没 @ 本人（也没 @所有人）的消息不生成待办。
            // 放在白名单之前，避免这类消息进入去重表与解析流程。
            if (shouldSkipMention(title, text)) {
                Log.i(TAG, "群聊 @ 未提及本人，跳过：$pkg - ${Privacy.mask(title)}")
                return
            }

            // 组装内容后做短时去重：同一来源、相同内容在窗口内重复 post（切歌/刷屏）只处理一次
            val dedupeKey = "$pkg|$title|$text"
            val nowMs = System.currentTimeMillis()
            // v6.7：已教过的正样本内容豁免短时去重——用户"再发一遍验证"通常是秒级重发，
            // 若被 8 秒去重吞掉就根本走不到正样本判定，会误以为"教过没用"。切歌/刷屏等噪声
            // 不会被教成正样本，故豁免不会放宽噪声去重。
            val dedupeContent = if (title.isNotEmpty() && text.isNotEmpty() && title != text) {
                "$title：$text"
            } else text.ifEmpty { title }
            val isLearnedContent = try { db.hasLearnedTodo(dedupeContent) } catch (e: Exception) { false }
            synchronized(seenLock) {
                val last = recentSeen[dedupeKey]
                if (!isLearnedContent && last != null && nowMs - last < dedupeWindowMs) {
                    Log.i(TAG, "重复通知已跳过（${nowMs - last}ms 内）：$pkg - ${Privacy.mask(title)}")
                    return
                }
                recentSeen[dedupeKey] = nowMs
            }

            val app = mapApp(pkg)

            // ★ 入口白名单过滤：未添加 / 已删除 / 已暂停监听的来源，解析前直接丢弃
            if (!passesWhitelistGate(app, title)) return

            val sender = title.ifEmpty { pkg }
            val content = if (title.isNotEmpty() && text.isNotEmpty() && title != text) {
                "$title：$text"
            } else {
                text.ifEmpty { title }
            }

            val postTime = sbn.postTime
            val receivedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.CHINA).format(Date(postTime))
            val base = Calendar.getInstance(Locale.CHINA).apply { time = Date(postTime) }

            executor.execute {
                try {
                    processNotification(app, pkg, sender, content, receivedAt, base)
                } catch (e: Exception) {
                    Log.e(TAG, "本地解析入库失败", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "处理通知回调时出错", e)
        }
    }

    /**
     * v4.0：判断是否为「群聊 @ 提及但与我无关」的消息。
     *
     * 规则：
     * - 文本不含 @：普通一对一通知 / 正式通知，照常处理（返回 false）；
     * - 文本含 @：只有同时 @ 了本人（config.myName，默认你本人），
     *   或 @所有人 / @全体成员 / 全体成员 / @all 时才放行；否则跳过（返回 true）。
     *
     * 注意：很多正式校园通知本身就带 @所有人，必须放行，不能误伤；
     * 一对一私聊一般不含 @，也不受影响。
     */
    private fun shouldSkipMention(title: String, content: String): Boolean {
        val combined = "$title $content"
        if ('@' !in combined) return false

        // v4.0 修正：先剔除邮箱地址（如 teacher@school.edu / xx@qq.com）再判断。
        // 否则含邮箱的正常学生通知（"请发到 xx@qq.com"）会因为含 @ 却没 @本人而被误杀。
        val withoutEmail = combined.replace(
            Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}"""),
            ""
        )
        if ('@' !in withoutEmail) return false

        val my = config.myName.trim()
        val mentionedMe = my.isNotEmpty() && withoutEmail.contains(my)
        val mentionedAll = listOf("@所有人", "@全体成员", "全体成员", "@all")
            .any { withoutEmail.contains(it, ignoreCase = true) }

        return !mentionedMe && !mentionedAll
    }

    /** 本地解析 → 通知入库 → 按分类生成待办/日程（含任务类型标签） */
    private fun processNotification(
        app: String, pkgRaw: String, sender: String, content: String,
        receivedAt: String, base: Calendar
    ) {
        // v7.0 班级边界：用户是 15 班学生，别的班消息只进通知流，不生成待办/日程。
        // 放在最前面（高于用户教过的正样本）：这是用户刚刚明确的身份边界，
        // 新诉求覆盖旧的「只要识别为事务就生成」逻辑。
        val classCheck = ClassFilter.check("$sender $content")
        if (classCheck.verdict == ClassFilter.Verdict.OTHER_CLASS) {
            Log.i(TAG, "班级过滤：${classCheck.reason}；原文=${Privacy.mask(content)}")
        }

        // ================================================================
        // v8.11 判定链：强规则 / 快递 / 时间变更仍是前置与旁路；
        // 库A（相似度学习库）与库B（NB 二分类库）只对普通通知各自独立判断：
        //   一致 → 直接判，不进 AI；分歧（含 NONE）→ 进 AI；AI 不可用 → 本地兜底。
        // 铁律：库只回答「是不是待办」，标题/时间/地点永远按当前通知重新解析（v8.6 教训）。
        // ================================================================

        // —— 库A①：精确样本（你亲手教过的正样本 / 标记过的忽略样本）——
        var learnedFiltered = db.isFalsePositive(content)
        val learnedTodo = db.learnedTodoFor(content)
        var learnedIsTodo = learnedTodo != null
        var learnedTaskType = learnedTodo?.taskType.orEmpty()
        var learnedPriority = learnedTodo?.priority.orEmpty()
        var simReason = ""

        // —— 库A②：相似度学习库（精确样本已定性时不再重复计算）——
        var aAnswer = when {
            learnedIsTodo -> DualLibraryDecision.LibraryAnswer.POSITIVE
            learnedFiltered -> DualLibraryDecision.LibraryAnswer.NEGATIVE
            else -> DualLibraryDecision.LibraryAnswer.NONE
        }
        when (aAnswer) {
            DualLibraryDecision.LibraryAnswer.POSITIVE ->
                simReason = "库A命中你亲自教过的待办样本"
            DualLibraryDecision.LibraryAnswer.NEGATIVE ->
                simReason = "库A命中你标记过的忽略样本"
            DualLibraryDecision.LibraryAnswer.NONE -> {
                val verdict = learningEngine.classify(
                    content, db.listLearnedTodos(), db.listFalsePositives()
                )
                when (verdict.kind) {
                    LearningEngine.Verdict.Kind.NEGATIVE -> {
                        learnedFiltered = true
                        if (verdict.matchedFingerprint.isNotBlank()) {
                            db.bumpFalsePositive(verdict.matchedFingerprint)
                        }
                        aAnswer = DualLibraryDecision.LibraryAnswer.NEGATIVE
                        simReason = verdict.reason
                    }
                    LearningEngine.Verdict.Kind.POSITIVE -> {
                        learnedIsTodo = true
                        if (verdict.matchedFingerprint.isNotBlank()) {
                            db.bumpLearnedTodo(verdict.matchedFingerprint)
                        }
                        if (learnedTaskType.isBlank()) learnedTaskType = verdict.taskType
                        if (learnedPriority.isBlank()) learnedPriority = verdict.priority
                        aAnswer = DualLibraryDecision.LibraryAnswer.POSITIVE
                        simReason = verdict.reason
                    }
                    LearningEngine.Verdict.Kind.NONE -> simReason = verdict.reason
                }
            }
        }

        // —— 库B：NB 二分类库，与库A 独立对同一条通知判断 ——
        val hard = NbClassifier.hardRule(content)
        val expressInfo = ExpressParser.parse(content, base)
        val nbSamples = db.allNbSamples()
        val nbReady = nbSamples.count { it.label } >= NbClassifier.MIN_TRAIN_PER_CLASS &&
            nbSamples.count { !it.label } >= NbClassifier.MIN_TRAIN_PER_CLASS
        var nbPred: NbClassifier.Prediction? = null
        // 强规则 / 快递 / 别的班消息是前置旁路，库B 不越权覆盖它们。
        if (nbReady && !hard.forced && expressInfo == null &&
            classCheck.verdict != ClassFilter.Verdict.OTHER_CLASS) {
            val model = db.loadNbModel()
            if (model.isReady()) {
                val idf = NbClassifier.computeIdf(
                    nbSamples.filter { it.label }.map { it.content },
                    nbSamples.filter { !it.label }.map { it.content }
                )
                nbPred = NbClassifier.predict(content, model, idf)
            }
        }
        val bAnswer = when {
            nbPred != null && nbPred!!.ready &&
                nbPred!!.band == NbClassifier.Prediction.Band.HIGH -> DualLibraryDecision.NbAnswer.TODO
            nbPred != null && nbPred!!.ready &&
                nbPred!!.band == NbClassifier.Prediction.Band.LOW -> DualLibraryDecision.NbAnswer.IGNORE
            else -> DualLibraryDecision.NbAnswer.UNKNOWN
        }

        // —— 两库裁决：一致直接判 / 分歧进 AI / AI 不可用本地兜底 ——
        val aiReady = aiConfig.isReady()
        val dual = DualLibraryDecision.decide(aAnswer, bAnswer, aiReady)
        Log.i(
            TAG,
            "两库判定[$app]：库A=${aAnswer.name}（$simReason），库B=${bAnswer.name}（${nbPred?.reason ?: "未就绪/未参与"}），" +
                "${dual.reason}；原文=${Privacy.mask(content)}"
        )

        // 当前通知重解析：所有库命中都只贡献「是不是待办」与标签提示，绝不覆盖原文信息
        val localParsed = parser.parse(content, base, app)

        val result = when {
            // 班级硬边界：别的班消息无论库/AI 怎么判，都只进通知流
            classCheck.verdict == ClassFilter.Verdict.OTHER_CLASS -> ParseResult(
                category = ParseCategory.FILTERED,
                isFiltered = true,
                priority = Priority.LOW,
                title = content.take(40),
                filterReason = classCheck.reason,
                parseReason = "${classCheck.reason}；仅记入通知流，不生成待办/日程",
                taskType = TaskType.GENERAL,
                skipAi = true
            )

            // 强忽略词：前置硬规则，优先于两库（保留 v8.7 关键词链路）
            hard.forced && !hard.isTodo -> ParseResult(
                category = ParseCategory.FILTERED,
                isFiltered = true,
                priority = Priority.LOW,
                title = content.take(40),
                filterReason = hard.reason,
                parseReason = hard.reason + "；${dual.reason}（强规则旁路，两库不越权）",
                taskType = TaskType.GENERAL,
                skipAi = true
            )

            // 取快递：用户明确的硬规则，优先于关键词过滤
            expressInfo != null -> ExpressParser.toResult(expressInfo)

            // 强制待办词：前置硬规则直接生成 B 类待办
            hard.forced && hard.isTodo -> ParseResult(
                category = ParseCategory.B,
                isFiltered = false,
                priority = Priority.LOW,
                title = content.take(40),
                parseReason = hard.reason + "；${dual.reason}（强规则旁路，两库不越权）",
                taskType = TaskType.GENERAL,
                skipAi = true
            )

            // 两库一致判待办 → 直接建待办/日程，不进 AI；信息按当前通知解析
            dual.directTodo -> localParsed.also { parsed ->
                parsed.category = if (parsed.extractedTime.isNotBlank()) ParseCategory.C else ParseCategory.B
                parsed.isFiltered = false
                if (parsed.taskType.isBlank() || parsed.taskType == TaskType.GENERAL) {
                    if (learnedTaskType.isNotBlank()) parsed.taskType = learnedTaskType
                }
                if (parsed.priority == Priority.LOW && learnedPriority.isNotBlank()) {
                    parsed.priority = learnedPriority
                }
                parsed.parseReason = "${dual.reason}；标题/时间/地点均按当前通知重新解析"
                parsed.skipAi = true
            }

            // 两库一致判忽略 → 直接忽略，不进 AI
            dual.directIgnore -> ParseResult(
                category = ParseCategory.FILTERED,
                isFiltered = true,
                priority = Priority.LOW,
                title = content.take(40),
                filterReason = "两库一致判忽略",
                parseReason = "${dual.reason}；仅记入通知流，不生成待办",
                taskType = TaskType.GENERAL,
                skipAi = true
            )

            // 两库分歧或一方拿不准 → 进 AI 复核（先不建待办，由 AI 最终裁决）
            dual.needAi -> localParsed.also { parsed ->
                parsed.category = ParseCategory.A
                parsed.isFiltered = false
                parsed.parseReason = "${dual.reason}；标题/时间/地点按当前通知重新解析，等 AI 裁决"
                parsed.skipAi = false
            }

            // AI 不可用 → 本地兜底，绝不把分歧消息停在通知流里；任一库判待办就建待办
            else -> localParsed.also { parsed ->
                parsed.category = if (dual.fallbackTodo) {
                    if (parsed.extractedTime.isNotBlank()) ParseCategory.C else ParseCategory.B
                } else ParseCategory.A
                parsed.isFiltered = false
                // v8.11.2：aiReady=false 时不会进 recognize 回调，这里把具体原因写进 parseReason，
                // 让「两库分歧却没复核」在识别日志里可解释，而不是一句干巴巴的本地兜底。
                val diag = aiConfig.unavailableReason()
                parsed.parseReason = "${dual.reason}" +
                    (if (diag.isNotBlank()) "；复核未生效原因：$diag" else "") +
                    "；标题/时间/地点按当前通知重新解析"
                parsed.skipAi = true
            }
        }

        // 1) 通知先入库（无论分类，都保留在通知流便于追溯）
        val nid = db.insertNotification(
            NotificationRecord(
                sourceApp = app,
                appRaw = pkgRaw,
                sender = sender,
                content = content,
                receivedAt = receivedAt,
                parseCategory = result.category,
                isFiltered = result.isFiltered,
                priority = result.priority,
                extractedTime = result.extractedTime,
                // v3.8：把本地规则的可解释判定理由随通知一起入库
                parseReason = result.parseReason,
                taskType = result.taskType
            )
        )

        // v8.7：把「生成新待办/日程 + 后续 AI 复核」整段封成局部函数。
        // 时间变更在本地命中但 AI 否定 / AI 不可用且不够高置信时，原样回退到这里，
        // 保证任何正常通知都不会因为新增的异步分支被吞掉。
        fun proceedWithNewTodo() {
        // 2) 按分类生成待办 / 日程
        var todoId = 0L
        val nowIso = TimeUtil.iso(Date())
        val title = result.title.ifEmpty { content.take(40) }

        when (result.category) {
            ParseCategory.C -> {
                todoId = db.insertTodo(
                    TodoRecord(
                        title = title,
                        priority = result.priority,
                        dueAt = result.extractedTime,
                        source = "notification",
                        sourceNotificationId = nid,
                        createdAt = nowIso,
                        taskType = result.taskType,
                        sourceApp = app
                    )
                )
                // v8.7：只有解析出时间才建日程（没有日程库，不会强制建无时间日程）
                if (result.extractedTime.isNotEmpty()) {
                    // v5.4：时间、地点分别落到日程对应字段；description 保留原文仅用于溯源，
                    // 标题已是「核心事件 + 时间 + 地点」的醒目精简版。
                    db.insertSchedule(
                        ScheduleRecord(
                            title = title,
                            startAt = result.extractedTime,
                            endAt = "",
                            location = result.location,
                            source = "notification",
                            sourceTodoId = todoId,
                            sourceNotificationId = nid,
                            createdAt = nowIso,
                            description = "由通知自动生成：$content"
                        )
                    )

                    // v4.0 日程分流：有时间的事 → 自动写入系统官方日历；没时间的事仍留在 APP 内。
                    if (result.extractedTime.isNotEmpty()) {
                    // 自动同步默认开启，但 WRITE_CALENDAR 属危险权限：未授权 / 无日历账户时
                    // CalendarSync.autoInsert 返回 -1，这里静默降级，绝不影响已创建的待办与日程。
                    // v5.4：时间传 startIso、地点传 location，二者分别加进系统日历对应字段。
                    if (config.autoSyncCalendar) {
                        try {
                            // v6.1：先清理历史遗留的「【提前准备】」独立事件（老版本写入的重复日程），
                            // 再以覆盖模式写入唯一的正式事件，保证系统日历里同一事项只有一条。
                            CalendarSync.deleteByTitle(this@TodoNotificationListener, "【提前准备】$title")
                            // v6.1：提前准备改为同一事件上的一条提前提醒，不再单独建事件。
                            val prepMinutes = if (config.prepReminderEnabled)
                                CalendarSync.prepReminderMinutes(
                                    result.extractedTime, config.prepReminderDays, config.prepReminderTime
                                ) else -1
                            val eventId = CalendarSync.autoInsert(
                                this@TodoNotificationListener,
                                title,
                                result.extractedTime,
                                "由通知自动生成：$content",
                                location = result.location,
                                prepReminderMinutesBefore = prepMinutes,
                                replaceExisting = true
                            )
                            if (eventId > 0L) {
                                Log.i(TAG, "C 类日程已写入系统日历 [$app]：${Privacy.mask(title)} @${Privacy.mask(result.location)}（事件 id=$eventId，提前提醒=$prepMinutes 分钟）")
                            } else {
                                Log.i(TAG, "C 类日程未写入系统日历（未授权或无可写日历）：${Privacy.mask(title)}")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "写入系统日历失败，已静默降级", e)
                        }
                    }
                    } // v8.9：内层有时间判断结束（仅有时间才写系统日历）
                }
                Log.i(TAG, "C 类→待办+日程 [$app/${result.taskType}]：${Privacy.mask(title)} @ ${result.extractedTime}")
            }

            ParseCategory.B -> {
                todoId = db.insertTodo(
                    TodoRecord(
                        title = title,
                        priority = result.priority,
                        dueAt = "",
                        source = "notification",
                        sourceNotificationId = nid,
                        createdAt = nowIso,
                        taskType = result.taskType,
                        sourceApp = app
                    )
                )
                Log.i(TAG, "B 类→待办 [$app/${result.taskType}]：${Privacy.mask(title)}")
            }

            ParseCategory.FILTERED -> Log.i(TAG, "噪声已过滤：${result.filterReason}")
            else -> Log.i(TAG, "A 类仅入通知流 [$app]：${Privacy.mask(title)}")
        }

        // 3) 回填通知的分类与关联待办 id
        db.updateNotificationParse(nid, result.category, todoId)

        // 4) v8.11 AI 复核：只在两库分歧/一方拿不准时调用；两库一致的通知绝不联网。
        //    后台自动路径保留每日配额 / 间隔 / 熔断；手动 AI（识图/编辑）不受限流。
        //    AI 调用失败时必须按两库宽松口径本地兜底，绝不把分歧消息停在通知流。
        //    脱敏在 AiClient.callApi 内对两条路径一律执行，绝不跳过。
        val noTodoYet = todoId == 0L
        val needAiReview = dual.needAi && aiReady && !result.skipAi && noTodoYet
        if (needAiReview) {
            aiClient.recognize(content, enforceQuota = true) { ai ->
                if (ai == null) {
                    // 无 Key / 网络失败 / 限流熔断 → 本地兜底（任一库判待办则建待办）
                    val fallback = DualLibraryDecision.decide(aAnswer, bAnswer, aiAvailable = false)
                    // v8.11.2：把「为什么不可用」说清楚——区分开关/Key/解密失败/限流/HTTP/网络，
                    // 不再只写笼统的「AI 不可用」，让用户在识别日志里一眼看到该怎么修。
                    val why = aiClient.lastError.ifBlank { aiConfig.unavailableReason() }
                    db.updateNotificationAiNote(nid, "🤖 AI 复核未生效（${why}）→ 本地兜底：${fallback.reason}")
                    Log.i(TAG, "AI 不可用（$why），本地兜底：${fallback.reason}；原文=${Privacy.mask(content)}")
                    if (fallback.fallbackTodo) {
                        result.category = if (localParsed.extractedTime.isNotBlank())
                            ParseCategory.C else ParseCategory.B
                        result.isFiltered = false
                        result.parseReason = "${fallback.reason}；按当前通知重新解析生成待办"
                        result.skipAi = true
                        proceedWithNewTodo()
                    }
                    return@recognize
                }
                if (!ai.hasTodo) {
                    db.updateNotificationAiNote(nid, "🤖 AI 复核：AI 判无需处理，未生成待办")
                    // AI 判无需处理同样沉淀为忽略样本，同类下次两库都更敢直接判忽略
                    db.addFalsePositive(content, source = "ai")
                    db.addNbSample(content, label = false)
                    return@recognize
                }
                try {
                    val newId = db.insertTodo(
                        TodoRecord(
                            title = ai.title,
                            priority = ai.priority,
                            dueAt = ai.dueAt,
                            source = "ai_fallback",
                            sourceNotificationId = nid,
                            createdAt = TimeUtil.iso(Date()),
                            taskType = ai.taskType,
                            sourceApp = app,
                            note = "两库分歧，AI 裁决为待办；原通知：${Privacy.mask(content)}"
                        )
                    )
                    val finalCategory =
                        if (ai.dueAt.isNotBlank()) ParseCategory.C else ParseCategory.B
                    if (ai.dueAt.isNotBlank()) {
                        val organized = ai.organizedDescription()
                        val loc = ai.location.ifBlank { result.location }
                        db.insertSchedule(
                            ScheduleRecord(
                                title = ai.title,
                                startAt = ai.dueAt,
                                endAt = "",
                                location = loc,
                                source = "ai_fallback",
                                sourceTodoId = newId,
                                sourceNotificationId = nid,
                                createdAt = TimeUtil.iso(Date()),
                                description = organized
                            )
                        )
                        // AI 生成的日程默认不自动写系统日历，需用户在详情页确认「加日历」。
                        if (config.autoSyncCalendar && !config.aiCalendarNeedsConfirm) {
                            try {
                                CalendarSync.deleteByTitle(this@TodoNotificationListener, "【提前准备】${ai.title}")
                                val prepMinutes = if (config.prepReminderEnabled)
                                    CalendarSync.prepReminderMinutes(
                                        ai.dueAt, config.prepReminderDays, config.prepReminderTime
                                    ) else -1
                                val eventId = CalendarSync.autoInsert(
                                    this@TodoNotificationListener, ai.title, ai.dueAt, organized,
                                    location = loc,
                                    prepReminderMinutesBefore = prepMinutes,
                                    replaceExisting = true
                                )
                                if (eventId > 0L) {
                                    Log.i(TAG, "AI 裁决日程已写入系统日历：${Privacy.mask(ai.title)}（事件 id=$eventId）")
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "AI 裁决的日程写入失败，已静默降级", e)
                            }
                        }
                    }
                    val aiReason = if (ai.dueAt.isNotBlank()) {
                        "两库分歧→AI 裁决为日程「${Privacy.mask(ai.title)}」，生成待办与日程"
                    } else {
                        "两库分歧→AI 裁决为待办「${Privacy.mask(ai.title)}」"
                    }
                    db.restoreNotificationAsTodo(nid, finalCategory, newId, aiReason)
                    db.updateNotificationAiUsed(nid, aiReason)
                    db.updateNotificationAiNote(nid, "🤖 AI 复核裁决：${Privacy.mask(ai.title)}")
                    // AI 裁决闭环：统一沉淀为待办正样本 + NB 二分类样本，不写日程库
                    db.addLearnedTodo(content, ai.title, ai.taskType, ai.priority, ai.dueAt, source = "ai")
                    db.addNbSample(content, label = true)
                    Log.i(TAG, "AI 裁决并记入本地待办样本库：${Privacy.mask(ai.title)}（$app）")
                } catch (e: Exception) {
                    Log.e(TAG, "AI 裁决结果入库失败", e)
                }
            }
        }
        }  // v8.7：局部函数 proceedWithNewTodo 结束

        // ================================================================
        // v8.7 通知时间变更识别
        // 位置：解析出 result 之后、生成新待办之前；通知已先入库便于追溯。
        // 路线：本地严格筛候选 → AI 二次确认（异步）→ 自动改期 + 可撤销通知；
        //      任何一步否定都回退 proceedWithNewTodo()，绝不吞掉正常通知。
        // ================================================================
        val mayTimeChange = config.timeChangeEnabled &&
            !result.isFiltered && result.category == ParseCategory.C &&
            result.extractedTime.isNotBlank()
        val timeChangeMatch = if (mayTimeChange) {
            TimeChangeDetector.detect(
                content = content,
                sourceApp = app,
                newTime = result.extractedTime,
                newTitle = result.title.ifEmpty { content.take(40) },
                db = db,
                sender = sender
            )
        } else null

        if (timeChangeMatch != null) {
            // v8.11：时间变更是旁路——同一件事改期优先走改期链路，两库结论不覆盖它。
            Log.i(TAG, "时间变更旁路：${dual.reason}；本次按改期处理，不新建待办")
            // 降级①：未配置 AI Key → 只有「本地高置信」才单独决策，否则按新事项新建。
            // 高置信 = 相似度再高一档 + 来源精确一致 + 去时间后核心事件文本完全一致。
            if (!aiConfig.isReady()) {
                if (timeChangeMatch.canLocalDecide) {
                    commitTimeChange(nid, timeChangeMatch, viaAi = false)
                } else {
                    proceedWithNewTodo()
                }
                return
            }
            // 降级②：AI 调用失败 / 被配额熔断返回 null → 同样按本地高置信降级处理。
            // enforceQuota=true 已在 confirmTimeChange 内部写死：后台自动行为受配额保护。
            aiClient.confirmTimeChange(
                oldTitle = timeChangeMatch.oldTitle,
                oldTime = timeChangeMatch.oldTime,
                newContent = content,
                newTime = timeChangeMatch.newTime
            ) { confirmed ->
                try {
                    when {
                        confirmed == true -> commitTimeChange(nid, timeChangeMatch, viaAi = true)
                        confirmed == null && timeChangeMatch.canLocalDecide ->
                            commitTimeChange(nid, timeChangeMatch, viaAi = false)
                        else -> proceedWithNewTodo()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "时间变更确认/执行失败，回退为新建待办", e)
                    proceedWithNewTodo()
                }
            }
            return
        }
        proceedWithNewTodo()
    }

    /**
     * v8.7：本地 + AI 双确认通过后执行变更并留痕。
     * 标题一律用 match.newTitle（新通知解析结果），旧标题只用于日历定位与撤销回写。
     */
    private fun commitTimeChange(
        nid: Long, match: TimeChangeDetector.TimeChangeMatch, viaAi: Boolean
    ) {
        TimeChangeApplier.apply(this, db, config, match, nid)
        val way = if (viaAi) "本地严格匹配 + AI 二次确认" else "未配置 AI，本地高置信单独决策"
        // ai_used 只在 AI 真正参与确认时置 1；本地高置信降级不改变该字段语义。
        // 两种路径的变更留痕都由 TimeChangeApplier 写进 ai_note，用户可见。
        if (nid > 0L && viaAi) {
            db.updateNotificationAiUsed(
                nid,
                "v8.7 时间变更：$way；由 ${TimeUtil.display(match.oldTime)} → ${TimeUtil.display(match.newTime)}，" +
                    "未新建待办，更新原待办「${match.newTitle}」"
            )
        }
        Log.i(
            TAG,
            "v8.7 时间变更已生效[$way=${viaAi}]：${Privacy.mask(match.newTitle)} " +
                "${match.oldTime} → ${match.newTime}"
        )
    }

    /**
     * v5.2：嫌疑判定——「最叫不准」的那类通知。
     *
     * 用户的核心诉求：AI 只用在拿不准的少数，且要「有关键词、但前文语境表明不是要做的」。
     * 所以这里要求同时满足：
     * ① 内容里出现学习/事务关键词（作业/考试/截止/提交/签到/成绩…）——说明可能是正事；
     * 但 ② 本地已经判成 A/FILTERED（没生成待办）——说明语境把它否掉了。
     * 这种「关键词与结论冲突」的就是嫌疑项，交给 AI 复核。
     * 纯噪声（音乐/导航/充电，无学习关键词）返回 false，永远不送 AI、不产生费用。
     */
    private val suspicionKeywords = listOf(
        "作业", "考试", "测验", "签到", "打卡", "截止", "提交", "上交", "复习", "预习",
        "背诵", "刷题", "资料", "课件", "笔记", "选课", "报名", "填写", "填报", "录入",
        "成绩", "分数", "排名", "讲座"
    )
    // 通用提醒词单独列出：只有和「非设备场景」共存时才算嫌疑，
    // 避免「充电完成，请及时拔电源」这类设备反馈因含「请及时」被误送 AI。
    private val softReminderWords = listOf("记得", "别忘了", "请回复", "务必", "请及时", "通知")
    // 明确的设备/系统反馈特征：命中即判定为非嫌疑（纯噪声，本地已能正确处理）
    private val deviceFeedbackWords = listOf(
        "充电", "电量", "已充满", "拔电源", "电池", "WiFi已", "WIFI已", "wifi已",
        "蓝牙已", "下载完成", "骚扰拦截", "登录提醒", "密码已"
    )

    private fun hasSuspicion(content: String): Boolean {
        if (deviceFeedbackWords.any { it in content }) return false
        if (suspicionKeywords.any { it in content }) return true
        return softReminderWords.any { it in content } // 兜底：无设备词时，通用提醒词算嫌疑
    }

    /**
     * 入口白名单过滤（来自用户提供的 TodoNotificationListener 设计）。
     * 未勾选 / 已暂停 / 已从列表移除的来源，在解析前直接 return：
     * 不入库、不生成待办/日程、不触发界面刷新，也不进 AI 兜底。
     */
    private fun passesWhitelistGate(app: String, title: String): Boolean {
        if (config.isMonitored(app)) return true
        Log.i(TAG, "APP [$app] 未在白名单或已暂停监听，跳过通知：${Privacy.mask(title)}")
        return false
    }

    /**
     * 把安卓包名映射为 APP 类型（内置 16 项 + 用户自定义 APP）。
     * 自定义 APP 的包名关键字优先匹配，便于覆盖小众 / 定制包名。
     */
    private fun mapApp(pkg: String): String {
        val lower = pkg.lowercase(Locale.ROOT)

        // 1) 用户自定义 APP：包名关键字命中则直接返回其 key
        for (meta in config.customApps) {
            val hint = meta.packageHint.trim().lowercase(Locale.ROOT)
            if (hint.isNotEmpty() && lower.contains(hint)) return meta.key
        }

        // 2) 内置 16 项映射
        return when {
            pkg.contains("tencent.mm") -> AppSource.WECHAT
            pkg.contains("tencent.mobileqq") || pkg.contains("tencent.qqlite") -> AppSource.QQ
            pkg.contains("messaging") || pkg.contains("sms") || pkg.contains("mms") -> AppSource.SMS

            // 多闪
            pkg.contains("duoshan") || pkg.contains("superserve") ||
                pkg.contains("ss.android.ugc.aweme.lite") -> AppSource.DUOSHAN

            // 中国大学MOOC / 网易云课堂：只用精确教育包名，
            // 不再用宽泛的 "netease"（网易云音乐 com.netease.cloudmusic 会被误判成慕课）
            pkg.contains("mooc") || pkg.contains("icourse") ||
                pkg.contains("netease.icourse") || pkg.contains("netease.study") -> AppSource.MOOC

            // 知到（智慧树）
            pkg.contains("zhidao") || pkg.contains("zhihushu") || pkg.contains("zhihuishu") -> AppSource.ZHIDAO

            // 钉钉
            lower.contains("alibaba.android.rimet") || lower.contains("dingtalk") -> AppSource.DINGTALK

            // 飞书
            lower.contains("ss.android.lark") || lower.contains("feishu") -> AppSource.FEISHU

            // 企业微信
            lower.contains("tencent.wework") -> AppSource.WECOM

            // B站
            lower.contains("danmaku.bili") || lower.contains("bilibili") -> AppSource.BILIBILI

            // 小红书
            lower.contains("xingin.xhs") || lower.contains("xiaohongshu") -> AppSource.XIAOHONGSHU

            // 淘宝
            lower.contains("taobao.taobao") || lower.contains("taobao") -> AppSource.TAOBAO

            // 京东
            lower.contains("jingdong") || lower.contains("jd.app") -> AppSource.JD

            // 美团
            lower.contains("sankuai.meituan") || lower.contains("meituan") -> AppSource.MEITUAN

            // 学习通（超星）：必须放在通用 edu 之前
            lower.contains("chaoxing") || lower.contains("xuexitong") || lower.contains("learning") -> AppSource.XUEXITONG

            // 教务系统 APP（各校定制包名，用通用关键词兜底）
            lower.contains("jiaowu") || lower.contains("jwc") ||
                lower.contains("教务") || (lower.contains("edu") && lower.contains("campus")) -> AppSource.JIAOWU

            else -> AppSource.OTHER
        }
    }

    companion object {
        private const val TAG = "NotifyLocal"
    }
}
