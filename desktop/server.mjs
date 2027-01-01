import http from 'node:http';
import https from 'node:https';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import crypto from 'node:crypto';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
};

const DEFAULT_CONFIG = {
  providers: [],
  preferences: {
    theme: 'dark',
    sendKey: 'enter',
    fontSize: 15,
    showMetrics: true,
    stream: true,
    expandThinking: false,
  },
  defaultParams: {
    temperature: 0.7,
    top_p: 0.95,
    max_tokens: null,
    contextLimit: 20,
    extraBody: '',
  },
  activeSelection: {
    mode: 'single',
    modelKey: '',
    compareKeys: [],
  },
};

const DEFAULT_ASSISTANTS = [
  {
    id: 'default',
    name: '通用助手',
    icon: '✦',
    description: '简洁、直接、高效的日常对话与问答',
    systemPrompt: '',
    temperature: 0.7,
  },
  {
    id: 'coder',
    name: '代码专家',
    icon: '</>',
    description: '精通系统架构、排错与高质量代码实现',
    systemPrompt:
      '你是一名资深全栈与系统架构师。回答问题时直接切中要害，优先给出完整、可运行、边界条件严谨的代码与清晰解释，不写冗余客套话。',
    temperature: 0.3,
  },
  {
    id: 'reasoner',
    name: '深度分析',
    icon: '◈',
    description: '复杂问题拆解、逻辑推理与多维对比',
    systemPrompt:
      '请对问题进行严谨的结构化分析：先明确核心前提与关键变量，再分点推演利弊与边界情况，最后给出清晰可执行的结论。',
    temperature: 0.5,
  },
  {
    id: 'translator',
    name: '翻译润色',
    icon: '文',
    description: '中英互译与地道表达润色',
    systemPrompt:
      '你是一名专业双语编辑。如果用户输入中文，请翻译为自然地道的英文；如果输入外文，请翻译为流畅准确的中文。除非用户要求，否则直接输出译文，保留原有排版与术语准确性。',
    temperature: 0.3,
  },
  {
    id: 'writer',
    name: '创意写作',
    icon: '✎',
    description: '长文创作、风格模仿与润色改写',
    systemPrompt:
      '你擅长细腻、富有画面感与节奏感的中文写作。严格遵循用户的题材、人设与风格设定，避免模板化的 AI 腔调与说教。',
    temperature: 0.9,
  },
];

// Serialized atomic file writes per file path
const writeQueues = new Map();

async function atomicWriteJson(filePath, data) {
  const prev = writeQueues.get(filePath) || Promise.resolve();
  const next = prev
    .catch(() => {})
    .then(async () => {
      await fs.mkdir(path.dirname(filePath), { recursive: true });
      const tmpPath = `${filePath}.${crypto.randomBytes(6).toString('hex')}.tmp`;
      const payload = JSON.stringify(data, null, 2);
      await fs.writeFile(tmpPath, payload, 'utf8');
      await fs.rename(tmpPath, filePath);
    });
  writeQueues.set(filePath, next);
  return next;
}

async function readJsonOrDefault(filePath, fallback) {
  try {
    const raw = await fs.readFile(filePath, 'utf8');
    return JSON.parse(raw);
  } catch (err) {
    if (err && err.code === 'ENOENT') {
      const cloned = structuredClone(fallback);
      await atomicWriteJson(filePath, cloned);
      return cloned;
    }
    console.error(`[storage] Failed reading ${filePath}:`, err.message);
    return structuredClone(fallback);
  }
}

function sendJson(res, statusCode, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
  });
  res.end(body);
}

async function readRequestBody(req, maxBytes = 32 * 1024 * 1024) {
  const chunks = [];
  let total = 0;
  for await (const chunk of req) {
    total += chunk.length;
    if (total > maxBytes) {
      throw Object.assign(new Error('Request body too large'), { statusCode: 413 });
    }
    chunks.push(chunk);
  }
  const raw = Buffer.concat(chunks).toString('utf8');
  return raw ? JSON.parse(raw) : {};
}

function normalizeEndpoint(baseUrl, protocol, kind) {
  const clean = String(baseUrl || '').trim().replace(/\/+$/, '');
  if (!clean) throw new Error('Base URL 不能为空');

  if (protocol === 'ollama') {
    const root = clean.replace(/\/api(\/(chat|tags|generate))?$/i, '').replace(/\/v1$/i, '');
    if (kind === 'models') return `${root}/api/tags`;
    if (kind === 'chat') return `${root}/api/chat`;
  }

  if (kind === 'models') {
    if (/\/chat\/completions$/i.test(clean)) return clean.replace(/\/chat\/completions$/i, '/models');
    if (/\/models$/i.test(clean)) return clean;
    if (/\/v1$/i.test(clean)) return `${clean}/models`;
    return `${clean}/v1/models`;
  }

  if (/\/chat\/completions$/i.test(clean)) return clean;
  if (/\/v1$/i.test(clean)) return `${clean}/chat/completions`;
  return `${clean}/v1/chat/completions`;
}

function buildUpstreamHeaders(provider) {
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
  };
  if (provider.apiKey && String(provider.apiKey).trim()) {
    headers.Authorization = `Bearer ${String(provider.apiKey).trim()}`;
  }
  if (provider.customHeaders) {
    let extra = provider.customHeaders;
    if (typeof extra === 'string' && extra.trim()) {
      try {
        extra = JSON.parse(extra);
      } catch {
        extra = null;
      }
    }
    if (extra && typeof extra === 'object') {
      for (const [k, v] of Object.entries(extra)) {
        if (k && v !== undefined && v !== null) {
          headers[String(k)] = String(v);
        }
      }
    }
  }
  return headers;
}

function convertMessagesForOllama(messages) {
  return messages.map((m) => {
    if (!Array.isArray(m.content)) {
      return { role: m.role, content: String(m.content ?? '') };
    }
    const textParts = [];
    const images = [];
    for (const part of m.content) {
      if (part.type === 'text') {
        textParts.push(part.text || '');
      } else if (part.type === 'image_url' && part.image_url?.url) {
        const match = String(part.image_url.url).match(/^data:[^;]+;base64,(.+)$/);
        if (match) images.push(match[1]);
      }
    }
    const out = { role: m.role, content: textParts.join('\n') };
    if (images.length) out.images = images;
    return out;
  });
}

function sseWrite(res, event, data) {
  if (res.writableEnded || res.destroyed) return;
  res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
}

function normalizeOpenWebUiOrigin(raw) {
  let s = String(raw || '').trim().replace(/\/+$/, '');
  if (!s) throw new Error('Base URL 不能为空');
  if (!/^https?:\/\//i.test(s)) s = `https://${s}`;
  for (const suffix of ['/ollama/v1', '/api/v1', '/api', '/v1']) {
    if (s.toLowerCase().endsWith(suffix)) {
      s = s.slice(0, -suffix.length).replace(/\/+$/, '');
    }
  }
  return s;
}

function htmlUnescape(str) {
  return String(str || '')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>');
}

function parseOpenWebUiRichContent(raw) {
  let reasoningParts = [];
  let toolCards = [];
  let working = String(raw || '').replace(
    /<details\s+type="tool_calls"([^>]*)>([\s\S]*?)<\/details>/gi,
    (_m, attrs) => {
      const getAttr = (n) => {
        const hit = attrs.match(new RegExp(`${n}="([^"]*)"`));
        return htmlUnescape(hit ? hit[1] : '');
      };
      const name = getAttr('name') || 'server_tool';
      const args = getAttr('arguments') || '{}';
      const res = getAttr('result');
      toolCards.push(`> **MCP 工具 \`${name}\`**\n> 参数：\`${args.slice(0, 300)}\`${res ? `\n> 返回：\`${res.slice(0, 400).replace(/\n/g, ' ')}\`` : ''}`);
      return '';
    }
  );
  working = working.replace(
    /<details\s+type="reasoning"([^>]*)>([\s\S]*?)<\/details>/gi,
    (_m, _attrs, inner) => {
      const cleaned = inner
        .replace(/<summary>[\s\S]*?<\/summary>/gi, '')
        .split(/\r?\n/)
        .map((l) => l.replace(/^>\s?/, ''))
        .join('\n')
        .trim();
      if (cleaned) reasoningParts.push(htmlUnescape(cleaned));
      return '';
    }
  );
  const content = (toolCards.length ? `${toolCards.join('\n\n')}\n\n` : '') + working.trimStart();
  return { content: content.trim(), reasoning: reasoningParts.join('\n\n').trim() };
}

async function openWebUiSignIn(origin, email, password) {
  if (!email || !password) {
    throw new Error('请填写 Open WebUI 账号邮箱与密码（或直接填 JWT Token）');
  }
  const target = new URL(`${origin}/api/v1/auths/signin`);
  const payload = JSON.stringify({ email: String(email).trim(), password: String(password) });
  const mod = target.protocol === 'https:' ? https : http;
  const { status, body } = await new Promise((resolve, reject) => {
    const req = mod.request(
      target,
      {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Content-Length': Buffer.byteLength(payload),
          'User-Agent': 'LocalAI-Desktop/3.0',
        },
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => resolve({ status: res.statusCode || 0, body: Buffer.concat(chunks).toString('utf8') }));
      }
    );
    req.on('error', reject);
    req.write(payload);
    req.end();
  });
  if (status < 200 || status >= 300) {
    throw new Error(`Open WebUI 登录失败 HTTP ${status}: ${body.slice(0, 180)}`);
  }
  const json = JSON.parse(body || '{}');
  if (!json.token) throw new Error('Open WebUI 登录未返回 token');
  return json.token;
}

async function resolveOpenWebUiToken(provider, forceRefresh = false) {
  const origin = normalizeOpenWebUiOrigin(provider.baseUrl);
  if (!forceRefresh && provider.apiKey && String(provider.apiKey).trim()) {
    return { origin, token: String(provider.apiKey).trim(), refreshed: false };
  }
  const token = await openWebUiSignIn(origin, provider.email, provider.password);
  return { origin, token, refreshed: true };
}

async function handleModelsFetch(body) {
  const protocol = body.protocol || 'openai';
  if (protocol === 'openwebui') {
    const start = performance.now();
    try {
      let { origin, token, refreshed } = await resolveOpenWebUiToken(body, !body.apiKey);
      let resp = await fetch(`${origin}/api/models`, {
        headers: { Authorization: `Bearer ${token}` },
      });
      if (resp.status === 401 && body.email && body.password) {
        token = await openWebUiSignIn(origin, body.email, body.password);
        refreshed = true;
        resp = await fetch(`${origin}/api/models`, {
          headers: { Authorization: `Bearer ${token}` },
        });
      }
      const latencyMs = Math.round(performance.now() - start);
      if (!resp.ok) {
        const errText = await resp.text().catch(() => '');
        return { ok: false, status: resp.status, latencyMs, error: `HTTP ${resp.status}: ${errText.slice(0, 200)}` };
      }
      const json = await resp.json();
      const modelToolIds = {};
      const models = (json.data || []).map((m) => {
        const tids = m.info?.meta?.toolIds;
        if (Array.isArray(tids) && tids.length) modelToolIds[m.id] = tids;
        return {
          id: m.id,
          name: m.name || m.id,
          note: Array.isArray(tids) && tids.length ? `服务端MCP (${tids.length})` : 'Open WebUI',
        };
      });
      return {
        ok: true,
        status: resp.status,
        latencyMs,
        modelCount: models.length,
        models,
        modelToolIds,
        refreshedToken: refreshed ? token : null,
      };
    } catch (err) {
      return { ok: false, latencyMs: Math.round(performance.now() - start), error: err.message || '连接失败' };
    }
  }
  const url = normalizeEndpoint(body.baseUrl, protocol, 'models');
  const headers = buildUpstreamHeaders(body);
  delete headers['Content-Type'];

  const start = performance.now();
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 20000);
  try {
    const upstream = await fetch(url, {
      method: 'GET',
      headers,
      signal: controller.signal,
    });
    const latencyMs = Math.round(performance.now() - start);
    if (!upstream.ok) {
      const errText = await upstream.text().catch(() => '');
      return {
        ok: false,
        status: upstream.status,
        latencyMs,
        error: `HTTP ${upstream.status}${errText ? `: ${errText.slice(0, 240)}` : ''}`,
      };
    }
    const json = await upstream.json();
    let models = [];
    if (protocol === 'ollama' && Array.isArray(json.models)) {
      models = json.models.map((m) => ({
        id: m.name || m.model,
        name: m.name || m.model,
        note: m.details?.parameter_size || '',
      }));
    } else if (Array.isArray(json.data)) {
      models = json.data
        .map((m) => ({
          id: m.id,
          name: m.id,
          note: m.owned_by && m.owned_by !== 'library' ? m.owned_by : '',
        }))
        .sort((a, b) => a.id.localeCompare(b.id));
    } else if (Array.isArray(json)) {
      models = json.map((m) => ({
        id: typeof m === 'string' ? m : m.id || m.name,
        name: typeof m === 'string' ? m : m.id || m.name,
        note: '',
      }));
    }
    return {
      ok: true,
      status: upstream.status,
      latencyMs,
      modelCount: models.length,
      models,
    };
  } catch (err) {
    const latencyMs = Math.round(performance.now() - start);
    return {
      ok: false,
      latencyMs,
      error: err.name === 'AbortError' ? '连接超时 (20s)' : err.message || '网络请求失败',
    };
  } finally {
    clearTimeout(timer);
  }
}

export async function startServer(options = {}) {
  const HOST = options.host || process.env.HOST || '127.0.0.1';
  const REQUESTED_PORT =
    options.port !== undefined ? Number(options.port) : Number(process.env.PORT || 3842);

  const PUBLIC_DIR = options.publicDir || path.join(__dirname, 'public');
  const DATA_DIR = options.dataDir || process.env.LUMEN_DATA_DIR || path.join(__dirname, 'data');
  const NODE_MODULES_DIR = options.nodeModulesDir || path.join(__dirname, 'node_modules');

  const CONFIG_PATH = path.join(DATA_DIR, 'config.json');
  const ASSISTANTS_PATH = path.join(DATA_DIR, 'assistants.json');
  const CONVERSATIONS_PATH = path.join(DATA_DIR, 'conversations.json');
  let activeStreamCount = 0;

  const VENDOR_ROOTS = {
    '/vendor/marked/': path.join(NODE_MODULES_DIR, 'marked', 'lib'),
    '/vendor/dompurify/': path.join(NODE_MODULES_DIR, 'dompurify', 'dist'),
    '/vendor/katex/': path.join(NODE_MODULES_DIR, 'katex', 'dist'),
    '/vendor/hljs/': path.join(NODE_MODULES_DIR, '@highlightjs', 'cdn-assets'),
  };

  await fs.mkdir(DATA_DIR, { recursive: true });
  await readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG);
  await readJsonOrDefault(ASSISTANTS_PATH, DEFAULT_ASSISTANTS);
  await readJsonOrDefault(CONVERSATIONS_PATH, []);

  let boundPort = REQUESTED_PORT;

  function isAllowedLocalRequest(req) {
    const host = (req.headers.host || '').toLowerCase();
    const validHost =
      host === `127.0.0.1:${boundPort}` ||
      host === `localhost:${boundPort}` ||
      host === '127.0.0.1' ||
      host === 'localhost';
    if (!validHost) return false;

    const origin = req.headers.origin;
    if (origin) {
      try {
        const u = new URL(origin);
        const isLocalOrigin =
          (u.hostname === '127.0.0.1' || u.hostname === 'localhost') &&
          (u.port === '' || Number(u.port) === boundPort);
        if (!isLocalOrigin) return false;
      } catch {
        return false;
      }
    }
    return true;
  }

  async function handleChatStream(req, res, body) {
    const config = await readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG);
    const provider =
      body.providerOverride || (config.providers || []).find((p) => p.id === body.providerId);

    if (!provider) {
      return sendJson(res, 400, { error: '未找到对应的模型节点，请在节点设置中检查配置。' });
    }

    const protocol = provider.protocol || 'openai';
    const model = body.model;
    const messages = Array.isArray(body.messages) ? body.messages : [];
    const params = body.params || {};
    const shouldStream = params.stream !== false;

    if (protocol === 'openwebui') {
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        Connection: 'keep-alive',
        'X-Accel-Buffering': 'no',
      });
      let clientClosed = false;
      res.on('close', () => {
        if (!res.writableEnded) clientClosed = true;
      });
      const keepaliveTimer = setInterval(() => {
        if (!res.writableEnded && !res.destroyed) res.write(': keepalive\n\n');
      }, 8000);
      const startedAt = performance.now();
      try {
        sseWrite(res, 'status', { stage: 'waiting_first_token' });
        let { origin, token, refreshed } = await resolveOpenWebUiToken(provider, !provider.apiKey);
        const persistTokenIfNeeded = async (tok) => {
          const pIdx = (config.providers || []).findIndex((p) => p.id === provider.id);
          if (pIdx >= 0 && config.providers[pIdx].apiKey !== tok) {
            config.providers[pIdx].apiKey = tok;
            await atomicWriteJson(CONFIG_PATH, config);
          }
        };
        if (refreshed) await persistTokenIfNeeded(token);

        const assistantMsgId = crypto.randomUUID();
        const nowSec = Math.floor(Date.now() / 1000);
        const histMap = {};
        const msgArr = [];
        let parentId = null;
        for (const m of messages) {
          if (m.role === 'system') continue;
          const mid = crypto.randomUUID();
          const txt = Array.isArray(m.content)
            ? m.content.filter((x) => x.type === 'text').map((x) => x.text).join('\n')
            : String(m.content ?? '');
          const nodeObj = {
            id: mid,
            parentId,
            childrenIds: [],
            role: m.role,
            content: txt,
            timestamp: nowSec,
            ...(m.role === 'assistant' ? { model, done: true } : {}),
          };
          if (parentId && histMap[parentId]) histMap[parentId].childrenIds.push(mid);
          histMap[mid] = nodeObj;
          msgArr.push(nodeObj);
          parentId = mid;
        }
        const placeholder = {
          id: assistantMsgId,
          parentId,
          childrenIds: [],
          role: 'assistant',
          content: '',
          model,
          modelName: model,
          done: false,
          timestamp: nowSec,
        };
        if (parentId && histMap[parentId]) histMap[parentId].childrenIds.push(assistantMsgId);
        histMap[assistantMsgId] = placeholder;
        msgArr.push(placeholder);

        const chatSnapshot = {
          chat: {
            title: body.convTitle || 'Local AI 对话',
            models: [model],
            history: { messages: histMap, currentId: assistantMsgId },
            messages: msgArr,
          },
        };
        const existingId = String(body.remoteChatId || '').trim();
        let chatResp = null;
        if (existingId) {
          chatResp = await fetch(`${origin}/api/v1/chats/${existingId}`, {
            method: 'POST',
            headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
            body: JSON.stringify(chatSnapshot),
          });
          if (chatResp.status === 401 && provider.email && provider.password) {
            token = await openWebUiSignIn(origin, provider.email, provider.password);
            await persistTokenIfNeeded(token);
            chatResp = await fetch(`${origin}/api/v1/chats/${existingId}`, {
              method: 'POST',
              headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
              body: JSON.stringify(chatSnapshot),
            });
          }
        }
        // Fallback to /api/v1/chats/new if no existingId or the remote chat was deleted/inaccessible
        if (!chatResp || !chatResp.ok) {
          chatResp = await fetch(`${origin}/api/v1/chats/new`, {
            method: 'POST',
            headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
            body: JSON.stringify(chatSnapshot),
          });
          if (chatResp.status === 401 && provider.email && provider.password) {
            token = await openWebUiSignIn(origin, provider.email, provider.password);
            await persistTokenIfNeeded(token);
            chatResp = await fetch(`${origin}/api/v1/chats/new`, {
              method: 'POST',
              headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
              body: JSON.stringify(chatSnapshot),
            });
          }
        }
        const chatJson = chatResp.ok ? await chatResp.json().catch(() => ({})) : {};
        const remoteChatId = chatJson.id || '';
        const toolIds = (provider.modelToolIds && provider.modelToolIds[model]) || [];

        const compPayload = {
          model,
          messages,
          stream: true,
          chat_id: remoteChatId,
          id: assistantMsgId,
          session_id: `localai-pc-${crypto.randomBytes(6).toString('hex')}`,
          params: {
            ...(params.temperature !== undefined ? { temperature: Number(params.temperature) } : {}),
            ...(params.max_tokens ? { max_tokens: Number(params.max_tokens) } : {}),
          },
          ...(toolIds.length ? { tool_ids: toolIds } : {}),
          features: { web_search: false, code_interpreter: false, image_generation: false },
        };

        const compResp = await fetch(`${origin}/api/chat/completions`, {
          method: 'POST',
          headers: {
            Authorization: `Bearer ${token}`,
            'Content-Type': 'application/json',
            Accept: 'application/json, text/event-stream',
          },
          body: JSON.stringify(compPayload),
        });
        if (!compResp.ok) {
          const errText = await compResp.text().catch(() => '');
          sseWrite(res, 'error', { status: compResp.status, message: `Open WebUI HTTP ${compResp.status}: ${errText.slice(0, 300)}` });
          return;
        }

        let firstTokenAt = null;
        let sentContent = '';
        let sentReasoning = '';
        const ct = compResp.headers.get('content-type') || '';
        const emitParsedDiff = (raw) => {
          const parsed = parseOpenWebUiRichContent(raw);
          const dc = parsed.content.startsWith(sentContent) ? parsed.content.slice(sentContent.length) : parsed.content;
          const dr = parsed.reasoning.startsWith(sentReasoning) ? parsed.reasoning.slice(sentReasoning.length) : parsed.reasoning;
          if (dc || dr) {
            if (firstTokenAt === null) firstTokenAt = performance.now();
            sentContent = parsed.content;
            sentReasoning = parsed.reasoning;
            sseWrite(res, 'delta', { content: dc, reasoning: dr });
          }
        };

        if (ct.includes('application/json')) {
          const compJson = await compResp.json();
          if (compJson.run_ids || (compJson.status && remoteChatId)) {
            for (let attempt = 1; attempt <= 600; attempt++) {
              if (clientClosed) break;
              await new Promise((r) => setTimeout(r, attempt <= 4 ? 700 : 1000));
              if (clientClosed) break;
              let pollResp = await fetch(`${origin}/api/v1/chats/${remoteChatId}`, {
                headers: { Authorization: `Bearer ${token}` },
              });
              if (pollResp.status === 401 && provider.email && provider.password) {
                token = await openWebUiSignIn(origin, provider.email, provider.password);
                await persistTokenIfNeeded(token);
                pollResp = await fetch(`${origin}/api/v1/chats/${remoteChatId}`, {
                  headers: { Authorization: `Bearer ${token}` },
                });
              }
              if (!pollResp.ok) continue;
              const pollJson = await pollResp.json().catch(() => null);
              const msgObj = pollJson?.chat?.history?.messages?.[assistantMsgId];
              if (!msgObj) continue;
              if (msgObj.content) emitParsedDiff(msgObj.content);
              if (msgObj.error) {
                const em = typeof msgObj.error === 'string' ? msgObj.error : msgObj.error.content || 'Open WebUI error';
                sseWrite(res, 'error', { status: 500, message: em });
                return;
              }
              if (msgObj.done === true) break;
            }
          } else {
            const msg = compJson.choices?.[0]?.message || {};
            emitParsedDiff(msg.content || '');
          }
        } else {
          const reader = compResp.body.getReader();
          const decoder = new TextDecoder('utf-8');
          let buf = '';
          let rawAcc = '';
          while (!clientClosed) {
            const { done, value } = await reader.read();
            if (done) break;
            buf += decoder.decode(value, { stream: true });
            const lines = buf.split(/\r?\n/);
            buf = lines.pop() ?? '';
            for (const line of lines) {
              const t = line.trim();
              if (!t.startsWith('data:')) continue;
              const ds = t.slice(5).trim();
              if (!ds || ds === '[DONE]') continue;
              try {
                const o = JSON.parse(ds);
                const d = o.choices?.[0]?.delta || {};
                if (typeof d.content === 'string') {
                  rawAcc += d.content;
                  emitParsedDiff(rawAcc);
                }
                if (typeof d.reasoning_content === 'string') {
                  if (firstTokenAt === null) firstTokenAt = performance.now();
                  sentReasoning += d.reasoning_content;
                  sseWrite(res, 'delta', { content: '', reasoning: d.reasoning_content });
                }
              } catch {}
            }
          }
        }

        const finishedAt = performance.now();
        const totalMs = Math.max(1, Math.round(finishedAt - startedAt));
        const ttftMs = firstTokenAt !== null ? Math.max(1, Math.round(firstTokenAt - startedAt)) : totalMs;
        const genSec = firstTokenAt !== null ? Math.max(0.1, (finishedAt - firstTokenAt) / 1000) : totalMs / 1000;
        const completionTokens = Math.max(1, Math.round((sentContent.length + sentReasoning.length) / 2.2));
        sseWrite(res, 'done', {
          ttftMs,
          totalMs,
          promptTokens: 0,
          completionTokens,
          totalTokens: completionTokens,
          tokPerSec: Number((completionTokens / genSec).toFixed(1)),
          estimated: true,
          remoteChatId,
        });
      } catch (err) {
        if (!clientClosed) sseWrite(res, 'error', { status: 502, message: err.message || 'Open WebUI 请求失败' });
      } finally {
        clearInterval(keepaliveTimer);
        if (!res.writableEnded) res.end();
      }
      return;
    }

    let extraBody = {};
    if (params.extraBody) {
      if (typeof params.extraBody === 'string' && params.extraBody.trim()) {
        try {
          extraBody = JSON.parse(params.extraBody);
        } catch (e) {
          return sendJson(res, 400, { error: `自定义附加参数 JSON 格式错误: ${e.message}` });
        }
      } else if (typeof params.extraBody === 'object') {
        extraBody = params.extraBody;
      }
    }

    let url;
    try {
      url = normalizeEndpoint(provider.baseUrl, protocol, 'chat');
    } catch (e) {
      return sendJson(res, 400, { error: e.message });
    }

    res.writeHead(200, {
      'Content-Type': 'text/event-stream; charset=utf-8',
      'Cache-Control': 'no-cache, no-transform',
      Connection: 'keep-alive',
      'X-Accel-Buffering': 'no',
    });

    const abortController = new AbortController();
    let clientClosed = false;
    res.on('close', () => {
      if (!res.writableEnded) {
        clientClosed = true;
        abortController.abort();
      }
    });

    const keepaliveTimer = setInterval(() => {
      if (!res.writableEnded && !res.destroyed) {
        res.write(': keepalive\n\n');
      }
    }, 8000);

    const startedAt = performance.now();
    let firstTokenAt = null;
    let totalOutputChars = 0;
    let usageInfo = null;
    let nativeTokPerSec = null;

    try {
      sseWrite(res, 'status', { stage: 'waiting_first_token' });
      const headers = buildUpstreamHeaders(provider);

      let payload;
      if (protocol === 'ollama') {
        payload = {
          model,
          messages: convertMessagesForOllama(messages),
          stream: shouldStream,
          options: {
            ...(params.temperature !== undefined && params.temperature !== null
              ? { temperature: Number(params.temperature) }
              : {}),
            ...(params.top_p !== undefined && params.top_p !== null
              ? { top_p: Number(params.top_p) }
              : {}),
            ...(params.max_tokens ? { num_predict: Number(params.max_tokens) } : {}),
          },
          ...extraBody,
        };
      } else {
        payload = {
          model,
          messages,
          stream: shouldStream,
          ...(params.temperature !== undefined && params.temperature !== null
            ? { temperature: Number(params.temperature) }
            : {}),
          ...(params.top_p !== undefined && params.top_p !== null
            ? { top_p: Number(params.top_p) }
            : {}),
          ...(params.max_tokens ? { max_tokens: Number(params.max_tokens) } : {}),
          ...(shouldStream ? { stream_options: { include_usage: true } } : {}),
          ...extraBody,
        };
      }

      let upstream = await fetch(url, {
        method: 'POST',
        headers,
        body: JSON.stringify(payload),
        signal: abortController.signal,
      });

      if (!upstream.ok && upstream.status === 400 && payload.stream_options) {
        const errPreview = await upstream.text().catch(() => '');
        if (/stream_options|unknown|unrecognized/i.test(errPreview)) {
          const retryPayload = { ...payload };
          delete retryPayload.stream_options;
          upstream = await fetch(url, {
            method: 'POST',
            headers,
            body: JSON.stringify(retryPayload),
            signal: abortController.signal,
          });
        } else {
          sseWrite(res, 'error', {
            status: upstream.status,
            message: `HTTP ${upstream.status}: ${errPreview.slice(0, 500)}`,
          });
          return;
        }
      }

      if (!upstream.ok) {
        const errText = await upstream.text().catch(() => '');
        let niceError = `HTTP ${upstream.status}`;
        try {
          const parsed = JSON.parse(errText);
          const msg = parsed.error?.message || parsed.message || parsed.detail || errText;
          niceError = `HTTP ${upstream.status}: ${String(msg).slice(0, 500)}`;
        } catch {
          if (errText) niceError = `HTTP ${upstream.status}: ${errText.slice(0, 500)}`;
        }
        sseWrite(res, 'error', { status: upstream.status, message: niceError });
        return;
      }

      const markFirstToken = () => {
        if (firstTokenAt === null) {
          firstTokenAt = performance.now();
        }
      };

      if (!shouldStream) {
        const json = await upstream.json();
        markFirstToken();
        if (protocol === 'ollama') {
          const content = json.message?.content || '';
          const reasoning = json.message?.thinking || '';
          totalOutputChars += content.length + reasoning.length;
          if (content || reasoning) sseWrite(res, 'delta', { content, reasoning });
          if (json.eval_count) {
            usageInfo = {
              promptTokens: json.prompt_eval_count || 0,
              completionTokens: json.eval_count || 0,
              totalTokens: (json.prompt_eval_count || 0) + (json.eval_count || 0),
            };
            if (json.eval_duration) {
              nativeTokPerSec = json.eval_count / (json.eval_duration / 1e9);
            }
          }
        } else {
          const msg = json.choices?.[0]?.message || {};
          const content = msg.content || '';
          const reasoning = msg.reasoning_content || msg.reasoning || '';
          totalOutputChars += content.length + reasoning.length;
          if (content || reasoning) sseWrite(res, 'delta', { content, reasoning });
          if (json.usage) {
            usageInfo = {
              promptTokens: json.usage.prompt_tokens || 0,
              completionTokens: json.usage.completion_tokens || 0,
              totalTokens: json.usage.total_tokens || 0,
            };
          }
          if (json.timings?.predicted_per_second) {
            nativeTokPerSec = Number(json.timings.predicted_per_second);
          }
        }
      } else {
        const reader = upstream.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let buffer = '';

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });

          const lines = buffer.split(/\r?\n/);
          buffer = lines.pop() ?? '';

          for (const rawLine of lines) {
            const line = rawLine.trim();
            if (!line) continue;

            if (protocol === 'ollama') {
              try {
                const obj = JSON.parse(line);
                const content = obj.message?.content || '';
                const reasoning = obj.message?.thinking || '';
                if (content || reasoning) {
                  markFirstToken();
                  totalOutputChars += content.length + reasoning.length;
                  sseWrite(res, 'delta', { content, reasoning });
                }
                if (obj.done && obj.eval_count) {
                  usageInfo = {
                    promptTokens: obj.prompt_eval_count || 0,
                    completionTokens: obj.eval_count || 0,
                    totalTokens: (obj.prompt_eval_count || 0) + (obj.eval_count || 0),
                  };
                  if (obj.eval_duration) {
                    nativeTokPerSec = obj.eval_count / (obj.eval_duration / 1e9);
                  }
                }
              } catch {
                // ignore partial line
              }
              continue;
            }

            if (!line.startsWith('data:')) continue;
            const dataStr = line.slice(5).trim();
            if (!dataStr || dataStr === '[DONE]') continue;

            try {
              const obj = JSON.parse(dataStr);
              if (obj.error) {
                sseWrite(res, 'error', {
                  status: 500,
                  message: obj.error.message || JSON.stringify(obj.error),
                });
                return;
              }
              const choice = obj.choices?.[0];
              const delta = choice?.delta || {};
              const content = typeof delta.content === 'string' ? delta.content : '';
              const reasoning =
                typeof delta.reasoning_content === 'string'
                  ? delta.reasoning_content
                  : typeof delta.reasoning === 'string'
                    ? delta.reasoning
                    : '';

              if (content || reasoning) {
                markFirstToken();
                totalOutputChars += content.length + reasoning.length;
                sseWrite(res, 'delta', { content, reasoning });
              }

              if (obj.usage) {
                usageInfo = {
                  promptTokens: obj.usage.prompt_tokens || 0,
                  completionTokens: obj.usage.completion_tokens || 0,
                  totalTokens: obj.usage.total_tokens || 0,
                };
              }
              if (obj.timings) {
                if (obj.timings.predicted_per_second) {
                  nativeTokPerSec = Number(obj.timings.predicted_per_second);
                }
                if (!usageInfo && (obj.timings.predicted_n || obj.timings.prompt_n)) {
                  usageInfo = {
                    promptTokens: obj.timings.prompt_n || 0,
                    completionTokens: obj.timings.predicted_n || 0,
                    totalTokens: (obj.timings.prompt_n || 0) + (obj.timings.predicted_n || 0),
                  };
                }
              }
            } catch {
              // ignore malformed chunk
            }
          }
        }
      }

      const finishedAt = performance.now();
      const totalMs = Math.max(1, Math.round(finishedAt - startedAt));
      const ttftMs = firstTokenAt !== null ? Math.max(1, Math.round(firstTokenAt - startedAt)) : totalMs;
      const genSec = firstTokenAt !== null ? Math.max(0.05, (finishedAt - firstTokenAt) / 1000) : totalMs / 1000;

      const completionTokens =
        usageInfo?.completionTokens || Math.max(1, Math.round(totalOutputChars / 2.2));
      const tokPerSec =
        nativeTokPerSec && Number.isFinite(nativeTokPerSec)
          ? Number(nativeTokPerSec.toFixed(1))
          : Number((completionTokens / genSec).toFixed(1));

      sseWrite(res, 'done', {
        ttftMs,
        totalMs,
        promptTokens: usageInfo?.promptTokens || 0,
        completionTokens,
        totalTokens: usageInfo?.totalTokens || completionTokens,
        tokPerSec,
        estimated: !usageInfo,
      });
    } catch (err) {
      if (!clientClosed && err.name !== 'AbortError') {
        sseWrite(res, 'error', {
          status: 502,
          message: err.cause?.message || err.message || '上游节点连接异常',
        });
      }
    } finally {
      clearInterval(keepaliveTimer);
      if (!res.writableEnded) res.end();
    }
  }

  async function serveStaticFile(res, rootDir, relPath) {
    const safeRel = path.normalize(relPath).replace(/^(\.\.(\/|\\|$))+/, '');
    const fullPath = path.join(rootDir, safeRel);
    if (!fullPath.startsWith(rootDir)) {
      res.writeHead(403);
      res.end('Forbidden');
      return;
    }
    try {
      const stat = await fs.stat(fullPath);
      if (!stat.isFile()) {
        res.writeHead(404);
        res.end('Not Found');
        return;
      }
      const ext = path.extname(fullPath).toLowerCase();
      const data = await fs.readFile(fullPath);
      res.writeHead(200, {
        'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
        'Cache-Control': rootDir === PUBLIC_DIR ? 'no-cache' : 'public, max-age=86400',
      });
      res.end(data);
    } catch {
      res.writeHead(404);
      res.end('Not Found');
    }
  }

  const server = http.createServer(async (req, res) => {
    try {
      if (!isAllowedLocalRequest(req)) {
        res.writeHead(403);
        res.end('Forbidden: localhost only');
        return;
      }

      const reqUrl = new URL(req.url || '/', `http://${req.headers.host}`);
      const pathname = decodeURIComponent(reqUrl.pathname);

      if (req.method === 'GET' && pathname === '/api/health') {
        return sendJson(res, 200, {
          ok: true,
          app: 'Local AI',
          version: '3.0.0',
          port: boundPort,
          dataDir: DATA_DIR,
          uptimeSec: Math.round(process.uptime()),
        });
      }

      if (req.method === 'GET' && pathname === '/api/state') {
        const [config, assistants, conversations] = await Promise.all([
          readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG),
          readJsonOrDefault(ASSISTANTS_PATH, DEFAULT_ASSISTANTS),
          readJsonOrDefault(CONVERSATIONS_PATH, []),
        ]);
        return sendJson(res, 200, { config, assistants, conversations });
      }

      if (req.method === 'PUT' && pathname === '/api/config') {
        const body = await readRequestBody(req);
        await atomicWriteJson(CONFIG_PATH, body);
        return sendJson(res, 200, { ok: true });
      }

      if (req.method === 'PUT' && pathname === '/api/assistants') {
        const body = await readRequestBody(req);
        await atomicWriteJson(ASSISTANTS_PATH, body);
        return sendJson(res, 200, { ok: true });
      }

      if (req.method === 'PUT' && pathname === '/api/conversations') {
        const body = await readRequestBody(req);
        await atomicWriteJson(CONVERSATIONS_PATH, body);
        return sendJson(res, 200, { ok: true });
      }

      if (req.method === 'GET' && pathname === '/api/export') {
        const [config, assistants, conversations] = await Promise.all([
          readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG),
          readJsonOrDefault(ASSISTANTS_PATH, DEFAULT_ASSISTANTS),
          readJsonOrDefault(CONVERSATIONS_PATH, []),
        ]);
        const backup = {
          app: 'LumenChat',
          exportedAt: new Date().toISOString(),
          config,
          assistants,
          conversations,
        };
        res.writeHead(200, {
          'Content-Type': 'application/json; charset=utf-8',
          'Content-Disposition': `attachment; filename="lumen-chat-backup-${new Date().toISOString().slice(0, 10)}.json"`,
        });
        res.end(JSON.stringify(backup, null, 2));
        return;
      }

      if (req.method === 'POST' && pathname === '/api/import') {
        const body = await readRequestBody(req);
        if (body.config) await atomicWriteJson(CONFIG_PATH, body.config);
        if (Array.isArray(body.assistants)) await atomicWriteJson(ASSISTANTS_PATH, body.assistants);
        if (Array.isArray(body.conversations)) {
          await atomicWriteJson(CONVERSATIONS_PATH, body.conversations);
        }
        return sendJson(res, 200, { ok: true });
      }

      if (req.method === 'POST' && pathname === '/api/openwebui/delete') {
        const body = await readRequestBody(req);
        const remoteChatId = String(body.remoteChatId || '').trim();
        if (!remoteChatId) return sendJson(res, 200, { ok: true });
        const config = await readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG);
        const p =
          (config.providers || []).find((x) => x.id === body.remoteProviderId && x.protocol === 'openwebui') ||
          (config.providers || []).find((x) => x.enabled !== false && x.protocol === 'openwebui');
        if (!p) return sendJson(res, 200, { ok: false, error: '未找到 Open WebUI 节点' });
        try {
          let { origin, token, refreshed } = await resolveOpenWebUiToken(p, !p.apiKey);
          let delResp = await fetch(`${origin}/api/v1/chats/${remoteChatId}`, {
            method: 'DELETE',
            headers: { Authorization: `Bearer ${token}` },
          });
          if (delResp.status === 401 && p.email && p.password) {
            token = await openWebUiSignIn(origin, p.email, p.password);
            refreshed = true;
            delResp = await fetch(`${origin}/api/v1/chats/${remoteChatId}`, {
              method: 'DELETE',
              headers: { Authorization: `Bearer ${token}` },
            });
          }
          if (refreshed) {
            p.apiKey = token;
            await atomicWriteJson(CONFIG_PATH, config);
          }
          return sendJson(res, 200, {
            ok: delResp.ok || delResp.status === 404,
            error: delResp.ok || delResp.status === 404 ? null : `HTTP ${delResp.status}`,
          });
        } catch (e) {
          return sendJson(res, 200, { ok: false, error: e.message });
        }
      }

      if (req.method === 'POST' && pathname === '/api/openwebui/sync') {
        const config = await readJsonOrDefault(CONFIG_PATH, DEFAULT_CONFIG);
        const owuiProviders = (config.providers || []).filter((p) => p.enabled !== false && p.protocol === 'openwebui');
        const synced = [];
        let lastError = null;
        for (const p of owuiProviders) {
          try {
            let { origin, token, refreshed } = await resolveOpenWebUiToken(p, !p.apiKey);
            let listResp = await fetch(`${origin}/api/v1/chats/?page=1`, {
              headers: { Authorization: `Bearer ${token}` },
            });
            if (listResp.status === 401 && p.email && p.password) {
              token = await openWebUiSignIn(origin, p.email, p.password);
              refreshed = true;
              listResp = await fetch(`${origin}/api/v1/chats/?page=1`, {
                headers: { Authorization: `Bearer ${token}` },
              });
            }
            if (refreshed) {
              p.apiKey = token;
              await atomicWriteJson(CONFIG_PATH, config);
            }
            if (!listResp.ok) continue;
            const list = await listResp.json();
            for (const item of (list || []).slice(0, 15)) {
              const detResp = await fetch(`${origin}/api/v1/chats/${item.id}`, {
                headers: { Authorization: `Bearer ${token}` },
              });
              if (!detResp.ok) continue;
              const det = await detResp.json();
              let rawMsgs = [];
              const histObj = det?.chat?.history;
              if (histObj && histObj.messages && typeof histObj.messages === 'object') {
                const chain = [];
                const seen = new Set();
                let curId = histObj.currentId;
                while (curId && histObj.messages[curId] && !seen.has(curId)) {
                  seen.add(curId);
                  chain.push(histObj.messages[curId]);
                  curId = histObj.messages[curId].parentId;
                }
                if (chain.length) {
                  rawMsgs = chain.reverse();
                } else {
                  rawMsgs = Object.values(histObj.messages).sort((a, b) => (a.timestamp || 0) - (b.timestamp || 0));
                }
              }
              if (!rawMsgs.length && Array.isArray(det?.chat?.messages)) {
                rawMsgs = det.chat.messages;
              }
              const modelId = det?.chat?.models?.[0] || p.models?.[0]?.id || '';
              const messages = [];
              for (const m of rawMsgs) {
                if (m.role === 'user') {
                  messages.push({ id: m.id || crypto.randomUUID(), role: 'user', content: m.content || '', attachments: [] });
                } else if (m.role === 'assistant') {
                  const parsed = parseOpenWebUiRichContent(m.content || '');
                  messages.push({
                    id: m.id || crypto.randomUUID(),
                    role: 'assistant',
                    responses: [
                      {
                        id: crypto.randomUUID(),
                        providerId: p.id,
                        providerName: p.shortTag || p.name,
                        model: m.model || modelId,
                        content: parsed.content,
                        reasoning: parsed.reasoning,
                        status: 'done',
                        error: '',
                      },
                    ],
                  });
                }
              }
              synced.push({
                id: `owui_${item.id}`,
                remoteChatId: item.id,
                remoteProviderId: p.id,
                title: `☁ ${item.title || '云端对话'}`,
                assistantId: 'default',
                updatedAt: (item.updated_at || Math.floor(Date.now() / 1000)) * 1000,
                createdAt: (item.created_at || item.updated_at || Math.floor(Date.now() / 1000)) * 1000,
                messages,
              });
            }
          } catch (e) {
            lastError = e.message;
          }
        }
        return sendJson(res, 200, { ok: true, conversations: synced, error: lastError });
      }

      if (
        req.method === 'POST' &&
        (pathname === '/api/providers/test' || pathname === '/api/providers/models')
      ) {
        const body = await readRequestBody(req);
        const result = await handleModelsFetch(body);
        return sendJson(res, 200, result);
      }

      if (req.method === 'POST' && pathname === '/api/chat/stream') {
        const body = await readRequestBody(req);
        activeStreamCount++;
        try {
          return await handleChatStream(req, res, body);
        } finally {
          activeStreamCount = Math.max(0, activeStreamCount - 1);
        }
      }

      if (req.method === 'GET' && pathname.startsWith('/vendor/')) {
        for (const [prefix, dir] of Object.entries(VENDOR_ROOTS)) {
          if (pathname.startsWith(prefix)) {
            return await serveStaticFile(res, dir, pathname.slice(prefix.length));
          }
        }
      }

      if (req.method === 'GET') {
        const rel = pathname === '/' ? 'index.html' : pathname.slice(1);
        return await serveStaticFile(res, PUBLIC_DIR, rel);
      }

      res.writeHead(404);
      res.end('Not Found');
    } catch (err) {
      console.error('[server] Error:', err);
      if (!res.headersSent) {
        sendJson(res, err.statusCode || 500, { error: err.message || 'Internal Server Error' });
      } else if (!res.writableEnded) {
        res.end();
      }
    }
  });

  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(REQUESTED_PORT, HOST, () => {
      const addr = server.address();
      boundPort = typeof addr === 'object' && addr ? addr.port : REQUESTED_PORT;
      resolve();
    });
  });

  return {
    server,
    host: HOST,
    port: boundPort,
    url: `http://${HOST}:${boundPort}`,
    dataDir: DATA_DIR,
    getActiveStreamCount: () => activeStreamCount,
    close: () =>
      new Promise((resolve) => {
        server.close(() => resolve());
      }),
  };
}

// Auto-start when invoked directly via `node server.mjs`
const isDirectEntry =
  process.argv[1] && path.resolve(process.argv[1]) === path.resolve(__filename);

if (isDirectEntry) {
  const instance = await startServer();
  console.log(`Local AI Desktop 已启动: ${instance.url}`);
}
