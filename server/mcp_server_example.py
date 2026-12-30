#!/usr/bin/env python3
"""
Local AI Starter Streamable HTTP MCP Server (Example).

Exposes safe read-only system inspection tools over standard Streamable HTTP MCP
with Bearer token authentication. Compatible with Local AI Android app & Open WebUI.

Install:
    pip install "mcp>=1.10.0" "uvicorn>=0.34.0"
Run:
    MCP_TOKEN="change-me-strong-token" python3 mcp_server_example.py
"""
import asyncio
import hmac
import json
import os
import platform
import time

import uvicorn
from mcp.server.mcpserver import MCPServer

MCP_TOKEN = os.environ.get("MCP_TOKEN", "").strip()
MCP_HOST = os.environ.get("MCP_HOST", "127.0.0.1")
MCP_PORT = int(os.environ.get("MCP_PORT", "8095"))

mcp = MCPServer(
    name="localai_ops_example",
    title="Local AI Server Inspector (Read-Only Example)",
    description="Safe read-only Linux server diagnostics for Local AI MCP client.",
)


async def _run_readonly(cmd: str, timeout: int = 15) -> str:
    proc = await asyncio.create_subprocess_exec(
        "/bin/bash", "-c", cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout=timeout)
    except asyncio.TimeoutError:
        proc.kill()
        return json.dumps({"error": "timeout"}, ensure_ascii=False)
    return json.dumps(
        {
            "exit_code": proc.returncode,
            "stdout": out.decode("utf-8", errors="replace")[:12000],
            "stderr": err.decode("utf-8", errors="replace")[:2000],
        },
        ensure_ascii=False,
    )


@mcp.tool()
async def server_status() -> str:
    """Return CPU load, memory usage, disk space, uptime, and OS info."""
    cmd = "hostname; uname -sr; uptime; echo '---MEM---'; free -h; echo '---DISK---'; df -h /"
    return await _run_readonly(cmd)


@mcp.tool()
async def list_containers() -> str:
    """List running Docker containers and their health status."""
    return await _run_readonly("docker ps --format 'table {{.Names}}\t{{.Status}}\t{{.Image}}' 2>&1")


@mcp.tool()
async def server_time() -> str:
    """Return current server UTC timestamp and platform details."""
    return json.dumps(
        {
            "unix_ts": int(time.time()),
            "platform": platform.platform(),
            "python": platform.python_version(),
        },
        ensure_ascii=False,
    )


class BearerAuthASGI:
    def __init__(self, app, token: str):
        self.app = app
        self.expected = f"Bearer {token}".encode("utf-8") if token else b""

    async def __call__(self, scope, receive, send):
        if scope["type"] == "http" and self.expected:
            auth = b""
            for k, v in scope.get("headers", []):
                if k.lower() == b"authorization":
                    auth = v
                    break
            if not hmac.compare_digest(auth, self.expected):
                body = b'{"error":"Unauthorized"}'
                await send(
                    {
                        "type": "http.response.start",
                        "status": 401,
                        "headers": [
                            (b"content-type", b"application/json"),
                            (b"content-length", str(len(body)).encode()),
                        ],
                    }
                )
                await send({"type": "http.response.body", "body": body})
                return
        await self.app(scope, receive, send)


base_app = mcp.streamable_http_app(streamable_http_path="/mcp", stateless_http=True, host=MCP_HOST)
app = BearerAuthASGI(base_app, MCP_TOKEN)

if __name__ == "__main__":
    uvicorn.run(app, host=MCP_HOST, port=MCP_PORT, log_level="info")
