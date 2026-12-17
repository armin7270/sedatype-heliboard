package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * On-device storage + download of the offline Persian language pack.
 *
 * The pack is tinyasr's official public `en-fa` model (Persian + English,
 * Zipformer2, GPL-3.0-or-later), downloaded from the tinyasr GitHub repo:
 *   en-fa.tzf.gz        30,111,631 bytes (28.7 MiB) -> en-fa.tzf
 *   silero_vad.onnx.gz   1,936,861 bytes            -> silero_vad.onnx
 * Both live in app-private storage: filesDir/models/.
 */
object ModelStore {

    const val MODEL_ID = "en-fa"
    // v0.9.5: Google Drive is the PRIMARY host for both tinyasr
    // files (fast + unfiltered from Iran, resumable — verified
    // 2026-12-10); the original raw.githubusercontent.com URLs are
    // the last-resort fallback.
    const val MODEL_GZ_URL =
        "https://drive.usercontent.google.com/download?id=1rfvU-pfTCtkx-feVdRKJ72xeBhPWIYni&export=download&confirm=t"
    const val MODEL_GZ_FALLBACK_URL =
        "https://raw.githubusercontent.com/dkaraush/tinyasr/main/models/en-fa.tzf.gz"
    const val MODEL_GZ_BYTES = 30_111_631L

    /**
     * Pinned SHA-256 of the downloaded archives (step 2). Upstream
     * publishes no checksum; these two were computed 2026-12-16 from
     * the real files in dkaraush/tinyasr at fe093cb2 (en-fa.tzf.gz
     * 30,111,631 bytes, silero_vad.onnx.gz 1,936,861 bytes — both
     * byte-identical to the previous pin). A host serving different
     * bytes fails verification and the downloader moves to the next
     * host. Lombalo has no trusted hash yet: null = UNKNOWN, only
     * size+magic are checked; never guessed.
     */
    const val MODEL_GZ_SHA256 =
        "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411"
    const val VAD_GZ_SHA256 =
        "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"
    val LOMBALO_SHA256: String? = null
    const val VAD_GZ_URL =
        "https://drive.usercontent.google.com/download?id=1Y3y3Iyvq6X8SfU8_JPjCstVCXLpcWFb9&export=download&confirm=t"
    const val VAD_GZ_FALLBACK_URL =
        "https://raw.githubusercontent.com/dkaraush/tinyasr/main/models/silero_vad.onnx.gz"
    const val VAD_GZ_BYTES = 1_936_861L

    // jsDelivr CDN mirror of the small VAD file, first fallback
    // after Drive (verified reachable + correct file on
    // 2026-12-10). The 30 MB model file is NOT mirrored there —
    // jsDelivr refuses GitHub files over 20 MB (HTTP 403).
    const val VAD_GZ_MIRROR_URL =
        "https://cdn.jsdelivr.net/gh/dkaraush/tinyasr@main/models/silero_vad.onnx.gz"

    fun modelsDir(context: Context): File =
        File(context.filesDir, "models").apply { if (!exists()) mkdirs() }

    fun modelFile(context: Context): File = File(modelsDir(context), "$MODEL_ID.tzf")

    fun lombaloFile(context: Context): File = File(modelsDir(context), "lombalo.tzf")

    fun isLombaloDownloaded(context: Context): Boolean {
        val f = lombaloFile(context)
        return f.exists() && f.length() > 20_000_000L
    }

    /** The pack the engine should load, per the Settings choice. */
    fun activeModelFile(context: Context): File =
        if (SpeechSettings.getFaModel(context) == SpeechSettings.FA_MODEL_LOMBALO &&
            isLombaloDownloaded(context)
        ) lombaloFile(context) else modelFile(context)

    fun vadFile(context: Context): File = File(modelsDir(context), "silero_vad.onnx")

    fun isDownloaded(context: Context): Boolean {
        val m = modelFile(context)
        val v = vadFile(context)
        return m.exists() && m.length() > 20_000_000L &&
            v.exists() && v.length() > 500_000L
    }

    /**
     * Verify a freshly downloaded archive before extraction. A
     * mismatch means complete-but-corrupt: the file is deleted so a
     * later attempt never resumes corrupt bytes, and download fails
     * with a clear message. UNKNOWN (no pinned hash) passes through
     * to the size+magic checks.
     */
    private fun verifyDownloaded(file: File, expectedSha256: String?, label: String) {
        if (FileChecksum.verify(file, expectedSha256) ==
            FileChecksum.Result.MISMATCH
        ) {
            file.delete()
            throw IOException("سلامت فایل $label تأیید نشد — دوباره دانلود کنید")
        }
    }

    fun downloadedSize(context: Context): Long =
        if (modelFile(context).exists()) modelFile(context).length() else 0L

    fun delete(context: Context) {
        modelFile(context).delete()
        vadFile(context).delete()
        // Also drop partials, or the UI would keep showing a
        // resumable "partial download" for a deleted pack (v0.7).
        val dir = modelsDir(context)
        File(dir, "$MODEL_ID.tzf.gz.tmp").delete()
        File(dir, "$MODEL_ID.tzf.tmp").delete()
        File(dir, "silero_vad.onnx.gz.tmp").delete()
        File(dir, "silero_vad.onnx.tmp").delete()
    }

    /**
     * Blocking download + extract. Call from a background thread.
     * Progress: 0-5 VAD, 5-85 model download, 85-100 extraction.
     * Verifies the extracted model: >20 MB and starts with the TZF magic.
     */
    fun download(context: Context, onProgress: (Int) -> Unit): Result<File> {
        val dir = modelsDir(context)
        val gzTmp = File(dir, "$MODEL_ID.tzf.gz.tmp")
        val rawTmp = File(dir, "$MODEL_ID.tzf.tmp")
        val vadGzTmp = File(dir, "silero_vad.onnx.gz.tmp")
        val vadTmp = File(dir, "silero_vad.onnx.tmp")
        return try {
            // 1) VAD (small, needed by tinyasr_load).
            onProgress(1)
            Downloader.fetch(
                context, VAD_GZ_URL, vadGzTmp, VAD_GZ_BYTES, onFraction = null,
                extraFallbacks = listOf(VAD_GZ_MIRROR_URL, VAD_GZ_FALLBACK_URL),
                expectedSha256 = VAD_GZ_SHA256
            )
            verifyDownloaded(vadGzTmp, VAD_GZ_SHA256, "VAD")
            gunzip(vadGzTmp, vadTmp)
            vadGzTmp.delete()
            replace(vadTmp, vadFile(context))
            onProgress(5)

            // 2) The Persian pack itself.
            Downloader.fetch(context, MODEL_GZ_URL, gzTmp, MODEL_GZ_BYTES,
                extraFallbacks = listOf(MODEL_GZ_FALLBACK_URL),
                expectedSha256 = MODEL_GZ_SHA256) { frac ->
                onProgress(5 + (frac * 80).toInt())
            }
            onProgress(88)

            // 3) Verify checksum (when pinned), extract + verify.
            verifyDownloaded(gzTmp, MODEL_GZ_SHA256, "مدل فارسی")
            gunzip(gzTmp, rawTmp)
            gzTmp.delete()
            val size = rawTmp.length()
            if (size < 20_000_000L) {
                throw IOException("مدل ناقص دانلود شد ($size بایت)")
            }
            FileInputStream(rawTmp).use { fis ->
                val magic = ByteArray(3)
                if (fis.read(magic) != 3 || magic[0] != 'T'.code.toByte() ||
                    magic[1] != 'Z'.code.toByte() || magic[2] != 'F'.code.toByte()
                ) {
                    // Complete-but-corrupt source: the gz partial was
                    // already consumed above, so nothing stale remains.
                    throw IOException("قالب فایل مدل معتبر نیست")
                }
            }
            replace(rawTmp, modelFile(context))
            onProgress(100)
            Result.success(modelFile(context))
        } catch (e: Exception) {
            // Keep the .gz partials: Downloader resumes them on the
            // next attempt instead of restarting from zero.
            rawTmp.delete(); vadTmp.delete()
            Result.failure(e)
        }
    }

    // ---- Optional higher-accuracy pack: lombalo/persian-lombalo ----
    // Fine-tune of Shenava-Rizeh-v1.5 (itself a fine-tune of en-fa),
    // GPL-3.0, TZF3 — the SAME container/layout as the stock pack
    // (upstream documents TZF3 packs as drop-in replacements for
    // en-fa.tzf in any tinyasr app, and Telegram Desktop uses this
    // exact file as its fa.tzf). Ships uncompressed on HuggingFace.
    // v0.9.5: Google Drive primary, then hf-mirror.com, then the
    // original huggingface.co URL as the last resort.
    const val LOMBALO_URL =
        "https://drive.usercontent.google.com/download?id=1uua1HtGwRwpDXCdG9-fYEdjNM7j-2ekC&export=download&confirm=t"
    const val LOMBALO_MIRROR_URL =
        "https://hf-mirror.com/lombalo/persian-lombalo/resolve/main/en-fa.tzf"
    const val LOMBALO_ORIGINAL_URL =
        "https://huggingface.co/lombalo/persian-lombalo/resolve/main/en-fa.tzf"
    const val LOMBALO_BYTES = 34_619_127L

    /**
     * Blocking download of the lombalo pack. Call from a background
     * thread. Also fetches the VAD if it is somehow missing.
     * Verifies: >20 MB and TZF magic, same as the stock pack.
     */
    fun downloadLombalo(context: Context, onProgress: (Int) -> Unit): Result<File> {
        val dir = modelsDir(context)
        val tmp = File(dir, "lombalo.tzf.tmp")
        val vadGzTmp = File(dir, "silero_vad.onnx.gz.tmp")
        val vadTmp = File(dir, "silero_vad.onnx.tmp")
        return try {
            if (!vadFile(context).exists()) {
                onProgress(1)
                Downloader.fetch(
                    context, VAD_GZ_URL, vadGzTmp, VAD_GZ_BYTES, onFraction = null,
                    extraFallbacks = listOf(VAD_GZ_MIRROR_URL, VAD_GZ_FALLBACK_URL),
                    expectedSha256 = VAD_GZ_SHA256
                )
                verifyDownloaded(vadGzTmp, VAD_GZ_SHA256, "VAD")
                gunzip(vadGzTmp, vadTmp)
                vadGzTmp.delete()
                replace(vadTmp, vadFile(context))
            }
            Downloader.fetch(context, LOMBALO_URL, tmp, LOMBALO_BYTES,
                extraFallbacks = listOf(LOMBALO_MIRROR_URL, LOMBALO_ORIGINAL_URL)) { frac ->
                onProgress(5 + (frac * 90).toInt())
            }
            verifyDownloaded(tmp, LOMBALO_SHA256, "مدل فارسی")
            val size = tmp.length()
            if (size < 20_000_000L) {
                throw IOException("مدل ناقص دانلود شد ($size بایت)")
            }
            FileInputStream(tmp).use { fis ->
                val magic = ByteArray(3)
                if (fis.read(magic) != 3 || magic[0] != 'T'.code.toByte() ||
                    magic[1] != 'Z'.code.toByte() || magic[2] != 'F'.code.toByte()
                ) {
                    tmp.delete() // complete but corrupt: don't resume it
                    throw IOException("قالب فایل مدل معتبر نیست")
                }
            }
            replace(tmp, lombaloFile(context))
            onProgress(100)
            Result.success(lombaloFile(context))
        } catch (e: Exception) {
            // Keep `tmp` (and any VAD partial): resume on next attempt.
            vadTmp.delete()
            Result.failure(e)
        }
    }

    fun deleteLombalo(context: Context) {
        lombaloFile(context).delete()
        File(modelsDir(context), "lombalo.tzf.tmp").delete()
        if (SpeechSettings.getFaModel(context) == SpeechSettings.FA_MODEL_LOMBALO) {
            SpeechSettings.setFaModel(context, SpeechSettings.FA_MODEL_STOCK)
        }
    }

    private fun gunzip(src: File, dest: File) {
        GZIPInputStream(BufferedInputStream(FileInputStream(src), 64 * 1024)).use { gz ->
            FileOutputStream(dest).use { fos ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = gz.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                }
                fos.flush()
            }
        }
    }

    private fun replace(tmp: File, target: File) {
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) throw IOException("ذخیره فایل نهایی نشد")
    }
}
