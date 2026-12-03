//! Post-session speech analysis (spec `docs/v1.4.0-spec.md` §3–§6).
//!
//! Everything here runs after a session has been saved, off the UI thread. Audio never touches the
//! disk: the webview keeps the per-turn PCM16 buffers in memory and hands them over as base64 in the
//! analysis request. Each capability is optional and every failure degrades to a per-turn error so
//! one bad provider can never take down the whole report.

use crate::sessions::now_ms;
use crate::settings::Settings;
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::sync::Mutex;
use std::time::Duration;
use tauri::Emitter;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const READ_TIMEOUT: Duration = Duration::from_secs(30);
const DEFAULT_SAMPLE_RATE: u32 = 16_000;
const MAX_ERROR_CHARS: usize = 240;
const AZURE_MAX_AUDIO_MS: i64 = 30_000;

// ---------------------------------------------------------------- data model (spec §7)

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct AnalysisIssue {
    pub turn: i32,
    pub original: String,
    pub corrected: String,
    /// `tense|article|preposition|word_choice|agreement|spelling|other`
    #[serde(rename = "type")]
    pub issue_type: String,
    pub explanation: String,
    /// 1 = minor suggestion, 2 = clear mistake, 3 = affects understanding
    pub severity: i32,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct WordScore {
    pub word: String,
    pub score: f64,
    /// `None|Mispronunciation|Omission|Insertion`
    pub error_type: String,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct PronScore {
    pub provider: String,
    pub overall: f64,
    pub accuracy: f64,
    pub fluency: f64,
    pub completeness: f64,
    pub words: Vec<WordScore>,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct TurnAnalysis {
    pub turn: i32,
    pub text: String,
    pub asr_text: Option<String>,
    pub grammar: Vec<AnalysisIssue>,
    pub pron: Option<PronScore>,
    pub duration_ms: i64,
    pub wpm: i32,
    pub unit: String,
    pub pause_count: i32,
    pub pause_ms: i64,
    pub filler_count: i32,
    pub asr_error: Option<String>,
    pub pron_error: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct AnalysisReport {
    /// `done` | `partial` | `off`
    pub status: String,
    pub created_at: i64,
    pub turns: Vec<TurnAnalysis>,
    pub summary: Option<String>,
    /// Grammar runs as one batch request, so its failure cannot be attached to a single turn.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub grammar_error: Option<String>,
}

/// One user turn handed over by the webview.
#[derive(Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase", default)]
pub struct TurnInput {
    pub turn: i32,
    pub text: String,
    /// base64 of the raw little-endian PCM16 samples (mono, 16 kHz)
    pub pcm_base64: String,
    pub sample_rate: u32,
}

// ---------------------------------------------------------------- public entry point

fn provider_of(settings: &Settings) -> &'static str {
    match settings.pron_provider.trim().to_ascii_lowercase().as_str() {
        "azure" => "azure",
        "aliyun" => "aliyun",
        _ => "off",
    }
}

fn asr_ready(settings: &Settings) -> bool {
    settings.asr_enabled
        && !settings.asr_endpoint.trim().is_empty()
        && !effective_asr_key(settings).is_empty()
}

fn effective_asr_key(settings: &Settings) -> String {
    let key = settings.asr_key.trim();
    if key.is_empty() {
        settings.api_key.trim().to_string()
    } else {
        key.to_string()
    }
}

fn grammar_ready(settings: &Settings) -> bool {
    settings.grammar_enabled
        && !settings.text_endpoint.trim().is_empty()
        && !settings.text_model.trim().is_empty()
        && !settings.api_key.trim().is_empty()
}

fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(CONNECT_TIMEOUT)
        .timeout_read(READ_TIMEOUT)
        .timeout_write(READ_TIMEOUT)
        .build()
}

/// Runs the full analysis pipeline. Never returns `Err`: per-capability failures become fields of
/// the report so the UI can explain them (spec §5.3 / §9).
pub fn run(
    app: &tauri::AppHandle,
    session_id: &str,
    language: &str,
    turns: Vec<TurnInput>,
) -> AnalysisReport {
    let settings = crate::settings::load(app);
    let mut report = AnalysisReport {
        status: "off".into(),
        created_at: now_ms(),
        turns: Vec::new(),
        summary: None,
        grammar_error: None,
    };

    let asr_on = asr_ready(&settings);
    let grammar_on = grammar_ready(&settings);
    let provider = provider_of(&settings);
    let pron_on = provider != "off"
        && ((provider == "azure" && !settings.azure_key.trim().is_empty())
            || (provider == "aliyun"
                && !settings.aliyun_app_key.trim().is_empty()
                && !settings.aliyun_access_key_id.trim().is_empty()
                && !settings.aliyun_access_key_secret.trim().is_empty()));
    // A capability the user switched on but left half-configured must still explain itself instead
    // of silently producing no result (spec §5.3 / §9).
    let asr_selected = settings.asr_enabled;
    let grammar_selected = settings.grammar_enabled;
    let pron_selected = provider != "off";
    if !asr_selected && !grammar_selected && !pron_selected {
        // Nothing configured: no network call at all (spec §9 first acceptance bullet).
        return report;
    }

    let http = agent();
    let total = turns.len().max(1);
    let mut any_error = false;
    let mut any_success = false;

    for (index, input) in turns.iter().enumerate() {
        emit_progress(app, session_id, "turn", index + 1, total);
        let pcm = decode_pcm(&input.pcm_base64);
        let sample_rate = if input.sample_rate >= 8_000 {
            input.sample_rate
        } else {
            DEFAULT_SAMPLE_RATE
        };
        let wav = pcm
            .as_ref()
            .map(|samples| wav_bytes(samples, sample_rate))
            .unwrap_or_default();
        let mut text = input.text.trim().to_string();

        let (mut asr_text, mut asr_error) = (None, None);
        if asr_selected {
            if !asr_on {
                asr_error = Some("ASR is enabled but its endpoint or key is not configured".into());
                any_error = true;
            } else if !wav.is_empty() {
                // Turns the user typed have no audio: the realtime transcript is already exact, so
                // there is nothing to re-transcribe (and no reason to send a request for them).
                match transcribe(&http, &settings, &wav, language) {
                    Ok(value) => {
                        // An empty ASR answer would silently wipe the reference text, so treat it
                        // as an error and keep the realtime transcript (spec §3 failure handling).
                        if value.trim().is_empty() {
                            asr_error = Some("empty_transcript".into());
                            any_error = true;
                        } else {
                            text = value.clone();
                            asr_text = Some(value);
                            any_success = true;
                        }
                    }
                    Err(error) => {
                        asr_error = Some(error);
                        any_error = true;
                    }
                }
            }
        }

        let (duration_ms, wpm, unit, pause_count, pause_ms, filler_count) = match &pcm {
            Some(samples) if !samples.is_empty() => fluency(samples, sample_rate, &text),
            _ => (0, 0, unit_for(&text).to_string(), 0, 0, filler_count(&text)),
        };

        let mut pron = None;
        let mut pron_error = None;
        if pron_selected {
            if !pron_on {
                pron_error = Some(format!(
                    "{provider} pronunciation is selected but its credentials are not configured"
                ));
                any_error = true;
            } else if text.is_empty() {
                pron_error = Some("no_reference_text".into());
                any_error = true;
            } else if wav.is_empty() {
                pron_error = Some("no_audio".into());
                any_error = true;
            } else {
                let result = if provider == "azure" {
                    azure_assess(&http, &settings, &wav, duration_ms, &text, language)
                } else {
                    aliyun_assess(&settings, &wav, &text)
                };
                match result {
                    Ok(score) => {
                        pron = Some(score);
                        any_success = true;
                    }
                    Err(error) => {
                        pron_error = Some(error);
                        any_error = true;
                    }
                }
            }
        }

        report.turns.push(TurnAnalysis {
            turn: if input.turn > 0 {
                input.turn
            } else {
                index as i32 + 1
            },
            text,
            asr_text,
            grammar: Vec::new(),
            pron,
            duration_ms,
            wpm,
            unit,
            pause_count,
            pause_ms,
            filler_count,
            asr_error,
            pron_error,
        });
    }

    if grammar_selected {
        if !grammar_on {
            report.grammar_error = Some(
                "Grammar check is enabled but the text endpoint, model or API key is missing".into(),
            );
            any_error = true;
        } else if !report.turns.is_empty() {
            emit_progress(app, session_id, "grammar", total, total);
            let utterances: Vec<String> = report.turns.iter().map(|t| t.text.clone()).collect();
            match grammar_check(&http, &settings, &utterances) {
                Ok(issues) => {
                    for issue in issues {
                        let index = issue.turn.max(1) as usize - 1;
                        if let Some(turn) = report.turns.get_mut(index) {
                            turn.grammar.push(issue);
                        }
                    }
                    any_success = true;
                }
                Err(error) => {
                    report.grammar_error = Some(error);
                    any_error = true;
                }
            }
        }
    }

    report.status = if any_error {
        "partial".into()
    } else if any_success {
        "done".into()
    } else {
        "partial".into()
    };
    report
}

fn emit_progress(app: &tauri::AppHandle, session_id: &str, stage: &str, done: usize, total: usize) {
    let _ = app.emit(
        "analysis-progress",
        json!({
            "sessionId": session_id,
            "stage": stage,
            "done": done,
            "total": total
        }),
    );
}

fn truncate(text: &str, max: usize) -> String {
    let cleaned = text.replace(['\r', '\n'], " ");
    let mut out: String = cleaned.chars().take(max).collect();
    if cleaned.chars().count() > max {
        out.push('…');
    }
    out
}

fn http_error(code: u16, body: &str) -> String {
    format!("HTTP {code}: {}", truncate(body, MAX_ERROR_CHARS))
}

// ---------------------------------------------------------------- PCM / WAV

fn decode_pcm(base64_text: &str) -> Option<Vec<i16>> {
    let trimmed = base64_text.trim();
    if trimmed.is_empty() {
        return Some(Vec::new());
    }
    let bytes = B64.decode(trimmed).ok()?;
    let samples: Vec<i16> = bytes
        .chunks_exact(2)
        .map(|chunk| i16::from_le_bytes([chunk[0], chunk[1]]))
        .collect();
    Some(samples)
}

/// 16-bit mono PCM WAV header + samples (spec §3: `speech.wav`, 16 kHz mono 16 bit).
fn wav_bytes(samples: &[i16], sample_rate: u32) -> Vec<u8> {
    let data_len = (samples.len() * 2) as u32;
    let mut out = Vec::with_capacity(44 + data_len as usize);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM
    out.extend_from_slice(&1u16.to_le_bytes()); // mono
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&(sample_rate * 2).to_le_bytes()); // byte rate
    out.extend_from_slice(&2u16.to_le_bytes()); // block align
    out.extend_from_slice(&16u16.to_le_bytes()); // bits per sample
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    for sample in samples {
        out.extend_from_slice(&sample.to_le_bytes());
    }
    out
}

// ---------------------------------------------------------------- ASR (spec §3)

/// Accepts either a full `/audio/transcriptions` URL or a bare base (spec §2).
fn asr_url(endpoint: &str) -> String {
    let trimmed = endpoint.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return String::new();
    }
    if trimmed.ends_with("/audio/transcriptions") {
        trimmed.to_string()
    } else {
        format!("{trimmed}/audio/transcriptions")
    }
}

fn asr_language(language: &str) -> Option<String> {
    let code = language.trim().to_ascii_lowercase();
    if code.is_empty() || code == "auto" {
        return None;
    }
    if code.len() <= 8
        && code
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-')
    {
        Some(code)
    } else {
        None
    }
}

fn multipart_field(body: &mut Vec<u8>, boundary: &str, name: &str, value: &str) {
    body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
    body.extend_from_slice(
        format!("Content-Disposition: form-data; name=\"{name}\"\r\n\r\n").as_bytes(),
    );
    body.extend_from_slice(value.as_bytes());
    body.extend_from_slice(b"\r\n");
}

fn multipart_file(body: &mut Vec<u8>, boundary: &str, name: &str, filename: &str, mime: &str, data: &[u8]) {
    body.extend_from_slice(format!("--{boundary}\r\n").as_bytes());
    body.extend_from_slice(
        format!(
            "Content-Disposition: form-data; name=\"{name}\"; filename=\"{filename}\"\r\n"
        )
        .as_bytes(),
    );
    body.extend_from_slice(format!("Content-Type: {mime}\r\n\r\n").as_bytes());
    body.extend_from_slice(data);
    body.extend_from_slice(b"\r\n");
}

/// `POST {asrEndpoint}` multipart (spec §3). Returns the transcript text.
pub fn transcribe(
    http: &ureq::Agent,
    settings: &Settings,
    wav: &[u8],
    language: &str,
) -> Result<String, String> {
    let endpoint = asr_url(&settings.asr_endpoint);
    if endpoint.is_empty() {
        return Err("asr endpoint is not configured".into());
    }
    let key = effective_asr_key(settings);
    if key.is_empty() {
        return Err("no API key for ASR".into());
    }
    let model = if settings.asr_model.trim().is_empty() {
        "whisper-1"
    } else {
        settings.asr_model.trim()
    };
    let boundary = format!("----SpkPrac{}", now_ms());
    let mut body: Vec<u8> = Vec::with_capacity(wav.len() + 1024);
    multipart_file(&mut body, &boundary, "file", "speech.wav", "audio/wav", wav);
    multipart_field(&mut body, &boundary, "model", model);
    multipart_field(&mut body, &boundary, "response_format", "json");
    if let Some(code) = asr_language(language) {
        multipart_field(&mut body, &boundary, "language", &code);
    }
    body.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());

    let response = http
        .post(&endpoint)
        .set("Authorization", &format!("Bearer {key}"))
        .set(
            "Content-Type",
            &format!("multipart/form-data; boundary={boundary}"),
        )
        .send_bytes(&body);

    let value: Value = match response {
        Ok(resp) => resp
            .into_json()
            .map_err(|e| format!("invalid response: {e}"))?,
        Err(ureq::Error::Status(code, resp)) => {
            let body = resp.into_string().unwrap_or_default();
            return Err(http_error(code, &body));
        }
        Err(error) => return Err(truncate(&error.to_string(), MAX_ERROR_CHARS)),
    };
    value["text"]
        .as_str()
        .map(|text| text.trim().to_string())
        .ok_or_else(|| format!("unexpected response: {}", truncate(&value.to_string(), 160)))
}

// ---------------------------------------------------------------- grammar (spec §4)

fn strip_code_fences(raw: &str) -> String {
    let trimmed = raw.trim();
    if !trimmed.starts_with("```") {
        return trimmed.to_string();
    }
    let mut lines = trimmed.lines();
    lines.next(); // ```json
    let mut collected = Vec::new();
    for line in lines {
        if line.trim_start().starts_with("```") {
            break;
        }
        collected.push(line);
    }
    collected.join("\n")
}

/// Tolerant JSON extraction: whole string, code-fenced body, then the first balanced `{...}` block.
fn extract_json_object(raw: &str) -> Option<Value> {
    let cleaned = strip_code_fences(raw);
    if let Ok(value) = serde_json::from_str::<Value>(&cleaned) {
        if value.is_object() {
            return Some(value);
        }
    }
    let bytes: Vec<char> = cleaned.chars().collect();
    let start = bytes.iter().position(|c| *c == '{')?;
    let mut depth = 0i32;
    let mut in_string = false;
    let mut escaped = false;
    for (index, ch) in bytes.iter().enumerate().skip(start) {
        if in_string {
            if escaped {
                escaped = false;
            } else if *ch == '\\' {
                escaped = true;
            } else if *ch == '"' {
                in_string = false;
            }
            continue;
        }
        match ch {
            '"' => in_string = true,
            '{' => depth += 1,
            '}' => {
                depth -= 1;
                if depth == 0 {
                    let candidate: String = bytes[start..=index].iter().collect();
                    return serde_json::from_str::<Value>(&candidate)
                        .ok()
                        .filter(|value| value.is_object());
                }
            }
            _ => {}
        }
    }
    None
}

fn issue_type(raw: &str) -> String {
    let value = raw.trim().to_ascii_lowercase();
    const TYPES: [&str; 7] = [
        "tense",
        "article",
        "preposition",
        "word_choice",
        "agreement",
        "spelling",
        "other",
    ];
    if TYPES.contains(&value.as_str()) {
        value
    } else {
        "other".into()
    }
}

fn grammar_prompt(language: &str, utterances: &[String]) -> (String, String) {
    let ui = language.trim().to_ascii_lowercase();
    let explanation_lang = if ui == "en" { "English" } else { "Chinese (简体中文)" };
    let system = format!(
        "You are a strict but helpful spoken-language grammar checker. The user provides numbered \
         learner utterances. Report only real mistakes (grammar, articles, prepositions, word \
         choice, agreement, spelling). Reply with ONE JSON object and nothing else, in this exact \
         shape: {{\"issues\":[{{\"turn\":1,\"original\":\"...\",\"corrected\":\"...\",\
         \"type\":\"tense|article|preposition|word_choice|agreement|spelling|other\",\
         \"explanation\":\"...\",\"severity\":1}}]}}. severity: 1 = minor suggestion, \
         2 = clear mistake, 3 = affects understanding. Put the learner's original substring in \
         \"original\" and the fixed version in \"corrected\". Explanations must be written in \
         {explanation_lang}. If there are no mistakes return {{\"issues\":[]}}. Do not use markdown \
         fences or add any prose outside the JSON."
    );
    let list = utterances
        .iter()
        .enumerate()
        .map(|(index, text)| format!("[{}] {}", index + 1, text))
        .collect::<Vec<_>>()
        .join("\n");
    (system, format!("Learner utterances:\n{list}"))
}

/// One chat-completion request for the whole session (spec §4), returns issues with `turn` filled.
fn grammar_check(
    http: &ureq::Agent,
    settings: &Settings,
    utterances: &[String],
) -> Result<Vec<AnalysisIssue>, String> {
    let (system, user) = grammar_prompt(&settings.language, utterances);
    let payload = json!({
        "model": settings.text_model,
        "messages": [
            { "role": "system", "content": system },
            { "role": "user", "content": user }
        ],
        "temperature": 0.1,
        "max_tokens": 2000
    });
    let response = http
        .post(settings.text_endpoint.trim())
        .set("Authorization", &format!("Bearer {}", settings.api_key.trim()))
        .set("Content-Type", "application/json")
        .send_json(payload);
    let value: Value = match response {
        Ok(resp) => resp
            .into_json()
            .map_err(|e| format!("invalid response: {e}"))?,
        Err(ureq::Error::Status(code, resp)) => {
            let body = resp.into_string().unwrap_or_default();
            return Err(http_error(code, &body));
        }
        Err(error) => return Err(truncate(&error.to_string(), MAX_ERROR_CHARS)),
    };
    let content = value["choices"]
        .get(0)
        .and_then(|choice| choice.get("message"))
        .and_then(|message| message.get("content"))
        .and_then(|content| content.as_str())
        .ok_or_else(|| "empty response from model".to_string())?;
    let parsed = extract_json_object(content)
        .ok_or_else(|| format!("could not parse JSON: {}", truncate(content, 160)))?;
    let raw_issues = parsed["issues"]
        .as_array()
        .ok_or_else(|| "JSON has no issues array".to_string())?;
    let mut issues = Vec::new();
    for item in raw_issues {
        let turn = item["turn"].as_i64().unwrap_or(0) as i32;
        let original = item["original"].as_str().unwrap_or("").trim().to_string();
        let corrected = item["corrected"].as_str().unwrap_or("").trim().to_string();
        let explanation = item["explanation"].as_str().unwrap_or("").trim().to_string();
        if turn < 1 || original.is_empty() || corrected.is_empty() {
            continue;
        }
        let severity = item["severity"].as_i64().unwrap_or(1).clamp(1, 3) as i32;
        issues.push(AnalysisIssue {
            turn,
            original: truncate(&original, 240),
            corrected: truncate(&corrected, 240),
            issue_type: issue_type(item["type"].as_str().unwrap_or("other")),
            explanation: truncate(&explanation, 400),
            severity,
        });
    }
    Ok(issues)
}

// ---------------------------------------------------------------- Azure pronunciation (spec §5.1)

fn has_cjk(text: &str) -> bool {
    text.chars()
        .any(|c| matches!(c as u32, 0x3040..=0x30FF | 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xAC00..=0xD7AF))
}

fn azure_locale(language: &str, reference: &str) -> String {
    let code = language.trim().to_ascii_lowercase();
    let mapped = match code.as_str() {
        "en" => Some("en-US"),
        "zh" => Some("zh-CN"),
        "ja" => Some("ja-JP"),
        "ko" => Some("ko-KR"),
        "de" => Some("de-DE"),
        "fr" => Some("fr-FR"),
        "es" => Some("es-ES"),
        _ => None,
    };
    if let Some(locale) = mapped {
        return locale.to_string();
    }
    if code.is_empty() || code == "auto" {
        return if has_cjk(reference) {
            "zh-CN".into()
        } else {
            "en-US".into()
        };
    }
    format!("{code}-{}", code.to_uppercase())
}

fn score(value: &Value, key: &str) -> f64 {
    value[key].as_f64().unwrap_or(0.0)
}

fn azure_seed_assessment(reference: &str) -> String {
    json!({
        "ReferenceText": reference,
        "GradingSystem": "HundredMark",
        "Granularity": "Word",
        "Dimension": "Comprehensive",
        "EnableMiscue": false
    })
    .to_string()
}

fn azure_assess(
    http: &ureq::Agent,
    settings: &Settings,
    wav: &[u8],
    duration_ms: i64,
    reference: &str,
    language: &str,
) -> Result<PronScore, String> {
    if duration_ms > AZURE_MAX_AUDIO_MS {
        // Spec §5.1: never truncate and upload — record the reason and move on.
        return Err("audio_too_long".into());
    }
    let key = settings.azure_key.trim();
    if key.is_empty() {
        return Err("azure key is not configured".into());
    }
    let region = {
        let value = settings.azure_region.trim();
        if value.is_empty() {
            "eastasia"
        } else {
            value
        }
    };
    let locale = azure_locale(language, reference);
    let url = format!(
        "https://{region}.stt.speech.microsoft.com/speech/recognition/conversation/cognitiveservices/v1?language={locale}&format=detailed"
    );
    let header = B64.encode(azure_seed_assessment(reference));
    let response = http
        .post(&url)
        .set("Ocp-Apim-Subscription-Key", key)
        .set(
            "Content-Type",
            "audio/wav; codecs=audio/pcm; samplerate=16000",
        )
        .set("Pronunciation-Assessment", &header)
        .send_bytes(wav);
    let value: Value = match response {
        Ok(resp) => resp
            .into_json()
            .map_err(|e| format!("invalid response: {e}"))?,
        Err(ureq::Error::Status(code, resp)) => {
            let body = resp.into_string().unwrap_or_default();
            return Err(format!("azure {}", http_error(code, &body)));
        }
        Err(error) => return Err(format!("azure {}", truncate(&error.to_string(), MAX_ERROR_CHARS))),
    };
    let status = value["RecognitionStatus"].as_str().unwrap_or("");
    if status != "Success" {
        let detail = if status.is_empty() {
            truncate(&value.to_string(), 160)
        } else {
            status.to_string()
        };
        return Err(format!("azure recognition failed: {detail}"));
    }
    let best = value["NBest"]
        .as_array()
        .and_then(|best| best.first())
        .ok_or_else(|| "azure response has no NBest".to_string())?;
    let assessment = &best["PronunciationAssessment"];
    let words = best["Words"]
        .as_array()
        .map(|words| {
            words
                .iter()
                .map(|word| WordScore {
                    word: word["Word"].as_str().unwrap_or("").to_string(),
                    score: score(&word["PronunciationAssessment"], "AccuracyScore"),
                    error_type: word["PronunciationAssessment"]["ErrorType"]
                        .as_str()
                        .unwrap_or("None")
                        .to_string(),
                })
                .collect()
        })
        .unwrap_or_default();
    Ok(PronScore {
        provider: "azure".into(),
        overall: score(assessment, "PronScore"),
        accuracy: score(assessment, "AccuracyScore"),
        fluency: score(assessment, "FluencyScore"),
        completeness: score(assessment, "CompletenessScore"),
        words,
    })
}

// ---------------------------------------------------------------- Aliyun pronunciation (spec §5.2, experimental)

/// Cached NLS token: `(token, expire_unix_seconds)`.
static ALIYUN_TOKEN: Mutex<Option<(String, i64)>> = Mutex::new(None);

fn aliyun_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 3);
    for byte in input.bytes() {
        let ch = byte as char;
        if ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_' | '.' | '~') {
            out.push(ch);
        } else {
            out.push_str(&format!("%{byte:02X}"));
        }
    }
    out
}

// --- minimal SHA1 + HMAC-SHA1 (the RPC signature needs them and we may not add dependencies) ---

fn sha1(message: &[u8]) -> [u8; 20] {
    let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let mut data = message.to_vec();
    let bit_len = (message.len() as u64) * 8;
    data.push(0x80);
    while data.len() % 64 != 56 {
        data.push(0);
    }
    data.extend_from_slice(&bit_len.to_be_bytes());
    let mut w = [0u32; 80];
    for chunk in data.chunks_exact(64) {
        for (i, word) in chunk.chunks_exact(4).enumerate() {
            w[i] = u32::from_be_bytes([word[0], word[1], word[2], word[3]]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
        for (i, word) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                _ => (b ^ c ^ d, 0xCA62C1D6),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(*word);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
    }
    let mut out = [0u8; 20];
    for (i, value) in h.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&value.to_be_bytes());
    }
    out
}

fn hmac_sha1(key: &[u8], message: &[u8]) -> [u8; 20] {
    let mut block = [0u8; 64];
    if key.len() > 64 {
        block[..20].copy_from_slice(&sha1(key));
    } else {
        block[..key.len()].copy_from_slice(key);
    }
    let mut inner = Vec::with_capacity(64 + message.len());
    let mut outer = Vec::with_capacity(64 + 20);
    for byte in block {
        inner.push(byte ^ 0x36);
        outer.push(byte ^ 0x5c);
    }
    inner.extend_from_slice(message);
    outer.extend_from_slice(&sha1(&inner));
    sha1(&outer)
}

fn aliyun_timestamp() -> String {
    chrono::Utc::now().format("%Y-%m-%dT%H:%M:%SZ").to_string()
}

fn aliyun_nonce() -> String {
    format!("{}-{}", now_ms(), std::process::id())
}

fn aliyun_region(settings: &Settings) -> String {
    let region = settings.aliyun_region.trim();
    if region.is_empty() {
        "cn-shanghai".into()
    } else {
        region.to_string()
    }
}

/// `CreateToken` RPC call signed with the AccessKey pair (POP signature v1.0). Cached for 5 minutes
/// before expiry as the spec requires.
fn aliyun_token(settings: &Settings) -> Result<String, String> {
    let access_id = settings.aliyun_access_key_id.trim();
    let access_secret = settings.aliyun_access_key_secret.trim();
    if access_id.is_empty() || access_secret.is_empty() {
        return Err("aliyun AccessKey is not configured".into());
    }
    if let Ok(guard) = ALIYUN_TOKEN.lock() {
        if let Some((token, expire)) = guard.clone() {
            if expire > now_ms() / 1000 + 300 {
                return Ok(token);
            }
        }
    }
    let region = aliyun_region(settings);
    let mut params: Vec<(String, String)> = vec![
        ("AccessKeyId".into(), access_id.into()),
        ("Action".into(), "CreateToken".into()),
        ("Format".into(), "JSON".into()),
        ("RegionId".into(), region.clone()),
        ("SignatureMethod".into(), "HMAC-SHA1".into()),
        ("SignatureNonce".into(), aliyun_nonce()),
        ("SignatureVersion".into(), "1.0".into()),
        ("Timestamp".into(), aliyun_timestamp()),
        ("Version".into(), "2019-02-28".into()),
    ];
    params.sort_by(|a, b| a.0.cmp(&b.0));
    let canonical = params
        .iter()
        .map(|(key, value)| format!("{}={}", aliyun_encode(key), aliyun_encode(value)))
        .collect::<Vec<_>>()
        .join("&");
    let string_to_sign = format!("GET&%2F&{}", aliyun_encode(&canonical));
    let signature = B64.encode(hmac_sha1(
        format!("{access_secret}&").as_bytes(),
        string_to_sign.as_bytes(),
    ));
    let url = format!(
        "https://nls-meta.{region}.aliyuncs.com/?{canonical}&Signature={}",
        aliyun_encode(&signature)
    );
    let response = agent().get(&url).call();
    let value: Value = match response {
        Ok(resp) => resp
            .into_json()
            .map_err(|e| format!("invalid token response: {e}"))?,
        Err(ureq::Error::Status(code, resp)) => {
            let body = resp.into_string().unwrap_or_default();
            return Err(format!("token {}", http_error(code, &body)));
        }
        Err(error) => return Err(format!("token {}", truncate(&error.to_string(), MAX_ERROR_CHARS))),
    };
    let token = value["Token"]["Id"]
        .as_str()
        .filter(|token| !token.trim().is_empty())
        .ok_or_else(|| {
            format!(
                "token: {}",
                truncate(&value.to_string(), MAX_ERROR_CHARS)
            )
        })?
        .to_string();
    let expire = value["Token"]["ExpireTime"].as_i64().unwrap_or(0);
    if let Ok(mut guard) = ALIYUN_TOKEN.lock() {
        *guard = Some((token.clone(), expire));
    }
    Ok(token)
}

fn pick_number(value: &Value, keys: &[&str]) -> Option<f64> {
    for key in keys {
        if let Some(number) = value.get(*key).and_then(|v| {
            v.as_f64()
                .or_else(|| v.as_str().and_then(|s| s.parse::<f64>().ok()))
        }) {
            return Some(number);
        }
    }
    None
}

/// Best-effort NLS speech-assessment call. The protocol is documented per SDK only; without an
/// Alibaba Cloud account this path cannot be verified end to end, so every failure is surfaced as a
/// readable per-turn `pronError` instead of silently doing nothing (spec §5.2).
fn aliyun_assess(settings: &Settings, wav: &[u8], reference: &str) -> Result<PronScore, String> {
    let token = aliyun_token(settings)?;
    let appkey = settings.aliyun_app_key.trim();
    let region = aliyun_region(settings);
    let url = format!("wss://nls-gateway.{region}.aliyuncs.com/ws/v1?token={token}");
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|e| format!("aliyun runtime: {e}"))?;
    runtime.block_on(aliyun_ws(&url, appkey, wav, reference))
}

async fn aliyun_ws(
    url: &str,
    appkey: &str,
    wav: &[u8],
    reference: &str,
) -> Result<PronScore, String> {
    use futures_util::{SinkExt, StreamExt};
    use tokio_tungstenite::tungstenite::Message;

    let (mut socket, _) = tokio::time::timeout(
        CONNECT_TIMEOUT,
        tokio_tungstenite::connect_async(url),
    )
    .await
    .map_err(|_| "aliyun ws connect timed out".to_string())?
    .map_err(|error| format!("aliyun ws connect: {error}"))?;

    let message_id = format!("{}-assess", now_ms());
    let start = json!({
        "header": {
            "appkey": appkey,
            "message_id": message_id,
            "task": "assess",
            "namespace": "SpeechAssess"
        },
        "payload": {
            "audio": { "format": "wav", "sample_rate": 16000 },
            "text": reference
        }
    });
    socket
        .send(Message::Text(start.to_string()))
        .await
        .map_err(|error| format!("aliyun ws start: {error}"))?;
    for chunk in wav.chunks(3200) {
        socket
            .send(Message::Binary(chunk.to_vec()))
            .await
            .map_err(|error| format!("aliyun ws audio: {error}"))?;
    }
    socket
        .send(Message::Text(
            json!({
                "header": {
                    "appkey": appkey,
                    "message_id": format!("{message_id}-stop"),
                    "task": "stop",
                    "namespace": "SpeechAssess"
                }
            })
            .to_string(),
        ))
        .await
        .map_err(|error| format!("aliyun ws stop: {error}"))?;

    let deadline = tokio::time::Instant::now() + READ_TIMEOUT;
    loop {
        let next = tokio::time::timeout_at(deadline, socket.next()).await;
        let message = match next {
            Err(_) => return Err("aliyun assessment timed out".into()),
            Ok(None) => return Err("aliyun connection closed without a result (experimental protocol)".into()),
            Ok(Some(Err(error))) => return Err(format!("aliyun ws: {error}")),
            Ok(Some(Ok(message))) => message,
        };
        let text = match message {
            Message::Text(text) => text,
            Message::Binary(_) => continue,
            Message::Close(_) => {
                return Err("aliyun connection closed without a result (experimental protocol)".into())
            }
            _ => continue,
        };
        let Ok(value) = serde_json::from_str::<Value>(&text) else {
            continue;
        };
        let name = value["header"]["name"].as_str().unwrap_or("");
        if name.to_ascii_lowercase().contains("failed")
            || name.to_ascii_lowercase().contains("error")
        {
            let detail = value["header"]["status_text"]
                .as_str()
                .or_else(|| value["payload"]["message"].as_str())
                .unwrap_or("unknown error");
            return Err(format!("aliyun: {detail}"));
        }
        // Result payload shapes vary between NLS SDK versions; look for score fields anywhere.
        let payload = value["payload"].clone();
        let result = if payload["result"].is_object() {
            payload["result"].clone()
        } else {
            payload.clone()
        };
        if let Some(overall) = pick_number(&result, &["score", "overall", "total_score", "sentence_score"]) {
            let accuracy = pick_number(&result, &["accuracy", "accuracy_score"]).unwrap_or(0.0);
            let fluency = pick_number(&result, &["fluency", "fluency_score"]).unwrap_or(0.0);
            let completeness =
                pick_number(&result, &["completeness", "completeness_score"]).unwrap_or(0.0);
            let words = result["words"]
                .as_array()
                .map(|words| {
                    words
                        .iter()
                        .map(|word| WordScore {
                            word: word["word"]
                                .as_str()
                                .or_else(|| word["text"].as_str())
                                .unwrap_or("")
                                .to_string(),
                            score: pick_number(word, &["score", "accuracy"]).unwrap_or(0.0),
                            error_type: word["error_type"]
                                .as_str()
                                .or_else(|| word["errorType"].as_str())
                                .unwrap_or("None")
                                .to_string(),
                        })
                        .collect()
                })
                .unwrap_or_default();
            return Ok(PronScore {
                provider: "aliyun".into(),
                overall,
                accuracy,
                fluency,
                completeness,
                words,
            });
        }
        if name.to_ascii_lowercase().contains("completed") {
            return Err("aliyun: assessment completed without score fields (experimental protocol)".into());
        }
    }
}

// ---------------------------------------------------------------- fluency (spec §6)

fn unit_for(text: &str) -> &'static str {
    let cjk = text
        .chars()
        .filter(|c| matches!(*c as u32, 0x3040..=0x30FF | 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xAC00..=0xD7AF))
        .count();
    if cjk == 0 {
        return "words";
    }
    let latin_words = text
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|part| !part.is_empty())
        .count();
    if cjk >= latin_words.max(1) {
        "chars"
    } else {
        "words"
    }
}

fn filler_count(text: &str) -> i32 {
    let lower = text.to_lowercase();
    let mut count = 0i32;
    // English fillers only count as whole words (spec §6).
    let mut word = String::new();
    for ch in lower.chars() {
        if ch.is_ascii_alphabetic() || ch == '\'' {
            word.push(ch);
        } else {
            if matches!(word.as_str(), "um" | "uh" | "er" | "ah") {
                count += 1;
            }
            word.clear();
        }
    }
    if matches!(word.as_str(), "um" | "uh" | "er" | "ah") {
        count += 1;
    }
    // Chinese fillers are matched as substrings.
    for filler in ["嗯", "啊", "额", "那个", "就是"] {
        count += lower.matches(filler).count() as i32;
    }
    count
}

fn unit_count(text: &str, unit: &str) -> i32 {
    if unit == "chars" {
        text.chars()
            .filter(|c| {
                !c.is_whitespace()
                    && !matches!(
                        *c as u32,
                        0x3000..=0x303F | 0xFF00..=0xFFEF | 0x0021..=0x002F | 0x003A..=0x0040
                    )
            })
            .count() as i32
    } else {
        text.split(|c: char| !c.is_alphanumeric() && c != '\'')
            .filter(|part| !part.is_empty())
            .count() as i32
    }
}

/// Pure-local fluency metrics (spec §6). Pauses are measured on the speech region only, so leading
/// and trailing silence (which the server VAD adds) does not inflate the count.
fn fluency(samples: &[i16], sample_rate: u32, text: &str) -> (i64, i32, String, i32, i64, i32) {
    let rate = sample_rate.max(8_000);
    let duration_ms = (samples.len() as i64 * 1000) / rate as i64;
    let unit = unit_for(text).to_string();
    let units = unit_count(text, &unit);
    let wpm = if duration_ms > 0 {
        ((units as f64) * 60_000.0 / duration_ms as f64).round() as i32
    } else {
        0
    };

    let frame_size = (rate / 50) as usize; // 20 ms frames
    let mut frames: Vec<f64> = Vec::with_capacity(samples.len() / frame_size.max(1) + 1);
    for chunk in samples.chunks(frame_size.max(1)) {
        if chunk.is_empty() {
            continue;
        }
        let sum: f64 = chunk
            .iter()
            .map(|sample| {
                let value = *sample as f64 / 32768.0;
                value * value
            })
            .sum();
        frames.push((sum / chunk.len() as f64).sqrt());
    }

    let (pause_count, pause_ms) = if frames.len() < 2 {
        (0, 0)
    } else {
        let overall = frames.iter().sum::<f64>() / frames.len() as f64;
        let threshold = (overall * 0.10).max(120.0 / 32768.0);
        let first = frames.iter().position(|level| *level >= threshold);
        let last = frames.iter().rposition(|level| *level >= threshold);
        match (first, last) {
            (Some(first), Some(last)) if last > first => {
                let mut count = 0i32;
                let mut total = 0i64;
                let mut run = 0usize;
                for frame in &frames[first..=last] {
                    if *frame < threshold {
                        run += 1;
                    } else {
                        if run * 20 >= 400 {
                            count += 1;
                            total += (run * 20) as i64;
                        }
                        run = 0;
                    }
                }
                if run * 20 >= 400 {
                    count += 1;
                    total += (run * 20) as i64;
                }
                (count, total)
            }
            _ => (0, 0),
        }
    };

    (duration_ms, wpm, unit, pause_count, pause_ms, filler_count(text))
}

// ---------------------------------------------------------------- test hooks

/// Settings-screen "test" probe for ASR: sends a short silent clip and reports the server verdict.
pub fn test_asr(app: &tauri::AppHandle) -> Result<String, String> {
    let settings = crate::settings::load(app);
    if !settings.asr_enabled {
        return Err("ASR is disabled".into());
    }
    if !asr_ready(&settings) {
        return Err("ASR endpoint or key is missing".into());
    }
    let samples = vec![0i16; DEFAULT_SAMPLE_RATE as usize / 2]; // 0.5 s of silence
    let wav = wav_bytes(&samples, DEFAULT_SAMPLE_RATE);
    transcribe(&agent(), &settings, &wav, "").map(|text| {
        if text.is_empty() {
            "ok (empty transcript for silence)".to_string()
        } else {
            format!("ok: {text}")
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wav_header_is_valid_pcm16_mono() {
        let samples = vec![1i16, -1, 300, -300];
        let wav = wav_bytes(&samples, 16_000);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(&wav[12..16], b"fmt ");
        assert_eq!(u16::from_le_bytes([wav[22], wav[23]]), 1); // mono
        assert_eq!(
            u32::from_le_bytes([wav[24], wav[25], wav[26], wav[27]]),
            16_000
        );
        assert_eq!(u16::from_le_bytes([wav[34], wav[35]]), 16);
        assert_eq!(&wav[36..40], b"data");
        assert_eq!(
            u32::from_le_bytes([wav[40], wav[41], wav[42], wav[43]]) as usize,
            samples.len() * 2
        );
        assert_eq!(wav.len(), 44 + samples.len() * 2);
    }

    #[test]
    fn grammar_json_extraction_survives_prose_and_fences() {
        let direct = extract_json_object("{\"issues\":[]}").unwrap();
        assert!(direct["issues"].is_array());
        let fenced = extract_json_object("```json\n{\"issues\":[{\"turn\":1}]}\n```").unwrap();
        assert_eq!(fenced["issues"][0]["turn"], 1);
        let prose = extract_json_object(
            "Sure! Here you go: {\"issues\":[{\"turn\":2,\"original\":\"a\"}]} hope it helps",
        )
        .unwrap();
        assert_eq!(prose["issues"][0]["original"], "a");
        assert!(extract_json_object("no json at all").is_none());
    }

    #[test]
    fn sha1_known_vectors() {
        // RFC 3174 test vectors.
        assert_eq!(
            sha1(b"abc").to_vec(),
            vec![
                0xa9, 0x99, 0x3e, 0x36, 0x47, 0x06, 0x81, 0x6a, 0xba, 0x3e, 0x25, 0x71, 0x78, 0x50,
                0xc2, 0x6c, 0x9c, 0xd0, 0xd8, 0x9d
            ]
        );
        assert_eq!(
            sha1(b"").to_vec(),
            vec![
                0xda, 0x39, 0xa3, 0xee, 0x5e, 0x6b, 0x4b, 0x0d, 0x32, 0x55, 0xbf, 0xef, 0x95, 0x60,
                0x18, 0x90, 0xaf, 0xd8, 0x07, 0x09
            ]
        );
    }

    #[test]
    fn hmac_sha1_known_vector() {
        // RFC 2202 test case 2.
        assert_eq!(
            hmac_sha1(b"Jefe", b"what do ya want for nothing?").to_vec(),
            vec![
                0xef, 0xfc, 0xdf, 0x6a, 0xe5, 0xeb, 0x2f, 0xa2, 0xd2, 0x74, 0x16, 0xd5, 0xf1, 0x84,
                0xdf, 0x9c, 0x25, 0x9a, 0x7c, 0x79
            ]
        );
    }

    #[test]
    fn fluency_counts_internal_pauses_only() {
        // 300 ms silence, 1 s of "speech" (square wave), 500 ms silence, 1 s speech, 300 ms silence.
        let rate = 16_000;
        let speech = |ms: u32| -> Vec<i16> {
            let count = (rate / 1000 * ms) as usize;
            (0..count)
                .map(|i| if (i / 8) % 2 == 0 { 8000 } else { -8000 })
                .collect()
        };
        let silence = |ms: u32| vec![0i16; (rate / 1000 * ms) as usize];
        let mut samples = silence(300);
        samples.extend(speech(1000));
        samples.extend(silence(500));
        samples.extend(speech(1000));
        samples.extend(silence(300));
        let (duration, wpm, unit, pauses, pause_ms, fillers) =
            fluency(&samples, rate, "I like apples and oranges");
        assert_eq!(duration, 3100);
        assert_eq!(unit, "words");
        assert_eq!(wpm, 97); // 5 words in 3.1 s
        assert_eq!(pauses, 1);
        // The 500 ms gap between the two speech runs is the only pause; the 300 ms lead-in/out are
        // outside the speech region and must not inflate the count.
        assert_eq!(pause_ms, 500);
        assert_eq!(fillers, 0);
    }

    #[test]
    fn filler_and_unit_detection() {
        assert_eq!(filler_count("Um, I uh think this is, er, fine."), 3);
        assert_eq!(filler_count("嗯我觉得那个可以"), 2);
        assert_eq!(unit_for("I want a coffee"), "words");
        assert_eq!(unit_for("我想喝一杯咖啡"), "chars");
    }

    #[test]
    fn asr_url_normalization() {
        assert_eq!(
            asr_url("https://api.openai.com/v1"),
            "https://api.openai.com/v1/audio/transcriptions"
        );
        assert_eq!(
            asr_url("https://api.openai.com/v1/audio/transcriptions/"),
            "https://api.openai.com/v1/audio/transcriptions"
        );
    }

    #[test]
    fn azure_locale_mapping() {
        assert_eq!(azure_locale("en", "hello"), "en-US");
        assert_eq!(azure_locale("zh", "你好"), "zh-CN");
        assert_eq!(azure_locale("pt", "olá"), "pt-PT");
        assert_eq!(azure_locale("", "你好"), "zh-CN");
        assert_eq!(azure_locale("", "hello"), "en-US");
    }

    #[test]
    fn asr_language_is_only_passed_when_plausible() {
        assert_eq!(asr_language("en").as_deref(), Some("en"));
        assert_eq!(asr_language("zh").as_deref(), Some("zh"));
        assert_eq!(asr_language("auto"), None);
        assert_eq!(asr_language(""), None);
        assert_eq!(asr_language("中文"), None);
    }

    #[test]
    fn default_settings_touch_no_provider() {
        // Spec v1.4.0 §9: with nothing configured there is no analysis request at all.
        let settings = Settings::default();
        assert!(!asr_ready(&settings));
        assert!(!grammar_ready(&settings));
        assert_eq!(provider_of(&settings), "off");
        assert!(effective_asr_key(&settings).is_empty());
    }

    #[test]
    fn decode_pcm_roundtrip() {
        let samples = vec![0i16, 1, -1, 256, -256];
        let mut bytes = Vec::new();
        for sample in &samples {
            bytes.extend_from_slice(&sample.to_le_bytes());
        }
        let decoded = decode_pcm(&B64.encode(bytes)).unwrap();
        assert_eq!(decoded, samples);
    }
}
