# OpenCode JetBrains Plugin

[English](README.md) | [简体中文](README.zh-CN.md)

[![JetBrains Plugin](https://img.shields.io/badge/JetBrains-Plugin-blue)](https://plugins.jetbrains.com)
[![OpenCode](https://img.shields.io/badge/OpenCode-AI%20Agent-green)](https://opencode.ai)

A JetBrains IDE plugin that integrates [OpenCode](https://opencode.ai) — the open-source AI coding agent — directly into your development workflow.

## Features

| Feature | Description | Shortcut (Mac) | Shortcut (Win/Linux) |
|---------|-------------|----------------|----------------------|
| **Quick Launch** | Connect to existing OpenCode server or create new terminal | `Cmd + Esc` | `Ctrl + \` |
| **Add to Terminal** | Send current file/selection or selected files to OpenCode | `Opt + Cmd + K` | `Ctrl + Alt + K` |
| **Diff Review** | View diffs and accept/reject changes in IDE | — | — |
| **Notifications** | System alert when task completes | — | — |
| **Auto-Resume** | Restore last session on launch | — | — |
| **Smart Links** | Clickable file paths in terminal | — | — |
| **Auth Support** | Optional password for OpenCode server | — | — |
| **Local Change Alert** | Warn when local edits differ from AI output | — | — |
| **Inline Terminal Images** | Render images (screenshots, diagrams, pasted images) directly in the OpenCode terminal via the Kitty graphics protocol | — | — |
| **Clickable Links** | Open OSC 8 / detected links with `Cmd + Click` (`Ctrl + Click`), even while the TUI captures mouse input | `Cmd + Click` | `Ctrl + Click` |
| **IME Input** | Chinese / Japanese / Korean input methods work inside the terminal | — | — |
| **Image Paste** | Paste clipboard images into the terminal | `Cmd + V` | `Ctrl + V` |

## What This Fork Fixes

This build bundles the **KetraTerm** terminal engine into OpenCode UI and fixes several long-standing problems of running the OpenCode TUI inside PyCharm / JetBrains IDEs:

![Inline image rendered inside the OpenCode terminal](images/terminal-image.png)
*Example: an image displayed inline in the OpenCode terminal — the bundled KetraTerm engine renders it with the Kitty graphics protocol (PyCharm's built-in terminal cannot show this).*

1. **Images can now be displayed in the terminal.** PyCharm's built-in terminal cannot render terminal graphics, so OpenCode's image output (screenshots, diagrams, `@image` attachments, inline image responses) used to show up as blank / placeholder boxes. The bundled KetraTerm engine renders them natively using the **Kitty graphics protocol** (`OPENTUI_IMAGE_PROTOCOL=kitty`), including inline images inside the TUI.
2. **`Cmd + Click` / `Ctrl + Click` hyperlinks work while the TUI captures the mouse.** OpenCode's TUI enables terminal mouse reporting, so clicks were consumed by the TUI and links never opened. A navigation-modifier click on a resolvable link is now handled before mouse reporting and opens the link in the browser.
3. **IME (Chinese / Japanese / Korean) input works** inside the terminal, including composition preview and candidate handling.
4. **Full-bleed terminal rendering.** No extra scrollbar, padding or gutter; the terminal background is filled consistently (`#101010`) and resizes cleanly.
5. **Image paste.** Paste images from the clipboard directly into the terminal / OpenCode prompt.
6. **Smooth fullscreen behavior.** The terminal is hosted in an **editor tab** (the same hosting model the original OpenCode UI used before the KetraTerm merge). Opening any tool window (Project, Notifications, Database, Terminal, …) makes it appear in its normal docked position while the TUI simply yields space; closing it restores fullscreen automatically — no black flash, no squeezed panels, and the KetraTerm tool window itself is hidden from the sidebar.
7. **Reliable completion notifications.** Completion voice is owned by a single process with stale-tail deduplication, so announcements are neither lost nor played twice.
8. **Single plugin.** KetraTerm is bundled — no separate KetraTerm plugin is required (an installed `io.github.ketraterm.terminal` plugin is marked incompatible and disabled automatically).

## Merged Projects & Sources

OpenCode UI 1.1.21+ merges two additional projects (patched forks of the KetraTerm terminal stack) into the plugin distribution:

- **KetraTerm core / terminal libraries** — upstream: [ketraterm/KetraTerm](https://github.com/ketraterm/KetraTerm)
  - Maintained fork with our patches: [VipCrazyMaster/KetraTerm](https://github.com/VipCrazyMaster/KetraTerm)
  - Carries: IME support (`KetraTermImeSupport`), navigation-modifier hyperlink click during terminal mouse reporting, full-bleed padding/gutter removal, `#101010` grid fill, Kitty graphics / API updates.
- **KetraTerm IntelliJ plugin** — upstream: [ketraterm/KetraTerm-IntelliJ](https://github.com/ketraterm/KetraTerm-IntelliJ)
  - Maintained fork with our patches: [VipCrazyMaster/KetraTerm-IntelliJ](https://github.com/VipCrazyMaster/KetraTerm-IntelliJ)
  - Carries: clipboard image paste (`KetraTermImagePaste`), startup tool-window hider (`KetraTermStartupHider`), Gradle dependency cleanup, Ctrl+C/V shortcut handling fixes.

The prebuilt jars live in [`libs/ketraterm/`](libs/ketraterm) and are bundled into the plugin's `lib/` directory; their original licenses (Apache-2.0 for KetraTerm) are preserved. KetraTerm settings remain available under **Settings → Tools → KetraTerm**.

### Feature Comparison with Claude Code

| Feature | Claude Code | OpenCode |
|---------|-------------|----------|
| Quick Launch | ✅ | ✅ |
| Diff Viewing | ✅ | ✅ |
| File Reference Shortcuts | ✅ | ✅ |
| Diagnostic Sharing | ✅ | ❌ (uses built-in LSP) |

### Sidebar Icon

Click the **OpenCode** icon in the right sidebar to instantly focus or create an OpenCode terminal session.

### Context Menus

- **Editor**: Right-click in editor → *OpenCode: Add Context*
- **Project View**: Right-click on files/folders → *OpenCode: Add File(s)*

## Requirements

- **JetBrains IDE**: IntelliJ IDEA, WebStorm, PyCharm, etc. (2025.2+)
- **OpenCode CLI**: Install via `npm install -g opencode` or see [opencode.ai/download](https://opencode.ai/download)

## Installation

**Plugin URL**: https://plugins.jetbrains.com/plugin/29744-opencode-ui

Open **Settings** → **Plugins** → **Marketplace** → Search "OpenCode" → **Install**

## Usage

### 1. Launch OpenCode Terminal

Press `Cmd+Esc` (Mac) or `Ctrl+\` (Win/Linux) to open the connection dialog. You can:

- **Connect to existing server**: Enter `host:port` (e.g., `127.0.0.1:58052`) and optional password to connect to OpenCode Desktop or any running OpenCode server. Authentication is detected automatically if available.
- **Create new terminal**: Use default `127.0.0.1:4096` to create a local OpenCode terminal session. The terminal tab will be named `OpenCode(4096)`.

*Your last connection settings (address, mode, password) are remembered automatically.*

![Step 1: Launch OpenCode](images/1.png)

### 2. Send Code Context to OpenCode

In the editor or Project View, press `Opt+Cmd+K` (Mac) or `Ctrl+Alt+K` (Win/Linux).

- If the OpenCode terminal is not open yet, the plugin creates/focuses it automatically.
- In the editor, it shares the **current file** even if nothing is selected.

![Step 2: Selection](images/2.png)

The plugin will send:

- **Editor selection**: `@path/to/file.kt#L10-25`
- **Editor (no selection)**: `@path/to/file.kt`
- **Project View selection**: `@path/to/file.kt` for each selected file

![Step 3: Result in Terminal](images/3.png)

This allows OpenCode to understand the context of your question or request.

### 3. Sidebar Button

Click the OpenCode icon in the right sidebar to quickly focus or create the OpenCode terminal.

![Step 4: Sidebar Button](images/4.png)

### 4. Review Diffs

When OpenCode edits files, the plugin opens a native IDE diff viewer.

- **Chronological View**: Changes are shown in the order they were made, starting from the first modified file.
- **Navigation**: Use **← →** arrows to switch files and **↑ ↓** arrows to jump between changes.
- **Trigger**: The diff viewer opens automatically when OpenCode finishes a response (session idle).
- **Progress**: The title shows your review progress (e.g., `1 of 5`) for multi-file changes.
- **Accept**: Writes the AI's changes to disk and stages the file (git add). Automatically opens the next file.
- **Reject**: Restores the file to its state before the AI started editing. Automatically opens the next file.
- **Local Modified**: The diff title shows `(Local Modified)` when your file differs from AI output.

![Diff Viewer - Accept](images/5.png)
![Diff Viewer - Reject](images/6.png)

### 5. Task Notifications

The plugin sends a system notification when OpenCode finishes a task (transitions from Busy to Idle). This allows you to switch to other work while the AI is generating code, and be notified immediately when it's done.

> **Tip**: To receive desktop notifications, please ensure your operating system allows notifications for the JetBrains IDE (e.g., on macOS: *System Settings > Notifications > IntelliJ IDEA*).

### 6. Smart File Links

File paths in the terminal output (e.g., `@src/main/kotlin/Main.kt#L10-20`) are clickable. Clicking them opens the file in the editor and highlights the referenced lines.

## Keyboard Shortcuts

All shortcuts are customizable via **Settings** → **Keymap** → search for "OpenCode".

| Action | Mac | Windows/Linux |
|--------|-----|---------------|
| Open/Focus OpenCode | `Cmd + Esc` | `Ctrl + \` |
| Add to OpenCode Terminal | `Opt + Cmd + K` | `Ctrl + Alt + K` |

## Terminal Management

The plugin uses a single terminal per project, hosted in an **editor tab** named **"OpenCode"** (backed by the bundled KetraTerm engine).

- Only one OpenCode terminal session per project
- The terminal persists across plugin actions
- Closing the terminal tab will create a new one on next launch (after a short grace period)
- The internal `KetraTerm` tool window is only a session holder; its sidebar button is hidden while the terminal lives in the editor tab
- If you need to fall back to the IDE's built-in terminal, set the environment variable `OPENCODE_UI_DISABLE_KETRATERM=1`

## Troubleshooting

### "opencode: command not found"

Install the OpenCode CLI:

```bash
npm install -g opencode-ai
```

Or download from [opencode.ai/download](https://opencode.ai/download)

### Terminal not responding

Try closing the "OpenCode" editor tab and pressing `Cmd+Esc` or `Ctrl+\` again to create a fresh session.

### Images still not visible

Make sure the session is using the bundled KetraTerm engine (not the fallback terminal, i.e. `OPENCODE_UI_DISABLE_KETRATERM` must not be set). Also verify `Settings → Tools → KetraTerm` does not force a conflicting image protocol; OpenCode UI launches the terminal with `OPENTUI_IMAGE_PROTOCOL=kitty`.

### Keyboard shortcuts (Ctrl+C / Ctrl+V) or IME behave oddly

The bundled KetraTerm engine handles these terminal-side; open `Settings → Tools → KetraTerm` for terminal options. If you also have a standalone KetraTerm plugin installed, uninstall/disable it — OpenCode UI now ships its own copy and marks the standalone plugin incompatible.

### Shortcuts not working

1. Check for conflicts in **Settings** → **Keymap**
2. Search for your shortcut to see if it's assigned to another action
3. Reassign or remove conflicting shortcuts

## Support

- [OpenCode Documentation](https://opencode.ai/docs)
- [GitHub Issues](https://github.com/anomalyco/opencode/issues)
- [Discord Community](https://opencode.ai/discord)

## License

MIT License. See [LICENSE](LICENSE) for details.
