package com.google.android.inputmethod.latin.asr;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Standalone JVM unit test for AsrConfig per-service profile memory and migrations. */
public final class AsrConfigTest {
    private static final class MemoryPrefs implements SharedPreferences {
        final Map<String, Object> data = new HashMap<>();

        @Override public Map<String, ?> getAll() { return new HashMap<>(data); }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @Override @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            return v instanceof Set ? (Set<String>) v : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() { return new MemEditor(data); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
    }

    private static final class MemEditor implements SharedPreferences.Editor {
        private final Map<String, Object> target;
        private final Map<String, Object> pending = new HashMap<>();
        private final java.util.Set<String> removals = new java.util.HashSet<>();
        private boolean clearAll;

        MemEditor(Map<String, Object> target) { this.target = target; }
        @Override public SharedPreferences.Editor putString(String k, String v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor putStringSet(String k, Set<String> v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor putInt(String k, int v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor putLong(String k, long v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor putFloat(String k, float v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor putBoolean(String k, boolean v) { pending.put(k, v); removals.remove(k); return this; }
        @Override public SharedPreferences.Editor remove(String k) { removals.add(k); pending.remove(k); return this; }
        @Override public SharedPreferences.Editor clear() { clearAll = true; pending.clear(); removals.clear(); return this; }
        @Override public boolean commit() { apply(); return true; }
        @Override public void apply() {
            if (clearAll) target.clear();
            for (String k : removals) target.remove(k);
            target.putAll(pending);
        }
    }

    private static void eq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    private static void testFreshDefaults() {
        MemoryPrefs p = new MemoryPrefs();
        AsrConfig c = AsrConfig.load(p);
        eq(AsrConfig.PROTO_DEEPSEEK, c.protocol, "fresh protocol");
        eq(AsrConfig.DEFAULT_DEEPSEEK_URL, c.url, "fresh url");
        eq("", c.apiKey, "fresh key");
        eq(AsrConfig.CONFIG_VERSION, p.getInt("config_version", 0), "fresh version saved");
    }

    private static void testV1Migration() {
        MemoryPrefs p = new MemoryPrefs();
        p.edit()
                .putInt("config_version", 1)
                .putString("protocol", "openai")
                .putString("url", "https://old.example.com/v1")
                .putString("api_key", "sk-v1-key")
                .putInt("long_press_ms", 420)
                .putInt("silence_ms", 3000)
                .putInt("vad_rms", 800)
                .putBoolean("append_space", true)
                .apply();
        AsrConfig c = AsrConfig.load(p);
        eq(AsrConfig.PROTO_DEEPSEEK, c.protocol, "v1 migrated protocol");
        eq(AsrConfig.DEFAULT_DEEPSEEK_URL, c.url, "v1 migrated url");
        eq("sk-v1-key", c.apiKey, "v1 migrated key");
        eq(420, c.longPressMs, "v1 long_press_ms");
        eq(3000, c.silenceMs, "v1 silence_ms");
        eq(800, c.vadRms, "v1 vad_rms");
        eq(true, c.appendSpace, "v1 append_space");
        AsrConfig.ServiceProfile ds = AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK);
        eq("sk-v1-key", ds.apiKey, "v1 deepseek profile key");
        eq(AsrConfig.DEFAULT_DEEPSEEK_URL, ds.url, "v1 deepseek profile url");
    }

    private static void testV2MigrationDeepSeek() {
        MemoryPrefs p = new MemoryPrefs();
        p.edit()
                .putInt("config_version", 2)
                .putString("protocol", "deepseek")
                .putString("url", "https://api.deepseek.com/v1/tools/asr")
                .putString("api_key", "sk-ds-key")
                .putString("extra_headers", "X-Test: 1")
                .apply();
        AsrConfig c = AsrConfig.load(p);
        eq(AsrConfig.PROTO_DEEPSEEK, c.protocol, "v2 ds protocol");
        eq("https://api.deepseek.com/v1/tools/asr", c.url, "v2 ds url");
        eq("sk-ds-key", c.apiKey, "v2 ds key");
        eq("X-Test: 1", c.extraHeaders, "v2 ds headers");
        eq("sk-ds-key", AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK).apiKey, "v2 ds profile key");
    }

    private static void testV2MigrationOpenAiLocalPreservesDeepSeekKey() {
        MemoryPrefs p = new MemoryPrefs();
        p.edit()
                .putInt("config_version", 2)
                .putString("protocol", "openai")
                .putString("url", "http://127.0.0.1:8787/v1/audio/transcriptions")
                .putString("api_key", "sk-test-key")
                .putString("model", "whisper-1")
                .putString("language", "auto")
                .putInt("silence_ms", 5000)
                .apply();
        AsrConfig c = AsrConfig.load(p);
        eq(AsrConfig.PROTO_OPENAI, c.protocol, "v2 local active protocol");
        eq("http://127.0.0.1:8787/v1/audio/transcriptions", c.url, "v2 local active url");
        eq("sk-test-key", c.apiKey, "v2 local active key");
        eq(5000, c.silenceMs, "v2 local silence");

        AsrConfig.ServiceProfile oa = AsrConfig.loadProfile(p, AsrConfig.PROTO_OPENAI);
        eq("http://127.0.0.1:8787/v1/audio/transcriptions", oa.url, "v2 openai profile url");
        eq("sk-test-key", oa.apiKey, "v2 openai profile key");

        AsrConfig.ServiceProfile ds = AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK);
        eq(AsrConfig.DEFAULT_DEEPSEEK_URL, ds.url, "v2 deepseek backup url");
        eq("sk-test-key", ds.apiKey, "v2 deepseek backup key");
    }

    private static void testAllFourProfilesIndependentAndSwitchable() {
        MemoryPrefs p = new MemoryPrefs();
        Map<String, AsrConfig.ServiceProfile> profiles = new LinkedHashMap<>();

        AsrConfig.ServiceProfile ds = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_DEEPSEEK);
        ds.apiKey = "sk-ds";
        ds.extraHeaders = "X-DS: a";
        profiles.put(AsrConfig.PROTO_DEEPSEEK, ds);

        AsrConfig.ServiceProfile oa = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_OPENAI);
        oa.url = "http://127.0.0.1:8787/v1/audio/transcriptions";
        oa.apiKey = "oa-key";
        oa.model = "tinyasr";
        oa.language = "zh";
        oa.prompt = "专有名词";
        oa.extraHeaders = "X-OA: b";
        profiles.put(AsrConfig.PROTO_OPENAI, oa);

        AsrConfig.ServiceProfile raw = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_RAW);
        raw.url = "http://127.0.0.1:9000/asr";
        raw.apiKey = "raw-key";
        raw.extraHeaders = "X-Raw: c";
        profiles.put(AsrConfig.PROTO_RAW, raw);

        AsrConfig.ServiceProfile b64 = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_JSON_B64);
        b64.url = "https://gw.example.com/asr";
        b64.apiKey = "b64-key";
        b64.model = "custom-m";
        b64.language = "en";
        b64.prompt = "hello";
        b64.extraHeaders = "X-B64: d";
        profiles.put(AsrConfig.PROTO_JSON_B64, b64);

        AsrConfig c = new AsrConfig();
        c.protocol = AsrConfig.PROTO_OPENAI;
        c.applyProfile(oa);
        c.saveWithProfiles(p, profiles);

        AsrConfig loaded = AsrConfig.load(p);
        eq(AsrConfig.PROTO_OPENAI, loaded.protocol, "active openai");
        eq(oa.url, loaded.url, "active openai url");
        eq(oa.apiKey, loaded.apiKey, "active openai key");
        eq(oa.model, loaded.model, "active openai model");
        eq(oa.language, loaded.language, "active openai lang");
        eq(oa.prompt, loaded.prompt, "active openai prompt");
        eq(oa.extraHeaders, loaded.extraHeaders, "active openai headers");

        Map<String, AsrConfig.ServiceProfile> all = AsrConfig.loadAllProfiles(p);
        eq(ds.url, all.get(AsrConfig.PROTO_DEEPSEEK).url, "ds url");
        eq(ds.apiKey, all.get(AsrConfig.PROTO_DEEPSEEK).apiKey, "ds key");
        eq(ds.extraHeaders, all.get(AsrConfig.PROTO_DEEPSEEK).extraHeaders, "ds headers");
        eq(raw.url, all.get(AsrConfig.PROTO_RAW).url, "raw url");
        eq(raw.apiKey, all.get(AsrConfig.PROTO_RAW).apiKey, "raw key");
        eq(b64.url, all.get(AsrConfig.PROTO_JSON_B64).url, "b64 url");
        eq(b64.apiKey, all.get(AsrConfig.PROTO_JSON_B64).apiKey, "b64 key");
        eq(b64.model, all.get(AsrConfig.PROTO_JSON_B64).model, "b64 model");
        eq(b64.language, all.get(AsrConfig.PROTO_JSON_B64).language, "b64 lang");
        eq(b64.prompt, all.get(AsrConfig.PROTO_JSON_B64).prompt, "b64 prompt");

        // Switch active to JSON Base64 without overwriting other profiles.
        c.protocol = AsrConfig.PROTO_JSON_B64;
        c.applyProfile(all.get(AsrConfig.PROTO_JSON_B64));
        c.save(p);
        loaded = AsrConfig.load(p);
        eq(AsrConfig.PROTO_JSON_B64, loaded.protocol, "switched to b64");
        eq(b64.url, loaded.url, "switched b64 url");
        eq(oa.url, AsrConfig.loadProfile(p, AsrConfig.PROTO_OPENAI).url, "openai preserved after switch");
        eq(ds.apiKey, AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK).apiKey, "deepseek preserved after switch");

        // Built-in TinyASR profile coexists independently with DeepSeek and OpenAI.
        eq(AsrConfig.PROTO_TINYASR, AsrConfig.normalizeProtocol("tinyasr"), "tinyasr normalize");
        eq("本地 TinyASR（离线）", AsrConfig.displayName(AsrConfig.PROTO_TINYASR), "tinyasr display name");
        AsrConfig.ServiceProfile tiny = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_TINYASR);
        eq("", tiny.url, "tinyasr default url empty");
        eq("auto", tiny.language, "tinyasr default lang auto");
        tiny.prompt = "地灾监测";
        c.protocol = AsrConfig.PROTO_TINYASR;
        c.applyProfile(tiny);
        c.save(p);
        loaded = AsrConfig.load(p);
        eq(AsrConfig.PROTO_TINYASR, loaded.protocol, "switched to tinyasr");
        eq("地灾监测", loaded.prompt, "tinyasr prompt persisted");
        eq(ds.apiKey, AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK).apiKey, "deepseek preserved after tinyasr switch");
        eq(oa.url, AsrConfig.loadProfile(p, AsrConfig.PROTO_OPENAI).url, "openai preserved after tinyasr switch");

        // Resetting one protocol's defaults keeps its key and leaves others untouched.
        AsrConfig.ServiceProfile resetOa = AsrConfig.ServiceProfile.defaultFor(AsrConfig.PROTO_OPENAI);
        resetOa.apiKey = all.get(AsrConfig.PROTO_OPENAI).apiKey;
        all.put(AsrConfig.PROTO_OPENAI, resetOa);
        AsrConfig.saveAllProfiles(p, all);
        eq("", AsrConfig.loadProfile(p, AsrConfig.PROTO_OPENAI).url, "reset oa url cleared");
        eq("oa-key", AsrConfig.loadProfile(p, AsrConfig.PROTO_OPENAI).apiKey, "reset oa key kept");
        eq("sk-ds", AsrConfig.loadProfile(p, AsrConfig.PROTO_DEEPSEEK).apiKey, "ds untouched on oa reset");
        eq(b64.url, AsrConfig.loadProfile(p, AsrConfig.PROTO_JSON_B64).url, "b64 untouched on oa reset");
    }

    public static void main(String[] args) {
        testFreshDefaults();
        testV1Migration();
        testV2MigrationDeepSeek();
        testV2MigrationOpenAiLocalPreservesDeepSeekKey();
        testAllFourProfilesIndependentAndSwitchable();
        System.out.println("AsrConfigTest: ALL 5 TESTS PASSED");
    }
}
