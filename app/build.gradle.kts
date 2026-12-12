plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.notifyforwarder"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.notifyforwarder"
        minSdk = 23
        targetSdk = 34
        // v8.14.6 决定性修复：用户 vivo 手机测试通知（标准 BigTextStyle）能显示、常驻卡片
        // （自定义 RemoteViews）不显示——根因是自定义布局在国产 ROM 渲染失败被丢弃。
        // 常驻卡片改用标准 BigTextStyle（与测试通知同路径），待办+日程列表进 BigText，
        // 保留一键完成/新建 action + 诊断能力。版本码高于 v8.14.5(75)；DB_VERSION 保持 13。
        // v8.14.7：只优化标准卡文本排版（▓░ 进度条 + 分隔线 + 🔥 紧急 + 完成态），渲染机制与 v8.14.6 完全相同。
        // v8.14.8：修 v8.14.7 三个真机丑点——▓░/━ 渲染成噪点、📅 双图标、时间折行；改纯文字进度+紧凑时间，渲染机制仍不变。
        // v8.14.9：新增磨砂卡试探——独立 ID 4004 + 极简自定义布局(无反射/4行/纯TextView)，诊断区按钮手动试用；标准卡 4003 不动。
        // v8.14.10：磨砂卡可交互——每条待办点一下即完成(复用 QuickActionReceiver.DONE)、折叠+展开都设磨砂布局(默认展开)、setOngoing 常驻、完成后实时刷新。
        // v8.14.11：磨砂卡转正——持久化开关(重启不丢)、标准卡让位杜绝重复、所有完成路径统一刷新、6 行、ROM 吞卡自动回退标准卡。
        // v8.14.12：识图多事项拆分(一图多条逐个确认弹窗)+AI分类(考试/作业/互评/其他)+开始/截止时间分离+天级提前提醒(APP通知栏)。
        // v8.14.14：撤回 v8.14.13 全部 UI 动画(晃眼)，保留安全加固；AI 识图事件沉淀进相似度库+NB库。
        // v8.14.15：每条待办/日程编辑页可自定义「提前 N 天每天提醒」(从N到1每天响,最后一天显示最后期限/截止)，
        //           天级提醒覆盖日程，通知「查看」点击直达对应事项详情并置顶。
        // v8.14.16：vivo 适配——磨砂卡/标准卡「看全部」改走整条通知 contentIntent 直达待办详情页；
        //           通知诊断横幅从待办首屏移入「我的 → 设置与工具」弹窗。DB_VERSION 仍为 13。
        // v8.14.17：提前提醒通知写明「提前 N 天 / 该做」；「查看全部」弹窗只列未完成待办并带提前摘要；
        //           AI 识图识别作业含互评环节时自动生成截止后的互评待办。DB_VERSION 仍为 13。
        // v8.14.18：修复提前提醒不响——闹钟改精确自调度链、去掉 remindEnabled 误挡、回前台补扫；
        //           常驻卡纳入未来7天事项并显示「截止 MM-dd · 提前N天」。DB_VERSION 仍为 13。
        // v8.14.19：新增「今天该干的事」独立窗口（TodayListActivity）——完整显示待办+日程、标题不截断；
        //           通知「看全部」与磨砂卡逐行点击改跳该窗口，点行不再直接完成（改窗口内独立按钮）。DB_VERSION 仍为 13。
        // v8.14.20：「今天该干的事」窗口加「＋手动添加待办/日程」入口（复用主页弹窗），待办补显示备注原文。
        // v8.14.21：修复「状态栏有待办、点进窗口却空白」——窗口补状态栏同口径空兜底（未填截止时间的待办）；
        //           并补 queryDoneTodosOn 让今日已完成待办也置底可见。DB_VERSION 仍为 13。
        // v8.14.22：修复「独立窗口打开但列表全空」的真正根因——竖向 LinearLayout 里把列表 ScrollView
        //           写成 LayoutParams(0,0,1f)，weight 只作用于高度、宽度被定成 0dp，整张列表 0 像素宽。
        //           今日清单/日程管理/复盘三页一起改为 MATCH_PARENT；空状态附库内计数便于定位。DB_VERSION 仍为 13。
        // v8.14.23：待办补「↩ 撤销」完成键（此前只有日程有）——新增 AppDatabase.markTodoUndone
        //           （恢复 PENDING + 清空 completed_at + 重置 remind_stage/last_reminded_at 让提醒重新生效），
        //           今日清单里已完成待办显示撤销按钮，处理链同日程撤销。DB_VERSION 仍为 13。
        versionCode = 93
        versionName = "8.14.23-local"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

// 纯本地版：刻意不引入任何第三方库（Room / WorkManager / OkHttp 等），
// 全部使用 Android 系统自带 API（SQLite / AlarmManager / NotificationManager）。
// 优势：离线可编译、APK 体积最小、无网络权限、通知内容不出手机。
