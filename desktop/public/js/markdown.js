import { Marked } from '/vendor/marked/marked.esm.js';
import hljs from '/vendor/hljs/es/highlight.min.js';
import katex from '/vendor/katex/katex.mjs';
import DOMPurify from '/vendor/dompurify/purify.es.mjs';

const marked = new Marked({
  gfm: true,
  breaks: true,
});

function escapeHtml(str) {
  return String(str)
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;')
    .replaceAll("'", '&#39;');
}

marked.use({
  renderer: {
    code({ text, lang }) {
      const cleanLang = (lang || '').trim().split(/\s+/)[0].toLowerCase();
      let highlighted;
      let displayLang = cleanLang || 'text';
      try {
        if (cleanLang && hljs.getLanguage(cleanLang)) {
          highlighted = hljs.highlight(text, { language: cleanLang, ignoreIllegals: true }).value;
        } else {
          const auto = hljs.highlightAuto(text);
          highlighted = auto.value;
          if (!cleanLang && auto.language) displayLang = auto.language;
        }
      } catch {
        highlighted = escapeHtml(text);
      }

      const encodedRaw = encodeURIComponent(text);
      return `<div class="code-block-wrap">
        <div class="code-block-header">
          <span>${escapeHtml(displayLang)}</span>
          <button type="button" class="code-copy-btn" data-copy-code="${encodedRaw}">复制代码</button>
        </div>
        <pre><code class="hljs language-${escapeHtml(displayLang)}">${highlighted}</code></pre>
      </div>`;
    },
    link({ href, title, tokens }) {
      const text = this.parser.parseInline(tokens);
      const safeHref = href && /^(https?:|mailto:|#)/i.test(href) ? escapeHtml(href) : '#';
      const titleAttr = title ? ` title="${escapeHtml(title)}"` : '';
      return `<a href="${safeHref}"${titleAttr} target="_blank" rel="noopener noreferrer">${text}</a>`;
    },
  },
});

/**
 * Splits inline <think>...</think> or <thought>...</thought> blocks from streamed content,
 * combining with explicit API reasoning_content when provided.
 */
export function splitReasoningAndContent(rawContent = '', apiReasoning = '') {
  let reasoningParts = [];
  if (apiReasoning) reasoningParts.push(apiReasoning);

  let text = String(rawContent || '');
  let isThinkingOpen = false;

  // Match complete <think>...</think> or <thought>...</thought>
  const completeRegex = /<(think|thought)>([\s\S]*?)<\/\1>/gi;
  text = text.replace(completeRegex, (_, _tag, inner) => {
    if (inner.trim()) reasoningParts.push(inner.trim());
    return '';
  });

  // Match still-streaming unclosed <think> or <thought>
  const openMatch = text.match(/<(think|thought)>([\s\S]*)$/i);
  if (openMatch) {
    isThinkingOpen = true;
    const partial = openMatch[2];
    if (partial) reasoningParts.push(partial);
    text = text.slice(0, openMatch.index);
  }

  return {
    reasoning: reasoningParts.join('\n\n').trim(),
    content: text.trimStart(),
    isThinkingOpen,
  };
}

/**
 * Protects code blocks/inline code, renders KaTeX math expressions, then parses Markdown + sanitizes.
 */
export function renderMarkdownSafe(source = '') {
  if (!source) return '';

  const mathPlaceholders = [];
  const codePlaceholders = [];

  // 1. Temporarily protect fenced code blocks and inline code from math regex
  let processed = String(source).replace(/(```[\s\S]*?```|`[^`\n]+`)/g, (match) => {
    const idx = codePlaceholders.push(match) - 1;
    return `@@CODE_BLOCK_${idx}@@`;
  });

  const renderMath = (expr, displayMode) => {
    try {
      const rendered = katex.renderToString(expr.trim(), {
        displayMode,
        throwOnError: false,
        strict: false,
      });
      const idx = mathPlaceholders.push(rendered) - 1;
      return displayMode ? `\n@@MATH_BLOCK_${idx}@@\n` : `@@MATH_INLINE_${idx}@@`;
    } catch {
      return displayMode ? `$$${expr}$$` : `$${expr}$`;
    }
  };

  // 2. Display math: $$...$$ and \[...\]
  processed = processed.replace(/\$\$([\s\S]+?)\$\$/g, (_, expr) => renderMath(expr, true));
  processed = processed.replace(/\\\[([\s\S]+?)\\\]/g, (_, expr) => renderMath(expr, true));

  // 3. Inline math: \(...\) and $...$ (avoid matching currency like $100)
  processed = processed.replace(/\\\((.+?)\\\)/g, (_, expr) => renderMath(expr, false));
  processed = processed.replace(/(^|[^\\$])\$([^\s$][^$\n]*?[^\s$]|[^\s$\\$])\$(?!\d)/g, (m, pre, expr) => {
    return `${pre}${renderMath(expr, false)}`;
  });

  // 4. Restore code blocks
  processed = processed.replace(/@@CODE_BLOCK_(\d+)@@/g, (_, idx) => codePlaceholders[Number(idx)] ?? '');

  // 5. Parse Markdown
  let html = marked.parse(processed);

  // 6. Restore KaTeX HTML
  html = html.replace(/<p>@@MATH_BLOCK_(\d+)@@<\/p>/g, (_, idx) => mathPlaceholders[Number(idx)] ?? '');
  html = html.replace(/@@MATH_BLOCK_(\d+)@@/g, (_, idx) => mathPlaceholders[Number(idx)] ?? '');
  html = html.replace(/@@MATH_INLINE_(\d+)@@/g, (_, idx) => mathPlaceholders[Number(idx)] ?? '');

  // 7. Sanitize via DOMPurify (preserving KaTeX MathML/classes/styles & safe copy button data attr)
  return DOMPurify.sanitize(html, {
    USE_PROFILES: { html: true, mathMl: true, svg: true },
    ADD_ATTR: ['target', 'rel', 'data-copy-code'],
    FORBID_TAGS: ['script', 'iframe', 'object', 'embed', 'form', 'input', 'textarea', 'style'],
  });
}

/**
 * Helper to insert sanitized HTML into a container safely.
 */
export function setSafeMarkdownHTML(el, markdownText) {
  el.innerHTML = renderMarkdownSafe(markdownText);
}

export { escapeHtml };
