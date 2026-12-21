package com.google.android.inputmethod.latin.asr;

import android.content.Context;
import android.content.SharedPreferences;

/** Persistent configuration shared by the patched IME and the settings Activity. */
public final class AsrConfig {
    public static final String PREFS = "yg_asr_config";
    public static final int CONFIG_VERSION = 2;
    public static final String DEFAULT_DEEPSEEK_URL = "https://api.deepseek.com/v1/tools/asr";
    public static final String PROTO_DEEPSEEK = "deepseek";
    public static final String PROTO_OPENAI = "openai";
    public static final String PROTO_RAW = "raw";
    public static final String PROTO_JSON_B64 = "json_b64";

    public String url = DEFAULT_DEEPSEEK_URL;
    public String apiKey = "";
    public String model = "whisper-1";
    public String language = "auto";
    public String prompt = "";
    public String extraHeaders = "";
    public String protocol = PROTO_DEEPSEEK;
    public int timeoutSec = 60;
    public int maxRecordSec = 120;
    public int silenceMs = 2000;
    public int longPressMs = 350;
    public int vadRms = 600;
    public boolean appendSpace = false;

    public static AsrConfig load(Context context) {
        AsrConfig c = new AsrConfig();
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int version = p.getInt("config_version", 1);
        if (version < CONFIG_VERSION) {
            // v1 是通用/OpenAI 配置；升级到 ggboard v2 时切到 DeepSeek 默认服务，
            // 保留 API Key 与语音输入手感相关的偏好。
            c.apiKey = p.getString("api_key", "");
            c.longPressMs = p.getInt("long_press_ms", c.longPressMs);
            c.silenceMs = p.getInt("silence_ms", c.silenceMs);
            c.vadRms = p.getInt("vad_rms", c.vadRms);
            c.appendSpace = p.getBoolean("append_space", c.appendSpace);
            c.sanitize();
            c.save(context);
            return c;
        }
        c.url = p.getString("url", c.url);
        c.apiKey = p.getString("api_key", c.apiKey);
        c.model = p.getString("model", c.model);
        c.language = p.getString("language", c.language);
        c.prompt = p.getString("prompt", c.prompt);
        c.extraHeaders = p.getString("extra_headers", c.extraHeaders);
        c.protocol = p.getString("protocol", c.protocol);
        c.timeoutSec = p.getInt("timeout_sec", c.timeoutSec);
        c.maxRecordSec = p.getInt("max_record_sec", c.maxRecordSec);
        c.silenceMs = p.getInt("silence_ms", c.silenceMs);
        c.longPressMs = p.getInt("long_press_ms", c.longPressMs);
        c.vadRms = p.getInt("vad_rms", c.vadRms);
        c.appendSpace = p.getBoolean("append_space", c.appendSpace);
        c.sanitize();
        return c;
    }

    public void save(Context context) {
        sanitize();
        SharedPreferences.Editor e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString("url", url);
        e.putString("api_key", apiKey);
        e.putString("model", model);
        e.putString("language", language);
        e.putString("prompt", prompt);
        e.putString("extra_headers", extraHeaders);
        e.putString("protocol", protocol);
        e.putInt("timeout_sec", timeoutSec);
        e.putInt("max_record_sec", maxRecordSec);
        e.putInt("silence_ms", silenceMs);
        e.putInt("long_press_ms", longPressMs);
        e.putInt("vad_rms", vadRms);
        e.putBoolean("append_space", appendSpace);
        e.putInt("config_version", CONFIG_VERSION);
        e.apply();
    }

    public void sanitize() {
        if (url == null) url = "";
        if (apiKey == null) apiKey = "";
        if (model == null) model = "";
        if (language == null) language = "";
        if (prompt == null) prompt = "";
        if (extraHeaders == null) extraHeaders = "";
        if (!PROTO_DEEPSEEK.equals(protocol) && !PROTO_RAW.equals(protocol) && !PROTO_JSON_B64.equals(protocol)) {
            protocol = PROTO_OPENAI;
        }
        timeoutSec = clamp(timeoutSec, 3, 300);
        maxRecordSec = clamp(maxRecordSec, 5, 120);
        silenceMs = clamp(silenceMs, 0, 15000);
        longPressMs = clamp(longPressMs, 250, 1500);
        vadRms = clamp(vadRms, 100, 5000);
    }

    public static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
