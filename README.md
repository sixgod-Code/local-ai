<p align="center">
  <img src="docs/local_ai_icon.png" width="128" height="128" alt="Local AI Mascot Icon" />
</p>

<h1 align="center">Local AI</h1>

<p align="center">
  <b>Rust 原生核心 + 原生安卓界面打造的零第三方私密大模型全能终端</b><br/>
  流式文字 · 视觉识图 · 零第三方实时语音通话 · 多模型并发 PK · 原生 MCP 连设备干活
</p>

<p align="center">
  <a href="https://github.com/sixgod-Code/local-ai/releases/latest"><img src="https://img.shields.io/github/v/release/sixgod-Code/local-ai?color=38BDF8" alt="Release" /></a>
  <img src="https://img.shields.io/badge/Rust_Core-1.101%2B-DEA584?logo=rust" alt="Rust Core" />
  <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026--35)-34D399?logo=android" alt="Android" />
  <img src="https://img.shields.io/badge/License-MIT-6366F1" alt="MIT License" />
</p>

---

> **Local AI** 将原先的 `SixGod AI`（轻量文字/PK 客户端）与 `自建AI对话`（离线语音通话客户端）全面合并重构为统一旗舰版：底层以 **Rust 原生库（`liblocalai_core.so`）** 驱动音频 DSP、流式思考解析、低延迟分句与全文检索，上层保持 100% 原生安卓丝滑交互，并新增 **视觉识图** 与 **Streamable HTTP MCP 工具调用**。

---

## 核心特性

1. **🦀 Rust 原生核心引擎（`rust-core/` → `arm64-v8a` & `armeabi-v7a`）**
   - **音频 DSP**：PCM16 实时能量计算（RMS）、防破音双曲正切软限幅响度增益（`1.0x–2.5x`）、标准 RIFF WAV 零拷贝封装。
   - **低延迟流式引擎**：跨分片 `<think>...</think>` 与 `reasoning_content` 增量解析、TTS 多语言智能分句与 Markdown/URL/代码块语音清洗。
   - **极速文本处理**：Base URL 智能纠错、代码块一键提取、历史会话多关键词毫秒级检索。
2. **💬 完整桌面级文字与多模型 PK**
   - 支持同时管理多台 **Ollama / LM Studio / llama.cpp / llama-swap / vLLM / OpenAI 兼容 `/v1`** 节点，一键测速拉取模型、JSON 批量导入导出。
   - 实时流式输出 + 可折叠「深度思考」+ 真实 `tok/s` 测速 + Markdown 表格/代码块渲染 + 一键复制代码 + 导出对话为 Markdown。
   - 右上角一键进入 **PK 模式**，2–3 个模型同屏并发回答同一问题并支持「设为上下文」继续追问。
3. **🖼️ 多模态视觉识图**
   - 点击输入框左侧图片按钮即可从相册选图，自动无损缩放压缩（≤1024px JPEG）并通过标准 OpenAI `image_url` 发送，完美适配 Qwen4 / Gemma4 / LLaVA 等本地视觉模型。
4. **🎙️ 100% 零第三方私密语音通话**
   - 配合仓库内置 `server/voice_gateway.py`（纯本地 `sherpa-onnx` SenseVoice STT + Kokoro TTS），从收音、转写、推理到播报**全程零第三方云服务**。
   - 60fps 发光小机器人表情交互（聆听/思考/说话/眨眼动画），支持自适应 VAD 自动连续对话与按住说话切换，点击小机器人随时打断，通话记录自动沉淀进文字会话。
5. **🔧 原生 MCP 工具调用（让 AI 连设备干活）**
   - 在 **⚙ 设置 → MCP 工具服务器** 添加任意 Streamable HTTP MCP 服务端（支持 Bearer Token 鉴权），聊天栏开启 **「MCP: 开」** 后即可自动多轮调用工具并在气泡内折叠展示执行过程与返回值。
   - 内置「**每次调用前弹窗确认**」安全开关，防止误操作。

---

## 一、手机端安装（1 分钟上手）

1. 前往 [Releases 最新版本](https://github.com/sixgod-Code/local-ai/releases/latest) 下载 **`LocalAI-v2.0.0.apk`**（约 6 MB，支持 Android 8.0–16）。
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
