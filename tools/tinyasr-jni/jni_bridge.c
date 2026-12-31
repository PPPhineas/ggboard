#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stddef.h>
#include <time.h>

#define LOG_TAG "TinyAsrJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern void *ggboard_asr_create(const char *models_dir, int32_t threads, int32_t beam,
                                char *err_buf, size_t err_len);
extern int32_t ggboard_asr_info(void *handle, char **out_info);
extern int32_t ggboard_asr_transcribe(void *handle, const uint8_t *pcm16le, size_t pcm_len,
                                      const char *language, const char *prompt,
                                      char **out_text, char *err_buf, size_t err_len);
extern void ggboard_asr_free_str(char *ptr);
extern void ggboard_asr_destroy(void *handle);

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static void throw_state_err(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg && msg[0] ? msg : "TinyASR error");
    }
}

JNIEXPORT jlong JNICALL
Java_com_google_android_inputmethod_latin_asr_TinyAsrNative_nativeInit(
        JNIEnv *env, jclass clazz, jstring modelsDir, jint threads, jint beam) {
    (void)clazz;
    if (modelsDir == NULL) {
        throw_state_err(env, "模型目录为空");
        return 0;
    }
    const char *dir = (*env)->GetStringUTFChars(env, modelsDir, NULL);
    if (dir == NULL) {
        throw_state_err(env, "读取模型目录失败");
        return 0;
    }
    char err[512];
    err[0] = '\0';
    int64_t t0 = now_ms();
    void *h = ggboard_asr_create(dir, threads, beam, err, sizeof(err));
    int64_t cost = now_ms() - t0;
    LOGI("init dir=%s threads=%d beam=%d ok=%d ms=%lld",
         dir, threads, beam, h != NULL ? 1 : 0, (long long)cost);
    (*env)->ReleaseStringUTFChars(env, modelsDir, dir);
    if (h == NULL) {
        LOGE("init failed: %s", err);
        throw_state_err(env, err);
        return 0;
    }
    return (jlong)(uintptr_t)h;
}

JNIEXPORT jstring JNICALL
Java_com_google_android_inputmethod_latin_asr_TinyAsrNative_nativeInfo(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (handle == 0) {
        return (*env)->NewStringUTF(env, "");
    }
    char *info = NULL;
    int32_t rc = ggboard_asr_info((void *)(uintptr_t)handle, &info);
    if (rc != 0 || info == NULL) {
        return (*env)->NewStringUTF(env, "");
    }
    jstring ret = (*env)->NewStringUTF(env, info);
    ggboard_asr_free_str(info);
    return ret;
}

JNIEXPORT jstring JNICALL
Java_com_google_android_inputmethod_latin_asr_TinyAsrNative_nativeTranscribe(
        JNIEnv *env, jclass clazz, jlong handle, jbyteArray pcm16le, jstring language, jstring prompt) {
    (void)clazz;
    if (handle == 0) {
        throw_state_err(env, "TinyASR 引擎未初始化");
        return NULL;
    }
    const char *lang = language != NULL ? (*env)->GetStringUTFChars(env, language, NULL) : NULL;
    const char *pr = prompt != NULL ? (*env)->GetStringUTFChars(env, prompt, NULL) : NULL;
    jbyte *bytes = NULL;
    jsize len = 0;
    if (pcm16le != NULL) {
        len = (*env)->GetArrayLength(env, pcm16le);
        if (len > 0) {
            bytes = (*env)->GetByteArrayElements(env, pcm16le, NULL);
        }
    }

    char *out_text = NULL;
    char err[512];
    err[0] = '\0';
    int64_t t0 = now_ms();
    int32_t rc = ggboard_asr_transcribe(
            (void *)(uintptr_t)handle,
            (const uint8_t *)bytes,
            (size_t)(len > 0 ? len : 0),
            lang, pr, &out_text, err, sizeof(err));
    int64_t cost = now_ms() - t0;

    if (bytes != NULL) {
        (*env)->ReleaseByteArrayElements(env, pcm16le, bytes, JNI_ABORT);
    }
    if (lang != NULL) {
        (*env)->ReleaseStringUTFChars(env, language, lang);
    }
    if (pr != NULL) {
        (*env)->ReleaseStringUTFChars(env, prompt, pr);
    }

    if (rc != 0) {
        LOGE("transcribe failed bytes=%d ms=%lld err=%s", (int)len, (long long)cost, err);
        throw_state_err(env, err);
        return NULL;
    }
    LOGI("transcribe bytes=%d audio_ms=%d infer_ms=%lld",
         (int)len, (int)(len / 32), (long long)cost);
    jstring ret = (*env)->NewStringUTF(env, out_text != NULL ? out_text : "");
    if (out_text != NULL) {
        ggboard_asr_free_str(out_text);
    }
    return ret;
}

JNIEXPORT void JNICALL
Java_com_google_android_inputmethod_latin_asr_TinyAsrNative_nativeDestroy(
        JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    if (handle != 0) {
        ggboard_asr_destroy((void *)(uintptr_t)handle);
        LOGI("destroyed handle");
    }
}
