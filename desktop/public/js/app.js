import { api } from './api.js';
import { splitReasoningAndContent, setSafeMarkdownHTML, escapeHtml } from './markdown.js';

// ======================== State ========================
const state = {
  config: null,
  assistants: [],
  conversations: [],
  activeConvId: null,
  activeAssistantFilter: null,
  searchQuery: '',
  pendingAttachments: [],
  activeStreams: new Map(), // key: `${msgId}:${respId}` -> { abortController, timerId, startedAt }
  editingProviderId: null,
  editingAssistantId: null,
  userScrolledUp: false,
};

// ======================== DOM Helpers ========================
const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

const dom = {
  sidebar: $('#sidebar'),
  btnNewChat: $('#btn-new-chat'),
  btnToggleSidebar: $('#btn-toggle-sidebar'),
  searchInput: $('#search-input'),
  assistantsStrip: $('#assistants-strip'),
  btnManageAssistants: $('#btn-manage-assistants'),
  convList: $('#conversation-list'),
  convCount: $('#conv-count'),
  btnCloudSync: $('#btn-cloud-sync'),
  sidebarNodeBadge: $('#sidebar-node-badge'),
  btnOpenSettings: $('#btn-open-settings'),
  btnThemeToggle: $('#btn-theme-toggle'),
  themeIcon: $('#theme-icon'),

  btnModelPicker: $('#btn-model-picker'),
  activeModelLabel: $('#active-model-label'),
  modelPickerMenu: $('#model-picker-menu'),
  modelFilterInput: $('#model-filter-input'),
  modelPickerPresets: $('#model-picker-presets'),
  modelPickerList: $('#model-picker-list'),
  pickerHint: $('#picker-hint'),
  btnPickerAddNode: $('#btn-picker-add-node'),
  btnCompareMode: $('#btn-compare-mode'),

  btnClearContext: $('#btn-clear-context'),
  btnExportMd: $('#btn-export-md'),
  btnToggleParams: $('#btn-toggle-params'),

  messagesScroll: $('#messages-scroll'),
  messagesContainer: $('#messages-container'),
  btnScrollBottom: $('#btn-scroll-bottom'),

  composerCard: $('#composer-card'),
  attachmentsBar: $('#attachments-bar'),
  chatInput: $('#chat-input'),
  fileInput: $('#file-input'),
  btnAttach: $('#btn-attach'),
  btnComposerClearCtx: $('#btn-composer-clear-ctx'),
  composerMeta: $('#composer-meta'),
  btnSend: $('#btn-send'),
  btnStop: $('#btn-stop'),

  paramsDrawer: $('#params-drawer'),
  btnCloseParams: $('#btn-close-params'),
  paramSystemPrompt: $('#param-system-prompt'),
  paramTemperature: $('#param-temperature'),
  valTemperature: $('#val-temperature'),
  paramTopP: $('#param-top-p'),
  valTopP: $('#val-top-p'),
  paramContextLimit: $('#param-context-limit'),
  valContextLimit: $('#val-context-limit'),
  paramMaxTokens: $('#param-max-tokens'),
  paramStream: $('#param-stream'),
  paramShowMetrics: $('#param-show-metrics'),
  paramExpandThinking: $('#param-expand-thinking'),
  paramExtraBody: $('#param-extra-body'),

  settingsDialog: $('#settings-dialog'),
  btnCloseSettings: $('#btn-close-settings'),
  btnAddProvider: $('#btn-add-provider'),
  providerList: $('#provider-list'),
  providerEditor: $('#provider-editor'),
  btnAddAssistant: $('#btn-add-assistant'),
  assistantManageList: $('#assistant-manage-list'),
  assistantEditor: $('#assistant-editor'),
  prefTheme: $('#pref-theme'),
  prefSendKey: $('#pref-send-key'),
  prefFontSize: $('#pref-font-size'),
  btnExportBackup: $('#btn-export-backup'),
  inputImportBackup: $('#input-import-backup'),
  btnClearAllChats: $('#btn-clear-all-chats'),

  confirmDialog: $('#confirm-dialog'),
  confirmTitle: $('#confirm-title'),
  confirmMessage: $('#confirm-message'),
  confirmInput: $('#confirm-input'),
  confirmCancel: $('#confirm-cancel'),
  confirmOk: $('#confirm-ok'),

  lightboxDialog: $('#lightbox-dialog'),
  lightboxImg: $('#lightbox-img'),
  lightboxClose: $('#lightbox-close'),
  toastContainer: $('#toast-container'),
};

// ======================== Utilities ========================
const uid = (prefix = 'id') => `${prefix}_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 7)}`;

function debounce(fn, ms = 250) {
  let timer;
  return (...args) => {
    clearTimeout(timer);
    timer = setTimeout(() => fn(...args), ms);
  };
}

const persistConfig = debounce(() => api.saveConfig(state.config).catch(console.error), 180);
const persistAssistants = debounce(() => api.saveAssistants(state.assistants).catch(console.error), 180);
const persistConversations = debounce(() => api.saveConversations(state.conversations).catch(console.error), 220);

function toast(message, type = 'info') {
  const el = document.createElement('div');
  el.className = `toast ${type === 'ok' ? 'is-ok' : type === 'err' ? 'is-err' : ''}`;
  el.textContent = message;
  dom.toastContainer.appendChild(el);
  setTimeout(() => {
    el.style.opacity = '0';
    el.style.transition = 'opacity 0.2s';
    setTimeout(() => el.remove(), 220);
  }, 2600);
}

async function copyToClipboard(text) {
  try {
    await navigator.clipboard.writeText(text);
    toast('已复制到剪贴板', 'ok');
  } catch {
    const ta = document.createElement('textarea');
    ta.value = text;
    document.body.appendChild(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
    toast('已复制到剪贴板', 'ok');
  }
}

function showConfirm({ title = '确认', message = '', inputValue = null, okText = '确定', danger = false }) {
  return new Promise((resolve) => {
    dom.confirmTitle.textContent = title;
    dom.confirmMessage.textContent = message;
    dom.confirmOk.textContent = okText;
    dom.confirmOk.className = danger ? 'btn btn-danger' : 'btn btn-primary';

    if (inputValue !== null) {
      dom.confirmInput.hidden = false;
      dom.confirmInput.value = inputValue;
    } else {
      dom.confirmInput.hidden = true;
      dom.confirmInput.value = '';
    }

    const cleanup = (result) => {
      dom.confirmOk.removeEventListener('click', onOk);
      dom.confirmCancel.removeEventListener('click', onCancel);
      dom.confirmDialog.removeEventListener('close', onClose);
      dom.confirmInput.removeEventListener('keydown', onKey);
      resolve(result);
    };

    const onOk = () => {
      const val = inputValue !== null ? dom.confirmInput.value.trim() : true;
      dom.confirmDialog.close('ok');
      cleanup(val);
    };
    const onCancel = () => {
      dom.confirmDialog.close('cancel');
      cleanup(null);
    };
    const onClose = () => cleanup(null);
    const onKey = (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        onOk();
      }
    };

    dom.confirmOk.addEventListener('click', onOk);
    dom.confirmCancel.addEventListener('click', onCancel);
    dom.confirmDialog.addEventListener('close', onClose, { once: true });
    dom.confirmInput.addEventListener('keydown', onKey);

    dom.confirmDialog.showModal();
    if (inputValue !== null) {
      dom.confirmInput.focus();
      dom.confirmInput.select();
    } else {
      dom.confirmCancel.focus();
    }
  });
}

// Progressive fallback for <dialog closedby="any">
function setupDialogLightDismissFallback() {
  if ('closedBy' in HTMLDialogElement.prototype) return;
  const outside = (e, dialog) => {
    const r = dialog.getBoundingClientRect();
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
  };
  for (const dialog of $$('dialog[closedby="any"]')) {
    let pressedOutside = false;
    dialog.addEventListener('pointerdown', (e) => {
      pressedOutside = outside(e, dialog);
    });
    dialog.addEventListener('pointerup', (e) => {
      if (pressedOutside && outside(e, dialog)) dialog.close();
    });
  }
}

// ======================== Theme ========================
const systemDarkMql = window.matchMedia('(prefers-color-scheme: dark)');

function applyTheme() {
  const pref = state.config?.preferences?.theme || 'dark';
  const resolved = pref === 'system' ? (systemDarkMql.matches ? 'dark' : 'light') : pref;
  document.documentElement.dataset.theme = resolved;
  const darkCss = $('#hljs-theme-dark');
  const lightCss = $('#hljs-theme-light');
  if (darkCss && lightCss) {
    darkCss.disabled = resolved !== 'dark';
    lightCss.disabled = resolved === 'dark';
  }
  const fontSize = state.config?.preferences?.fontSize || 15;
  document.documentElement.style.setProperty('--chat-font-size', `${fontSize}px`);

  // Update theme toggle icon
  if (resolved === 'dark') {
    dom.themeIcon.innerHTML = '<circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/>';
  } else {
    dom.themeIcon.innerHTML = '<path d="M21 12.79A9 9 0 1 1 11.21 3a7 7 0 0 0 9.79 9.79z"/>';
  }
}

systemDarkMql.addEventListener('change', () => {
  if (state.config?.preferences?.theme === 'system') applyTheme();
});

// ======================== Model Helpers ========================
function makeModelKey(providerId, modelId) {
  return `${providerId}::${modelId}`;
}

function parseModelKey(key) {
  if (!key || !key.includes('::')) return null;
  const idx = key.indexOf('::');
  const providerId = key.slice(0, idx);
  const modelId = key.slice(idx + 2);
  const provider = (state.config?.providers || []).find((p) => p.id === providerId);
  if (!provider) return null;
  const modelObj = (provider.models || []).find((m) => m.id === modelId);
  return {
    key,
    providerId,
    providerName: provider.name,
    shortTag: provider.shortTag || provider.name.slice(0, 6),
    modelId,
    modelName: modelObj?.name || modelId,
    note: modelObj?.note || '',
  };
}

function getAllEnabledModels() {
  const list = [];
  for (const p of state.config?.providers || []) {
    if (p.enabled === false) continue;
    for (const m of p.models || []) {
      if (m.enabled === false) continue;
      list.push({
        key: makeModelKey(p.id, m.id),
        providerId: p.id,
        providerName: p.name,
        shortTag: p.shortTag || p.name.slice(0, 6),
        modelId: m.id,
        modelName: m.name || m.id,
        note: m.note || '',
      });
    }
  }
  return list;
}

function getSelectedTargets() {
  const sel = state.config.activeSelection || { mode: 'single', modelKey: '', compareKeys: [] };
  const all = getAllEnabledModels();
  if (!all.length) return [];

  if (sel.mode === 'compare') {
    const valid = (sel.compareKeys || []).map(parseModelKey).filter(Boolean).slice(0, 3);
    if (valid.length >= 2) return valid;
    const fallback = all.slice(0, Math.min(3, all.length));
    sel.compareKeys = fallback.map((m) => m.key);
    return fallback;
  }

  const single = parseModelKey(sel.modelKey) || all[0];
  sel.modelKey = single.key;
  return [single];
}

function detectComparePresets() {
  // Automatically detects model families sharing the suffix after "/" (e.g. qwen4-35b, gemma4-26b, muse-30b)
  const groups = new Map();
  for (const m of getAllEnabledModels()) {
    const parts = m.modelId.split('/');
    if (parts.length === 2) {
      const family = parts[1];
      if (!groups.has(family)) groups.set(family, []);
      groups.get(family).push(m);
    }
  }
  const presets = [];
  for (const [family, items] of groups.entries()) {
    if (items.length >= 2) {
      presets.push({
        label: `${family} (${Math.min(3, items.length)}派对比)`,
        keys: items.slice(0, 3).map((x) => x.key),
      });
    }
  }
  return presets;
}

// ======================== Conversation Helpers ========================
function getActiveConv() {
  return state.conversations.find((c) => c.id === state.activeConvId) || null;
}

function createConversation(assistantId = null) {
  const asst =
    state.assistants.find((a) => a.id === (assistantId || state.activeAssistantFilter || 'default')) ||
    state.assistants[0] || { id: 'default', name: '通用助手', systemPrompt: '', temperature: 0.7 };

  const dp = state.config.defaultParams || {};
  const conv = {
    id: uid('conv'),
    title: '新对话',
    assistantId: asst.id,
    pinned: false,
    createdAt: Date.now(),
    updatedAt: Date.now(),
    systemPrompt: asst.systemPrompt || '',
    params: {
      temperature: asst.temperature ?? dp.temperature ?? 0.7,
      top_p: dp.top_p ?? 0.95,
      max_tokens: dp.max_tokens ?? null,
      contextLimit: dp.contextLimit ?? 20,
      extraBody: dp.extraBody ?? '',
    },
    messages: [],
  };

  state.conversations.unshift(conv);
  state.activeConvId = conv.id;
  persistConversations();
  renderAll();
  dom.chatInput.focus();
  return conv;
}

function ensureActiveConv() {
  return getActiveConv() || createConversation();
}

function buildContextMessages(conv, upToMessageIndexExclusive) {
  const slice = conv.messages.slice(0, upToMessageIndexExclusive);
  // Find the last context-clear divider
  let startIdx = 0;
  for (let i = slice.length - 1; i >= 0; i--) {
    if (slice[i].role === 'divider') {
      startIdx = i + 1;
      break;
    }
  }

  let effective = slice.slice(startIdx).filter((m) => m.role === 'user' || m.role === 'assistant');
  const limit = Number(conv.params?.contextLimit ?? 20);
  if (limit > 0 && effective.length > limit) {
    effective = effective.slice(-limit);
  }

  const out = [];
  const sys = (conv.systemPrompt || '').trim();
  if (sys) {
    out.push({ role: 'system', content: sys });
  }

  for (const m of effective) {
    if (m.role === 'user') {
      out.push(formatUserMessageForApi(m));
    } else if (m.role === 'assistant') {
      const idx = Math.min(m.adoptedIndex || 0, (m.responses?.length || 1) - 1);
      const chosen = m.responses?.[idx];
      if (chosen && chosen.content) {
        // Strip <think> blocks from historical assistant turns to keep context clean & token-efficient
        const clean = splitReasoningAndContent(chosen.content, '').content;
        if (clean) out.push({ role: 'assistant', content: clean });
      }
    }
  }
  return out;
}

function formatUserMessageForApi(msg) {
  const atts = msg.attachments || [];
  const textFiles = atts.filter((a) => a.kind === 'text');
  const images = atts.filter((a) => a.kind === 'image');

  let combinedText = msg.content || '';
  if (textFiles.length) {
    const fileBlocks = textFiles
      .map((f) => `\n\n[附件文件: ${f.name}]\n\`\`\`\n${f.text}\n\`\`\``)
      .join('');
    combinedText = `${combinedText}${fileBlocks}`.trim();
  }

  if (!images.length) {
    return { role: 'user', content: combinedText };
  }

  const parts = [];
  if (combinedText) parts.push({ type: 'text', text: combinedText });
  for (const img of images) {
    parts.push({ type: 'image_url', image_url: { url: img.dataUrl } });
  }
  return { role: 'user', content: parts };
}

function autoTitleFromText(text) {
  const clean = String(text || '')
    .replace(/\s+/g, ' ')
    .trim();
  if (!clean) return '新对话';
  return clean.length > 26 ? `${clean.slice(0, 26)}…` : clean;
}

// ======================== Streaming Engine ========================
function updateStreamingButtons() {
  const busy = state.activeStreams.size > 0;
  dom.btnStop.hidden = !busy;
  dom.btnSend.disabled = busy;
}

function stopAllStreams() {
  for (const entry of state.activeStreams.values()) {
    clearInterval(entry.timerId);
    entry.abortController.abort();
  }
  state.activeStreams.clear();
  updateStreamingButtons();
}

function stopSingleStream(msgId, respId) {
  const key = `${msgId}:${respId}`;
  const entry = state.activeStreams.get(key);
  if (entry) {
    clearInterval(entry.timerId);
    entry.abortController.abort();
    state.activeStreams.delete(key);
  }
  updateStreamingButtons();
}

async function runResponseStream(conv, msg, resp) {
  const streamKey = `${msg.id}:${resp.id}`;
  stopSingleStream(msg.id, resp.id);

  const msgIndex = conv.messages.findIndex((m) => m.id === msg.id);
  const apiMessages = buildContextMessages(conv, msgIndex);

  resp.content = '';
  resp.reasoning = '';
  resp.error = '';
  resp.status = 'waiting';
  resp.metrics = null;
  resp.thinkMs = 0;

  const abortController = new AbortController();
  const startedAt = performance.now();
  let thinkStartAt = null;
  let thinkEndAt = null;
  let rafPending = false;

  const syncCardDom = () => {
    rafPending = false;
    updateResponseCardDom(msg, resp, startedAt);
    if (!state.userScrolledUp) {
      dom.messagesScroll.scrollTop = dom.messagesScroll.scrollHeight;
    }
  };

  const scheduleCardDom = () => {
    if (!rafPending) {
      rafPending = true;
      requestAnimationFrame(syncCardDom);
    }
  };

  // Live waiting / thinking elapsed timer
  const timerId = setInterval(() => {
    if (resp.status === 'waiting' || (resp.status === 'streaming' && thinkStartAt && !thinkEndAt)) {
      if (thinkStartAt && !thinkEndAt) {
        resp.thinkMs = Math.round(performance.now() - thinkStartAt);
      }
      scheduleCardDom();
    }
  }, 200);

  state.activeStreams.set(streamKey, { abortController, timerId, startedAt });
  updateStreamingButtons();
  syncCardDom();

  const prefs = state.config.preferences || {};
  const params = {
    temperature: conv.params?.temperature ?? 0.7,
    top_p: conv.params?.top_p ?? 0.95,
    max_tokens: conv.params?.max_tokens || null,
    stream: prefs.stream !== false,
    extraBody: conv.params?.extraBody || '',
  };

  try {
    await api.streamChat({
      providerId: resp.providerId,
      model: resp.model,
      messages: apiMessages,
      params,
      remoteChatId: conv.remoteProviderId === resp.providerId ? conv.remoteChatId || '' : '',
      convTitle: conv.title || 'Local AI 对话',
      signal: abortController.signal,
      onStatus: () => {
        if (resp.status === 'waiting') scheduleCardDom();
      },
      onDelta: ({ content = '', reasoning = '' }) => {
        resp.status = 'streaming';
        if (reasoning) {
          if (!thinkStartAt) thinkStartAt = performance.now();
          resp.reasoning += reasoning;
          resp.thinkMs = Math.round(performance.now() - thinkStartAt);
        }
        if (content) {
          resp.content += content;
          const parsed = splitReasoningAndContent(resp.content, resp.reasoning);
          if (parsed.reasoning && !thinkStartAt) thinkStartAt = performance.now();
          if (parsed.isThinkingOpen) {
            resp.thinkMs = Math.round(performance.now() - thinkStartAt);
          } else if (thinkStartAt && !thinkEndAt && parsed.content) {
            thinkEndAt = performance.now();
            resp.thinkMs = Math.round(thinkEndAt - thinkStartAt);
          }
        }
        scheduleCardDom();
      },
      onDone: (metrics) => {
        resp.status = 'done';
        resp.metrics = metrics;
        if (metrics?.remoteChatId) {
          conv.remoteChatId = metrics.remoteChatId;
          conv.remoteProviderId = resp.providerId;
        }
        if (thinkStartAt && !thinkEndAt) {
          resp.thinkMs = Math.round(thinkEndAt ? thinkEndAt - thinkStartAt : performance.now() - thinkStartAt);
        }
        conv.updatedAt = Date.now();
        persistConversations();
        syncCardDom();
      },
      onError: ({ message }) => {
        resp.status = 'error';
        resp.error = message || '请求失败';
        persistConversations();
        syncCardDom();
      },
    });
  } finally {
    clearInterval(timerId);
    state.activeStreams.delete(streamKey);
    if (resp.status === 'waiting' || resp.status === 'streaming') {
      resp.status = 'aborted';
      persistConversations();
      syncCardDom();
    }
    updateStreamingButtons();
  }
}

async function sendMessage() {
  if (state.activeStreams.size > 0) return;

  const text = dom.chatInput.value.trim();
  const atts = [...state.pendingAttachments];
  if (!text && !atts.length) return;

  const targets = getSelectedTargets();
  if (!targets.length) {
    toast('请先在设置中添加至少一个模型节点', 'err');
    openSettings('providers');
    return;
  }

  const conv = ensureActiveConv();
  if (conv.messages.length === 0 && conv.title === '新对话') {
    conv.title = autoTitleFromText(text || atts[0]?.name || '新对话');
  }

  const userMsg = {
    id: uid('m'),
    role: 'user',
    content: text,
    attachments: atts,
    createdAt: Date.now(),
  };

  const assistantMsg = {
    id: uid('m'),
    role: 'assistant',
    adoptedIndex: 0,
    responses: targets.map((t) => ({
      id: uid('r'),
      providerId: t.providerId,
      providerName: t.shortTag,
      model: t.modelId,
      content: '',
      reasoning: '',
      error: '',
      status: 'waiting',
      metrics: null,
      thinkMs: 0,
    })),
    createdAt: Date.now(),
  };

  conv.messages.push(userMsg, assistantMsg);
  conv.updatedAt = Date.now();

  dom.chatInput.value = '';
  autoResizeTextarea();
  state.pendingAttachments = [];
  renderAttachmentsBar();
  state.userScrolledUp = false;

  persistConversations();
  renderSidebar();
  renderMessages();
  scrollToBottom();

  await Promise.all(assistantMsg.responses.map((resp) => runResponseStream(conv, assistantMsg, resp)));
}

// ======================== Rendering ========================
function renderAll() {
  applyTheme();
  renderSidebar();
  renderTopbar();
  renderMessages();
  renderParamsDrawer();
  renderAttachmentsBar();
}

function renderSidebar() {
  const providers = state.config?.providers || [];
  const enabledNodes = providers.filter((p) => p.enabled !== false).length;
  dom.sidebarNodeBadge.textContent = `${enabledNodes} 节点`;

  // Assistants chips
  dom.assistantsStrip.innerHTML = '';
  for (const a of state.assistants) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `assistant-chip ${state.activeAssistantFilter === a.id ? 'is-active' : ''}`;
    btn.title = a.description || a.name;
    btn.innerHTML = `<span>${escapeHtml(a.icon || '✦')}</span><span>${escapeHtml(a.name)}</span>`;
    btn.addEventListener('click', () => {
      if (state.activeAssistantFilter === a.id) {
        state.activeAssistantFilter = null;
      } else {
        state.activeAssistantFilter = a.id;
        // If current chat is empty, apply this assistant immediately!
        const conv = getActiveConv();
        if (conv && conv.messages.length === 0) {
          conv.assistantId = a.id;
          conv.systemPrompt = a.systemPrompt || '';
          if (a.temperature !== undefined) conv.params.temperature = a.temperature;
          persistConversations();
          renderParamsDrawer();
          renderMessages();
        } else {
          createConversation(a.id);
          return;
        }
      }
      renderSidebar();
    });
    dom.assistantsStrip.appendChild(btn);
  }

  // Filter & group conversations
  const q = state.searchQuery.trim().toLowerCase();
  const filtered = state.conversations
    .filter((c) => {
      if (!q) return true;
      if ((c.title || '').toLowerCase().includes(q)) return true;
      return (c.messages || []).some((m) => {
        if (m.role === 'user') return (m.content || '').toLowerCase().includes(q);
        if (m.role === 'assistant') {
          return (m.responses || []).some((r) => (r.content || '').toLowerCase().includes(q));
        }
        return false;
      });
    })
    .sort((a, b) => {
      if (Boolean(a.pinned) !== Boolean(b.pinned)) return a.pinned ? -1 : 1;
      return (b.updatedAt || 0) - (a.updatedAt || 0);
    });

  dom.convCount.textContent = String(filtered.length);
  dom.convList.innerHTML = '';

  if (!filtered.length) {
    dom.convList.innerHTML = `<div style="padding:18px 12px;color:var(--text-muted);font-size:12.5px;text-align:center;">${
      q ? '未找到匹配会话' : '暂无历史对话'
    }</div>`;
    return;
  }

  const now = new Date();
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const startOfYesterday = startOfToday - 86400000;
  const startOf7Days = startOfToday - 7 * 86400000;

  const groups = new Map([
    ['置顶', []],
    ['今天', []],
    ['昨天', []],
    ['近 7 天', []],
    ['更早', []],
  ]);

  for (const c of filtered) {
    if (c.pinned) groups.get('置顶').push(c);
    else if ((c.updatedAt || 0) >= startOfToday) groups.get('今天').push(c);
    else if ((c.updatedAt || 0) >= startOfYesterday) groups.get('昨天').push(c);
    else if ((c.updatedAt || 0) >= startOf7Days) groups.get('近 7 天').push(c);
    else groups.get('更早').push(c);
  }

  for (const [label, items] of groups.entries()) {
    if (!items.length) continue;
    const h = document.createElement('div');
    h.className = 'conv-group-title';
    h.textContent = label;
    dom.convList.appendChild(h);

    for (const c of items) {
      const item = document.createElement('div');
      item.className = `conv-item ${c.id === state.activeConvId ? 'is-active' : ''}`;
      const asst = state.assistants.find((a) => a.id === c.assistantId);
      const msgCount = (c.messages || []).filter((m) => m.role === 'user').length;
      item.innerHTML = `
        ${c.pinned ? '<span class="conv-pin-dot" title="已置顶">★</span>' : ''}
        <div class="conv-item-main">
          <div class="conv-item-title">${escapeHtml(c.title || '新对话')}</div>
          <div class="conv-item-sub">${escapeHtml(asst?.name || '助手')} · ${msgCount} 轮</div>
        </div>
        <div class="conv-item-actions">
          <button type="button" class="icon-btn-xs" data-act="pin" title="${c.pinned ? '取消置顶' : '置顶'}">★</button>
          <button type="button" class="icon-btn-xs" data-act="rename" title="重命名">✎</button>
          <button type="button" class="icon-btn-xs" data-act="delete" title="删除">×</button>
        </div>
      `;

      item.addEventListener('click', (e) => {
        const actBtn = e.target.closest('[data-act]');
        if (actBtn) {
          e.stopPropagation();
          const act = actBtn.dataset.act;
          if (act === 'pin') {
            c.pinned = !c.pinned;
            persistConversations();
            renderSidebar();
          } else if (act === 'rename') {
            showConfirm({
              title: '重命名对话',
              message: '输入新的对话标题：',
              inputValue: c.title || '',
              okText: '保存',
            }).then((val) => {
              if (val) {
                c.title = val;
                persistConversations();
                renderSidebar();
              }
            });
          } else if (act === 'delete') {
            const cloudTip = c.remoteChatId ? '（该会话已同步至 Open WebUI 云端，将一并从服务器删除，下次同步不会再出现）' : '该操作不可撤销。';
            showConfirm({
              title: '删除对话',
              message: `确定删除「${c.title || '新对话'}」吗？${cloudTip}`,
              okText: '删除',
              danger: true,
            }).then((ok) => {
              if (!ok) return;
              const delRemoteId = c.remoteChatId;
              const delRemotePid = c.remoteProviderId;
              state.conversations = state.conversations.filter((x) => x.id !== c.id);
              if (state.activeConvId === c.id) {
                state.activeConvId = state.conversations[0]?.id || null;
              }
              persistConversations();
              renderAll();
              if (delRemoteId) {
                api.deleteOpenWebUiChat(delRemoteId, delRemotePid).then((r) => {
                  if (r?.ok) toast('已同步从 Open WebUI 云端删除', 'ok');
                  else if (r?.error) toast(`本地已删，云端删除失败: ${r.error}`, 'err');
                }).catch((e) => toast(`本地已删，云端删除失败: ${e.message}`, 'err'));
              }
            });
          }
          return;
        }
        state.activeConvId = c.id;
        state.userScrolledUp = false;
        renderSidebar();
        renderMessages();
        renderParamsDrawer();
      });

      dom.convList.appendChild(item);
    }
  }
}

function renderTopbar() {
  const sel = state.config.activeSelection || { mode: 'single', modelKey: '', compareKeys: [] };
  const isCompare = sel.mode === 'compare';
  dom.btnCompareMode.classList.toggle('is-active', isCompare);

  const targets = getSelectedTargets();
  if (!targets.length) {
    dom.activeModelLabel.textContent = '未配置模型 — 点击添加';
    dom.composerMeta.textContent = '';
  } else if (isCompare) {
    dom.activeModelLabel.textContent = `并排对比 (${targets.length}): ${targets.map((t) => t.modelId).join(' / ')}`;
    dom.composerMeta.textContent = `同时发送至 ${targets.length} 个模型`;
  } else {
    const t = targets[0];
    dom.activeModelLabel.textContent = `${t.shortTag} · ${t.modelId}`;
    dom.composerMeta.textContent = t.note ? `${t.note}` : t.providerName;
  }

  dom.messagesContainer.classList.toggle('is-wide', isCompare || hasCompareMessagesInActiveConv());
  renderModelPickerList();
}

function hasCompareMessagesInActiveConv() {
  const conv = getActiveConv();
  if (!conv) return false;
  return (conv.messages || []).some((m) => m.role === 'assistant' && (m.responses?.length || 0) > 1);
}

function renderModelPickerList() {
  const sel = state.config.activeSelection || { mode: 'single', modelKey: '', compareKeys: [] };
  const isCompare = sel.mode === 'compare';
  const filter = (dom.modelFilterInput.value || '').trim().toLowerCase();

  dom.pickerHint.textContent = isCompare
    ? `多选对比模式：勾选 2~3 个模型（已选 ${(sel.compareKeys || []).length}/3）`
    : '单模型模式：点击切换当前模型';

  // Auto compare presets
  const presets = detectComparePresets();
  if (presets.length) {
    dom.modelPickerPresets.hidden = false;
    dom.modelPickerPresets.innerHTML = '';
    for (const preset of presets) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'mini-chip';
      btn.textContent = `⚡ ${preset.label}`;
      btn.addEventListener('click', () => {
        state.config.activeSelection.mode = 'compare';
        state.config.activeSelection.compareKeys = preset.keys;
        persistConfig();
        renderTopbar();
        closeModelPicker();
        toast(`已切换至 ${preset.label}`, 'ok');
      });
      dom.modelPickerPresets.appendChild(btn);
    }
  } else {
    dom.modelPickerPresets.hidden = true;
  }

  dom.modelPickerList.innerHTML = '';
  const providers = (state.config?.providers || []).filter((p) => p.enabled !== false);
  let shownCount = 0;

  for (const p of providers) {
    const models = (p.models || []).filter((m) => {
      if (m.enabled === false) return false;
      if (!filter) return true;
      return (
        m.id.toLowerCase().includes(filter) ||
        (m.name || '').toLowerCase().includes(filter) ||
        (m.note || '').toLowerCase().includes(filter) ||
        p.name.toLowerCase().includes(filter)
      );
    });
    if (!models.length) continue;

    const groupLabel = document.createElement('div');
    groupLabel.className = 'picker-group-label';
    groupLabel.innerHTML = `<span>${escapeHtml(p.name)}</span><span>${models.length} 模型</span>`;
    dom.modelPickerList.appendChild(groupLabel);

    for (const m of models) {
      shownCount++;
      const key = makeModelKey(p.id, m.id);
      const isSelected = isCompare
        ? (sel.compareKeys || []).includes(key)
        : sel.modelKey === key;

      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `picker-model-item ${isSelected ? 'is-selected' : ''}`;
      btn.innerHTML = `
        <div style="display:flex;align-items:center;gap:8px;min-width:0;">
          ${isCompare ? `<span class="picker-check">${isSelected ? '✓' : ''}</span>` : ''}
          <div style="min-width:0;">
            <div style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escapeHtml(m.id)}</div>
            ${m.note ? `<div class="picker-model-meta">${escapeHtml(m.note)}</div>` : ''}
          </div>
        </div>
        ${!isCompare && isSelected ? '<span style="color:var(--accent);font-weight:700;">✓</span>' : ''}
      `;

      btn.addEventListener('click', () => {
        if (isCompare) {
          const list = new Set(sel.compareKeys || []);
          if (list.has(key)) {
            if (list.size <= 1) {
              toast('对比模式至少保留 1 个模型', 'info');
              return;
            }
            list.delete(key);
          } else {
            if (list.size >= 3) {
              toast('最多同时并排对比 3 个模型', 'info');
              return;
            }
            list.add(key);
          }
          sel.compareKeys = Array.from(list);
          persistConfig();
          renderTopbar();
        } else {
          sel.modelKey = key;
          persistConfig();
          renderTopbar();
          closeModelPicker();
        }
      });

      dom.modelPickerList.appendChild(btn);
    }
  }

  if (!shownCount) {
    dom.modelPickerList.innerHTML =
      '<div style="padding:20px;text-align:center;color:var(--text-muted);font-size:13px;">没有匹配的模型</div>';
  }
}

function toggleModelPicker() {
  const open = dom.modelPickerMenu.hidden;
  dom.modelPickerMenu.hidden = !open;
  dom.btnModelPicker.setAttribute('aria-expanded', String(open));
  if (open) {
    dom.modelFilterInput.value = '';
    renderModelPickerList();
    dom.modelFilterInput.focus();
  }
}

function closeModelPicker() {
  dom.modelPickerMenu.hidden = true;
  dom.btnModelPicker.setAttribute('aria-expanded', 'false');
}

// ======================== Messages Rendering ========================
function renderMessages() {
  const conv = getActiveConv();
  dom.messagesContainer.classList.toggle(
    'is-wide',
    state.config?.activeSelection?.mode === 'compare' || hasCompareMessagesInActiveConv()
  );

  if (!conv || !conv.messages.length) {
    renderWelcomeView(conv);
    return;
  }

  dom.messagesContainer.innerHTML = '';
  for (let i = 0; i < conv.messages.length; i++) {
    const msg = conv.messages[i];
    if (msg.role === 'divider') {
      dom.messagesContainer.appendChild(createDividerEl(conv, msg));
    } else if (msg.role === 'user') {
      dom.messagesContainer.appendChild(createUserMessageEl(conv, msg));
    } else if (msg.role === 'assistant') {
      dom.messagesContainer.appendChild(createAssistantMessageEl(conv, msg));
    }
  }
}

function renderWelcomeView(conv) {
  const targets = getSelectedTargets();
  const presets = detectComparePresets();
  const asst = state.assistants.find((a) => a.id === (conv?.assistantId || 'default')) || state.assistants[0];

  const div = document.createElement('div');
  div.className = 'welcome-view';
  div.innerHTML = `
    <img src="/favicon.png" alt="Local AI" width="60" height="60" style="border-radius:16px;margin-bottom:14px;border:1px solid var(--border-subtle);">
    <h2 style="letter-spacing:-0.02em;font-weight:600;">Local AI</h2>
    <div class="welcome-badge" style="margin-top:6px;">
      <span class="status-dot"></span>
      <span>${
        targets.length
          ? `${targets.map((t) => `${t.shortTag} · ${t.modelId}`).join(' + ')}`
          : '点击左下角「节点与设置」添加私有节点'
      }</span>
    </div>
    <p class="welcome-sub" style="max-width:460px;">
      桌面与手机端同源同步的极简私有 AI 工作台。支持本地核显、云端 Open WebUI 服务端 MCP 工具与跨端会话同步。
    </p>
    <div class="welcome-grid">
      <button type="button" class="welcome-card" data-welcome-act="sync">
        <div class="welcome-card-title">☁ 同步手机 / 云端会话</div>
        <div class="welcome-card-desc">一键拉取 Open WebUI 云端记录，与 OPPO 手机 Local AI 双向接力</div>
      </button>
      <button type="button" class="welcome-card" data-welcome-act="compare">
        <div class="welcome-card-title">⚡ 多模型并排 PK</div>
        <div class="welcome-card-desc">${
          presets.length
            ? `一键开启 ${escapeHtml(presets[0].label)} 同屏对比回复与 tok/s`
            : '同时选 2~3 个模型，单次提问并行流式对比'
        }</div>
      </button>
      <button type="button" class="welcome-card" data-welcome-act="settings">
        <div class="welcome-card-title">⚙ 节点管理 (${(state.config?.providers || []).length})</div>
        <div class="welcome-card-desc">支持 Open WebUI (服务端MCP)、OpenAI /v1 与 Ollama 协议</div>
      </button>
    </div>
  `;

  div.addEventListener('click', (e) => {
    const card = e.target.closest('[data-welcome-act]');
    if (!card) return;
    const act = card.dataset.welcomeAct;
    if (act === 'sync') {
      syncCloudConversations();
    } else if (act === 'compare') {
      if (presets.length) {
        state.config.activeSelection.mode = 'compare';
        state.config.activeSelection.compareKeys = presets[0].keys;
        persistConfig();
        renderTopbar();
        toast(`已开启 ${presets[0].label}`, 'ok');
      } else {
        toggleCompareMode();
      }
      dom.chatInput.focus();
    } else if (act === 'params') {
      toggleParamsDrawer(true);
    } else if (act === 'settings') {
      openSettings('providers');
    }
  });

  dom.messagesContainer.innerHTML = '';
  dom.messagesContainer.appendChild(div);
}

function createDividerEl(conv, msg) {
  const el = document.createElement('div');
  el.className = 'context-divider';
  el.innerHTML = `<span>以上上下文已清除</span><button type="button" title="移除分割线以恢复历史上下文">撤销</button>`;
  el.querySelector('button').addEventListener('click', () => {
    conv.messages = conv.messages.filter((m) => m.id !== msg.id);
    persistConversations();
    renderMessages();
  });
  return el;
}

function createUserMessageEl(conv, msg) {
  const row = document.createElement('div');
  row.className = 'msg-row is-user';
  row.dataset.msgId = msg.id;

  const bubble = document.createElement('div');
  bubble.className = 'user-bubble';

  if (msg.attachments?.length) {
    const attBox = document.createElement('div');
    attBox.className = 'msg-attachments';
    for (const att of msg.attachments) {
      if (att.kind === 'image') {
        const img = document.createElement('img');
        img.className = 'msg-img-thumb';
        img.src = att.dataUrl;
        img.alt = att.name;
        img.addEventListener('click', () => {
          dom.lightboxImg.src = att.dataUrl;
          dom.lightboxDialog.showModal();
        });
        attBox.appendChild(img);
      } else {
        const chip = document.createElement('span');
        chip.className = 'file-chip';
        chip.textContent = `📄 ${att.name}`;
        attBox.appendChild(chip);
      }
    }
    bubble.appendChild(attBox);
  }

  const textNode = document.createElement('div');
  textNode.textContent = msg.content || '';
  bubble.appendChild(textNode);

  const actions = document.createElement('div');
  actions.className = 'msg-actions';
  actions.innerHTML = `
    <button type="button" class="msg-act-btn" data-uact="copy">复制</button>
    <button type="button" class="msg-act-btn" data-uact="edit">编辑重发</button>
    <button type="button" class="msg-act-btn" data-uact="delete">删除</button>
  `;

  actions.addEventListener('click', (e) => {
    const btn = e.target.closest('[data-uact]');
    if (!btn) return;
    const act = btn.dataset.uact;
    if (act === 'copy') {
      copyToClipboard(msg.content || '');
    } else if (act === 'edit') {
      startInlineEditUserMessage(conv, msg, row);
    } else if (act === 'delete') {
      conv.messages = conv.messages.filter((m) => m.id !== msg.id);
      persistConversations();
      renderMessages();
      renderSidebar();
    }
  });

  row.append(bubble, actions);
  return row;
}

function startInlineEditUserMessage(conv, msg, row) {
  row.innerHTML = '';
  const box = document.createElement('div');
  box.className = 'inline-edit-box';
  box.style.maxWidth = '720px';
  box.innerHTML = `
    <textarea></textarea>
    <div class="inline-edit-actions">
      <button type="button" class="btn btn-secondary btn-sm" data-edit="cancel">取消</button>
      <button type="button" class="btn btn-primary btn-sm" data-edit="resend">保存并重新生成</button>
    </div>
  `;
  const ta = box.querySelector('textarea');
  ta.value = msg.content || '';
  row.appendChild(box);
  ta.focus();

  box.addEventListener('click', async (e) => {
    const btn = e.target.closest('[data-edit]');
    if (!btn) return;
    if (btn.dataset.edit === 'cancel') {
      renderMessages();
      return;
    }
    const newContent = ta.value.trim();
    if (!newContent && !(msg.attachments?.length)) return;
    stopAllStreams();
    msg.content = newContent;
    const idx = conv.messages.findIndex((m) => m.id === msg.id);
    // Drop messages after this user turn and regenerate
    conv.messages = conv.messages.slice(0, idx + 1);
    const targets = getSelectedTargets();
    const assistantMsg = {
      id: uid('m'),
      role: 'assistant',
      adoptedIndex: 0,
      responses: targets.map((t) => ({
        id: uid('r'),
        providerId: t.providerId,
        providerName: t.shortTag,
        model: t.modelId,
        content: '',
        reasoning: '',
        error: '',
        status: 'waiting',
        metrics: null,
        thinkMs: 0,
      })),
      createdAt: Date.now(),
    };
    conv.messages.push(assistantMsg);
    conv.updatedAt = Date.now();
    persistConversations();
    renderMessages();
    scrollToBottom();
    await Promise.all(assistantMsg.responses.map((resp) => runResponseStream(conv, assistantMsg, resp)));
  });
}

function createAssistantMessageEl(conv, msg) {
  const row = document.createElement('div');
  row.className = 'msg-row is-assistant';
  row.dataset.msgId = msg.id;

  const isMulti = (msg.responses?.length || 0) > 1;
  const wrap = document.createElement('div');
  wrap.className = isMulti ? 'compare-grid' : 'assistant-single';

  for (let idx = 0; idx < (msg.responses || []).length; idx++) {
    const resp = msg.responses[idx];
    const card = document.createElement('article');
    card.className = `response-card ${isMulti ? '' : 'is-single'} ${
      isMulti && (msg.adoptedIndex || 0) === idx ? 'is-adopted' : ''
    }`;
    card.dataset.respId = resp.id;
    card.innerHTML = buildResponseCardShell(msg, resp, idx, isMulti);
    wireResponseCardEvents(conv, msg, resp, idx, card);
    wrap.appendChild(card);
    updateResponseCardDom(msg, resp);
  }

  row.appendChild(wrap);
  return row;
}

function buildResponseCardShell(msg, resp, idx, isMulti) {
  const initials = (resp.model || 'AI').replace(/^[^/]+\//, '').slice(0, 2).toUpperCase();
  const isAdopted = isMulti && (msg.adoptedIndex || 0) === idx;
  return `
    <div class="response-header">
      <div class="response-model-info">
        <span class="model-avatar">${escapeHtml(initials)}</span>
        <span class="response-model-name" title="${escapeHtml(resp.model)}">${escapeHtml(resp.model)}</span>
        <span class="response-provider-tag">${escapeHtml(resp.providerName || '')}</span>
      </div>
      ${
        isMulti
          ? `<button type="button" class="msg-act-btn ${isAdopted ? 'is-adopted' : ''}" data-ract="adopt" title="作为后续多轮对话的上下文">
               ${isAdopted ? '✓ 已采纳上下文' : '采纳为上下文'}
             </button>`
          : ''
      }
    </div>
    <div class="resp-status-slot"></div>
    <div class="resp-think-slot"></div>
    <div class="resp-body-slot markdown-body"></div>
    <div class="resp-error-slot"></div>
    <div class="response-footer">
      <div class="metrics-row resp-metrics-slot"></div>
      <div class="msg-actions">
        <button type="button" class="msg-act-btn" data-ract="stop" hidden>停止</button>
        <button type="button" class="msg-act-btn" data-ract="copy">复制</button>
        <button type="button" class="msg-act-btn" data-ract="regen">重答</button>
        <button type="button" class="msg-act-btn" data-ract="switch-model" title="换另一个模型重新回答">换模型</button>
        <button type="button" class="msg-act-btn" data-ract="edit">编辑</button>
        <button type="button" class="msg-act-btn" data-ract="delete">删除</button>
      </div>
    </div>
  `;
}

function wireResponseCardEvents(conv, msg, resp, idx, card) {
  card.addEventListener('click', async (e) => {
    // Code block copy button
    const copyCodeBtn = e.target.closest('[data-copy-code]');
    if (copyCodeBtn) {
      const code = decodeURIComponent(copyCodeBtn.dataset.copyCode || '');
      await copyToClipboard(code);
      copyCodeBtn.textContent = '已复制 ✓';
      setTimeout(() => (copyCodeBtn.textContent = '复制代码'), 1400);
      return;
    }

    const btn = e.target.closest('[data-ract]');
    if (!btn) return;
    const act = btn.dataset.ract;

    if (act === 'stop') {
      stopSingleStream(msg.id, resp.id);
    } else if (act === 'copy') {
      const parsed = splitReasoningAndContent(resp.content, resp.reasoning);
      copyToClipboard(parsed.content || resp.content || '');
    } else if (act === 'adopt') {
      msg.adoptedIndex = idx;
      persistConversations();
      renderMessages();
      toast(`已采纳 ${resp.model} 作为后续上下文`, 'ok');
    } else if (act === 'regen') {
      await runResponseStream(conv, msg, resp);
    } else if (act === 'switch-model') {
      openQuickSwitchModelForResp(conv, msg, resp);
    } else if (act === 'edit') {
      startInlineEditAssistantResponse(conv, msg, resp, card);
    } else if (act === 'delete') {
      stopSingleStream(msg.id, resp.id);
      if (msg.responses.length > 1) {
        msg.responses = msg.responses.filter((r) => r.id !== resp.id);
        if (msg.adoptedIndex >= msg.responses.length) msg.adoptedIndex = 0;
      } else {
        conv.messages = conv.messages.filter((m) => m.id !== msg.id);
      }
      persistConversations();
      renderMessages();
      renderSidebar();
    }
  });
}

function startInlineEditAssistantResponse(conv, msg, resp, card) {
  const bodySlot = card.querySelector('.resp-body-slot');
  bodySlot.innerHTML = '';
  const box = document.createElement('div');
  box.className = 'inline-edit-box';
  box.innerHTML = `
    <textarea rows="6"></textarea>
    <div class="inline-edit-actions">
      <button type="button" class="btn btn-secondary btn-sm" data-aedit="cancel">取消</button>
      <button type="button" class="btn btn-primary btn-sm" data-aedit="save">保存修改</button>
    </div>
  `;
  const ta = box.querySelector('textarea');
  ta.value = resp.content || '';
  bodySlot.appendChild(box);
  ta.focus();

  box.addEventListener('click', (e) => {
    const b = e.target.closest('[data-aedit]');
    if (!b) return;
    if (b.dataset.aedit === 'save') {
      resp.content = ta.value;
      persistConversations();
    }
    updateResponseCardDom(msg, resp);
  });
}

function openQuickSwitchModelForResp(conv, msg, resp) {
  const all = getAllEnabledModels();
  if (!all.length) return;
  const currentKey = makeModelKey(resp.providerId, resp.model);
  const currentIdx = all.findIndex((m) => m.key === currentKey);
  const next = all[(currentIdx + 1) % all.length];
  resp.providerId = next.providerId;
  resp.providerName = next.shortTag;
  resp.model = next.modelId;
  persistConversations();
  renderMessages();
  toast(`切换为 ${next.modelId} 重新生成`, 'info');
  runResponseStream(conv, msg, resp);
}

function updateResponseCardDom(msg, resp, startedAtOverride = null) {
  const card = dom.messagesContainer.querySelector(
    `.msg-row[data-msg-id="${msg.id}"] .response-card[data-resp-id="${resp.id}"]`
  );
  if (!card) return;

  const statusSlot = card.querySelector('.resp-status-slot');
  const thinkSlot = card.querySelector('.resp-think-slot');
  const bodySlot = card.querySelector('.resp-body-slot');
  const errorSlot = card.querySelector('.resp-error-slot');
  const metricsSlot = card.querySelector('.resp-metrics-slot');
  const stopBtn = card.querySelector('[data-ract="stop"]');

  const isRunning = resp.status === 'waiting' || resp.status === 'streaming';
  if (stopBtn) stopBtn.hidden = !isRunning;

  // Cold-start / waiting indicator
  if (resp.status === 'waiting') {
    const streamEntry = state.activeStreams.get(`${msg.id}:${resp.id}`);
    const t0 = startedAtOverride || streamEntry?.startedAt || performance.now();
    const sec = ((performance.now() - t0) / 1000).toFixed(1);
    statusSlot.innerHTML = `<div class="live-status-pill"><span class="pulse-dot"></span><span>云端加载模型 / 等待首字… ${sec}s</span></div>`;
  } else {
    statusSlot.innerHTML = '';
  }

  // Split reasoning & content
  const parsed = splitReasoningAndContent(resp.content, resp.reasoning);
  const defaultExpand = Boolean(state.config?.preferences?.expandThinking);

  if (parsed.reasoning) {
    let details = thinkSlot.querySelector('details.think-box');
    const isThinkingActive = isRunning && (parsed.isThinkingOpen || !parsed.content);
    const secs = resp.thinkMs ? `${(resp.thinkMs / 1000).toFixed(1)}s` : '';
    const title = isThinkingActive
      ? `深度思考中… ${secs}`
      : `已深度思考${secs ? ` · ${secs}` : ''}`;

    if (!details) {
      thinkSlot.innerHTML = `
        <details class="think-box" ${defaultExpand || isThinkingActive ? 'open' : ''}>
          <summary>
            <svg class="icon think-chevron" viewBox="0 0 24 24" aria-hidden="true"><path d="M9 18l6-6-6-6"/></svg>
            <span class="think-title"></span>
          </summary>
          <div class="think-body"></div>
        </details>
      `;
      details = thinkSlot.querySelector('details.think-box');
    }
    details.querySelector('.think-title').textContent = title;
    details.querySelector('.think-body').textContent = parsed.reasoning;
  } else {
    thinkSlot.innerHTML = '';
  }

  // Main Markdown body
  if (parsed.content) {
    setSafeMarkdownHTML(bodySlot, parsed.content);
  } else {
    bodySlot.innerHTML = '';
  }

  // Error banner
  if (resp.error) {
    errorSlot.innerHTML = `<div class="error-banner">${escapeHtml(resp.error)}</div>`;
  } else {
    errorSlot.innerHTML = '';
  }

  // Metrics telemetry
  const showMetrics = state.config?.preferences?.showMetrics !== false;
  if (showMetrics && resp.metrics) {
    const m = resp.metrics;
    const ttftSec = (m.ttftMs / 1000).toFixed(2);
    const totalSec = (m.totalMs / 1000).toFixed(1);
    const estPrefix = m.estimated ? '~' : '';
    metricsSlot.innerHTML = `
      <span class="metric-chip" title="首字延迟 (TTFT)">首字 ${ttftSec}s</span>
      <span class="metric-chip is-speed" title="生成速度">${m.tokPerSec} tok/s</span>
      <span class="metric-chip" title="输出 Token / 总耗时">${estPrefix}${m.completionTokens} tok · ${totalSec}s</span>
    `;
  } else if (resp.status === 'aborted') {
    metricsSlot.innerHTML = '<span class="metric-chip">已手动停止</span>';
  } else {
    metricsSlot.innerHTML = '';
  }
}

function scrollToBottom() {
  dom.messagesScroll.scrollTop = dom.messagesScroll.scrollHeight;
}

// ======================== Parameters Drawer ========================
function toggleParamsDrawer(force = null) {
  const show = force !== null ? force : dom.paramsDrawer.hidden;
  dom.paramsDrawer.hidden = !show;
  dom.btnToggleParams.classList.toggle('is-active', show);
  if (show) renderParamsDrawer();
}

function renderParamsDrawer() {
  const conv = getActiveConv();
  const dp = state.config?.defaultParams || {};
  const prefs = state.config?.preferences || {};
  const params = conv?.params || dp;

  dom.paramSystemPrompt.value = conv?.systemPrompt ?? '';
  const temp = params.temperature ?? 0.7;
  dom.paramTemperature.value = String(temp);
  dom.valTemperature.textContent = Number(temp).toFixed(2);

  const topP = params.top_p ?? 0.95;
  dom.paramTopP.value = String(topP);
  dom.valTopP.textContent = Number(topP).toFixed(2);

  const ctxLimit = params.contextLimit ?? 20;
  dom.paramContextLimit.value = String(ctxLimit);
  dom.valContextLimit.textContent = ctxLimit === 0 ? '全部' : String(ctxLimit);

  dom.paramMaxTokens.value = params.max_tokens ? String(params.max_tokens) : '';
  dom.paramExtraBody.value = params.extraBody || '';

  dom.paramStream.checked = prefs.stream !== false;
  dom.paramShowMetrics.checked = prefs.showMetrics !== false;
  dom.paramExpandThinking.checked = Boolean(prefs.expandThinking);
}

// ======================== Attachments ========================
function renderAttachmentsBar() {
  if (!state.pendingAttachments.length) {
    dom.attachmentsBar.hidden = true;
    dom.attachmentsBar.innerHTML = '';
    return;
  }
  dom.attachmentsBar.hidden = false;
  dom.attachmentsBar.innerHTML = '';

  for (const att of state.pendingAttachments) {
    const item = document.createElement('div');
    item.className = 'attachment-item';
    item.innerHTML = `
      ${att.kind === 'image' ? `<img src="${att.dataUrl}" alt="">` : '<span>📄</span>'}
      <span class="attachment-name" title="${escapeHtml(att.name)}">${escapeHtml(att.name)}</span>
      <button type="button" class="attachment-remove" aria-label="移除附件">×</button>
    `;
    item.querySelector('.attachment-remove').addEventListener('click', () => {
      state.pendingAttachments = state.pendingAttachments.filter((x) => x.id !== att.id);
      renderAttachmentsBar();
    });
    dom.attachmentsBar.appendChild(item);
  }
}

async function ingestFiles(fileList) {
  for (const file of Array.from(fileList || [])) {
    if (file.type.startsWith('image/')) {
      if (file.size > 10 * 1024 * 1024) {
        toast(`图片 ${file.name} 超过 10MB 限制`, 'err');
        continue;
      }
      const dataUrl = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.onerror = reject;
        reader.readAsDataURL(file);
      });
      state.pendingAttachments.push({
        id: uid('att'),
        kind: 'image',
        name: file.name || '粘贴截图.png',
        dataUrl,
        size: file.size,
      });
    } else {
      if (file.size > 512 * 1024) {
        toast(`文本文件 ${file.name} 超过 512KB，建议分段粘贴`, 'err');
        continue;
      }
      const text = await file.text();
      state.pendingAttachments.push({
        id: uid('att'),
        kind: 'text',
        name: file.name,
        text,
        size: file.size,
      });
    }
  }
  renderAttachmentsBar();
}

// ======================== Markdown Export ========================
function exportCurrentConversationMarkdown() {
  const conv = getActiveConv();
  if (!conv || !conv.messages.length) {
    toast('当前对话为空', 'info');
    return;
  }
  const lines = [`# ${conv.title || 'Local AI 对话'}`, ''];
  if (conv.systemPrompt) {
    lines.push(`> **System Prompt**: ${conv.systemPrompt}`, '');
  }
  for (const m of conv.messages) {
    if (m.role === 'divider') {
      lines.push('---', '_（以上上下文已清除）_', '---', '');
    } else if (m.role === 'user') {
      lines.push('## 用户', '', m.content || '', '');
    } else if (m.role === 'assistant') {
      for (const r of m.responses || []) {
        const parsed = splitReasoningAndContent(r.content, r.reasoning);
        lines.push(`## 助手 · \`${r.model}\``, '');
        if (parsed.reasoning) {
          lines.push('<details><summary>思考过程</summary>', '', parsed.reasoning, '', '</details>', '');
        }
        lines.push(parsed.content || r.error || '', '');
      }
    }
  }

  const blob = new Blob([lines.join('\n')], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${(conv.title || 'chat').replace(/[\\/:*?"<>|]/g, '_')}.md`;
  a.click();
  URL.revokeObjectURL(url);
  toast('已导出 Markdown 文件', 'ok');
}

// ======================== Settings Dialog ========================
function openSettings(tab = 'providers') {
  switchSettingsTab(tab);
  renderProvidersSettings();
  renderAssistantsSettings();
  renderGeneralSettings();
  if (!dom.settingsDialog.open) {
    dom.settingsDialog.showModal();
  }
}

function switchSettingsTab(tab) {
  for (const btn of $$('.tab-btn', dom.settingsDialog)) {
    const active = btn.dataset.tab === tab;
    btn.classList.toggle('is-active', active);
    btn.setAttribute('aria-selected', String(active));
  }
  for (const panel of $$('.tab-panel', dom.settingsDialog)) {
    panel.hidden = panel.id !== `tab-${tab}`;
  }
}

function renderProvidersSettings() {
  const providers = state.config.providers || [];
  if (!state.editingProviderId || !providers.some((p) => p.id === state.editingProviderId)) {
    state.editingProviderId = providers[0]?.id || null;
  }

  dom.providerList.innerHTML = '';
  for (const p of providers) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `provider-list-item ${p.id === state.editingProviderId ? 'is-active' : ''}`;
    btn.innerHTML = `
      <div class="provider-item-top">
        <span>${escapeHtml(p.name || '未命名节点')}</span>
        <span class="pill-badge">${(p.models || []).filter((m) => m.enabled !== false).length}</span>
      </div>
      <div class="provider-item-sub">${escapeHtml(p.baseUrl || '未填写地址')}</div>
    `;
    btn.addEventListener('click', () => {
      state.editingProviderId = p.id;
      renderProvidersSettings();
    });
    dom.providerList.appendChild(btn);
  }

  const active = providers.find((p) => p.id === state.editingProviderId);
  if (!active) {
    dom.providerEditor.innerHTML =
      '<div style="color:var(--text-muted);padding:32px;text-align:center;">点击左侧「+ 添加新节点」配置你的云端或本地大模型服务。</div>';
    return;
  }

  dom.providerEditor.innerHTML = `
    <div class="editor-grid-2">
      <div class="field-group">
        <label>节点名称</label>
        <input id="pe-name" type="text" value="${escapeHtml(active.name || '')}" placeholder="例如：GCP 旗舰节点">
      </div>
      <div class="field-group">
        <label>协议类型</label>
        <select id="pe-protocol">
          <option value="openai" ${active.protocol !== 'ollama' && active.protocol !== 'openwebui' ? 'selected' : ''}>OpenAI 兼容 (/v1 · llama.cpp / vLLM)</option>
          <option value="openwebui" ${active.protocol === 'openwebui' ? 'selected' : ''}>Open WebUI 后端模式 (服务端MCP + 跨端同步)</option>
          <option value="ollama" ${active.protocol === 'ollama' ? 'selected' : ''}>Ollama 原生 (/api/chat)</option>
        </select>
      </div>
    </div>

    <div class="editor-grid-2">
      <div class="field-group">
        <label>Base URL (接口地址)</label>
        <input id="pe-url" type="url" class="mono-input" value="${escapeHtml(active.baseUrl || '')}" placeholder="https://your-host 或 https://your-host/v1">
      </div>
      <div class="field-group">
        <label>简称标签 (顶部栏显示)</label>
        <input id="pe-tag" type="text" value="${escapeHtml(active.shortTag || '')}" placeholder="例如：东京Root / 本地SER6">
      </div>
    </div>

    <div id="pe-owui-auth" class="editor-grid-2" ${active.protocol === 'openwebui' ? '' : 'hidden'}>
      <div class="field-group">
        <label>Open WebUI 登录邮箱</label>
        <input id="pe-email" type="email" value="${escapeHtml(active.email || '')}" placeholder="admin@example.local">
      </div>
      <div class="field-group">
        <label>Open WebUI 登录密码（自动换取 JWT）</label>
        <input id="pe-password" type="password" value="${escapeHtml(active.password || '')}" placeholder="登录密码">
      </div>
    </div>

    <div class="field-group">
      <label>API Key（无需鉴权的本地服务可留空）</label>
      <div class="input-with-btn">
        <input id="pe-key" type="password" class="mono-input" value="${escapeHtml(active.apiKey || '')}" placeholder="sk-...">
        <button id="pe-toggle-key" type="button" class="btn btn-secondary btn-sm">显示</button>
      </div>
    </div>

    <div class="provider-test-bar">
      <button id="pe-test" type="button" class="btn btn-secondary btn-sm">测试连接</button>
      <button id="pe-fetch" type="button" class="btn btn-primary btn-sm">拉取模型列表</button>
      <label style="display:inline-flex;align-items:center;gap:6px;font-size:12.5px;margin-left:auto;cursor:pointer;">
        <input id="pe-enabled" type="checkbox" ${active.enabled !== false ? 'checked' : ''}> 启用该节点
      </label>
      <button id="pe-delete" type="button" class="btn btn-danger-outline btn-sm">删除节点</button>
    </div>
    <div id="pe-status" class="test-status-msg"></div>

    <div class="field-group">
      <div class="field-row">
        <label>已配置模型 (${(active.models || []).length})</label>
        <span class="field-hint">勾选启用的模型会出现在顶部模型选择器</span>
      </div>
      <div class="input-with-btn">
        <input id="pe-add-model-id" type="text" class="mono-input" placeholder="手动添加模型 ID，例如 huihui/qwen4-35b">
        <input id="pe-add-model-note" type="text" placeholder="备注（可选，如 Q4_K_M · 28 tok/s）">
        <button id="pe-add-model-btn" type="button" class="btn btn-secondary btn-sm">添加</button>
      </div>
      <div id="pe-models-list" class="models-table"></div>
    </div>

    <details class="advanced-box">
      <summary>自定义 HTTP 请求头 (JSON，可选)</summary>
      <div class="field-group">
        <textarea id="pe-headers" class="mono-input" rows="3" placeholder='{"CF-Access-Client-Id": "..."}'>${escapeHtml(
          typeof active.customHeaders === 'string'
            ? active.customHeaders
            : active.customHeaders
              ? JSON.stringify(active.customHeaders, null, 2)
              : ''
        )}</textarea>
      </div>
    </details>
  `;

  const saveEdit = () => {
    active.name = $('#pe-name').value.trim() || '未命名节点';
    active.protocol = $('#pe-protocol').value;
    active.baseUrl = $('#pe-url').value.trim();
    active.shortTag = $('#pe-tag').value.trim() || active.name.slice(0, 6);
    active.apiKey = $('#pe-key').value.trim();
    active.email = $('#pe-email')?.value.trim() || '';
    active.password = $('#pe-password')?.value || '';
    active.enabled = $('#pe-enabled').checked;
    active.customHeaders = $('#pe-headers').value.trim();
    const owuiBox = $('#pe-owui-auth');
    if (owuiBox) owuiBox.hidden = active.protocol !== 'openwebui';
    persistConfig();
    renderSidebar();
    renderTopbar();
    const activeItem = dom.providerList.querySelector('.provider-list-item.is-active');
    if (activeItem) {
      activeItem.querySelector('.provider-item-top span').textContent = active.name;
      activeItem.querySelector('.provider-item-sub').textContent = active.baseUrl || '未填写地址';
    }
  };

  for (const id of ['#pe-name', '#pe-protocol', '#pe-url', '#pe-tag', '#pe-key', '#pe-email', '#pe-password', '#pe-enabled', '#pe-headers']) {
    const el = $(id);
    if (!el) continue;
    el.addEventListener('input', saveEdit);
    el.addEventListener('change', saveEdit);
  }

  $('#pe-toggle-key').addEventListener('click', () => {
    const inp = $('#pe-key');
    const isPwd = inp.type === 'password';
    inp.type = isPwd ? 'text' : 'password';
    $('#pe-toggle-key').textContent = isPwd ? '隐藏' : '显示';
  });

  const renderModelsRows = () => {
    const container = $('#pe-models-list');
    container.innerHTML = '';
    for (const m of active.models || []) {
      const row = document.createElement('div');
      row.className = 'model-manage-row';
      row.innerHTML = `
        <input type="checkbox" ${m.enabled !== false ? 'checked' : ''} aria-label="启用模型 ${escapeHtml(m.id)}">
        <code>${escapeHtml(m.id)}</code>
        <span class="model-manage-note">${escapeHtml(m.note || '')}</span>
        <button type="button" class="icon-btn-xs" title="移除模型">×</button>
      `;
      row.querySelector('input').addEventListener('change', (e) => {
        m.enabled = e.target.checked;
        persistConfig();
        renderTopbar();
      });
      row.querySelector('button').addEventListener('click', () => {
        active.models = active.models.filter((x) => x.id !== m.id);
        persistConfig();
        renderModelsRows();
        renderTopbar();
      });
      container.appendChild(row);
    }
  };
  renderModelsRows();

  $('#pe-add-model-btn').addEventListener('click', () => {
    const id = $('#pe-add-model-id').value.trim();
    const note = $('#pe-add-model-note').value.trim();
    if (!id) return;
    active.models = active.models || [];
    if (!active.models.some((m) => m.id === id)) {
      active.models.push({ id, name: id, note, enabled: true });
      persistConfig();
      renderModelsRows();
      renderTopbar();
      $('#pe-add-model-id').value = '';
      $('#pe-add-model-note').value = '';
    }
  });

  $('#pe-test').addEventListener('click', async () => {
    saveEdit();
    const statusEl = $('#pe-status');
    statusEl.className = 'test-status-msg';
    statusEl.textContent = '正在测试节点连通性…';
    try {
      const r = await api.testProvider(active);
      if (r.ok) {
        statusEl.className = 'test-status-msg is-ok';
        statusEl.textContent = `✓ 连接成功！响应延迟 ${r.latencyMs}ms，服务端在线模型 ${r.modelCount} 个。`;
      } else {
        statusEl.className = 'test-status-msg is-err';
        statusEl.textContent = `✗ 连接失败 (${r.latencyMs}ms): ${r.error}`;
      }
    } catch (e) {
      statusEl.className = 'test-status-msg is-err';
      statusEl.textContent = `✗ ${e.message}`;
    }
  });

  $('#pe-fetch').addEventListener('click', async () => {
    saveEdit();
    const statusEl = $('#pe-status');
    statusEl.className = 'test-status-msg';
    statusEl.textContent = '正在拉取模型列表…';
    try {
      const r = await api.fetchModels(active);
      if (!r.ok) {
        statusEl.className = 'test-status-msg is-err';
        statusEl.textContent = `✗ 拉取失败: ${r.error}`;
        return;
      }
      const existingMap = new Map((active.models || []).map((m) => [m.id, m]));
      let added = 0;
      for (const remote of r.models || []) {
        if (!existingMap.has(remote.id)) {
          existingMap.set(remote.id, {
            id: remote.id,
            name: remote.name || remote.id,
            note: remote.note || '',
            enabled: true,
          });
          added++;
        }
      }
      active.models = Array.from(existingMap.values());
      if (r.modelToolIds) active.modelToolIds = r.modelToolIds;
      if (r.refreshedToken) active.apiKey = r.refreshedToken;
      persistConfig();
      renderModelsRows();
      renderTopbar();
      statusEl.className = 'test-status-msg is-ok';
      statusEl.textContent = `✓ 已同步 ${r.modelCount} 个模型（新增 ${added} 个，延迟 ${r.latencyMs}ms）`;
    } catch (e) {
      statusEl.className = 'test-status-msg is-err';
      statusEl.textContent = `✗ ${e.message}`;
    }
  });

  $('#pe-delete').addEventListener('click', async () => {
    const ok = await showConfirm({
      title: '删除模型节点',
      message: `确定删除节点「${active.name}」吗？`,
      okText: '删除',
      danger: true,
    });
    if (!ok) return;
    state.config.providers = state.config.providers.filter((p) => p.id !== active.id);
    state.editingProviderId = state.config.providers[0]?.id || null;
    persistConfig();
    renderProvidersSettings();
    renderSidebar();
    renderTopbar();
  });
}

function addProviderFromPreset(preset) {
  const templates = {
    openwebui: {
      name: 'Open WebUI 节点 (服务端MCP)',
      shortTag: 'RootAgent',
      protocol: 'openwebui',
      baseUrl: 'https://your-openwebui-host',
      email: '',
      password: '',
      apiKey: '',
    },
    openai: {
      name: '自定义 OpenAI 兼容节点',
      shortTag: '云端',
      protocol: 'openai',
      baseUrl: 'https://your-domain/v1',
      apiKey: '',
    },
    ollama: {
      name: 'Ollama 节点',
      shortTag: 'Ollama',
      protocol: 'ollama',
      baseUrl: 'http://127.0.0.1:11434',
      apiKey: '',
    },
    lmstudio: {
      name: 'LM Studio 本地节点',
      shortTag: 'LMStudio',
      protocol: 'openai',
      baseUrl: 'http://127.0.0.1:1234/v1',
      apiKey: 'lm-studio',
    },
  };
  const tpl = templates[preset] || templates.openai;
  const p = {
    id: uid('node'),
    ...tpl,
    enabled: true,
    customHeaders: '',
    models: [],
  };
  state.config.providers.push(p);
  state.editingProviderId = p.id;
  persistConfig();
  renderProvidersSettings();
  renderSidebar();
}

function renderAssistantsSettings() {
  if (!state.editingAssistantId || !state.assistants.some((a) => a.id === state.editingAssistantId)) {
    state.editingAssistantId = state.assistants[0]?.id || null;
  }

  dom.assistantManageList.innerHTML = '';
  for (const a of state.assistants) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `provider-list-item ${a.id === state.editingAssistantId ? 'is-active' : ''}`;
    btn.innerHTML = `
      <div class="provider-item-top"><span>${escapeHtml(a.icon || '✦')} ${escapeHtml(a.name)}</span></div>
      <div class="provider-item-sub">${escapeHtml(a.description || '无描述')}</div>
    `;
    btn.addEventListener('click', () => {
      state.editingAssistantId = a.id;
      renderAssistantsSettings();
    });
    dom.assistantManageList.appendChild(btn);
  }

  const active = state.assistants.find((a) => a.id === state.editingAssistantId);
  if (!active) {
    dom.assistantEditor.innerHTML = '';
    return;
  }

  dom.assistantEditor.innerHTML = `
    <div class="editor-grid-2">
      <div class="field-group">
        <label>助手名称</label>
        <input id="ae-name" type="text" value="${escapeHtml(active.name || '')}">
      </div>
      <div class="field-group">
        <label>图标字符</label>
        <input id="ae-icon" type="text" maxlength="4" value="${escapeHtml(active.icon || '✦')}">
      </div>
    </div>
    <div class="editor-grid-2">
      <div class="field-group">
        <label>简介</label>
        <input id="ae-desc" type="text" value="${escapeHtml(active.description || '')}">
      </div>
      <div class="field-group">
        <label>默认 Temperature</label>
        <input id="ae-temp" type="number" min="0" max="2" step="0.05" value="${active.temperature ?? 0.7}">
      </div>
    </div>
    <div class="field-group">
      <label>System Prompt</label>
      <textarea id="ae-prompt" rows="8" placeholder="留空表示无系统提示词">${escapeHtml(active.systemPrompt || '')}</textarea>
    </div>
    <div style="display:flex;justify-content:flex-end;">
      <button id="ae-delete" type="button" class="btn btn-danger-outline btn-sm" ${
        state.assistants.length <= 1 ? 'disabled' : ''
      }>删除该助手</button>
    </div>
  `;

  const saveAsst = () => {
    active.name = $('#ae-name').value.trim() || '自定义助手';
    active.icon = $('#ae-icon').value.trim() || '✦';
    active.description = $('#ae-desc').value.trim();
    active.temperature = Number($('#ae-temp').value) || 0.7;
    active.systemPrompt = $('#ae-prompt').value;
    persistAssistants();
    renderSidebar();
  };

  for (const id of ['#ae-name', '#ae-icon', '#ae-desc', '#ae-temp', '#ae-prompt']) {
    $(id).addEventListener('input', saveAsst);
  }

  $('#ae-delete').addEventListener('click', () => {
    if (state.assistants.length <= 1) return;
    state.assistants = state.assistants.filter((a) => a.id !== active.id);
    state.editingAssistantId = state.assistants[0]?.id || null;
    persistAssistants();
    renderAssistantsSettings();
    renderSidebar();
  });
}

function renderGeneralSettings() {
  const prefs = state.config.preferences || {};
  dom.prefTheme.value = prefs.theme || 'dark';
  dom.prefSendKey.value = prefs.sendKey || 'enter';
  dom.prefFontSize.value = String(prefs.fontSize || 15);
}

// ======================== Interaction Wiring ========================
function autoResizeTextarea() {
  dom.chatInput.style.height = 'auto';
  dom.chatInput.style.height = `${Math.min(dom.chatInput.scrollHeight, 220)}px`;
}

function toggleCompareMode() {
  const sel = state.config.activeSelection;
  sel.mode = sel.mode === 'compare' ? 'single' : 'compare';
  if (sel.mode === 'compare' && (!sel.compareKeys || sel.compareKeys.length < 2)) {
    const presets = detectComparePresets();
    if (presets.length) {
      sel.compareKeys = presets[0].keys;
    } else {
      sel.compareKeys = getAllEnabledModels()
        .slice(0, 3)
        .map((m) => m.key);
    }
  }
  persistConfig();
  renderTopbar();
  if (sel.mode === 'compare') {
    toast('已进入并排对比模式：可在顶部下拉框勾选 2~3 个模型', 'info');
  }
}

function insertContextDivider() {
  const conv = getActiveConv();
  if (!conv || !conv.messages.length) {
    toast('当前对话还没有消息', 'info');
    return;
  }
  if (conv.messages[conv.messages.length - 1].role === 'divider') {
    toast('已经在最新位置插入了上下文分割线', 'info');
    return;
  }
  conv.messages.push({ id: uid('div'), role: 'divider', createdAt: Date.now() });
  persistConversations();
  renderMessages();
  scrollToBottom();
  toast('已清除上下文，后续提问将从此处重新开始', 'ok');
}

function bindEvents() {
  setupDialogLightDismissFallback();

async function syncCloudConversations() {
  const hasOwui = (state.config?.providers || []).some((p) => p.enabled !== false && p.protocol === 'openwebui');
  if (!hasOwui) {
    toast('请先在设置里添加一个 Open WebUI 节点', 'info');
    return;
  }
  toast('正在同步 Open WebUI 云端/手机会话…', 'info');
  try {
    const res = await api.syncOpenWebUi();
    let added = 0;
    let updated = 0;
    let pruned = 0;
    if (!res.error) {
      const liveIds = new Set((res.conversations || []).map((c) => c.remoteChatId).filter(Boolean));
      const beforeLen = state.conversations.length;
      state.conversations = state.conversations.filter(
        (c) => !c.remoteChatId || liveIds.has(c.remoteChatId)
      );
      pruned = beforeLen - state.conversations.length;
      if (!state.conversations.some((c) => c.id === state.activeConvId)) {
        state.activeConvId = state.conversations[0]?.id || null;
      }
    }
    for (const remote of res.conversations || []) {
      const idx = state.conversations.findIndex((c) => c.remoteChatId && c.remoteChatId === remote.remoteChatId);
      if (idx >= 0) {
        if ((remote.messages?.length || 0) >= (state.conversations[idx].messages?.length || 0)) {
          state.conversations[idx] = { ...remote, id: state.conversations[idx].id };
          updated++;
        }
      } else {
        state.conversations.unshift(remote);
        added++;
      }
    }
    state.conversations.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
    persistConversations();
    renderAll();
    if (added + updated + pruned > 0) {
      toast(`云端同步完成：新增 ${added}、更新 ${updated}、清理 ${pruned}`, 'ok');
    } else if (res.error) {
      toast(`同步失败: ${res.error}`, 'err');
    } else {
      toast('云端会话已是最新', 'ok');
    }
  } catch (e) {
    toast(`同步失败: ${e.message}`, 'err');
  }
}

  dom.btnNewChat.addEventListener('click', () => createConversation());
  if (dom.btnCloudSync) dom.btnCloudSync.addEventListener('click', () => syncCloudConversations());
  dom.btnToggleSidebar.addEventListener('click', () => dom.sidebar.classList.toggle('is-collapsed'));
  dom.btnManageAssistants.addEventListener('click', () => openSettings('assistants'));
  dom.btnOpenSettings.addEventListener('click', () => openSettings('providers'));

  dom.btnThemeToggle.addEventListener('click', () => {
    const current = document.documentElement.dataset.theme;
    state.config.preferences.theme = current === 'dark' ? 'light' : 'dark';
    persistConfig();
    applyTheme();
  });

  dom.searchInput.addEventListener('input', () => {
    state.searchQuery = dom.searchInput.value;
    renderSidebar();
  });

  // Model picker
  dom.btnModelPicker.addEventListener('click', (e) => {
    e.stopPropagation();
    toggleModelPicker();
  });
  dom.modelFilterInput.addEventListener('input', renderModelPickerList);
  dom.btnPickerAddNode.addEventListener('click', () => {
    closeModelPicker();
    openSettings('providers');
  });
  document.addEventListener('click', (e) => {
    if (!dom.modelPickerMenu.hidden && !e.target.closest('.model-picker-wrap')) {
      closeModelPicker();
    }
  });

  dom.btnCompareMode.addEventListener('click', toggleCompareMode);
  dom.btnClearContext.addEventListener('click', insertContextDivider);
  dom.btnComposerClearCtx.addEventListener('click', insertContextDivider);
  dom.btnExportMd.addEventListener('click', exportCurrentConversationMarkdown);
  dom.btnToggleParams.addEventListener('click', () => toggleParamsDrawer());
  dom.btnCloseParams.addEventListener('click', () => toggleParamsDrawer(false));

  // Composer
  dom.chatInput.addEventListener('input', autoResizeTextarea);
  dom.chatInput.addEventListener('keydown', (e) => {
    const sendKey = state.config?.preferences?.sendKey || 'enter';
    if (e.isComposing) return;
    if (sendKey === 'enter' && e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      sendMessage();
    } else if (sendKey === 'ctrl-enter' && e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
      e.preventDefault();
      sendMessage();
    }
  });

  // Paste images directly into composer
  dom.chatInput.addEventListener('paste', (e) => {
    const items = Array.from(e.clipboardData?.items || []);
    const files = items
      .filter((it) => it.kind === 'file')
      .map((it) => it.getAsFile())
      .filter(Boolean);
    if (files.length) {
      e.preventDefault();
      ingestFiles(files);
    }
  });

  // Drag & drop files onto composer
  dom.composerCard.addEventListener('dragover', (e) => {
    e.preventDefault();
    dom.composerCard.classList.add('is-dragover');
  });
  dom.composerCard.addEventListener('dragleave', () => {
    dom.composerCard.classList.remove('is-dragover');
  });
  dom.composerCard.addEventListener('drop', (e) => {
    e.preventDefault();
    dom.composerCard.classList.remove('is-dragover');
    if (e.dataTransfer?.files?.length) {
      ingestFiles(e.dataTransfer.files);
    }
  });

  dom.btnAttach.addEventListener('click', () => dom.fileInput.click());
  dom.fileInput.addEventListener('change', () => {
    if (dom.fileInput.files?.length) {
      ingestFiles(dom.fileInput.files);
      dom.fileInput.value = '';
    }
  });

  dom.btnSend.addEventListener('click', sendMessage);
  dom.btnStop.addEventListener('click', stopAllStreams);

  // Scroll tracking
  dom.messagesScroll.addEventListener('scroll', () => {
    const { scrollTop, scrollHeight, clientHeight } = dom.messagesScroll;
    const distFromBottom = scrollHeight - scrollTop - clientHeight;
    state.userScrolledUp = distFromBottom > 90;
    dom.btnScrollBottom.hidden = distFromBottom < 180;
  });
  dom.btnScrollBottom.addEventListener('click', () => {
    state.userScrolledUp = false;
    scrollToBottom();
  });

  // Parameters drawer bindings
  const updateConvParam = (fn) => {
    const conv = ensureActiveConv();
    fn(conv);
    persistConversations();
  };

  dom.paramSystemPrompt.addEventListener('input', () => {
    updateConvParam((c) => {
      c.systemPrompt = dom.paramSystemPrompt.value;
    });
  });

  dom.paramTemperature.addEventListener('input', () => {
    const v = Number(dom.paramTemperature.value);
    dom.valTemperature.textContent = v.toFixed(2);
    updateConvParam((c) => (c.params.temperature = v));
  });

  dom.paramTopP.addEventListener('input', () => {
    const v = Number(dom.paramTopP.value);
    dom.valTopP.textContent = v.toFixed(2);
    updateConvParam((c) => (c.params.top_p = v));
  });

  dom.paramContextLimit.addEventListener('input', () => {
    const v = Number(dom.paramContextLimit.value);
    dom.valContextLimit.textContent = v === 0 ? '全部' : String(v);
    updateConvParam((c) => (c.params.contextLimit = v));
  });

  dom.paramMaxTokens.addEventListener('input', () => {
    const raw = dom.paramMaxTokens.value.trim();
    updateConvParam((c) => (c.params.max_tokens = raw ? Number(raw) : null));
  });

  dom.paramExtraBody.addEventListener('input', () => {
    updateConvParam((c) => (c.params.extraBody = dom.paramExtraBody.value));
  });

  for (const chip of $$('[data-extra-json]')) {
    chip.addEventListener('click', () => {
      dom.paramExtraBody.value = chip.dataset.extraJson || '';
      updateConvParam((c) => (c.params.extraBody = dom.paramExtraBody.value));
      toast(dom.paramExtraBody.value ? '已填入附加参数' : '已清空附加参数', 'info');
    });
  }

  dom.paramStream.addEventListener('change', () => {
    state.config.preferences.stream = dom.paramStream.checked;
    persistConfig();
  });
  dom.paramShowMetrics.addEventListener('change', () => {
    state.config.preferences.showMetrics = dom.paramShowMetrics.checked;
    persistConfig();
    renderMessages();
  });
  dom.paramExpandThinking.addEventListener('change', () => {
    state.config.preferences.expandThinking = dom.paramExpandThinking.checked;
    persistConfig();
    renderMessages();
  });

  // Settings Modal bindings
  dom.btnCloseSettings.addEventListener('click', () => dom.settingsDialog.close());
  for (const btn of $$('.tab-btn', dom.settingsDialog)) {
    btn.addEventListener('click', () => switchSettingsTab(btn.dataset.tab));
  }

  dom.btnAddProvider.addEventListener('click', () => addProviderFromPreset('openai'));
  for (const btn of $$('[data-provider-preset]')) {
    btn.addEventListener('click', () => addProviderFromPreset(btn.dataset.providerPreset));
  }

  dom.btnAddAssistant.addEventListener('click', () => {
    const a = {
      id: uid('asst'),
      name: '新助手',
      icon: '✦',
      description: '',
      systemPrompt: '',
      temperature: 0.7,
    };
    state.assistants.push(a);
    state.editingAssistantId = a.id;
    persistAssistants();
    renderAssistantsSettings();
    renderSidebar();
  });

  dom.prefTheme.addEventListener('change', () => {
    state.config.preferences.theme = dom.prefTheme.value;
    persistConfig();
    applyTheme();
  });
  dom.prefSendKey.addEventListener('change', () => {
    state.config.preferences.sendKey = dom.prefSendKey.value;
    persistConfig();
  });
  dom.prefFontSize.addEventListener('change', () => {
    state.config.preferences.fontSize = Number(dom.prefFontSize.value);
    persistConfig();
    applyTheme();
  });

  dom.btnExportBackup.addEventListener('click', () => {
    window.location.href = '/api/export';
  });

  dom.inputImportBackup.addEventListener('change', async () => {
    const file = dom.inputImportBackup.files?.[0];
    if (!file) return;
    try {
      const parsed = JSON.parse(await file.text());
      await api.importBackup(parsed);
      toast('备份导入成功，正在重新加载…', 'ok');
      await init();
      dom.settingsDialog.close();
    } catch (e) {
      toast(`导入失败: ${e.message}`, 'err');
    } finally {
      dom.inputImportBackup.value = '';
    }
  });

  dom.btnClearAllChats.addEventListener('click', async () => {
    const ok = await showConfirm({
      title: '清空全部对话',
      message: '将永久删除所有本地历史对话（节点配置和助手预设会保留）。确认继续？',
      okText: '全部清空',
      danger: true,
    });
    if (!ok) return;
    state.conversations = [];
    state.activeConvId = null;
    persistConversations();
    renderAll();
    toast('已清空全部历史对话', 'ok');
  });

  dom.lightboxClose.addEventListener('click', () => dom.lightboxDialog.close());

  // Global keyboard shortcuts
  document.addEventListener('keydown', (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'n') {
      e.preventDefault();
      createConversation();
    } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
      e.preventDefault();
      dom.sidebar.classList.remove('is-collapsed');
      dom.searchInput.focus();
      dom.searchInput.select();
    } else if (e.key === 'Escape') {
      if (!dom.modelPickerMenu.hidden) {
        closeModelPicker();
      } else if (!dom.settingsDialog.open && !dom.confirmDialog.open && state.activeStreams.size > 0) {
        stopAllStreams();
      }
    }
  });
}

// ======================== Boot ========================
async function init() {
  try {
    const data = await api.getState();
    state.config = data.config;
    state.assistants = data.assistants || [];
    state.conversations = data.conversations || [];
    if (!state.activeConvId && state.conversations.length) {
      state.activeConvId = state.conversations[0].id;
    }
    renderAll();
  } catch (err) {
    toast(`初始化失败: ${err.message}`, 'err');
  }
}

bindEvents();
init();
