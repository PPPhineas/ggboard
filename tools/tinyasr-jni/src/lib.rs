use std::ffi::{CStr, CString, c_char, c_void};
use std::fs;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;
use std::sync::Mutex;
use std::time::Instant;

const TARGET_SAMPLE_RATE: u32 = 16_000;
const EN_AUTO_THRESHOLD: f32 = 0.75;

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
    fn load(models_dir: &Path, threads: usize, beam: usize) -> Result<Self, String> {
        let vad_path = models_dir.join("silero_vad.onnx");
        if !vad_path.is_file() {
            return Err(format!("缺少 VAD 模型文件: {}", vad_path.display()));
        }
        let vad_bytes = fs::read(&vad_path)
            .map_err(|e| format!("读取 {} 失败: {e}", vad_path.display()))?;

        let mut models = Vec::new();
        let mut zh_idx = None;
        let mut zh_code = String::new();
        let mut en_idx = None;

        for (name, file) in [("zh", "zh.tzf"), ("en-ru-uk", "en-ru-uk.tzf")] {
            let path = models_dir.join(file);
            if !path.is_file() {
                if name == "zh" {
                    return Err(format!("缺少中文模型文件: {}", path.display()));
                }
                continue;
            }
            let mut model = tinyasr::Models::load_file(&path, &vad_path)
                .map_err(|e| format!("加载 {file} 失败: {e}"))?;
            if threads > 1 {
                model.set_threads(threads);
            }
            let langs: Vec<String> = model.langs().into_iter().map(|s| s.to_string()).collect();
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

        let lid_path = models_dir.join("tinylid.bin");
        let lid = if lid_path.is_file() {
            let mut m = tinyasr::lid::Model::from_file(&lid_path)
                .map_err(|e| format!("加载 tinylid.bin 失败: {e}"))?;
            m.set_vad(&vad_bytes)
                .map_err(|e| format!("绑定 Silero VAD 到 tinylid 失败: {e}"))?;
            if threads > 1 {
                m.set_threads(threads);
            }
            Some(m)
        } else {
            None
        };

        Ok(Self {
            zh_idx,
            default_lang: zh_code.clone(),
            zh_code,
            en_idx,
            models,
            lid,
            beam: beam.max(1),
        })
    }

    fn info(&self) -> String {
        let mut parts: Vec<String> = self
            .models
            .iter()
            .map(|m| format!("{}({})", m.name, m.langs.join(",")))
            .collect();
        if self.lid.is_some() {
            parts.push("tinylid".to_string());
        }
        parts.join(", ")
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
                        if lang.eq_ignore_ascii_case(&self.zh_code)
                            || lang.eq_ignore_ascii_case("zh")
                        {
                            return Ok((zh_i, self.zh_code.clone()));
                        }
                    }
                }
            }
            if let Some(i) = self.zh_idx {
                return Ok((i, self.default_lang.clone()));
            }
            let first = self.models.first().ok_or("未加载任何模型")?;
            let lang = first.langs.first().cloned().ok_or("模型不包含语言")?;
            return Ok((0, lang));
        }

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
        if let Some(i) = self.zh_idx {
            return Ok((i, self.default_lang.clone()));
        }
        Err(format!("不支持的语言: {req}"))
    }

    fn transcribe(&self, pcm16le: &[u8], language: &str, prompt: &str) -> Result<String, String> {
        let pcm = pcm16_mono_to_f32(pcm16le);
        if pcm.is_empty() {
            return Ok(String::new());
        }
        let _t0 = Instant::now();
        let (model_idx, chosen_lang) = self.resolve_target(language, &pcm)?;
        let model = &self.models[model_idx].model;
        let mut tr = tinyasr::Transcription::new(model, &chosen_lang, self.beam)?;
        let p = prompt.trim();
        if !p.is_empty() {
            tr.set_context(&[(p, 1.5)], 0.0);
        }
        for chunk in pcm.chunks(TARGET_SAMPLE_RATE as usize * 5) {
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
        Ok(text.trim().to_string())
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
        .find(|l| norm(l).split('-').next() == w.split('-').next())
        .map(|s| s.as_str())
}

fn pcm16_mono_to_f32(data: &[u8]) -> Vec<f32> {
    let frames = data.len() / 2;
    let mut out = Vec::with_capacity(frames);
    for f in 0..frames {
        let off = f * 2;
        let sample = i16::from_le_bytes([data[off], data[off + 1]]);
        out.push(sample as f32 / 32768.0);
    }
    out
}

unsafe fn write_err(msg: &str, err_buf: *mut c_char, err_len: usize) {
    if err_buf.is_null() || err_len == 0 {
        return;
    }
    let mut n = msg.len().min(err_len - 1);
    while !msg.is_char_boundary(n) {
        n -= 1;
    }
    unsafe {
        ptr::copy_nonoverlapping(msg.as_ptr(), err_buf as *mut u8, n);
        *err_buf.add(n) = 0;
    }
}

unsafe fn cstr_to_str<'a>(p: *const c_char) -> &'a str {
    if p.is_null() {
        return "";
    }
    unsafe { CStr::from_ptr(p) }.to_str().unwrap_or("")
}

fn make_c_string(s: String) -> *mut c_char {
    let sanitized = if s.contains('\0') {
        s.replace('\0', "")
    } else {
        s
    };
    CString::new(sanitized)
        .map(|c| c.into_raw())
        .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "C" fn ggboard_asr_create(
    models_dir: *const c_char,
    threads: i32,
    beam: i32,
    err_buf: *mut c_char,
    err_len: usize,
) -> *mut c_void {
    let res = catch_unwind(AssertUnwindSafe(|| {
        if models_dir.is_null() {
            return Err("模型目录为空".to_string());
        }
        let dir = unsafe { cstr_to_str(models_dir) };
        if dir.is_empty() {
            return Err("模型目录无效".to_string());
        }
        let t = if threads <= 0 { 4 } else { threads as usize };
        let b = if beam <= 0 {
            tinyasr::DEFAULT_BEAM
        } else {
            beam as usize
        };
        Engine::load(Path::new(dir), t, b)
    }));
    match res {
        Ok(Ok(engine)) => Box::into_raw(Box::new(Mutex::new(engine))) as *mut c_void,
        Ok(Err(e)) => {
            unsafe { write_err(&e, err_buf, err_len) };
            ptr::null_mut()
        }
        Err(_) => {
            unsafe { write_err("TinyASR 初始化发生内部异常", err_buf, err_len) };
            ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn ggboard_asr_info(handle: *mut c_void, out_info: *mut *mut c_char) -> i32 {
    if handle.is_null() || out_info.is_null() {
        return -1;
    }
    let res = catch_unwind(AssertUnwindSafe(|| {
        let m = unsafe { &*(handle as *const Mutex<Engine>) };
        let guard = m.lock().map_err(|_| "engine mutex poisoned".to_string())?;
        Ok::<String, String>(guard.info())
    }));
    match res {
        Ok(Ok(info)) => {
            unsafe { *out_info = make_c_string(info) };
            0
        }
        _ => -1,
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn ggboard_asr_transcribe(
    handle: *mut c_void,
    pcm16le: *const u8,
    pcm_len: usize,
    language: *const c_char,
    prompt: *const c_char,
    out_text: *mut *mut c_char,
    err_buf: *mut c_char,
    err_len: usize,
) -> i32 {
    if handle.is_null() || out_text.is_null() {
        unsafe { write_err("引擎句柄为空", err_buf, err_len) };
        return -1;
    }
    unsafe { *out_text = ptr::null_mut() };
    let res = catch_unwind(AssertUnwindSafe(|| {
        let m = unsafe { &*(handle as *const Mutex<Engine>) };
        let guard = m.lock().map_err(|_| "引擎锁异常".to_string())?;
        let pcm = if pcm16le.is_null() || pcm_len == 0 {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(pcm16le, pcm_len) }
        };
        let lang = unsafe { cstr_to_str(language) };
        let pr = unsafe { cstr_to_str(prompt) };
        guard.transcribe(pcm, lang, pr)
    }));
    match res {
        Ok(Ok(text)) => {
            unsafe { *out_text = make_c_string(text) };
            0
        }
        Ok(Err(e)) => {
            unsafe { write_err(&e, err_buf, err_len) };
            -1
        }
        Err(_) => {
            unsafe { write_err("TinyASR 识别发生内部异常", err_buf, err_len) };
            -1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn ggboard_asr_free_str(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(CString::from_raw(ptr));
        }));
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn ggboard_asr_destroy(handle: *mut c_void) {
    if !handle.is_null() {
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(handle as *mut Mutex<Engine>));
        }));
    }
}
