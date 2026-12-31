package com.google.android.inputmethod.latin.asr;

import android.content.Context;

import java.io.File;

/** In-process JNI wrapper for Telegram TinyASR (INT4 Zipformer + Silero VAD + optional TinyLID). */
public final class TinyAsrNative {
    public static final int DEFAULT_THREADS = 4;
    public static final int DEFAULT_BEAM = 4;

    private static final Object LOCK = new Object();
    private static boolean sLoaded;
    private static long sHandle;
    private static String sLoadedDir;
    private static int sLoadedThreads;
    private static int sLoadedBeam;

    private TinyAsrNative() {}

    private static void ensureLoaded() {
        synchronized (LOCK) {
            if (sLoaded) return;
            try {
                System.loadLibrary("tinyasr_jni");
                sLoaded = true;
            } catch (Throwable t) {
                throw new IllegalStateException("加载内置 TinyASR 原生库失败: " + t.getMessage(), t);
            }
        }
    }

    public static String defaultModelsDirPath(Context ctx) {
        if (ctx != null) {
            File ext = ctx.getExternalFilesDir("tinyasr");
            if (ext != null) return ext.getAbsolutePath();
            return new File(ctx.getFilesDir(), "tinyasr").getAbsolutePath();
        }
        return "/sdcard/Android/data/com.google.android.inputmethod.latin/files/tinyasr";
    }

    public static File resolveModelsDir(Context ctx, String customPath) {
        String p = customPath == null ? "" : customPath.trim();
        if (!p.isEmpty() && !p.startsWith("http://") && !p.startsWith("https://")) {
            return new File(p);
        }
        return new File(defaultModelsDirPath(ctx));
    }

    public static boolean hasRequiredModels(Context ctx, AsrConfig cfg) {
        File dir = resolveModelsDir(ctx, cfg == null ? "" : cfg.url);
        File zh = new File(dir, "zh.tzf");
        File vad = new File(dir, "silero_vad.onnx");
        return zh.isFile() && zh.canRead() && vad.isFile() && vad.canRead();
    }

    private static long ensureHandle(Context ctx, AsrConfig cfg, int threads, int beam) {
        ensureLoaded();
        File dir = resolveModelsDir(ctx, cfg == null ? "" : cfg.url);
        String dirPath = dir.getAbsolutePath();
        if (!dir.isDirectory()) {
            throw new IllegalStateException("模型目录不存在: " + dirPath);
        }
        File zh = new File(dir, "zh.tzf");
        File vad = new File(dir, "silero_vad.onnx");
        if (!zh.isFile()) {
            throw new IllegalStateException("缺少 zh.tzf，请放入目录: " + dirPath);
        }
        if (!vad.isFile()) {
            throw new IllegalStateException("缺少 silero_vad.onnx，请放入目录: " + dirPath);
        }
        if (sHandle != 0 && dirPath.equals(sLoadedDir)
                && sLoadedThreads == threads && sLoadedBeam == beam) {
            return sHandle;
        }
        if (sHandle != 0) {
            try {
                nativeDestroy(sHandle);
            } catch (Throwable ignored) {}
            sHandle = 0;
            sLoadedDir = null;
        }
        long h = nativeInit(dirPath, threads, beam);
        if (h == 0) {
            throw new IllegalStateException("TinyASR 初始化失败: " + dirPath);
        }
        sHandle = h;
        sLoadedDir = dirPath;
        sLoadedThreads = threads;
        sLoadedBeam = beam;
        return h;
    }

    public static String transcribePcm16(Context ctx, AsrConfig cfg, byte[] pcm16le) {
        synchronized (LOCK) {
            long h = ensureHandle(ctx, cfg, DEFAULT_THREADS, DEFAULT_BEAM);
            String lang = (cfg != null && cfg.language != null) ? cfg.language.trim() : "auto";
            String prompt = (cfg != null && cfg.prompt != null) ? cfg.prompt.trim() : "";
            String out = nativeTranscribe(h, pcm16le == null ? new byte[0] : pcm16le, lang, prompt);
            return out == null ? "" : out.trim();
        }
    }

    public static String testAndInfo(Context ctx, AsrConfig cfg) {
        synchronized (LOCK) {
            long h = ensureHandle(ctx, cfg, DEFAULT_THREADS, DEFAULT_BEAM);
            nativeTranscribe(h, new byte[16000], "auto", "");
            String info = nativeInfo(h);
            return info == null ? "" : info;
        }
    }

    public static void release() {
        synchronized (LOCK) {
            if (sHandle != 0) {
                try {
                    nativeDestroy(sHandle);
                } catch (Throwable ignored) {}
                sHandle = 0;
                sLoadedDir = null;
            }
        }
    }

    private static native long nativeInit(String modelsDir, int threads, int beam);
    private static native String nativeInfo(long handle);
    private static native String nativeTranscribe(long handle, byte[] pcm16le, String language, String prompt);
    private static native void nativeDestroy(long handle);
}
