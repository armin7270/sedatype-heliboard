// SedaType — JNI bridge to whisper.cpp (MIT, ggml-org/whisper.cpp).
// whisper.cpp is built from source in CI as static libraries and
// linked into this single libwhisper_jni.so (see build workflow).
// Models: Persian fine-tunes in GGML format (givia, Nimruz/Nava).
// Language is forced to "fa", timestamps disabled (Nava's model has
// no timestamp tokens), greedy decoding — the whisper_full defaults
// equivalent of the CLI flags: -l fa -nt.

#include <jni.h>
#include <string>
#include <vector>

#include "whisper.h"

extern "C" JNIEXPORT jlong JNICALL
Java_ir_tipstopnetwork_sedatype_speech_WhisperNative_nativeInit(
        JNIEnv *env, jobject /*thiz*/, jstring model_path) {
    const char *path = env->GetStringUTFChars(model_path, nullptr);
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(path, cparams);
    env->ReleaseStringUTFChars(model_path, path);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jstring JNICALL
Java_ir_tipstopnetwork_sedatype_speech_WhisperNative_nativeTranscribe(
        JNIEnv *env, jobject /*thiz*/, jlong ctx_ptr, jfloatArray samples) {
    auto *ctx = reinterpret_cast<whisper_context *>(ctx_ptr);
    if (ctx == nullptr) return nullptr;
    const jsize n = env->GetArrayLength(samples);
    if (n <= 0) return nullptr;
    std::vector<float> pcm(n);
    env->GetFloatArrayRegion(samples, 0, n, pcm.data());

    whisper_full_params params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.language = "fa";
    params.translate = false;
    params.no_timestamps = true;
    params.n_threads = 4;
    params.print_progress = false;
    params.print_realtime = false;
    params.print_timestamps = false;
    params.suppress_blank = true;

    if (whisper_full(ctx, params, pcm.data(), n) != 0) return nullptr;

    std::string out;
    const int n_seg = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_seg; ++i) {
        const char *seg = whisper_full_get_segment_text(ctx, i);
        if (seg == nullptr) continue;
        if (!out.empty()) out += ' ';
        out += seg;
    }
    return env->NewStringUTF(out.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_ir_tipstopnetwork_sedatype_speech_WhisperNative_nativeFree(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong ctx_ptr) {
    auto *ctx = reinterpret_cast<whisper_context *>(ctx_ptr);
    if (ctx != nullptr) whisper_free(ctx);
}
