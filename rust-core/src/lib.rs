//! Local AI Native Rust Core Engine + Android JNI Bridge.

pub mod dsp;
pub mod speech;
pub mod stream_parser;
pub mod text_utils;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jfloat, jint, jstring};
use jni::JNIEnv;
use serde::Serialize;

#[derive(Serialize)]
struct FeedResultJson {
    sentences: Vec<String>,
    consumed: usize,
    inside_code_fence: bool,
    emitted_code_notice: bool,
}

fn jstr_to_string(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s).map(|v| v.into()).unwrap_or_default()
}

fn string_to_jstr(env: &mut JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|v| v.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeVersion(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    string_to_jstr(&mut env, concat!("localai-rust-core ", env!("CARGO_PKG_VERSION")))
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeNormalizeBaseUrl(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let input = jstr_to_string(&mut env, raw);
    let out = text_utils::normalize_base_url(&input);
    string_to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeExtractCodeBlocks(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let input = jstr_to_string(&mut env, raw);
    let out = text_utils::extract_code_blocks(&input);
    string_to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeSplitThinkJson(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let input = jstr_to_string(&mut env, raw);
    let state = stream_parser::split_think_once(&input);
    let json = serde_json::to_string(&state).unwrap_or_else(|_| "{}".to_string());
    string_to_jstr(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeCleanForSpeech(
    mut env: JNIEnv,
    _class: JClass,
    raw: JString,
) -> jstring {
    let input = jstr_to_string(&mut env, raw);
    let out = speech::clean_for_speech(&input);
    string_to_jstr(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeFeedSentencesJson(
    mut env: JNIEnv,
    _class: JClass,
    full_text: JString,
    consumed_bytes: jint,
    inside_code_fence: jboolean,
    emitted_code_notice: jboolean,
    flush_tail: jboolean,
) -> jstring {
    let input = jstr_to_string(&mut env, full_text);
    let (sentences, consumed, inside, noticed) = speech::feed_sentences(
        &input,
        consumed_bytes.max(0) as usize,
        inside_code_fence != 0,
        emitted_code_notice != 0,
        flush_tail != 0,
    );
    let payload = FeedResultJson {
        sentences,
        consumed,
        inside_code_fence: inside,
        emitted_code_notice: noticed,
    };
    let json = serde_json::to_string(&payload).unwrap_or_else(|_| "{}".to_string());
    string_to_jstr(&mut env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativePcm16Rms(
    env: JNIEnv,
    _class: JClass,
    pcm: JByteArray,
    length: jint,
) -> jfloat {
    let bytes = match env.convert_byte_array(&pcm) {
        Ok(b) => b,
        Err(_) => return 0.0,
    };
    let len = (length.max(0) as usize).min(bytes.len());
    dsp::pcm16_rms(&bytes[..len])
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeApplySoftGain<'a>(
    env: JNIEnv<'a>,
    _class: JClass<'a>,
    pcm: JByteArray<'a>,
    gain: jfloat,
) -> JByteArray<'a> {
    let mut bytes = match env.convert_byte_array(&pcm) {
        Ok(b) => b,
        Err(_) => return pcm,
    };
    let _ = dsp::apply_soft_gain_in_place(&mut bytes, gain);
    env.byte_array_from_slice(&bytes).unwrap_or(pcm)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeWrapPcm16ToWav<'a>(
    env: JNIEnv<'a>,
    _class: JClass<'a>,
    pcm: JByteArray<'a>,
    sample_rate: jint,
    channels: jint,
) -> JByteArray<'a> {
    let bytes = match env.convert_byte_array(&pcm) {
        Ok(b) => b,
        Err(_) => return pcm,
    };
    let wav = dsp::wrap_pcm16_to_wav(&bytes, sample_rate.max(8000) as u32, channels.clamp(1, 2) as u16);
    env.byte_array_from_slice(&wav).unwrap_or(pcm)
}

#[no_mangle]
pub extern "system" fn Java_com_sixgod_localai_core_RustCore_nativeMatchesSearch(
    mut env: JNIEnv,
    _class: JClass,
    haystack: JString,
    query: JString,
) -> jboolean {
    let h = jstr_to_string(&mut env, haystack);
    let q = jstr_to_string(&mut env, query);
    if text_utils::matches_search_query(&h, &q) {
        1
    } else {
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_normalize_base_url_variants() {
        assert_eq!(
            text_utils::normalize_base_url("http://192.168.1.10:11434"),
            "http://192.168.1.10:11434/v1"
        );
        assert_eq!(
            text_utils::normalize_base_url("https://example.com/v1/chat/completions/"),
            "https://example.com/v1"
        );
        assert_eq!(
            text_utils::normalize_base_url("https://example.com/v1/models"),
            "https://example.com/v1"
        );
        assert_eq!(
            text_utils::normalize_base_url("https://example.com/v1beta/"),
            "https://example.com/v1beta"
        );
    }

    #[test]
    fn test_think_stream_parser_split_chunks() {
        let mut p = stream_parser::ThinkStreamParser::new();
        p.append_content("前导<thi");
        p.append_content("nk>思考内容1");
        p.append_content("，继续</th");
        p.append_content("ink>正式回答");
        p.flush();
        let s = p.snapshot();
        assert_eq!(s.thinking, "思考内容1，继续");
        assert_eq!(s.content, "前导正式回答");
        assert!(!s.inside_think);
    }

    #[test]
    fn test_think_stream_parser_unclosed() {
        let s = stream_parser::split_think_once("<think>还在想");
        assert_eq!(s.thinking, "还在想");
        assert_eq!(s.content, "");
        assert!(s.inside_think);
    }

    #[test]
    fn test_sentence_splitter_streaming_and_code() {
        let full = "你好呀！这是第一句。\n```rust\nfn main() {}\n```\n看这里 3.14 很好用。";
        let (s1, off, inside, noticed) = speech::feed_sentences(full, 0, false, false, true);
        assert!(!inside);
        assert!(noticed);
        assert_eq!(off, full.len());
        assert_eq!(s1[0], "你好呀！");
        assert_eq!(s1[1], "这是第一句。");
        assert_eq!(s1[2], "代码片段已保存到聊天记录中。");
        assert_eq!(s1[3], "看这里 3.14 很好用。");
    }

    #[test]
    fn test_clean_for_speech() {
        let cleaned = speech::clean_for_speech("**重点**：查看 [官方文档](https://example.com) 或 https://a.b `code`");
        assert!(cleaned.contains("重点"));
        assert!(cleaned.contains("官方文档"));
        assert!(cleaned.contains("链接"));
        assert!(!cleaned.contains("**"));
        assert!(!cleaned.contains("https://"));
    }

    #[test]
    fn test_audio_dsp_rms_gain_and_wav() {
        let mut pcm = Vec::new();
        for _ in 0..320 {
            pcm.extend_from_slice(&16384i16.to_le_bytes());
        }
        let rms_before = dsp::pcm16_rms(&pcm);
        assert!((rms_before - 0.5).abs() < 0.01);

        let rms_after = dsp::apply_soft_gain_in_place(&mut pcm, 2.2);
        assert!(rms_after > rms_before && rms_after <= 1.0);

        let wav = dsp::wrap_pcm16_to_wav(&pcm, 16000, 1);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        let parsed = dsp::parse_wav_header(&wav).expect("valid wav");
        assert_eq!(parsed, (16000, 1, 44, pcm.len()));
    }

    #[test]
    fn test_extract_code_blocks_and_search() {
        let md = "说明\n```python\nprint(1)\n```\n中间\n```bash\necho hi\n```";
        assert_eq!(text_utils::extract_code_blocks(md), "print(1)\n\necho hi");
        assert!(text_utils::matches_search_query("部署 Local AI 到 OPPO", "local oppo"));
        assert!(!text_utils::matches_search_query("部署 Local AI", "iphone"));
    }
}
