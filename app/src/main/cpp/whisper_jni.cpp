#include <jni.h>
#include <string>
#include <vector>
#include <atomic>
#include <cstdint>
#include <android/log.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include "whisper.h"

#define LOG_TAG "WhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::atomic<bool> g_abort_flag{false};

struct CallbackHolder {
    JNIEnv *env;
    jobject callbackObj;
    jmethodID onProgressMethod;
};

struct AssetLoaderCtx {
    AAsset *asset;
    bool is_eof;
};

extern "C" JNIEXPORT jlong JNICALL
Java_com_offline_srt_WhisperBridge_nativeInit(JNIEnv *env, jobject, jstring modelPath) {
    const char *path = env->GetStringUTFChars(modelPath, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    struct whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(modelPath, path);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_offline_srt_WhisperBridge_nativeInitFromAsset(JNIEnv *env, jobject, jobject assetManager, jstring assetName) {
    AAssetManager *mgr = AAssetManager_fromJava(env, assetManager);
    if (!mgr) return 0;
    const char *name = env->GetStringUTFChars(assetName, nullptr);
    AAsset *asset = AAssetManager_open(mgr, name, AASSET_MODE_STREAMING);
    env->ReleaseStringUTFChars(assetName, name);
    if (!asset) { LOGE("Failed to open APK asset"); return 0; }

    auto *loaderCtx = new AssetLoaderCtx{asset, false};
    whisper_model_loader loader{};
    loader.context = loaderCtx;
    loader.read = [](void *ctx, void *output, size_t read_size) -> size_t {
        auto *c = static_cast<AssetLoaderCtx *>(ctx);
        size_t total = 0;
        auto *dst = static_cast<uint8_t *>(output);
        while (total < read_size) {
            int r = AAsset_read(c->asset, dst + total, read_size - total);
            if (r <= 0) { c->is_eof = true; break; }
            total += static_cast<size_t>(r);
        }
        return total;
    };
    loader.eof = [](void *ctx) -> bool {
        auto *c = static_cast<AssetLoaderCtx *>(ctx);
        return c->is_eof || (AAsset_getRemainingLength64(c->asset) <= 0);
    };
    loader.close = [](void *ctx) {
        auto *c = static_cast<AssetLoaderCtx *>(ctx);
        if (c->asset) { AAsset_close(c->asset); c->asset = nullptr; }
    };

    whisper_context_params cparams = whisper_context_default_params();
    struct whisper_context *ctx = whisper_init_with_params(&loader, cparams);
    delete loaderCtx;
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_offline_srt_WhisperBridge_nativeAbort(JNIEnv *, jobject) {
    g_abort_flag.store(true);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_offline_srt_WhisperBridge_nativeTranscribe(
        JNIEnv *env, jobject, jlong ctxPtr, jfloatArray audioData, jstring language,
        jboolean translate, jint threads, jint maxCharsPerLine, jobject callback) {
    auto *ctx = reinterpret_cast<struct whisper_context *>(ctxPtr);
    if (!ctx) return -1;
    g_abort_flag.store(false);

    jsize len = env->GetArrayLength(audioData);
    std::vector<float> pcm(len);
    env->GetFloatArrayRegion(audioData, 0, len, pcm.data());

    const char *langCStr = env->GetStringUTFChars(language, nullptr);
    std::string langStr(langCStr);
    env->ReleaseStringUTFChars(language, langCStr);

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onProgressMid = env->GetMethodID(cbClass, "onProgress", "(I)V");
    jmethodID onSegmentMid = env->GetMethodID(cbClass, "onSegment", "(JJLjava/lang/String;)V");
    CallbackHolder holder{env, callback, onProgressMid};

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = threads;
    params.translate = (translate == JNI_TRUE);
    params.language = (langStr == "auto") ? "auto" : langStr.c_str();
    params.detect_language = false;
    params.print_realtime = false;
    params.print_progress = false;
    params.print_timestamps = false;
    params.no_timestamps = false;
    if (maxCharsPerLine > 0) {
        params.max_len = maxCharsPerLine;
        params.token_timestamps = true;
        params.split_on_word = true;
    }
    params.progress_callback = [](struct whisper_context *, struct whisper_state *, int progress, void *user_data) {
        auto *h = static_cast<CallbackHolder *>(user_data);
        if (h && h->env && h->callbackObj && h->onProgressMethod) {
            h->env->CallVoidMethod(h->callbackObj, h->onProgressMethod, progress);
        }
    };
    params.progress_callback_user_data = &holder;
    params.abort_callback = [](void *) -> bool { return g_abort_flag.load(); };

    int ret = whisper_full(ctx, params, pcm.data(), static_cast<int>(pcm.size()));
    if (ret != 0 || g_abort_flag.load()) return g_abort_flag.load() ? -2 : ret;

    int n_segments = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_segments; ++i) {
        const char *text = whisper_full_get_segment_text(ctx, i);
        int64_t t0_ms = whisper_full_get_segment_t0(ctx, i) * 10LL;
        int64_t t1_ms = whisper_full_get_segment_t1(ctx, i) * 10LL;
        jstring jText = env->NewStringUTF(text ? text : "");
        env->CallVoidMethod(callback, onSegmentMid, static_cast<jlong>(t0_ms), static_cast<jlong>(t1_ms), jText);
        env->DeleteLocalRef(jText);
    }
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_offline_srt_WhisperBridge_nativeFree(JNIEnv *, jobject, jlong ctxPtr) {
    auto *ctx = reinterpret_cast<struct whisper_context *>(ctxPtr);
    if (ctx) whisper_free(ctx);
}
