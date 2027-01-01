<p align="center">
  <img src="docs/local_ai_icon.png" width="112" height="112" alt="Local AI Icon" />
</p>

<h1 align="center">Local AI</h1>

<p align="center">
  <b>Antigravity 极简风格 · 手机 + 电脑双端同源同步的零第三方私有 AI 工作台</b><br/>
  📱 原生安卓 (Rust 核心 + Kotlin) · 🖥️ Windows 桌面端 (Electron) · ☁️ Open WebUI 服务端 MCP 与双端历史同步 · 🎙️ 零第三方离线语音
</p>

<p align="center">
  <a href="https://github.com/sixgod-Code/local-ai/releases/latest"><img src="https://img.shields.io/github/v/release/sixgod-Code/local-ai?color=FF334B" alt="Release" /></a>
  <img src="https://img.shields.io/badge/Rust_Core-1.101%2B-DEA584?logo=rust" alt="Rust Core" />
  <img src="https://img.shields.io/badge/Android-8.0%2B-34D399?logo=android" alt="Android" />
  <img src="https://img.shields.io/badge/Windows-x64_Portable-F3F4F6?logo=windows" alt="Windows" />
  <img src="https://img.shields.io/badge/License-MIT-6366F1" alt="MIT License" />
</p>

---

> **Local AI v3.0** 将移动端（Rust 原生核心 + Kotlin）与桌面端（原 `LumenChat` 重构为 `desktop/`）正式合二为一：统一采用仿 Antigravity 的极简深曜石界面与全新红色小怪兽品牌图标，双端均原生支持 **OpenAI `/v1` 直连**、**Open WebUI 后端模式（服务端 MCP + 双端会话云同步）** 与 **多模型并发 PK**。

### 仓库结构
- `app/` + `rust-core/`：原生安卓客户端（约 6.3 MB，Rust JNI 音频 DSP / 流式解析 / 零第三方离线语音 / 系统分享文本直达 / 后台持续推理与云端断线续接）
- `desktop/`：Windows 桌面端客户端（支持 `npm start` 网页模式与 `npm run build:exe` 便携版 `Local AI.exe`，内置 KaTeX / Highlight.js / Open WebUI 云同步与系统托盘后台生成防中断）
- `server/`：可选私有服务端套件（100% 离线 SenseVoice + Kokoro 语音网关、透明 `-web` SearXNG 联网代理、Streamable HTTP MCP 示例）

---

## 核心特性

1. **🦀 Rust 原生核心引擎（`rust-core/` → `arm64-v8a` & `armeabi-v7a`）**
   - **音频 DSP**：PCM16 实时能量计算（RMS）、防破音双曲正切软限幅响度增益（`1.0x–2.5x`）、标准 RIFF WAV 零拷贝封装。
   - **低延迟流式引擎**：跨分片 `<think>...</think>` 与 `reasoning_content` 增量解析、TTS 多语言智能分句与 Markdown/URL/代码块语音清洗。
   - **极速文本处理**：Base URL 智能纠错、代码块一键提取、历史会话多关键词毫秒级检索。
2. **💬 完整桌面级文字、多角色预设与多模型 PK**
   - 支持 **OpenAI `/v1` 直连**（Ollama / LM Studio / llama.cpp / vLLM）与 **Open WebUI 后端模式**双轨接入，一键测速拉取模型、JSON 批量导入导出。
   - 实时流式输出 + 可折叠「深度思考」+ 真实 `tok/s` 测速 + **消息编辑重发 / 重新生成 / 单条删除** + 一键切换**多助手角色预设**（SRE 运维 / 中英互译 / 代码架构 / 文档精炼 / 自定义）+ 导出对话为 Markdown。
   - **后台持续生成不断线**：
     - **手机端**：生成引擎完全独立于界面生命周期，切后台、锁屏或划掉应用卡片后前台服务继续完成推理并自动落盘（完成后弹通知提醒）；Open WebUI 云端节点即便进程被强杀，重新打开 App 也会自动续接并拉回服务端生成的完整回复。
     - **电脑端**：正在生成时关闭窗口会自动隐藏至右下角系统托盘继续跑完并保存，点托盘图标秒还原；空闲时点击关闭则直接干净退出。
   - 右上角一键进入 **PK 模式**，2–3 个模型同屏并发回答同一问题并支持「设为上下文」继续追问。
3. **⚡ 极简纯对话与系统分享直达**
   - 专注纯文本对话、实时语音与服务端全权工具调用，移除冗余图片/文件附件入口，界面更轻更干净。
   - 注册安卓系统文本 **Share Sheet**，在浏览器、微信里点「分享 → Local AI」即可一键把文本丢给大模型分析。
4. **🎙️ 100% 零第三方私密语音通话**
   - 配合仓库内置 `server/voice_gateway.py`（纯本地 `sherpa-onnx` SenseVoice STT + Kokoro TTS），从收音、转写、推理到播报**全程零第三方云服务**。
   - 60fps 发光小机器人表情交互（聆听/思考/说话/眨眼动画），支持自适应 VAD 自动连续对话与按住说话切换，点击小机器人随时打断，通话记录自动沉淀进文字会话。
5. **🔧 双轨 MCP 工具调用 + Open WebUI 云端历史同步**
   - **直连 Streamable HTTP MCP**：在 **⚙ 设置 → MCP 工具服务器** 添加外部 MCP 端点，内置「每次调用前弹窗确认」安全开关。
   - **Open WebUI 后端模式**：填入 Open WebUI 地址与账号，自动换取 JWT 并继承服务端锁在 `127.0.0.1` 的内网 MCP 工具（无需向公网暴露 MCP 端口），同时支持在侧栏一键「☁️ 同步 Open WebUI 云端会话」与电脑浏览器双向衔接。

---

## 一、手机端安装（1 分钟上手）

1. 前往 [Releases 最新版本](https://github.com/sixgod-Code/local-ai/releases/latest) 下载 **`LocalAI-v3.0.3.apk`**（约 6.3 MB，支持 Android 8.0–16）。
2. 安装后打开 **Local AI** → 点右上角 **⚙ 设置 → + 添加节点**：
   - **连家里电脑 Ollama**：先在电脑设置 `OLLAMA_HOST=0.0.0.0:11434` 并放行防火墙 11434 端口、重启 Ollama；App 内填 `http://电脑局域网IP:11434/v1`（API Key 留空）。
   - **连 LM Studio**：开启 `Serve on Local Network`，填 `http://电脑局域网IP:1234/v1`。
   - **连自建云端 / PVE 私有节点**：填 `https://你的域名/v1`（或内网 `http://IP/v1`）及对应的 Bearer API Key。
3. 忘记操作步骤时，随时在欢迎页、左侧抽屉或设置页点击 **「📖 新手指南」** 查看完整图文说明与 JSON 模板。

---

## 二、可选服务端套件（`server/` 目录）

如果你不仅需要文字对话，还想在自己的 Linux 服务器上开启 **零第三方离线语音**、**匿名联网搜索（`-web`）** 或 **MCP 运维工具**：

- `server/voice_gateway.py`：100% 离线 `sherpa-onnx` SenseVoice-small STT + Kokoro v1.1 TTS（空闲 30 分钟自动释放内存）。
- `server/websearch_proxy.py`：透明 OpenAI 联网代理，普通模型字节级离线直通，`-web` 后缀自动查本机无追踪 SearXNG 注入实时网页。
- `server/mcp_server_example.py`：开箱即用的只读服务器诊断 Streamable HTTP MCP 示例服务（带 Bearer 鉴权）。
- `server/Caddyfile.example` & `*.service.example`：systemd 与 Caddy HTTPS 反向代理参考模板。

---

## 三、从源码编译（Rust 核心 + Android APK）

环境要求：**Rust (`stable`)**、**Android NDK r27+**、**JDK 17**、**Android SDK (API 35)**、**Gradle 8.10+**。

```bash
# 1. 添加 Rust 安卓交叉编译目标
rustup target add aarch64-linux-android armv7-linux-androideabi

# 2. 运行 Rust 单元测试并编译 arm64-v8a & armeabi-v7a 原生 .so
export ANDROID_NDK_HOME=/path/to/android-ndk-r27c
bash scripts/build-rust-android.sh

# 3. 运行 Kotlin 单元测试并编译 Release APK
gradle testReleaseUnitTest assembleRelease --no-daemon
# 产物：app/build/outputs/apk/release/app-release.apk
```

---

## 隐私与安全声明

- 零广告 SDK、零第三方埋点与统计，全部聊天记录与节点配置仅保存在手机本地私有目录。
- 仓库不内置任何真实服务器地址、API Key 或私密令牌；每次 CI 构建均自动执行密钥零泄露审计。

## License

[MIT License](LICENSE)
