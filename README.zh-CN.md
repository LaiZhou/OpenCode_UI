# OpenCode JetBrains 插件

[English](README.md) | **简体中文**

[![JetBrains Plugin](https://img.shields.io/badge/JetBrains-Plugin-blue)](https://plugins.jetbrains.com)
[![OpenCode](https://img.shields.io/badge/OpenCode-AI%20Agent-green)](https://opencode.ai)

这是一个把 [OpenCode](https://opencode.ai)（开源 AI 编程 Agent）直接集成进 JetBrains IDE 开发流程的插件。

## 功能特性

| 功能 | 说明 | 快捷键 (Mac) | 快捷键 (Win/Linux) |
|------|------|-------------|-------------------|
| **快速启动** | 连接已有 OpenCode 服务器或新建终端会话 | `Cmd + Esc` | `Ctrl + \` |
| **发送到终端** | 把当前文件/选中内容或项目视图中的文件发给 OpenCode | `Opt + Cmd + K` | `Ctrl + Alt + K` |
| **Diff 审查** | 在 IDE 中查看 AI 修改并逐文件接受/拒绝 | — | — |
| **完成通知** | 任务完成时系统通知 + 语音提醒 | — | — |
| **自动恢复** | 启动时恢复上次会话 | — | — |
| **智能链接** | 终端中的文件路径可点击打开 | — | — |
| **鉴权支持** | 可选 OpenCode 服务器密码 | — | — |
| **本地修改提醒** | 本地改动与 AI 输出不一致时提示 | — | — |
| **终端内联图片** | 通过 Kitty 图形协议在 OpenCode 终端中直接渲染图片（截图、图表、粘贴的图片等） | — | — |
| **可点击链接** | 即使 TUI 开启了鼠标捕获，仍可用 `Cmd + 点击`（`Ctrl + 点击`）打开 OSC 8 / 识别出的链接 | `Cmd + Click` | `Ctrl + Click` |
| **IME 输入** | 终端内支持中文 / 日文 / 韩文输入法 | — | — |
| **图片粘贴** | 把剪贴板图片直接粘贴进终端 | `Cmd + V` | `Ctrl + V` |

## 本分支解决了哪些问题

本版本把 **KetraTerm** 终端引擎打包进 OpenCode UI，修复了在 PyCharm / JetBrains IDE 里运行 OpenCode TUI 时的多个长期问题：

![OpenCode 终端内联显示图片](images/terminal-image.png)
*示例：在 OpenCode 终端里直接内联显示图片 —— 由内置 KetraTerm 引擎通过 Kitty 图形协议渲染（PyCharm 内置终端无法显示）。*

1. **终端里终于能显示图片了（最主要）。** PyCharm 内置终端无法渲染终端图形，OpenCode 输出的图片（截图、图表、`@image` 附件、内联图片回复）以前只会显示空白/占位框。合并后的 KetraTerm 引擎通过 **Kitty 图形协议**（`OPENTUI_IMAGE_PROTOCOL=kitty`）原生渲染终端图片，TUI 内的内联图片同样支持。
2. **TUI 捕获鼠标时 `Cmd + 点击` / `Ctrl + 点击` 超链接可用。** OpenCode TUI 默认开启鼠标上报，点击会被 TUI 吞掉，链接永远打不开。现在带导航修饰键的点击会在鼠标上报之前处理，命中可解析链接即用浏览器打开。
3. **终端支持 IME（中文 / 日文 / 韩文）输入**，包括候选词与组合输入预览。
4. **全屏渲染优化**：去掉多余的滚动条、内边距与 gutter；终端背景统一填充 `#101010`，resize 干净不花屏。
5. **支持图片粘贴**：剪贴板里的图片可直接粘贴进终端 / OpenCode 输入框。
6. **丝滑的全屏交互**：终端以**编辑器标签页**方式宿主（与原版 OpenCode UI 在合并 KetraTerm 之前的机制一致）。打开任意工具窗口（项目、通知、数据库、终端……）都会在它原本的停靠位置正常出现，TUI 平滑让出空间；关闭后自动恢复全屏——没有黑屏闪烁、没有挤成一团，KetraTerm 自己的工具窗口也不会出现在侧边条。
7. **可靠的完成通知**：完成语音由单一进程管理并对滞后的旧消息去重，既不丢播也不重播。
8. **单插件集成**：KetraTerm 已内置，无需单独安装 KetraTerm 插件（若已安装 `io.github.ketraterm.terminal` 会被标记为不兼容并自动禁用）。

## 合并的项目与来源

OpenCode UI 1.1.21+ 把 KetraTerm 终端栈的两个补丁分支项目合并进了插件发行包：

- **KetraTerm 核心 / 终端库** — 上游：[ketraterm/KetraTerm](https://github.com/ketraterm/KetraTerm)
  - 我们维护的补丁 fork：[VipCrazyMaster/KetraTerm](https://github.com/VipCrazyMaster/KetraTerm)
  - 包含：IME 支持（`KetraTermImeSupport`）、终端鼠标上报期间导航修饰键点击超链接、全屏渲染去掉 padding/gutter、`#101010` 网格填充、Kitty 图形 / API 更新。
- **KetraTerm IntelliJ 插件** — 上游：[ketraterm/KetraTerm-IntelliJ](https://github.com/ketraterm/KetraTerm-IntelliJ)
  - 我们维护的补丁 fork：[VipCrazyMaster/KetraTerm-IntelliJ](https://github.com/VipCrazyMaster/KetraTerm-IntelliJ)
  - 包含：剪贴板图片粘贴（`KetraTermImagePaste`）、启动时隐藏工具窗口（`KetraTermStartupHider`）、Gradle 依赖清理、Ctrl+C/V 快捷键处理修复。

预构建的 jar 位于 [`libs/ketraterm/`](libs/ketraterm)，构建时会打进插件的 `lib/` 目录；原有许可证（KetraTerm 为 Apache-2.0）保持不变。KetraTerm 设置仍在 **Settings → Tools → KetraTerm**。

### 与 Claude Code 的功能对比

| 功能 | Claude Code | OpenCode |
|------|-------------|----------|
| 快速启动 | ✅ | ✅ |
| Diff 查看 | ✅ | ✅ |
| 文件引用快捷键 | ✅ | ✅ |
| 诊断信息共享 | ✅ | ❌（使用内置 LSP） |

### 侧边栏图标

点击右侧边栏的 **OpenCode** 图标即可立刻聚焦或创建 OpenCode 终端会话。

### 右键菜单

- **编辑器**：右键 → *OpenCode: Add Context*
- **项目视图**：右键文件/文件夹 → *OpenCode: Add File(s)*

## 环境要求

- **JetBrains IDE**：IntelliJ IDEA、WebStorm、PyCharm 等（2025.2+）
- **OpenCode CLI**：`npm install -g opencode` 或见 [opencode.ai/download](https://opencode.ai/download)

## 安装

**插件地址**：https://plugins.jetbrains.com/plugin/29744-opencode-ui

**Settings** → **Plugins** → **Marketplace** → 搜索 “OpenCode” → **Install**

## 使用说明

### 1. 启动 OpenCode 终端

按 `Cmd+Esc`（Mac）或 `Ctrl+\`（Win/Linux）打开连接对话框：

- **连接已有服务器**：输入 `host:port`（如 `127.0.0.1:58052`）和可选密码，可连接 OpenCode Desktop 或任意运行中的 OpenCode 服务器；支持时自动鉴权。
- **新建终端**：使用默认 `127.0.0.1:4096` 创建本地 OpenCode 终端会话，标签页名为 `OpenCode`。

*上次连接设置（地址、模式、密码）会自动记住。*

![Step 1: Launch OpenCode](images/1.png)

### 2. 发送代码上下文给 OpenCode

在编辑器或项目视图按 `Opt+Cmd+K`（Mac）或 `Ctrl+Alt+K`（Win/Linux）：

- 如果 OpenCode 终端还没打开，插件会自动创建并聚焦；
- 编辑器中没有选中内容时分享**当前文件**。

![Step 2: Selection](images/2.png)

插件会发送：

- **编辑器选区**：`@path/to/file.kt#L10-25`
- **编辑器无选区**：`@path/to/file.kt`
- **项目视图多选**：每个文件一行 `@path/to/file.kt`

![Step 3: Result in Terminal](images/3.png)

这样 OpenCode 就能理解你的问题或需求所涉及的上下文。

### 3. 侧边栏按钮

点击右侧边栏的 OpenCode 图标快速聚焦或创建 OpenCode 终端。

![Step 4: Sidebar Button](images/4.png)

### 4. 审查 Diff

OpenCode 修改文件后，插件会打开 IDE 原生 diff 查看器：

- **按时间顺序**：从第一个被修改的文件开始，按修改顺序展示；
- **导航**：**← →** 切换文件，**↑ ↓** 在改动间跳转；
- **自动打开**：OpenCode 完成回复（会话空闲）时自动打开；
- **进度**：多文件时标题显示进度（如 `1 of 5`）；
- **接受（Accept）**：把 AI 修改写入磁盘并 `git add`，自动跳到下一个文件；
- **拒绝（Reject）**：恢复 AI 开始编辑前的内容，自动跳到下一个文件；
- **本地已修改**：文件与 AI 输出不一致时标题显示 `(Local Modified)`。

![Diff Viewer - Accept](images/5.png)
![Diff Viewer - Reject](images/6.png)

### 5. 任务通知

OpenCode 完成任务（Busy → Idle）时插件会发送系统通知（并语音播报），你可以先去处理别的工作，完成时立即收到提醒。

> **提示**：请确保操作系统允许 JetBrains IDE 发送通知（macOS：*系统设置 → 通知 → IntelliJ IDEA*）。

### 6. 智能文件链接

终端输出里的文件路径（如 `@src/main/kotlin/Main.kt#L10-20`）可点击，点击后在编辑器中打开并高亮对应行号。

## 快捷键

所有快捷键都可在 **Settings** → **Keymap** 中搜索 “OpenCode” 自定义。

| 操作 | Mac | Windows/Linux |
|------|-----|---------------|
| 打开/聚焦 OpenCode | `Cmd + Esc` | `Ctrl + \` |
| 添加到 OpenCode 终端 | `Opt + Cmd + K` | `Ctrl + Alt + K` |

## 终端管理

插件每个项目只使用一个终端，宿主为名为 **“OpenCode”** 的**编辑器标签页**（底层使用内置的 KetraTerm 引擎）：

- 每个项目只有一个 OpenCode 终端会话；
- 终端在插件操作之间保持存活；
- 关闭终端标签页后，下次启动会重新创建（有短暂宽限时间）；
- 内部的 `KetraTerm` 工具窗口仅作为会话宿主，其侧边条按钮已隐藏；
- 如需回退到 IDE 内置终端，可设置环境变量 `OPENCODE_UI_DISABLE_KETRATERM=1`。

## 故障排查

### “opencode: command not found”

安装 OpenCode CLI：

```bash
npm install -g opencode-ai
```

或从 [opencode.ai/download](https://opencode.ai/download) 下载。

### 终端无响应

关闭 “OpenCode” 编辑器标签页，再按 `Cmd+Esc` 或 `Ctrl+\` 重新创建会话。

### 图片仍然不显示

确认会话使用的是内置 KetraTerm 引擎（未被回退），即没有设置 `OPENCODE_UI_DISABLE_KETRATERM`。并检查 `Settings → Tools → KetraTerm` 是否强制了冲突的图片协议；OpenCode UI 启动终端时会设置 `OPENTUI_IMAGE_PROTOCOL=kitty`。

### 快捷键（Ctrl+C / Ctrl+V）或 IME 行为异常

终端侧由内置 KetraTerm 引擎处理，可在 `Settings → Tools → KetraTerm` 查看终端选项。如果你还装着独立的 KetraTerm 插件，请卸载/禁用它——OpenCode UI 已自带引擎，并把独立插件标记为不兼容。

### 快捷键不生效

1. 在 **Settings** → **Keymap** 中检查冲突；
2. 搜索你的快捷键，看是否已分配给其它操作；
3. 重新分配或移除冲突的快捷键。

## 支持

- [OpenCode 文档](https://opencode.ai/docs)
- [GitHub Issues](https://github.com/anomalyco/opencode/issues)
- [Discord 社区](https://opencode.ai/discord)

## 许可证

MIT License，详见 [LICENSE](LICENSE)。
