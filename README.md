# 通知待办管家 · NotifyTodo

> 把手机里那些"看过就忘"的通知，自动变成清清楚楚的待办和日程。

一个面向大学生的通知整理工具：监听系统通知，用本地规则 + 朴素贝叶斯分类器自动识别其中的考试、作业、签到、会议、调课等事务，转成待办/日程并按时提醒。默认**完全离线、不联网、不上传任何通知内容**；AI 兜底是可选功能，需要你自己填入 API Key 才会启用。

---

## 贡献者 · Contributors

本项目由以下两位共同完成：

| 贡献者 | GitHub | 主要分工 |
| --- | --- | --- |
| 鲁冠鑫 (Lu GuanXin) | [@Secularity-9](https://github.com/Secularity-9) | 项目发起 · 架构设计 · Android 端主体开发 |
| 赵彦博 | [@zyb2026-code](https://github.com/zyb2026-code) | 功能测试 · 场景规则 · 协作开发 |

> 合作说明：两位作者均已加入仓库协作，提交记录会显示在右侧 Contributors 栏中。

---

## 功能特性

- **通知自动转待办**：监听通知栏，正则 + 语境规则识别事务，本地朴素贝叶斯二分类"是不是待办"
- **时间智能解析**：第几节课 → 具体钟点；明天/周几/下周X → 具体日期；地点自动归纳
- **待办 & 日程**：分级优先级、提前 N 天逐日提醒、过期清理、撤销完成
- **系统日历同步**：可选，把带时间的日程写入系统日历（删除待办不会误删日历事件）
- **桌面小组件**：今日待办一览
- **磨砂通知卡**：常驻卡片、一键完成、展开折叠
- **AI 兜底（可选）**：DeepSeek / 豆包二选一，Key 用 Android Keystore + AES/GCM 加密存储
- **识图转待办**：手动上传图片，一图多事项自动拆分
- **周报生成**：本地汇总一周完成情况
- **隐私优先**：默认零联网、零第三方库、通知内容不出手机

## 平台支持

| 平台 | 状态 | 说明 |
| --- | --- | --- |
| **Android** | ✅ 完整可用 | 原生 Kotlin 实现，核心的通知监听能力在此端 |
| **Windows** | ✅ 可用 | C# / .NET 10 WPF，读系统通知数据库，详见 [windows/](windows/) |
| **Linux** | 🚧 规划中 | 拟用 D-Bus / FreeDesktop 通知接口实现 |
| iOS | ⛔ 不提供 | 系统沙盒禁止第三方 App 读取其他 App 通知，核心功能无法实现 |

详见 [docs/PLATFORMS.md](docs/PLATFORMS.md)。

## 快速开始

### 使用现成安装包
到 [Releases](../../releases) 下载最新的 `notifytodo-*.apk` 安装即可（Android 8.0+）。

首次使用需授予两项权限：**通知使用权**（设置 → 通知 → 通知使用权）和**通知发布权限**。不授予也能手动添加待办，但自动识别不会工作。

### 从源码构建
```bash
git clone https://github.com/Secularity-9/<repo>.git
cd <repo>
# 用 Android Studio 打开项目根目录，等待 Gradle 同步
# Build → Generate Signed Bundle / APK，或命令行执行 gradle assembleDebug
```

构建环境：JDK 17、Android SDK 34、AGP 8.5.2、Kotlin 2.0.20。项目使用阿里云 Maven 镜像，国内网络可直接同步依赖。

## 技术栈

- Kotlin + Android 原生 API（无第三方库）
- SQLite（原生 SQLiteDatabase，13 张表）
- AlarmManager 精确闹钟、NotificationListenerService、RemoteViews、AppWidgetProvider
- 朴素贝叶斯文本分类（本地增量训练，充电+息屏时自动执行）
- 可选 AI：DeepSeek Chat / 火山方舟豆包，OpenAI 兼容接口

## 隐私与安全

- 默认关闭联网，未配置 API Key 时本应用**不发起任何网络请求**
- 唯一会上传内容的路径：你手动开启 AI 兜底或识图，且填入自己的 Key；首次使用有明确提示
- API Key 使用 Android Keystore 生成密钥 + AES/GCM 加密后存储
- `allowBackup=false`，禁止 adb backup / 云备份把通知数据带出手机
- `usesCleartextTraffic=false` + networkSecurityConfig 强制 HTTPS

## 许可

本项目采用 MIT License，详见 [LICENSE](LICENSE)。

---

*Made with care by two people who got tired of forgetting things.*
