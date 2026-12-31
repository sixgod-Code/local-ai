async function jsonFetch(url, options = {}) {
  const res = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    ...options,
  });
  if (!res.ok) {
    let msg = `HTTP ${res.status}`;
    try {
      const data = await res.json();
      msg = data.error || msg;
    } catch {
      // ignore
    }
    throw new Error(msg);
  }
  return res.json();
}

export const api = {
  getState: () => jsonFetch('/api/state'),
  saveConfig: (config) => jsonFetch('/api/config', { method: 'PUT', body: JSON.stringify(config) }),
  saveAssistants: (assistants) =>
    jsonFetch('/api/assistants', { method: 'PUT', body: JSON.stringify(assistants) }),
  saveConversations: (conversations) =>
    jsonFetch('/api/conversations', { method: 'PUT', body: JSON.stringify(conversations) }),
  importBackup: (payload) =>
    jsonFetch('/api/import', { method: 'POST', body: JSON.stringify(payload) }),
  testProvider: (provider) =>
    jsonFetch('/api/providers/test', { method: 'POST', body: JSON.stringify(provider) }),
  fetchModels: (provider) =>
    jsonFetch('/api/providers/models', { method: 'POST', body: JSON.stringify(provider) }),
  syncOpenWebUi: () => jsonFetch('/api/openwebui/sync', { method: 'POST', body: '{}' }),
  deleteOpenWebUiChat: (remoteChatId, remoteProviderId) =>
    jsonFetch('/api/openwebui/delete', {
      method: 'POST',
      body: JSON.stringify({ remoteChatId, remoteProviderId }),
    }),

  /**
   * Streams normalized SSE events from /api/chat/stream.
   * Callbacks: { onStatus, onDelta, onDone, onError }
   */
  async streamChat({ providerId, model, messages, params, remoteChatId, convTitle, signal, onStatus, onDelta, onDone, onError }) {
    const res = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ providerId, model, messages, params, remoteChatId, convTitle }),
      signal,
    });

    if (!res.ok) {
      let msg = `HTTP ${res.status}`;
      try {
        const j = await res.json();
        msg = j.error || msg;
      } catch {
        // ignore
      }
      onError?.({ status: res.status, message: msg });
      return;
    }

    const reader = res.body.getReader();
    const decoder = new TextDecoder('utf-8');
    let buffer = '';
    let currentEvent = 'message';

    const dispatchBlock = (block) => {
      const lines = block.split(/\r?\n/);
      let eventName = 'message';
      const dataLines = [];
      for (const line of lines) {
        if (!line || line.startsWith(':')) continue;
        if (line.startsWith('event:')) {
          eventName = line.slice(6).trim();
        } else if (line.startsWith('data:')) {
          dataLines.push(line.slice(5).trim());
        }
      }
      if (!dataLines.length) return;
      currentEvent = eventName;
      let parsed;
      try {
        parsed = JSON.parse(dataLines.join('\n'));
      } catch {
        return;
      }
      if (currentEvent === 'status') onStatus?.(parsed);
      else if (currentEvent === 'delta') onDelta?.(parsed);
      else if (currentEvent === 'done') onDone?.(parsed);
      else if (currentEvent === 'error') onError?.(parsed);
    };

    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const parts = buffer.split(/\r?\n\r?\n/);
        buffer = parts.pop() ?? '';
        for (const part of parts) {
          if (part.trim()) dispatchBlock(part);
        }
      }
      if (buffer.trim()) dispatchBlock(buffer);
    } catch (err) {
      if (err.name !== 'AbortError') {
        onError?.({ status: 0, message: err.message || '流式连接中断' });
      }
    }
  },
};
