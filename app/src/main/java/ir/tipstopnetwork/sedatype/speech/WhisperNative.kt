package ir.tipstopnetwork.sedatype.speech

/**
 * Kotlin side of the whisper.cpp JNI bridge (native code:
 * app/src/main/cpp/whisper_jni.cpp; whisper.cpp is MIT, built from
 * source in CI and statically linked into libwhisper_jni.so — the
 * binary is not committed to the repo).
 */
object WhisperNative {

    init {
        System.loadLibrary("whisper_jni")
    }

    /** Returns an opaque whisper_context pointer, or 0 on failure. */
    external fun nativeInit(modelPath: String): Long

    /** Full transcription of 16 kHz mono float PCM. Blocking. */
    external fun nativeTranscribe(ctxPtr: Long, samples: FloatArray): String?

    external fun nativeFree(ctxPtr: Long)
}
