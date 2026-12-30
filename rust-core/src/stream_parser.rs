//! Stateful incremental parser for inline `<think>...</think>` blocks across arbitrary SSE chunks.

use serde::Serialize;

#[derive(Debug, Default, Clone, Serialize)]
pub struct ParsedStreamState {
    pub content: String,
    pub thinking: String,
    pub inside_think: bool,
}

#[derive(Debug, Default)]
pub struct ThinkStreamParser {
    content_buf: String,
    thinking_buf: String,
    tag_buf: String,
    inside_think: bool,
}

impl ThinkStreamParser {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn append_reasoning(&mut self, delta: &str) {
        if !delta.is_empty() {
            self.thinking_buf.push_str(delta);
        }
    }

    pub fn append_content(&mut self, delta: &str) {
        if delta.is_empty() {
            return;
        }
        self.tag_buf.push_str(delta);
        while !self.tag_buf.is_empty() {
            if !self.inside_think {
                if let Some(open_idx) = self.tag_buf.find("<think>") {
                    if open_idx > 0 {
                        self.content_buf.push_str(&self.tag_buf[..open_idx]);
                    }
                    self.tag_buf.drain(..open_idx + "<think>".len());
                    self.inside_think = true;
                } else {
                    let keep = trailing_partial_tag_len(&self.tag_buf, "<think>");
                    let flush_len = self.tag_buf.len() - keep;
                    if flush_len > 0 {
                        self.content_buf.push_str(&self.tag_buf[..flush_len]);
                        self.tag_buf.drain(..flush_len);
                    }
                    break;
                }
            } else if let Some(close_idx) = self.tag_buf.find("</think>") {
                if close_idx > 0 {
                    self.thinking_buf.push_str(&self.tag_buf[..close_idx]);
                }
                self.tag_buf.drain(..close_idx + "</think>".len());
                self.inside_think = false;
            } else {
                let keep = trailing_partial_tag_len(&self.tag_buf, "</think>");
                let flush_len = self.tag_buf.len() - keep;
                if flush_len > 0 {
                    self.thinking_buf.push_str(&self.tag_buf[..flush_len]);
                    self.tag_buf.drain(..flush_len);
                }
                break;
            }
        }
    }

    pub fn flush(&mut self) {
        if !self.tag_buf.is_empty() {
            if self.inside_think {
                self.thinking_buf.push_str(&self.tag_buf);
            } else {
                self.content_buf.push_str(&self.tag_buf);
            }
            self.tag_buf.clear();
        }
    }

    pub fn snapshot(&self) -> ParsedStreamState {
        ParsedStreamState {
            content: self.content_buf.clone(),
            thinking: self.thinking_buf.clone(),
            inside_think: self.inside_think,
        }
    }
}

/// Parse an entire text containing optional `<think>...</think>` tags in one shot.
pub fn split_think_once(raw: &str) -> ParsedStreamState {
    let mut p = ThinkStreamParser::new();
    p.append_content(raw);
    p.flush();
    p.snapshot()
}

pub fn trailing_partial_tag_len(buf: &str, tag: &str) -> usize {
    let b = buf.as_bytes();
    let t = tag.as_bytes();
    let max_check = b.len().min(t.len().saturating_sub(1));
    for len in (1..=max_check).rev() {
        if &b[b.len() - len..] == &t[..len] {
            return len;
        }
    }
    0
}
