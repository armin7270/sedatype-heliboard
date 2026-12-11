/* tinyasr JNI bridge for SedaType.
 *
 * Written for SedaType against the public C API in tinyasr's
 * include/tinyasr.h (dkaraush/tinyasr, GPL-3.0-or-later).
 * SedaType is GPL-3.0-or-later too; see LICENSE and docs/CREDITS.md.
 *
 * Audio in: mono float PCM, 16 kHz, [-1, 1].
 * Session push/finish return the library's UTF-8 JSON event array;
 * we hand it to Kotlin as a byte array so no UTF-8 mangling happens
 * in NewStringUTF (model output is valid UTF-8 but may contain any
 * Persian punctuation).
 */
#define _GNU_SOURCE

#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <time.h>
#include <android/log.h>

#include "tinyasr.h"

#define LOG_TAG "SedaTypeJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static double monotonic_clock(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

/* Pin the calling thread to the big cores; returns how many were found.
 * (Pattern documented in tinyasr.h itself.) */
static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE], n = 0, max = 0, big = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (max > 0 && cap[i] * 10 >= max * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
}

static uint8_t *mmap_file(const char *path, size_t *out_len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        return NULL;
    }
    void *ptr = mmap(NULL, (size_t)st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (ptr == MAP_FAILED) return NULL;
    *out_len = (size_t)st.st_size;
    return (uint8_t *)ptr;
}

static jbyteArray cstr_to_jbytes(JNIEnv *env, const char *s) {
    if (!s) return NULL;
    size_t len = strlen(s);
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr && len > 0) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)s);
    }
    return arr;
}

JNIEXPORT jint JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativePinToBigCores(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)pin_to_big_cores();
}

JNIEXPORT jlong JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeLoadFromFiles(
        JNIEnv *env, jobject thiz, jstring jAsrPath, jstring jVadPath, jint threads, jobjectArray errOut) {
    (void)thiz;
    if (!jAsrPath || !jVadPath) return 0;

    const char *asrPath = (*env)->GetStringUTFChars(env, jAsrPath, NULL);
    const char *vadPath = (*env)->GetStringUTFChars(env, jVadPath, NULL);

    size_t asrLen = 0, vadLen = 0;
    uint8_t *asrBuf = mmap_file(asrPath, &asrLen);
    uint8_t *vadBuf = mmap_file(vadPath, &vadLen);

    (*env)->ReleaseStringUTFChars(env, jAsrPath, asrPath);
    (*env)->ReleaseStringUTFChars(env, jVadPath, vadPath);

    char err[512] = {0};
    tinyasr_models *m = NULL;
    if (!asrBuf || !vadBuf) {
        snprintf(err, sizeof err, "Failed to read model files (asr=%d, vad=%d)",
                 asrBuf != NULL, vadBuf != NULL);
    } else {
        m = tinyasr_load(asrBuf, asrLen, vadBuf, vadLen, err, sizeof err);
        if (m && threads > 1) {
            tinyasr_set_threads(m, (uint32_t)threads);
        }
    }
    if (asrBuf) munmap(asrBuf, asrLen);
    if (vadBuf) munmap(vadBuf, vadLen);

    if (!m && errOut && (*env)->GetArrayLength(env, errOut) > 0) {
        LOGE("tinyasr_load failed: %s", err);
        (*env)->SetObjectArrayElement(env, errOut, 0, (*env)->NewStringUTF(env, err));
    }
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeFreeModel(JNIEnv *env, jobject thiz, jlong ptr) {
    (void)env; (void)thiz;
    if (ptr) tinyasr_free((tinyasr_models *)(uintptr_t)ptr);
}

JNIEXPORT jlong JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeSessionNew(
        JNIEnv *env, jobject thiz, jlong modelPtr, jstring jLangs, jstring jStartLang, jint beam, jint lowCpu) {
    (void)thiz;
    const tinyasr_models *m = (const tinyasr_models *)(uintptr_t)modelPtr;
    if (!m) return 0;
    const char *langs = jLangs ? (*env)->GetStringUTFChars(env, jLangs, NULL) : NULL;
    const char *startLang = jStartLang ? (*env)->GetStringUTFChars(env, jStartLang, NULL) : NULL;
    /* lowCpu (v0.9.2): tinyasr's low_cpu mode — live refreshes go
     * greedy (beam 1) and only sentence-end / finish passes use the
     * beam; re-decodes are also spaced further apart. Big smoothness
     * win on low-end phones, at a small accuracy cost while speaking. */
    tinyasr_session *s = tinyasr_session_new(m, langs, startLang, monotonic_clock,
                                             (uint32_t)(beam < 0 ? 0 : beam), lowCpu ? 1 : 0);
    if (langs) (*env)->ReleaseStringUTFChars(env, jLangs, langs);
    if (startLang) (*env)->ReleaseStringUTFChars(env, jStartLang, startLang);
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jbyteArray JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeSessionPush(
        JNIEnv *env, jobject thiz, jlong sessionPtr, jfloatArray pcm, jint length) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionPtr;
    if (!s || !pcm || length <= 0) return NULL;
    /* Never trust the caller's length: clamp it to the real array
     * length so a mismatched count can never make tinyasr read past
     * the end of the float array (v0.4.1 hardening). */
    jsize arrayLen = (*env)->GetArrayLength(env, pcm);
    if (length > arrayLen) length = arrayLen;
    if (length <= 0) return NULL;
    jfloat *buf = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!buf) return NULL;
    const char *json = tinyasr_session_push(s, (const float *)buf, (size_t)length);
    (*env)->ReleaseFloatArrayElements(env, pcm, buf, JNI_ABORT);
    return cstr_to_jbytes(env, json);
}

JNIEXPORT jbyteArray JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeSessionFinish(JNIEnv *env, jobject thiz, jlong sessionPtr) {
    (void)thiz;
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionPtr;
    if (!s) return NULL;
    const char *json = tinyasr_session_finish(s);
    return cstr_to_jbytes(env, json);
}

JNIEXPORT void JNICALL
Java_ir_tipstopnetwork_sedatype_speech_TinyAsrNative_nativeSessionFree(JNIEnv *env, jobject thiz, jlong sessionPtr) {
    (void)env; (void)thiz;
    if (sessionPtr) tinyasr_session_free((tinyasr_session *)(uintptr_t)sessionPtr);
}
