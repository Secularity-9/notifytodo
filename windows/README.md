# NotifyTodo · Windows 版

把 Windows 系统通知自动变成待办和日程的桌面应用。与 Android 版同源设计，默认完全本地、不联网。

## 技术栈

- **C# / .NET 10 + WPF**（Windows 原生桌面）
- **Microsoft.Data.Sqlite** —— 本地存储 + 读取系统通知数据库
- 零第三方 UI 库，零联网（未配置 AI 时）

## 工作原理

Windows 把所有 toast 通知存在系统数据库：
```
%LOCALAPPDATA%\Microsoft\Windows\Notifications\wpndatabase.db
```

本应用读取该数据库的 `Notification` 表，解析 toast XML payload（`<text>` 标签按顺序为标题+内容），关联 `NotificationHandler` 得到来源应用名，然后用与 Android 版相同的本地规则识别事务：

- 关键词：考试/作业/签到/会议/截止…
- 时间解析：明天19点 / 下周三第5-6节 / 12月25日 19:00 / 下午3点半
- 强忽略规则：充电完成、WiFi已连接、查分通知等不算待办

## 功能

- ✅ 监听系统通知，自动转待办（轮询，默认 3 秒）
- ✅ 扫描最近 30 条通知（手动触发）
- ✅ 手动添加待办（支持自然语言时间输入）
- ✅ 完成 / 撤销 / 删除 / 清空
- ✅ 优先级、地点、提醒时间
- ✅ 本地 SQLite 存储（`%LOCALAPPDATA%\NotifyTodo\notify_todo_local.db`）
- 🚧 系统托盘常驻（规划中）
- 🚧 AI 兜底识别（规划中，需填自己的 Key）

## 构建与运行

```bash
cd windows/NotifyTodo
dotnet restore
dotnet build
dotnet run
```

或用 Visual Studio 2022+ 打开 `NotifyTodo.csproj`，F5 运行。

发布单文件 exe：
```bash
dotnet publish -c Release -r win-x64 --self-contained false
```

## 与 Android 版的差异

| 能力 | Android | Windows |
|---|---|---|
| 通知监听 | NotificationListenerService（实时） | 读 wpndatabase.db（轮询） |
| 闹钟提醒 | AlarmManager 精确闹钟 | DispatcherTimer（应用运行时） |
| 桌面组件 | AppWidget | 规划中 |
| 日历同步 | CalendarContract | 规划中 |
| AI 兜底 | DeepSeek/豆包 | 规划中 |

Windows 的通知监听依赖系统数据库格式，Windows 10/11 均支持；数据库结构若在未来 Windows 版本变化，需要适配解析器。
