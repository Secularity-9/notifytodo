# 多平台规划

本文档说明各平台的可行性、当前状态与技术路线。

## 为什么各端能力不同

这个应用的核心能力是**读取系统通知**。各操作系统对"第三方 App 能否读取其他 App 的通知"的规定完全不同，这决定了各端能做到什么程度：

| 平台 | 能否读取其他 App 通知 | 结论 |
| --- | --- | --- |
| Android | ✅ 提供 `NotificationListenerService`，用户授权后可监听 | 完整功能 |
| Windows | ⚠️ 无统一公开 API，可通过通知历史数据库 / UI Automation 间接读取 | 部分可行 |
| Linux | ⚠️ 桌面环境提供 D-Bus 通知接口（freedesktop.org），可监听 | 部分可行（依赖桌面环境） |
| iOS | ⛔ 沙盒禁止，系统不提供任何合法接口 | 不可实现 |

## Android（✅ 已完成）

- 技术：原生 Kotlin，AGG 8.5.2
- 核心：`NotificationListenerService` + `AlarmManager` + `SQLite`
- 状态：v8.14.23，57 个源文件，完整可编译
- 安装包：`releases/notifytodo-*.apk`

## Windows（🚧 规划中）

拟采用 Flutter 重写 UI 层，通知监听走 Windows 平台通道：

- 方案 A：读取 Windows 10/11 通知历史数据库（`wpndatabase.db`），需解析二进制格式
- 方案 B：Windows App SDK 的 `UserNotificationListener` API（需打包为 MSIX，权限提示更规范）
- 待办/日程存储继续用 SQLite，提醒用 `win10toast` 或系统计划任务
- 预计能力：通知捕获（有限）+ 待办管理 + 提醒；日历同步需适配 Microsoft Graph

## Linux（🚧 规划中）

- 通过 D-Bus 的 `org.freedesktop.Notifications` 接口监听桌面通知（GNOME/KDE 均支持）
- 提醒用 `notify-send` + `at`/`cron`
- 存储用 SQLite
- 状态：仅 GNOME/KDE 等遵循 freedesktop 规范的桌面环境可用；Wayland 下部分能力受限

## iOS（⛔ 不做）

iOS 不向第三方 App 开放"读取其他 App 通知"的能力。可行的替代形态（本项目不采用）：

- 分享扩展：用户在别的 App 里点分享，把通知文本发进来手动解析
- 快捷指令：用户自己配置自动化触发
- 键盘扩展 / 剪贴板监听：体验差且受沙盒限制

这些都不是"通知自动转待办"，违背产品初衷，因此决定不做 iOS 版本。

## 跨端代码复用策略

三端共用纯逻辑层（用 Dart 重写）：

```
shared/            # 跨平台纯逻辑（Dart）
  parser/          # 时间解析、事务识别规则
  classifier/      # 朴素贝叶斯分类
  models/          # 数据模型
android/           # 现有 Kotlin 工程（保留原生通知能力）
flutter/           # Windows / Linux 端（Flutter + platform channel）
```

Android 端短期保留原生实现（通知监听深度依赖系统 API），中长期可逐步把纯逻辑层替换为 Dart 共享代码。
