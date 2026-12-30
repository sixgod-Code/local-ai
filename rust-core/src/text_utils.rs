//! High-speed URL normalization, Markdown code extraction, and conversation search utilities.

/// Normalize an OpenAI-compatible base URL into canonical `.../v1` form.
pub fn normalize_base_url(raw: &str) -> String {
    let mut u = raw.trim().trim_end_matches('/').to_string();
    if u.is_empty() {
        return String::new();
    }
    let suffixes = [
        "/chat/completions",
        "/completions",
        "/models",
        "/audio/transcriptions",
        "/audio/speech",
    ];
    let lower = u.to_ascii_lowercase();
    for suffix in suffixes {
        if lower.ends_with(suffix) {
            let cut = u.len() - suffix.len();
            u.truncate(cut);
            u = u.trim_end_matches('/').to_string();
            break;
        }
    }
    let lower_after = u.to_ascii_lowercase();
    if lower_after.ends_with("/v1") || lower_after.ends_with("/v1beta") {
        u
    } else {
        format!("{u}/v1")
    }
}

/// Extract all fenced code blocks from Markdown text joined by double newlines.
pub fn extract_code_blocks(raw: &str) -> String {
    let mut blocks = Vec::new();
    let mut rest = raw;
    while let Some(start) = rest.find("```") {
        let after_open = &rest[start + 3..];
        let body_start = match after_open.find('\n') {
            Some(nl) => nl + 1,
            None => break,
        };
        let after_header = &after_open[body_start..];
        if let Some(end) = after_header.find("```") {
            let code = after_header[..end].trim_end();
            if !code.is_empty() {
                blocks.push(code.to_string());
            }
            rest = &after_header[end + 3..];
        } else {
            let code = after_header.trim_end();
            if !code.is_empty() {
                blocks.push(code.to_string());
            }
            break;
        }
    }
    blocks.join("\n\n")
}

/// Case-insensitive multi-keyword substring match (all whitespace-separated terms must match).
pub fn matches_search_query(haystack: &str, query: &str) -> bool {
    let q = query.trim().to_lowercase();
    if q.is_empty() {
        return true;
    }
    let h = haystack.to_lowercase();
    q.split_whitespace().all(|term| h.contains(term))
}
