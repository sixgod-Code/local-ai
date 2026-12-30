#!/usr/bin/env bash
set -euo pipefail

# Local AI Optional Server Suite Installer (Voice Gateway + WebSearch Proxy + Starter MCP)
# Tested on Ubuntu 22.04 / 24.04 & Debian 12 (x86_64 / arm64)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "============================================================"
echo "  Local AI 可选服务端套件安装助手"
echo "  1) 离线语音网关 (SenseVoice-small STT + Kokoro v1.1 TTS)"
echo "  2) 透明联网代理 (-web 后缀自动查本机 SearXNG)"
echo "  3) 只读服务器诊断 MCP 示例服务 (:8095/mcp)"
echo "============================================================"

if [ "${EUID:-$(id -u)}" -ne 0 ]; then
  echo "请使用 sudo 或 root 运行本脚本。" >&2
  exit 1
fi

install_voice() {
  echo "==> 安装 100% 离线语音网关至 /opt/voice-gateway ..."
  mkdir -p /opt/voice-gateway/models
  cp "$SCRIPT_DIR/voice_gateway.py" "$SCRIPT_DIR/requirements.txt" /opt/voice-gateway/
  python3 -m venv /opt/voice-gateway/venv
  /opt/voice-gateway/venv/bin/pip install -q --upgrade pip
  /opt/voice-gateway/venv/bin/pip install -q -r /opt/voice-gateway/requirements.txt

  cd /opt/voice-gateway/models
  if [ ! -d sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17 ]; then
    curl -fL -o sensevoice.tar.bz2 \
      https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2
    tar -xf sensevoice.tar.bz2 && rm -f sensevoice.tar.bz2
    rm -f sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/model.onnx
  fi
  if [ ! -d kokoro-multi-lang-v1_1 ]; then
    curl -fL -o kokoro.tar.bz2 \
      https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-multi-lang-v1_1.tar.bz2
    tar -xf kokoro.tar.bz2 && rm -f kokoro.tar.bz2
  fi
  cp "$SCRIPT_DIR/voice-gateway.service.example" /etc/systemd/system/voice-gateway.service
  systemctl daemon-reload
  systemctl enable --now voice-gateway.service
  echo "✅ voice-gateway.service 已启动 (127.0.0.1:8090)"
}

install_websearch() {
  echo "==> 安装透明联网代理至 /opt/websearch-proxy ..."
  mkdir -p /opt/websearch-proxy
  cp "$SCRIPT_DIR/websearch_proxy.py" /opt/websearch-proxy/
  python3 -m venv /opt/websearch-proxy/venv
  /opt/websearch-proxy/venv/bin/pip install -q --upgrade pip fastapi uvicorn httpx
  cp "$SCRIPT_DIR/websearch-proxy.service.example" /etc/systemd/system/websearch-proxy.service
  systemctl daemon-reload
  systemctl enable --now websearch-proxy.service
  echo "✅ websearch-proxy.service 已启动 (127.0.0.1:8085)"
}

install_mcp() {
  echo "==> 安装只读诊断 MCP 示例至 /opt/localai-mcp ..."
  mkdir -p /opt/localai-mcp
  cp "$SCRIPT_DIR/mcp_server_example.py" /opt/localai-mcp/
  python3 -m venv /opt/localai-mcp/venv
  /opt/localai-mcp/venv/bin/pip install -q --upgrade pip "mcp>=1.10.0" "uvicorn>=0.34.0"
  TOKEN="$(openssl rand -hex 24)"
  echo "MCP_TOKEN=$TOKEN" > /opt/localai-mcp/.env
  chmod 600 /opt/localai-mcp/.env
  cat <<EOF > /etc/systemd/system/localai-mcp.service
[Unit]
Description=Local AI Read-Only Diagnostics MCP Server
After=network-online.target

[Service]
Type=simple
EnvironmentFile=/opt/localai-mcp/.env
ExecStart=/opt/localai-mcp/venv/bin/python /opt/localai-mcp/mcp_server_example.py
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
EOF
  systemctl daemon-reload
  systemctl enable --now localai-mcp.service
  echo "✅ localai-mcp.service 已启动 (127.0.0.1:8095/mcp)"
  echo "🔑 Bearer Token 已写入 /opt/localai-mcp/.env (chmod 600)"
}

case "${1:-all}" in
  voice)     install_voice ;;
  websearch) install_websearch ;;
  mcp)       install_mcp ;;
  all)       install_voice; install_websearch; install_mcp ;;
  *)
    echo "用法: sudo bash $0 [voice|websearch|mcp|all]"
    exit 1
    ;;
esac
