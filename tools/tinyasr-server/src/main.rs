#![forbid(unsafe_code)]

use std::collections::HashMap;
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::mpsc;
use std::thread;
use std::time::{Duration, Instant};

const MAX_BODY_BYTES: usize = 32 * 1024 * 1024;
const TARGET_SAMPLE_RATE: u32 = 16_000;
const EN_AUTO_THRESHOLD: f32 = 0.75;

struct Config {
    bind: String,
    models_dir: PathBuf,
    default_lang: String,
    threads: usize,
    beam: usize,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            bind: "127.0.0.1:8787".to_string(),
            models_dir: PathBuf::from("/data/local/tmp/tinyasr/models"),
            default_lang: String::new(),
            threads: 4,
            beam: tinyasr::DEFAULT_BEAM,
        }
    }
}

struct TranscribeRequest {
    pcm: Vec<f32>,
    language: String,
    prompt: String,
    reply: mpsc::Sender<Result<TranscribeResponse, String>>,
}

struct TranscribeResponse {
    text: String,
    language: String,
    duration_ms: u64,
    infer_ms: u64,
}

enum WorkerMsg {
    Health(mpsc::Sender<String>),
    Transcribe(TranscribeRequest),
}

struct LoadedModel {
    name: String,
    model: tinyasr::Models,
    langs: Vec<String>,
}

struct Engine {
    zh_idx: Option<usize>,
    zh_code: String,
    en_idx: Option<usize>,
    models: Vec<LoadedModel>,
    lid: Option<tinyasr::lid::Model>,
    default_lang: String,
    beam: usize,
}

impl Engine {
    fn load(cfg: &Config) -> Result<Self, String> {
        let dir = &cfg.models_dir;
        let vad_path = dir.join("silero_vad.onnx");
        if !vad_path.is_file() {
            return Err(format!("missing VAD model: {}", vad_path.display()));
        }
        let vad_bytes = fs::read(&vad_path)
            .map_err(|e| format!("failed to read {}: {e}", vad_path.display()))?;

        let mut models = Vec::new();
        let mut zh_idx = None;
        let mut zh_code = String::new();
        let mut en_idx = None;

        for (name, file) in [("zh", "zh.tzf"), ("en-ru-uk", "en-ru-uk.tzf")] {
            let path = dir.join(file);
            if !path.is_file() {
                if name == "zh" {
                    return Err(format!("missing primary model: {}", path.display()));
                }
                eprintln!("[tinyasr] optional model not found: {}", path.display());
                continue;
            }
            let t0 = Instant::now();
            let mut model = tinyasr::Models::load_file(&path, &vad_path)
                .map_err(|e| format!("failed to load {}: {e}", path.display()))?;
            if cfg.threads > 1 {
                model.set_threads(cfg.threads);
            }
            let langs: Vec<String> = model.langs().into_iter().map(|s| s.to_string()).collect();
            eprintln!(
                "[tinyasr] loaded {} in {} ms (langs: {})",
                file,
                t0.elapsed().as_millis(),
                langs.join(", ")
            );
            let idx = models.len();
            if name == "zh" {
                zh_idx = Some(idx);
                zh_code = langs
                    .iter()
                    .find(|l| l.eq_ignore_ascii_case("zh-Hans"))
                    .or_else(|| langs.first())
                    .cloned()
                    .unwrap_or_else(|| "zh-Hans".to_string());
            } else if name == "en-ru-uk" && langs.iter().any(|l| l.eq_ignore_ascii_case("en")) {
                en_idx = Some(idx);
            }
            models.push(LoadedModel {
                name: name.to_string(),
                model,
                langs,
            });
        }

        let default_lang = if !cfg.default_lang.trim().is_empty() {
            cfg.default_lang.trim().to_string()
        } else {
            zh_code.clone()
        };

        let lid_path = dir.join("tinylid.bin");
        let lid = if lid_path.is_file() {
            let t0 = Instant::now();
            let mut m = tinyasr::lid::Model::from_file(&lid_path)
                .map_err(|e| format!("failed to load {}: {e}", lid_path.display()))?;
            m.set_vad(&vad_bytes)
                .map_err(|e| format!("failed to bind VAD to tinylid: {e}"))?;
            if cfg.threads > 1 {
                m.set_threads(cfg.threads);
            }
            eprintln!(
                "[tinyasr] loaded tinylid.bin with Silero VAD in {} ms",
                t0.elapsed().as_millis()
            );
            Some(m)
        } else {
            eprintln!("[tinyasr] optional tinylid.bin not found; auto language disabled");
            None
        };

        Ok(Self {
            zh_idx,
            zh_code,
            en_idx,
            models,
            lid,
            default_lang,
            beam: cfg.beam.max(1),
        })
    }

    fn health_json(&self) -> String {
        let model_names: Vec<String> = self
            .models
            .iter()
            .map(|m| format!("\"{}\"", json_escape(&m.name)))
            .collect();
        let mut all_langs = Vec::new();
        for m in &self.models {
            for l in &m.langs {
                all_langs.push(format!("\"{}\"", json_escape(l)));
            }
        }
        format!(
            "{{\"status\":\"ok\",\"models\":[{}],\"langs\":[{}],\"default_lang\":\"{}\",\"lid\":{}}}",
            model_names.join(","),
            all_langs.join(","),
            json_escape(&self.default_lang),
            self.lid.is_some()
        )
    }

    fn resolve_target(&self, requested: &str, pcm: &[f32]) -> Result<(usize, String), String> {
        let req = requested.trim();
        let lower = req.to_ascii_lowercase();
        let is_auto = req.is_empty() || lower == "auto" || req == "自动";

        if is_auto {
            if let (Some(lid), Some(zh_i), Some(en_i)) = (&self.lid, self.zh_idx, self.en_idx) {
                if !pcm.is_empty() {
                    let candidates = [self.zh_code.as_str(), "en"];
                    if let Some((lang, prob)) = lid.detect(pcm, &candidates) {
                        if lang.eq_ignore_ascii_case("en") && prob >= EN_AUTO_THRESHOLD {
                            return Ok((en_i, "en".to_string()));
                        }
                        if lang.eq_ignore_ascii_case(&self.zh_code) || lang.eq_ignore_ascii_case("zh") {
                            return Ok((zh_i, self.zh_code.clone()));
                        }
                    }
                }
            }
            if let Some(i) = self.zh_idx {
                return Ok((i, self.default_lang.clone()));
            }
            let first = self.models.first().ok_or("no models loaded")?;
            let lang = first.langs.first().cloned().ok_or("model has no languages")?;
            return Ok((0, lang));
        }

        // Normalize common aliases.
        let canonical = match lower.as_str() {
            "zh" | "zh-cn" | "zh_cn" | "zh-hans" | "zh_hans" | "chinese" | "cmn" => {
                if let Some(i) = self.zh_idx {
                    let code = find_lang(&self.models[i].langs, "zh-Hans")
                        .unwrap_or(&self.zh_code)
                        .to_string();
                    return Ok((i, code));
                }
                req.to_string()
            }
            "zh-tw" | "zh_tw" | "zh-hk" | "zh_hk" | "zh-hant" | "zh_hant" => {
                if let Some(i) = self.zh_idx {
                    let code = find_lang(&self.models[i].langs, "zh-Hant")
                        .unwrap_or(&self.zh_code)
                        .to_string();
                    return Ok((i, code));
                }
                req.to_string()
            }
            "en" | "en-us" | "en_us" | "en-gb" | "en_gb" | "english" => "en".to_string(),
            _ => req.to_string(),
        };

        for (i, m) in self.models.iter().enumerate() {
            if let Some(matched) = find_lang(&m.langs, &canonical) {
                return Ok((i, matched.to_string()));
            }
        }
        // Fallback to default model if caller sent an unsupported language tag.
        if let Some(i) = self.zh_idx {
            eprintln!(
                "[tinyasr] requested language '{req}' not found in loaded models; falling back to {}",
                self.default_lang
            );
            return Ok((i, self.default_lang.clone()));
        }
        Err(format!("unsupported language: {req}"))
    }

    fn transcribe(&self, req: TranscribeRequest) -> Result<TranscribeResponse, String> {
        let duration_ms = (req.pcm.len() as u64 * 1000) / TARGET_SAMPLE_RATE as u64;
        if req.pcm.is_empty() {
            return Ok(TranscribeResponse {
                text: String::new(),
                language: self.default_lang.clone(),
                duration_ms: 0,
                infer_ms: 0,
            });
        }

        let t0 = Instant::now();
        let (model_idx, chosen_lang) = self.resolve_target(&req.language, &req.pcm)?;
        let model = &self.models[model_idx].model;
        let mut tr = tinyasr::Transcription::new(model, &chosen_lang, self.beam)?;
        let prompt = req.prompt.trim();
        if !prompt.is_empty() {
            tr.set_context(&[(prompt, 1.5)], 0.0);
        }

        for chunk in req.pcm.chunks(TARGET_SAMPLE_RATE as usize * 5) {
            tr.push(chunk);
        }
        tr.finish();

        let mut text = String::new();
        for words in tr {
            for w in words {
                if !text.is_empty()
                    && !w.join
                    && !text.ends_with('\n')
                    && !w.text.starts_with('\n')
                {
                    text.push(' ');
                }
                text.push_str(&w.text);
            }
        }
        let text = text.trim().to_string();
        let infer_ms = t0.elapsed().as_millis() as u64;
        let rtf = if duration_ms > 0 {
            infer_ms as f64 / duration_ms as f64
        } else {
            0.0
        };
        eprintln!(
            "[tinyasr] audio={}ms lang={} infer={}ms rtf={:.3} text=\"{}\"",
            duration_ms,
            chosen_lang,
            infer_ms,
            rtf,
            preview(&text, 60)
        );
        Ok(TranscribeResponse {
            text,
            language: chosen_lang,
            duration_ms,
            infer_ms,
        })
    }
}

fn find_lang<'a>(langs: &'a [String], wanted: &str) -> Option<&'a str> {
    let norm = |s: &str| s.replace('_', "-").to_ascii_lowercase();
    let w = norm(wanted);
    if let Some(l) = langs.iter().find(|l| norm(l) == w) {
        return Some(l.as_str());
    }
    langs
        .iter()
        .find(|l| {
            let nl = norm(l);
            nl.split('-').next() == w.split('-').next()
        })
        .map(|s| s.as_str())
}

fn preview(s: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (i, ch) in s.chars().enumerate() {
        if i >= max_chars {
            out.push('…');
            break;
        }
        if ch == '\n' || ch == '\r' {
            out.push(' ');
        } else {
            out.push(ch);
        }
    }
    out
}

fn parse_args() -> Result<Config, String> {
    let mut cfg = Config::default();
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bind" => {
                cfg.bind = args.next().ok_or("--bind requires an address")?;
            }
            "--models-dir" => {
                cfg.models_dir = PathBuf::from(args.next().ok_or("--models-dir requires a path")?);
            }
            "--default-lang" => {
                cfg.default_lang = args.next().ok_or("--default-lang requires a value")?;
            }
            "--threads" => {
                let v = args.next().ok_or("--threads requires a number")?;
                cfg.threads = v.parse().map_err(|_| format!("invalid --threads: {v}"))?;
            }
            "--beam" => {
                let v = args.next().ok_or("--beam requires a number")?;
                cfg.beam = v.parse().map_err(|_| format!("invalid --beam: {v}"))?;
            }
            "-h" | "--help" => {
                eprintln!(
                    "Usage: tinyasr-server [--bind 127.0.0.1:8787] [--models-dir DIR] [--default-lang LANG] [--threads 4] [--beam 4]"
                );
                std::process::exit(0);
            }
            other => return Err(format!("unknown argument: {other}")),
        }
    }
    Ok(cfg)
}

fn main() {
    let cfg = match parse_args() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("[tinyasr] arg error: {e}");
            std::process::exit(2);
        }
    };

    let (tx, rx) = mpsc::channel::<WorkerMsg>();
    let (ready_tx, ready_rx) = mpsc::channel::<Result<(), String>>();
    let models_dir = cfg.models_dir.clone();
    let default_lang = cfg.default_lang.clone();
    let threads = cfg.threads;
    let beam = cfg.beam;

    thread::Builder::new()
        .name("tinyasr-worker".to_string())
        .spawn(move || {
            let load_cfg = Config {
                bind: String::new(),
                models_dir,
                default_lang,
                threads,
                beam,
            };
            let engine = match Engine::load(&load_cfg) {
                Ok(e) => {
                    let _ = ready_tx.send(Ok(()));
                    e
                }
                Err(e) => {
                    let _ = ready_tx.send(Err(e));
                    return;
                }
            };
            for msg in rx {
                match msg {
                    WorkerMsg::Health(reply) => {
                        let _ = reply.send(engine.health_json());
                    }
                    WorkerMsg::Transcribe(req) => {
                        let res = engine.transcribe(req_clone_for_call(&req));
                        let _ = req.reply.send(res);
                    }
                }
            }
        })
        .expect("failed to spawn worker thread");

    match ready_rx.recv() {
        Ok(Ok(())) => {}
        Ok(Err(e)) => {
            eprintln!("[tinyasr] failed to initialize engine: {e}");
            std::process::exit(1);
        }
        Err(_) => {
            eprintln!("[tinyasr] worker thread exited before ready");
            std::process::exit(1);
        }
    }

    let listener = match TcpListener::bind(&cfg.bind) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("[tinyasr] failed to bind {}: {e}", cfg.bind);
            std::process::exit(1);
        }
    };
    eprintln!(
        "[tinyasr] listening on http://{} (models={}, threads={}, beam={})",
        cfg.bind,
        Path::new(&cfg.models_dir).display(),
        cfg.threads,
        cfg.beam
    );

    for stream in listener.incoming() {
        match stream {
            Ok(conn) => {
                let tx = tx.clone();
                thread::spawn(move || {
                    if let Err(e) = handle_client(conn, tx) {
                        eprintln!("[tinyasr] client error: {e}");
                    }
                });
            }
            Err(e) => {
                eprintln!("[tinyasr] accept error: {e}");
            }
        }
    }
}

fn req_clone_for_call(req: &TranscribeRequest) -> TranscribeRequest {
    let (dummy_tx, _) = mpsc::channel();
    TranscribeRequest {
        pcm: req.pcm.clone(),
        language: req.language.clone(),
        prompt: req.prompt.clone(),
        reply: dummy_tx,
    }
}

fn handle_client(stream: TcpStream, tx: mpsc::Sender<WorkerMsg>) -> Result<(), String> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(60)));
    let mut reader = BufReader::new(
        stream
            .try_clone()
            .map_err(|e| format!("clone stream failed: {e}"))?,
    );
    let mut writer = stream;

    let mut request_line = String::new();
    let n = reader
        .read_line(&mut request_line)
        .map_err(|e| format!("read request line: {e}"))?;
    if n == 0 {
        return Ok(());
    }
    let parts: Vec<&str> = request_line.trim_end().split_whitespace().collect();
    if parts.len() < 2 {
        return write_json(&mut writer, 400, "Bad Request", "{\"error\":\"bad request line\"}");
    }
    let method = parts[0].to_ascii_uppercase();
    let path = parts[1].split('?').next().unwrap_or(parts[1]);

    let mut headers: HashMap<String, String> = HashMap::new();
    loop {
        let mut line = String::new();
        let n = reader
            .read_line(&mut line)
            .map_err(|e| format!("read header: {e}"))?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    if let Some(expect) = headers.get("expect") {
        if expect.eq_ignore_ascii_case("100-continue") {
            let _ = writer.write_all(b"HTTP/1.1 100 Continue\r\n\r\n");
            let _ = writer.flush();
        }
    }

    if method == "GET" && (path == "/health" || path == "/") {
        let (rtx, rrx) = mpsc::channel();
        tx.send(WorkerMsg::Health(rtx))
            .map_err(|_| "worker unavailable".to_string())?;
        let body = rrx.recv().map_err(|_| "worker dropped reply".to_string())?;
        return write_json(&mut writer, 200, "OK", &body);
    }

    if method != "POST"
        || !matches!(
            path,
            "/v1/audio/transcriptions" | "/v1/tools/asr" | "/asr" | "/"
        )
    {
        return write_json(&mut writer, 404, "Not Found", "{\"error\":\"not found\"}");
    }

    let body = match read_body(&mut reader, &headers) {
        Ok(b) => b,
        Err(e) => {
            return write_json(
                &mut writer,
                400,
                "Bad Request",
                &format!("{{\"error\":\"{}\"}}", json_escape(&e)),
            );
        }
    };

    let ctype = headers
        .get("content-type")
        .map(|s| s.as_str())
        .unwrap_or("");
    let ctype_lower = ctype.to_ascii_lowercase();

    let (audio_bytes, language, prompt) = if ctype_lower.contains("multipart/form-data") {
        match parse_multipart(ctype, &body) {
            Ok(v) => v,
            Err(e) => {
                return write_json(
                    &mut writer,
                    400,
                    "Bad Request",
                    &format!("{{\"error\":\"{}\"}}", json_escape(&e)),
                );
            }
        }
    } else if ctype_lower.contains("application/json") {
        match parse_json_request(&body) {
            Ok(v) => v,
            Err(e) => {
                return write_json(
                    &mut writer,
                    400,
                    "Bad Request",
                    &format!("{{\"error\":\"{}\"}}", json_escape(&e)),
                );
            }
        }
    } else {
        (body, String::new(), String::new())
    };

    let pcm = match decode_audio_to_16k_f32(&audio_bytes) {
        Ok(p) => p,
        Err(e) => {
            return write_json(
                &mut writer,
                400,
                "Bad Request",
                &format!("{{\"error\":\"{}\"}}", json_escape(&e)),
            );
        }
    };

    let (rtx, rrx) = mpsc::channel();
    tx.send(WorkerMsg::Transcribe(TranscribeRequest {
        pcm,
        language,
        prompt,
        reply: rtx,
    }))
    .map_err(|_| "worker unavailable".to_string())?;

    match rrx.recv() {
        Ok(Ok(resp)) => {
            let json = format!(
                "{{\"text\":\"{}\",\"language\":\"{}\",\"duration_ms\":{},\"infer_ms\":{}}}",
                json_escape(&resp.text),
                json_escape(&resp.language),
                resp.duration_ms,
                resp.infer_ms
            );
            write_json(&mut writer, 200, "OK", &json)
        }
        Ok(Err(e)) => write_json(
            &mut writer,
            500,
            "Internal Server Error",
            &format!("{{\"error\":\"{}\"}}", json_escape(&e)),
        ),
        Err(_) => write_json(
            &mut writer,
            500,
            "Internal Server Error",
            "{\"error\":\"worker dropped reply\"}",
        ),
    }
}

fn read_body<R: BufRead>(reader: &mut R, headers: &HashMap<String, String>) -> Result<Vec<u8>, String> {
    if let Some(te) = headers.get("transfer-encoding") {
        if te.to_ascii_lowercase().contains("chunked") {
            let mut out = Vec::new();
            loop {
                let mut size_line = String::new();
                if reader
                    .read_line(&mut size_line)
                    .map_err(|e| format!("read chunk size: {e}"))?
                    == 0
                {
                    return Err("unexpected EOF in chunked body".to_string());
                }
                let size_str = size_line.split(';').next().unwrap_or("").trim();
                let size = usize::from_str_radix(size_str, 16)
                    .map_err(|_| format!("invalid chunk size: {size_str}"))?;
                if size == 0 {
                    // Consume trailing headers until blank line.
                    loop {
                        let mut trailer = String::new();
                        if reader.read_line(&mut trailer).unwrap_or(0) == 0
                            || trailer == "\r\n"
                            || trailer == "\n"
                        {
                            break;
                        }
                    }
                    break;
                }
                if out.len().saturating_add(size) > MAX_BODY_BYTES {
                    return Err("request body exceeds 32 MiB limit".to_string());
                }
                let mut chunk = vec![0u8; size];
                reader
                    .read_exact(&mut chunk)
                    .map_err(|e| format!("read chunk data: {e}"))?;
                out.extend_from_slice(&chunk);
                let mut crlf = [0u8; 2];
                reader
                    .read_exact(&mut crlf)
                    .map_err(|e| format!("read chunk CRLF: {e}"))?;
            }
            return Ok(out);
        }
    }

    let len = headers
        .get("content-length")
        .ok_or_else(|| "missing Content-Length".to_string())?
        .parse::<usize>()
        .map_err(|_| "invalid Content-Length".to_string())?;
    if len > MAX_BODY_BYTES {
        return Err("request body exceeds 32 MiB limit".to_string());
    }
    let mut buf = vec![0u8; len];
    reader
        .read_exact(&mut buf)
        .map_err(|e| format!("read body: {e}"))?;
    Ok(buf)
}

fn write_json(writer: &mut TcpStream, code: u16, status: &str, body: &str) -> Result<(), String> {
    let bytes = body.as_bytes();
    let header = format!(
        "HTTP/1.1 {code} {status}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    writer
        .write_all(header.as_bytes())
        .and_then(|_| writer.write_all(bytes))
        .and_then(|_| writer.flush())
        .map_err(|e| format!("write response: {e}"))
}

fn parse_multipart(content_type: &str, body: &[u8]) -> Result<(Vec<u8>, String, String), String> {
    let boundary = extract_boundary(content_type)
        .ok_or_else(|| "missing multipart boundary".to_string())?;
    let delim = format!("--{boundary}").into_bytes();

    let mut file_bytes: Option<Vec<u8>> = None;
    let mut language = String::new();
    let mut prompt = String::new();

    let mut pos = 0;
    while let Some(rel_start) = find_bytes(&body[pos..], &delim) {
        let mut part_start = pos + rel_start + delim.len();
        if body[part_start..].starts_with(b"--") {
            break;
        }
        if body[part_start..].starts_with(b"\r\n") {
            part_start += 2;
        } else if body[part_start..].starts_with(b"\n") {
            part_start += 1;
        }
        let next_delim = match find_bytes(&body[part_start..], &delim) {
            Some(d) => part_start + d,
            None => break,
        };
        let mut part_end = next_delim;
        if part_end >= 2 && &body[part_end - 2..part_end] == b"\r\n" {
            part_end -= 2;
        } else if part_end >= 1 && body[part_end - 1] == b'\n' {
            part_end -= 1;
        }
        let part = &body[part_start..part_end];
        let (head, payload) = if let Some(idx) = find_bytes(part, b"\r\n\r\n") {
            (&part[..idx], &part[idx + 4..])
        } else if let Some(idx) = find_bytes(part, b"\n\n") {
            (&part[..idx], &part[idx + 2..])
        } else {
            pos = next_delim;
            continue;
        };
        let head_str = String::from_utf8_lossy(head);
        let name = extract_param(&head_str, "name").unwrap_or_default();
        match name.as_str() {
            "file" | "audio" => {
                file_bytes = Some(payload.to_vec());
            }
            "language" => {
                language = String::from_utf8_lossy(payload).trim().to_string();
            }
            "prompt" => {
                prompt = String::from_utf8_lossy(payload).trim().to_string();
            }
            _ => {}
        }
        pos = next_delim;
    }

    let audio = file_bytes.ok_or_else(|| "multipart missing 'file' field".to_string())?;
    Ok((audio, language, prompt))
}

fn extract_boundary(ctype: &str) -> Option<String> {
    for part in ctype.split(';') {
        let p = part.trim();
        if p.len() >= 9 && p[..9].eq_ignore_ascii_case("boundary=") {
            let val = p[9..].trim().trim_matches('"');
            if !val.is_empty() {
                return Some(val.to_string());
            }
        }
    }
    None
}

fn extract_param(headers: &str, key: &str) -> Option<String> {
    let needle = format!("{key}=\"");
    let lower = headers.to_ascii_lowercase();
    let idx = lower.find(&needle.to_ascii_lowercase())?;
    let start = idx + needle.len();
    let end = headers[start..].find('"')?;
    Some(headers[start..start + end].to_string())
}

fn find_bytes(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || needle.len() > haystack.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn parse_json_request(body: &[u8]) -> Result<(Vec<u8>, String, String), String> {
    let s = std::str::from_utf8(body).map_err(|_| "JSON body is not valid UTF-8".to_string())?;
    let b64 = extract_json_string(s, "audio_base64")
        .or_else(|| extract_json_string(s, "audio"))
        .ok_or_else(|| "JSON missing 'audio_base64' field".to_string())?;
    let audio = decode_base64(&b64)?;
    let language = extract_json_string(s, "language").unwrap_or_default();
    let prompt = extract_json_string(s, "prompt").unwrap_or_default();
    Ok((audio, language, prompt))
}

fn extract_json_string(json: &str, key: &str) -> Option<String> {
    let pattern = format!("\"{key}\"");
    let mut search_from = 0;
    while let Some(rel) = json[search_from..].find(&pattern) {
        let mut i = search_from + rel + pattern.len();
        let bytes = json.as_bytes();
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() || bytes[i] != b':' {
            search_from = i;
            continue;
        }
        i += 1;
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() || bytes[i] != b'"' {
            return None;
        }
        i += 1;
        let mut out = String::new();
        let chars = json[i..].char_indices();
        let mut iter = chars;
        while let Some((_, ch)) = iter.next() {
            match ch {
                '"' => return Some(out),
                '\\' => {
                    if let Some((_, esc)) = iter.next() {
                        match esc {
                            '"' => out.push('"'),
                            '\\' => out.push('\\'),
                            '/' => out.push('/'),
                            'b' => out.push('\u{0008}'),
                            'f' => out.push('\u{000c}'),
                            'n' => out.push('\n'),
                            'r' => out.push('\r'),
                            't' => out.push('\t'),
                            'u' => {
                                let mut hex = String::with_capacity(4);
                                for _ in 0..4 {
                                    if let Some((_, h)) = iter.next() {
                                        hex.push(h);
                                    }
                                }
                                if let Ok(v) = u32::from_str_radix(&hex, 16) {
                                    if let Some(c) = char::from_u32(v) {
                                        out.push(c);
                                    }
                                }
                            }
                            other => out.push(other),
                        }
                    }
                }
                other => out.push(other),
            }
        }
        return None;
    }
    None
}

fn decode_base64(input: &str) -> Result<Vec<u8>, String> {
    let val = |b: u8| -> Result<Option<u8>, String> {
        match b {
            b'A'..=b'Z' => Ok(Some(b - b'A')),
            b'a'..=b'z' => Ok(Some(b - b'a' + 26)),
            b'0'..=b'9' => Ok(Some(b - b'0' + 52)),
            b'+' => Ok(Some(62)),
            b'/' => Ok(Some(63)),
            b'=' => Ok(None),
            b' ' | b'\r' | b'\n' | b'\t' => Ok(Some(255)),
            _ => Err(format!("invalid base64 byte: {b}")),
        }
    };
    let mut out = Vec::with_capacity(input.len() * 3 / 4);
    let mut buf = [0u8; 4];
    let mut n = 0;
    let mut pad = 0;
    for b in input.bytes() {
        match val(b)? {
            Some(255) => continue,
            Some(v) => {
                buf[n] = v;
                n += 1;
            }
            None => {
                buf[n] = 0;
                n += 1;
                pad += 1;
            }
        }
        if n == 4 {
            let triple = ((buf[0] as u32) << 18)
                | ((buf[1] as u32) << 12)
                | ((buf[2] as u32) << 6)
                | (buf[3] as u32);
            out.push(((triple >> 16) & 0xFF) as u8);
            if pad < 2 {
                out.push(((triple >> 8) & 0xFF) as u8);
            }
            if pad < 1 {
                out.push((triple & 0xFF) as u8);
            }
            n = 0;
            pad = 0;
        }
    }
    Ok(out)
}

fn decode_audio_to_16k_f32(bytes: &[u8]) -> Result<Vec<f32>, String> {
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WAVE" {
        let mut pos = 12usize;
        let mut channels = 1u16;
        let mut sample_rate = TARGET_SAMPLE_RATE;
        let mut bits_per_sample = 16u16;
        let mut audio_format = 1u16;
        let mut data_slice: Option<&[u8]> = None;

        while pos + 8 <= bytes.len() {
            let id = &bytes[pos..pos + 4];
            let sz = u32::from_le_bytes([
                bytes[pos + 4],
                bytes[pos + 5],
                bytes[pos + 6],
                bytes[pos + 7],
            ]) as usize;
            pos += 8;
            let end = pos.saturating_add(sz).min(bytes.len());
            if id == b"fmt " && end - pos >= 16 {
                audio_format = u16::from_le_bytes([bytes[pos], bytes[pos + 1]]);
                channels = u16::from_le_bytes([bytes[pos + 2], bytes[pos + 3]]);
                sample_rate = u32::from_le_bytes([
                    bytes[pos + 4],
                    bytes[pos + 5],
                    bytes[pos + 6],
                    bytes[pos + 7],
                ]);
                bits_per_sample = u16::from_le_bytes([bytes[pos + 14], bytes[pos + 15]]);
            } else if id == b"data" {
                data_slice = Some(&bytes[pos..end]);
                break;
            }
            pos = end + (sz & 1);
        }

        let data = data_slice.ok_or_else(|| "WAV missing data chunk".to_string())?;
        if audio_format != 1 || bits_per_sample != 16 {
            return Err(format!(
                "unsupported WAV format (format={audio_format}, bits={bits_per_sample}); expected 16-bit PCM"
            ));
        }
        if channels == 0 || sample_rate == 0 {
            return Err("invalid WAV channel count or sample rate".to_string());
        }
        let mono = pcm16_to_mono_f32(data, channels as usize);
        return Ok(resample_linear(&mono, sample_rate, TARGET_SAMPLE_RATE));
    }

    // Fallback: treat as raw 16 kHz mono 16-bit little-endian PCM.
    Ok(pcm16_to_mono_f32(bytes, 1))
}

fn pcm16_to_mono_f32(data: &[u8], channels: usize) -> Vec<f32> {
    let frame_bytes = channels * 2;
    let frames = data.len() / frame_bytes;
    let mut out = Vec::with_capacity(frames);
    for f in 0..frames {
        let base = f * frame_bytes;
        let mut sum = 0.0f32;
        for c in 0..channels {
            let off = base + c * 2;
            let sample = i16::from_le_bytes([data[off], data[off + 1]]);
            sum += sample as f32 / 32768.0;
        }
        out.push(sum / channels as f32);
    }
    out
}

fn resample_linear(input: &[f32], src_rate: u32, dst_rate: u32) -> Vec<f32> {
    if src_rate == dst_rate || input.is_empty() {
        return input.to_vec();
    }
    let ratio = src_rate as f64 / dst_rate as f64;
    let out_len = ((input.len() as f64) / ratio).round() as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let idx = pos.floor() as usize;
        let frac = (pos - idx as f64) as f32;
        let s0 = input[idx.min(input.len() - 1)];
        let s1 = input[(idx + 1).min(input.len() - 1)];
        out.push(s0 + (s1 - s0) * frac);
    }
    out
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}
