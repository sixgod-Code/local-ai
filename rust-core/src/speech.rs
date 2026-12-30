//! Low-latency incremental multi-language sentence splitter & speech sanitizer for offline TTS.

/// Clean Markdown/URL/code clutter from a sentence before sending to TTS.
pub fn clean_for_speech(raw: &str) -> String {
    let mut text = strip_code_fences(raw);
    text = replace_markdown_links(&text);
    text = replace_urls(&text);
    text = strip_inline_code_ticks(&text);
    text = strip_list_prefixes(&text);

    let mut cleaned = String::with_capacity(text.len());
    let mut last_space = true;
    for ch in text.chars() {
        if matches!(ch, '*' | '_' | '#' | '~' | '>' | '|' | '`') {
            continue;
        }
        if ch.is_whitespace() {
            if !last_space {
                cleaned.push(' ');
                last_space = true;
            }
        } else {
            cleaned.push(ch);
            last_space = false;
        }
    }
    let trimmed = cleaned.trim().to_string();
    let has_meaningful = trimmed
        .chars()
        .any(|c| c.is_alphanumeric() || ('\u{4E00}'..='\u{9FFF}').contains(&c));
    if has_meaningful {
        trimmed
    } else {
        String::new()
    }
}

/// Split streaming text into speakable sentences starting from `consumed_byte_offset`.
/// Returns `(sentences, new_consumed_byte_offset, inside_code_fence, emitted_code_notice)`.
pub fn feed_sentences(
    full: &str,
    consumed_offset: usize,
    mut inside_code_fence: bool,
    mut emitted_code_notice: bool,
    flush_tail: bool,
) -> (Vec<String>, usize, bool, bool) {
    let mut results = Vec::new();
    let mut cursor = consumed_offset.min(full.len());
    while cursor > 0 && !full.is_char_boundary(cursor) {
        cursor -= 1;
    }

    while cursor < full.len() {
        let rest = &full[cursor..];
        let fence_rel = rest.find("```");

        if inside_code_fence {
            if let Some(rel) = fence_rel {
                inside_code_fence = false;
                let after = cursor + rel + 3;
                cursor = match full[after..].find('\n') {
                    Some(nl) => after + nl + 1,
                    None => full.len(),
                };
                continue;
            } else {
                cursor = full.len();
                break;
            }
        } else if fence_rel == Some(0) {
            inside_code_fence = true;
            if !emitted_code_notice {
                emitted_code_notice = true;
                results.push("代码片段已保存到聊天记录中。".to_string());
            }
            let after = cursor + 3;
            cursor = match full[after..].find('\n') {
                Some(nl) => after + nl + 1,
                None => full.len(),
            };
            continue;
        }

        let end_bound = match fence_rel {
            Some(rel) if rel > 0 => cursor + rel,
            _ => full.len(),
        };
        let slice = &full[cursor..end_bound];

        if let Some(split_byte_end) = find_split_byte_end(slice) {
            let raw_sentence = &slice[..split_byte_end];
            cursor += split_byte_end;
            let cleaned = clean_for_speech(raw_sentence);
            if !cleaned.is_empty() {
                results.push(cleaned);
            }
        } else if let Some(rel) = fence_rel {
            if rel > 0 {
                let cleaned = clean_for_speech(slice);
                if !cleaned.is_empty() {
                    results.push(cleaned);
                }
                cursor += rel;
                continue;
            }
            break;
        } else {
            break;
        }
    }

    if flush_tail && !inside_code_fence && cursor < full.len() {
        let cleaned = clean_for_speech(&full[cursor..]);
        cursor = full.len();
        if !cleaned.is_empty() {
            results.push(cleaned);
        }
    }

    (results, cursor, inside_code_fence, emitted_code_notice)
}

fn find_split_byte_end(s: &str) -> Option<usize> {
    let chars: Vec<(usize, char)> = s.char_indices().collect();
    for (idx, &(byte_pos, ch)) in chars.iter().enumerate() {
        let end_pos = byte_pos + ch.len_utf8();
        if matches!(ch, '。' | '！' | '？' | '\n') && (idx >= 2 || ch == '\n') {
            return Some(end_pos);
        }
        if matches!(ch, '!' | '?' | '.') && idx >= 6 {
            let prev_digit = idx > 0 && chars[idx - 1].1.is_ascii_digit();
            let next_digit = idx + 1 < chars.len() && chars[idx + 1].1.is_ascii_digit();
            if !(ch == '.' && (prev_digit || next_digit)) {
                return Some(end_pos);
            }
        }
        if idx >= 34 && matches!(ch, '，' | '；' | ',' | ';' | '：') {
            return Some(end_pos);
        }
    }
    if chars.len() >= 90 {
        let (byte_pos, ch) = chars[89];
        return Some(byte_pos + ch.len_utf8());
    }
    None
}

fn strip_code_fences(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(start) = rest.find("```") {
        out.push_str(&rest[..start]);
        out.push(' ');
        let after = &rest[start + 3..];
        if let Some(end) = after.find("```") {
            rest = &after[end + 3..];
        } else {
            return out;
        }
    }
    out.push_str(rest);
    out
}

fn replace_markdown_links(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut i = 0;
    let bytes = raw.as_bytes();
    while i < bytes.len() {
        if bytes[i] == b'[' {
            if let Some(close_bracket) = raw[i + 1..].find(']') {
                let label_end = i + 1 + close_bracket;
                if label_end + 1 < bytes.len() && bytes[label_end + 1] == b'(' {
                    if let Some(close_paren) = raw[label_end + 2..].find(')') {
                        out.push_str(&raw[i + 1..label_end]);
                        i = label_end + 2 + close_paren + 1;
                        continue;
                    }
                }
            }
        }
        let ch = raw[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn replace_urls(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for part in raw.split(' ') {
        if !out.is_empty() {
            out.push(' ');
        }
        if part.starts_with("http://") || part.starts_with("https://") {
            out.push_str("链接");
        } else {
            out.push_str(part);
        }
    }
    out
}

fn strip_inline_code_ticks(raw: &str) -> String {
    raw.replace('`', "")
}

fn strip_list_prefixes(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for (idx, line) in raw.lines().enumerate() {
        if idx > 0 {
            out.push(' ');
        }
        let t = line.trim_start();
        if let Some(stripped) = t.strip_prefix("- ").or_else(|| t.strip_prefix("• ")) {
            out.push_str(stripped);
        } else {
            // Strip numbered list prefix like "1. "
            let digits = t.bytes().take_while(|b| b.is_ascii_digit()).count();
            if digits > 0 && t[digits..].starts_with(". ") {
                out.push_str(&t[digits + 2..]);
            } else {
                out.push_str(t);
            }
        }
    }
    out
}
