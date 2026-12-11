package ir.tipstopnetwork.sedatype.speech

/**
 * Kotlin side of the tinyasr JNI bridge (native code:
 * app/src/main/cpp/tinyasr_jni.c, built in CI from dkaraush/tinyasr,
 * GPL-3.0-or-later — see docs/CREDITS.md).
 *
 * The native library is built per-ABI into jniLibs/ by the GitHub
 * Actions workflow; it is not committed to the repo.
 */
object TinyAsrNative {

    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun nativeVersion(): Int
    external fun nativePinToBigCores(): Int
    external fun nativeLoadFromFiles(
        asrPath: String,
        vadPath: String,
        threads: Int,
        errOut: Array<String?>
    ): Long
    external fun nativeFreeModel(ptr: Long)
    external fun nativeSessionNew(
        modelPtr: Long,
        langs: String?,
        startLang: String?,
        beam: Int,
        lowCpu: Int
    ): Long
    external fun nativeSessionPush(sessionPtr: Long, pcm: FloatArray, length: Int): ByteArray?
    external fun nativeSessionFinish(sessionPtr: Long): ByteArray?
    external fun nativeSessionFree(sessionPtr: Long)
}
