package com.google.android.inputmethod.latin.asr;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.Map;

/** Persistent configuration shared by the patched IME and the settings Activity. */
public final class AsrConfig {
    public static final String PREFS = "yg_asr_config";
    public static final int CONFIG_VERSION = 3;
    public static final String DEFAULT_DEEPSEEK_URL = "https://api.deepseek.com/v1/tools/asr";
    public static final String PROTO_DEEPSEEK = "deepseek";
    public static final String PROTO_TINYASR = "tinyasr";
    public static final String PROTO_OPENAI = "openai";
    public static final String PROTO_RAW = "raw";
    public static final String PROTO_JSON_B64 = "json_b64";
    public static final String[] ALL_PROTOCOLS = new String[]{
            PROTO_DEEPSEEK, PROTO_TINYASR, PROTO_OPENAI, PROTO_RAW, PROTO_JSON_B64
    };

    /** Per-protocol service credentials and request parameters. */
    public static final class ServiceProfile {
        public String url = "";
        public String apiKey = "";
        public String model = "";
        public String language = "auto";
        public String prompt = "";
        public String extraHeaders = "";

        public ServiceProfile copy() {
            ServiceProfile c = new ServiceProfile();
            c.url = url;
            c.apiKey = apiKey;
            c.model = model;
            c.language = language;
            c.prompt = prompt;
            c.extraHeaders = extraHeaders;
            c.sanitize();
            return c;
        }

        public void sanitize() {
            if (url == null) url = "";
            if (apiKey == null) apiKey = "";
            if (model == null) model = "";
            if (language == null) language = "";
            if (prompt == null) prompt = "";
            if (extraHeaders == null) extraHeaders = "";
        }

        public static ServiceProfile defaultFor(String protocol) {
            String p = normalizeProtocol(protocol);
            ServiceProfile sp = new ServiceProfile();
            if (PROTO_DEEPSEEK.equals(p)) {
                sp.url = DEFAULT_DEEPSEEK_URL;
                sp.model = "";
            } else if (PROTO_TINYASR.equals(p)) {
                sp.url = "";
                sp.model = "";
            } else if (PROTO_OPENAI.equals(p)) {
                sp.url = "";
                sp.model = "whisper-1";
            } else if (PROTO_RAW.equals(p)) {
                sp.url = "";
                sp.model = "";
            } else {
                sp.url = "";
                sp.model = "whisper-1";
            }
            sp.apiKey = "";
            sp.language = "auto";
            sp.prompt = "";
            sp.extraHeaders = "";
            return sp;
        }
    }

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

    public static String normalizeProtocol(String protocol) {
        if (PROTO_DEEPSEEK.equals(protocol)) return PROTO_DEEPSEEK;
        if (PROTO_TINYASR.equals(protocol)) return PROTO_TINYASR;
        if (PROTO_RAW.equals(protocol)) return PROTO_RAW;
        if (PROTO_JSON_B64.equals(protocol)) return PROTO_JSON_B64;
        return PROTO_OPENAI;
    }

    public static String displayName(String protocol) {
        String p = normalizeProtocol(protocol);
        if (PROTO_DEEPSEEK.equals(p)) return "DeepSeek";
        if (PROTO_TINYASR.equals(p)) return "本地 TinyASR（离线）";
        if (PROTO_RAW.equals(p)) return "原始 WAV";
        if (PROTO_JSON_B64.equals(p)) return "JSON Base64";
        return "OpenAI 兼容";
    }

    private static String profileKey(String protocol, String field) {
        return "profile_" + normalizeProtocol(protocol) + "_" + field;
    }

    private static boolean isLocalUrl(String rawUrl) {
        if (rawUrl == null) return false;
        String u = rawUrl.trim().toLowerCase();
        return u.contains("://127.0.0.1") || u.contains("://localhost")
                || u.contains("://[::1]") || u.contains("://10.0.2.2");
    }

    public ServiceProfile toProfile() {
        ServiceProfile sp = new ServiceProfile();
        sp.url = url;
        sp.apiKey = apiKey;
        sp.model = model;
        sp.language = language;
        sp.prompt = prompt;
        sp.extraHeaders = extraHeaders;
        sp.sanitize();
        return sp;
    }

    public void applyProfile(ServiceProfile profile) {
        ServiceProfile sp = profile == null ? ServiceProfile.defaultFor(protocol) : profile.copy();
        url = sp.url;
        apiKey = sp.apiKey;
        model = sp.model;
        language = sp.language;
        prompt = sp.prompt;
        extraHeaders = sp.extraHeaders;
    }

    public static AsrConfig load(Context context) {
        return load(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    static AsrConfig load(SharedPreferences p) {
        AsrConfig c = new AsrConfig();
        int version = p.getInt("config_version", 1);
        if (version < 2) {
            // v1 是通用/OpenAI 配置；升级时切到 DeepSeek 默认服务，
            // 保留 API Key 与语音输入手感相关的偏好。
            c.protocol = PROTO_DEEPSEEK;
            c.applyProfile(ServiceProfile.defaultFor(PROTO_DEEPSEEK));
            c.apiKey = p.getString("api_key", "");
            c.longPressMs = p.getInt("long_press_ms", c.longPressMs);
            c.silenceMs = p.getInt("silence_ms", c.silenceMs);
            c.vadRms = p.getInt("vad_rms", c.vadRms);
            c.appendSpace = p.getBoolean("append_space", c.appendSpace);
            c.sanitize();
            c.save(p);
            return c;
        }
        if (version == 2) {
            // v2 -> v3 无损迁移：把当前扁平配置归档到对应协议的 profile 中，
            // 若当前切在本地 OpenAI/兼容服务且保留了 sk- 密钥，则同时备份到 DeepSeek profile。
            c.protocol = normalizeProtocol(p.getString("protocol", PROTO_DEEPSEEK));
            c.url = p.getString("url", PROTO_DEEPSEEK.equals(c.protocol) ? DEFAULT_DEEPSEEK_URL : "");
            c.apiKey = p.getString("api_key", "");
            c.model = p.getString("model", ServiceProfile.defaultFor(c.protocol).model);
            c.language = p.getString("language", "auto");
            c.prompt = p.getString("prompt", "");
            c.extraHeaders = p.getString("extra_headers", "");
            c.timeoutSec = p.getInt("timeout_sec", c.timeoutSec);
            c.maxRecordSec = p.getInt("max_record_sec", c.maxRecordSec);
            c.silenceMs = p.getInt("silence_ms", c.silenceMs);
            c.longPressMs = p.getInt("long_press_ms", c.longPressMs);
            c.vadRms = p.getInt("vad_rms", c.vadRms);
            c.appendSpace = p.getBoolean("append_space", c.appendSpace);
            c.sanitize();

            Map<String, ServiceProfile> migrated = new LinkedHashMap<>();
            migrated.put(c.protocol, c.toProfile());
            if (!PROTO_DEEPSEEK.equals(c.protocol) && !p.getBoolean(profileKey(PROTO_DEEPSEEK, "saved"), false)) {
                ServiceProfile ds = ServiceProfile.defaultFor(PROTO_DEEPSEEK);
                if (c.apiKey.trim().startsWith("sk-") && isLocalUrl(c.url)) {
                    ds.apiKey = c.apiKey;
                }
                migrated.put(PROTO_DEEPSEEK, ds);
            }
            c.saveWithProfiles(p, migrated);
            return c;
        }
        c.protocol = normalizeProtocol(p.getString("protocol", PROTO_DEEPSEEK));
        c.applyProfile(loadProfile(p, c.protocol));
        c.timeoutSec = p.getInt("timeout_sec", c.timeoutSec);
        c.maxRecordSec = p.getInt("max_record_sec", c.maxRecordSec);
        c.silenceMs = p.getInt("silence_ms", c.silenceMs);
        c.longPressMs = p.getInt("long_press_ms", c.longPressMs);
        c.vadRms = p.getInt("vad_rms", c.vadRms);
        c.appendSpace = p.getBoolean("append_space", c.appendSpace);
        c.sanitize();
        return c;
    }

    public static ServiceProfile loadProfile(Context context, String protocol) {
        return loadProfile(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), protocol);
    }

    static ServiceProfile loadProfile(SharedPreferences p, String protocol) {
        String proto = normalizeProtocol(protocol);
        ServiceProfile sp = ServiceProfile.defaultFor(proto);
        if (p.getBoolean(profileKey(proto, "saved"), false)) {
            sp.url = p.getString(profileKey(proto, "url"), sp.url);
            sp.apiKey = p.getString(profileKey(proto, "api_key"), sp.apiKey);
            sp.model = p.getString(profileKey(proto, "model"), sp.model);
            sp.language = p.getString(profileKey(proto, "language"), sp.language);
            sp.prompt = p.getString(profileKey(proto, "prompt"), sp.prompt);
            sp.extraHeaders = p.getString(profileKey(proto, "extra_headers"), sp.extraHeaders);
            sp.sanitize();
            return sp;
        }
        String flatProto = normalizeProtocol(p.getString("protocol", PROTO_DEEPSEEK));
        if (proto.equals(flatProto)) {
            sp.url = p.getString("url", sp.url);
            sp.apiKey = p.getString("api_key", sp.apiKey);
            sp.model = p.getString("model", sp.model);
            sp.language = p.getString("language", sp.language);
            sp.prompt = p.getString("prompt", sp.prompt);
            sp.extraHeaders = p.getString("extra_headers", sp.extraHeaders);
        }
        sp.sanitize();
        return sp;
    }

    public static Map<String, ServiceProfile> loadAllProfiles(Context context) {
        return loadAllProfiles(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    static Map<String, ServiceProfile> loadAllProfiles(SharedPreferences p) {
        Map<String, ServiceProfile> out = new LinkedHashMap<>();
        for (String proto : ALL_PROTOCOLS) {
            out.put(proto, loadProfile(p, proto));
        }
        return out;
    }

    static void saveAllProfiles(SharedPreferences p, Map<String, ServiceProfile> profiles) {
        if (profiles == null || profiles.isEmpty()) return;
        SharedPreferences.Editor e = p.edit();
        for (Map.Entry<String, ServiceProfile> entry : profiles.entrySet()) {
            writeProfile(e, entry.getKey(), entry.getValue());
        }
        e.apply();
    }

    public void save(Context context) {
        save(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    void save(SharedPreferences p) {
        saveWithProfiles(p, null);
    }

    public void saveWithProfiles(Context context, Map<String, ServiceProfile> profiles) {
        saveWithProfiles(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE), profiles);
    }

    void saveWithProfiles(SharedPreferences p, Map<String, ServiceProfile> profiles) {
        sanitize();
        SharedPreferences.Editor e = p.edit();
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
        if (profiles != null) {
            for (Map.Entry<String, ServiceProfile> entry : profiles.entrySet()) {
                writeProfile(e, entry.getKey(), entry.getValue());
            }
        }
        writeProfile(e, protocol, toProfile());
        e.apply();
    }

    private static void writeProfile(SharedPreferences.Editor e, String protocol, ServiceProfile profile) {
        String proto = normalizeProtocol(protocol);
        ServiceProfile sp = profile == null ? ServiceProfile.defaultFor(proto) : profile.copy();
        e.putBoolean(profileKey(proto, "saved"), true);
        e.putString(profileKey(proto, "url"), sp.url);
        e.putString(profileKey(proto, "api_key"), sp.apiKey);
        e.putString(profileKey(proto, "model"), sp.model);
        e.putString(profileKey(proto, "language"), sp.language);
        e.putString(profileKey(proto, "prompt"), sp.prompt);
        e.putString(profileKey(proto, "extra_headers"), sp.extraHeaders);
    }

    public void sanitize() {
        if (url == null) url = "";
        if (apiKey == null) apiKey = "";
        if (model == null) model = "";
        if (language == null) language = "";
        if (prompt == null) prompt = "";
        if (extraHeaders == null) extraHeaders = "";
        protocol = normalizeProtocol(protocol);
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
