package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * Downloadable offline engine packs (v0.4).
 *
 * Every pack lives in app-private storage under filesDir/packs/<id>/
 * — except the two tinyasr-family packs, which keep using the
 * long-standing [ModelStore] location (filesDir/models/).
 *
 * All sizes/URLs below were verified against the live repos on
 * 2026-12-09 (HuggingFace API / alphacephei.com):
 *  - shenava   Reza2kn/Shenava-Koochik-v1.5-RNNT-sherpa-onnx (int8 set)
 *  - nemotron  mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8
 *  - givia     pejmans21/whisper-large-v3-turbo-persian-ggml (q5_0)
 *  - nava      Nimruz/Nava-ggml (q5_0)
 *  - vosk      alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip
 *
 * Accuracy notes are the authors' published numbers; the research
 * report stresses they come from DIFFERENT test sets/normalisers and
 * are not directly comparable — the UI says the same.
 */
enum class PackKind { TINYASR_STOCK, TINYASR_LOMBALO, SHERPA_OFFLINE, SHERPA_ONLINE, WHISPER, VOSK, NEURAL_ZWNJ }

data class PackFile(
    val url: String,
    val rel: String,
    val bytes: Long,
    /** Ordered fallback URLs tried after [url] (v0.9.5). */
    val fallbacks: List<String> = emptyList()
)

data class PackDef(
    val id: String,
    val nameFa: String,
    val familyFa: String,
    val noteFa: String,
    val licenseFa: String,
    val kind: PackKind,
    val files: List<PackFile>,
    /** Shown size for packs whose files live outside [files] (tinyasr family). */
    val displayBytes: Long = 0L
) {
    val totalBytes: Long get() = files.sumOf { it.bytes }
    val shownBytes: Long get() = if (displayBytes > 0L) displayBytes else totalBytes
}

// v0.9.5: Google Drive is the PRIMARY host for every pack file
// (fast + unfiltered from Iran, resumable — verified 2026-12-10,
// see sedatype-models/URLS.md); hf-mirror.com is the first
// fallback and the original huggingface.co URL the last resort.
// Downloader.fetch tries the candidates in order.
private fun driveUrl(id: String) =
    "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"

private fun hf(repo: String, file: String, bytes: Long, driveId: String) =
    PackFile(
        driveUrl(driveId), file, bytes,
        fallbacks = listOf(
            "https://hf-mirror.com/$repo/resolve/main/$file",
            "https://huggingface.co/$repo/resolve/main/$file"
        )
    )

object Packs {

    const val ID_TINYASR = "tinyasr"
    const val ID_LOMBALO = "lombalo"
    const val ID_SHENAVA = "shenava"
    const val ID_NEMOTRON = "nemotron"
    const val ID_GIVIA = "givia"
    const val ID_NAVA = "nava"
    const val ID_VOSK = "vosk"
    const val ID_ZWNJ = "zwnj"

    /** Accuracy ranking from the research (WER order). Was the ensemble tie-break order; kept as reference data. */
    val PRIORITY: List<String> = listOf(
        ID_GIVIA, ID_NAVA, ID_LOMBALO, ID_TINYASR, ID_NEMOTRON, ID_SHENAVA, ID_VOSK
    )

    val ALL: List<PackDef> = listOf(
        PackDef(
            ID_TINYASR, "tinyasr استاندارد (فارسی+انگلیسی)", "tinyasr",
            "سبک و سریع؛ خطای گزارش‌شده ۵٫۸۷٪ روی FLEURS (بنچمارک سازنده)",
            "GPL-3.0", PackKind.TINYASR_STOCK, emptyList(),
            // en-fa.tzf.gz (30,111,631) + silero_vad.onnx.gz (1,936,861)
            displayBytes = 32_048_492L
        ),
        PackDef(
            ID_LOMBALO, "lombalo دقیق‌تر", "tinyasr",
            "ریزتنظیم فارسی؛ خطای گزارش‌شده ۴٫۹۹٪ روی Neyshekar (داده آزمایشی سازنده)",
            "GPL-3.0", PackKind.TINYASR_LOMBALO, emptyList(),
            displayBytes = 34_619_127L
        ),
        PackDef(
            ID_SHENAVA, "شنوا کوچیک (Shenava-Koochik)", "sherpa-onnx",
            "خطای گزارش‌شده ~۱۰٫۶٪ روی FLEURS-fa؛ سریع و استریمی",
            "Apache-2.0", PackKind.SHERPA_OFFLINE,
            listOf(
                hf("Reza2kn/Shenava-Koochik-v1.5-RNNT-sherpa-onnx", "encoder.int8.onnx", 131_342_912L, "1x2i-GlYYroDiPxW8CU9cfc0vbpkUEhuI"),
                hf("Reza2kn/Shenava-Koochik-v1.5-RNNT-sherpa-onnx", "decoder.int8.onnx", 3_956_194L, "1psQwKa3weNQQo5QpItF6Z0iFIYJhvgaf"),
                hf("Reza2kn/Shenava-Koochik-v1.5-RNNT-sherpa-onnx", "joiner.int8.onnx", 1_408_514L, "1-acXZ1X6-W-cUr-ZSaYtTMzMoBX3FTqq"),
                hf("Reza2kn/Shenava-Koochik-v1.5-RNNT-sherpa-onnx", "tokens.txt", 12_236L, "1IVPtmHtNu-3kMeZTjxcNvUcivO4HFqhE")
            )
        ),
        PackDef(
            ID_NEMOTRON, "نمترون فارسی (Nemotron)", "sherpa-onnx",
            "خطای گزارش‌شده ۸٫۸۱٪ روی FLEURS؛ استریمی ولی سنگین (~۱٫۷ گیگ رم)؛ تأخیر ذاتی حدود ۱ ثانیه (پردازش چانکی)",
            "OpenMDW-1.1", PackKind.SHERPA_ONLINE,
            listOf(
                hf("mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8", "encoder.int8.onnx", 657_573_705L, "1dTkj4j7BoF079Kp57MamzNvKBUclG52m"),
                hf("mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8", "decoder.int8.onnx", 7_257_753L, "1OBao5-xDvwP_MBumzeAsNs3jf2mhUc0y"),
                hf("mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8", "joiner.int8.onnx", 1_735_861L, "1i1ldOz-PODzVsUezFvi_kJPAUPXXvnDq"),
                hf("mentisialog/sherpa-onnx-nemotron-asr-streaming-farsi-1120ms-int8", "tokens.txt", 15_037L, "1znpMtvkN24zl-SWyRBx1tJgkmnHfYZ1I")
            )
        ),
        PackDef(
            ID_GIVIA, "ویس‌پر فارسی givia", "whisper.cpp",
            "دقیق‌ترین عدد منتشرشده: ۶٫۴٪ روی زیرمجموعه FLEURS (داده هم‌دامنه آموزش)؛ کند و سنگین؛ پردازش بعد از توقف (زنده نیست)",
            "مدل CC-BY-4.0 / کد MIT", PackKind.WHISPER,
            listOf(
                hf("pejmans21/whisper-large-v3-turbo-persian-ggml", "ggml-large-v3-turbo-persian-q5_0.bin", 574_041_195L, "1akFIDnFhHzMWWljKdXwxaNnk2fPN6IVn")
            )
        ),
        PackDef(
            ID_NAVA, "ناوا (Nava)", "whisper.cpp",
            "خطای گزارش‌شده ۸٫۷٪ روی FLEURS و ۱۱٫۷٪ روی گفت‌وگوی واقعی؛ کند و سنگین؛ پردازش بعد از توقف (زنده نیست)",
            "MIT", PackKind.WHISPER,
            listOf(
                hf("Nimruz/Nava-ggml", "ggml-nava-q5_0.bin", 574_041_195L, "1xY0YScJm-Xue718QaRy3D1A1EU7j7rOB")
            )
        ),
        PackDef(
            ID_VOSK, "واسک فارسی (Vosk)", "Vosk",
            "سبک‌ترین پک؛ خطای گزارش‌شده ۱۴٪ روی FLEURS — مناسب گوشی‌های ضعیف",
            "Apache-2.0", PackKind.VOSK,
            listOf(
                PackFile(
                    driveUrl("1khXfdP7Kz_oMRu1lxWyfb4U0Csp2U1RL"),
                    "vosk-model-small-fa-0.42.zip", 53_431_220L,
                    fallbacks = listOf(
                        "https://alphacephei.com/vosk/models/vosk-model-small-fa-0.42.zip"
                    )
                )
            )
        ),
        // v0.9.19: NOT an ASR engine — a post-processing pack.
        // PerSpaCor (bert-fa-zwnj token classifier, INT8 ONNX
        // export) repairs space/ZWNJ placement on closed
        // segments and finals inside FinalTextPipeline; without
        // it the pipeline is byte-for-byte the v0.9.18 one.
        // Model license GPL-3.0 (declared in the HF card
        // metadata of PerSpaCor/HooshvareLab-bert-fa-zwnj-base).
        PackDef(
            ID_ZWNJ, "بهبود نیم‌فاصلهٔ عصبی (PerSpaCor)", "پاس پس‌پردازش (ONNX)",
            "موتور تشخیص گفتار نیست: متنِ نهاییِ دیکته را پیش از تحویل، از نظر فاصله و نیم‌فاصله با مدل عصبی اصلاح می‌کند. روی متنِ در حال تایپ (پارشال زنده) اجرا نمی‌شود.",
            "GPL-3.0", PackKind.NEURAL_ZWNJ,
            listOf(
                PackFile(driveUrl("1_Y5YSSeWg0MNS0mAqaFOB0CBAEf10kbi"), "zwnj.int8.onnx", 118_601_087L),
                PackFile(driveUrl("1FeG7HTy09DpklsE1C7DJvJMkkPwSWXZ7"), "vocab.txt", 426_422L)
            )
        )
    )

    fun byId(id: String): PackDef = ALL.first { it.id == id }

    /** Packs whose last successful download came via the HF mirror (in-memory note). */
    private val mirrorUsed = HashMap<String, Boolean>()
    fun usedMirror(id: String): Boolean = mirrorUsed[id] == true

    fun dir(context: Context, def: PackDef): File =
        File(context.filesDir, "packs/${def.id}").apply { if (!exists()) mkdirs() }

    fun file(context: Context, def: PackDef, rel: String): File = File(dir(context, def), rel)

    /** The extracted Vosk model directory. */
    fun voskModelDir(context: Context): File =
        File(dir(context, byId(ID_VOSK)), "vosk-model-small-fa-0.42")

    fun isReady(context: Context, def: PackDef): Boolean = when (def.kind) {
        PackKind.TINYASR_STOCK -> ModelStore.isDownloaded(context)
        PackKind.TINYASR_LOMBALO -> ModelStore.isLombaloDownloaded(context)
        PackKind.VOSK -> {
            val d = voskModelDir(context)
            d.isDirectory && File(d, "conf").isDirectory
        }
        else -> def.files.all {
            val f = file(context, def, it.rel)
            f.exists() && sizeOk(f.length(), it.bytes)
        }
    }

    fun readyPacks(context: Context): List<PackDef> = ALL.filter { isReady(context, it) }

    /**
     * v0.9.6: STRICT readiness — every declared file must exist with
     * its EXACT expected byte size (no tolerance). Used as a
     * pre-flight before any native recognizer call, so a corrupt or
     * truncated download can never reach the native layer.
     */
    fun strictReady(context: Context, def: PackDef): Boolean {
        if (def.files.isEmpty()) return isReady(context, def)
        return def.files.all {
            val f = file(context, def, it.rel)
            f.exists() && f.length() == it.bytes
        }
    }

    /** Bytes currently on disk for this pack (best effort). */
    fun diskSize(context: Context, def: PackDef): Long = when (def.kind) {
        PackKind.TINYASR_STOCK -> ModelStore.downloadedSize(context) +
            (if (ModelStore.vadFile(context).exists()) ModelStore.vadFile(context).length() else 0L)
        PackKind.TINYASR_LOMBALO ->
            if (ModelStore.lombaloFile(context).exists()) ModelStore.lombaloFile(context).length() else 0L
        else -> dir(context, def).walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun totalDiskSize(context: Context): Long = ALL.sumOf { diskSize(context, it) }

    fun delete(context: Context, def: PackDef) {
        when (def.kind) {
            PackKind.TINYASR_STOCK -> ModelStore.delete(context)
            PackKind.TINYASR_LOMBALO -> ModelStore.deleteLombalo(context)
            else -> dir(context, def).deleteRecursively()
        }
        if (SpeechSettings.getActivePack(context) == def.id) {
            SpeechSettings.setActivePack(context, ID_TINYASR)
        }
    }

    private fun sizeOk(actual: Long, expected: Long): Boolean {
        if (expected <= 0L) return actual > 0L
        val tol = maxOf(1_000_000L, expected / 100)
        return kotlin.math.abs(actual - expected) <= tol
    }

    /**
     * Bytes of this pack already on disk as an unfinished download
     * (v0.7) — drives the per-row «دانلود ناتمام» indicator. For the
     * generic packs this counts completed target files plus the
     * partial `.tmp` of the file in flight; for the tinyasr family
     * it approximates from the `.gz.tmp` partial.
     */
    fun partialBytes(context: Context, def: PackDef): Long = when (def.kind) {
        PackKind.TINYASR_STOCK -> {
            val gz = File(ModelStore.modelsDir(context), "${ModelStore.MODEL_ID}.tzf.gz.tmp")
            if (gz.exists()) {
                (gz.length().toFloat() / ModelStore.MODEL_GZ_BYTES * def.shownBytes)
                    .toLong().coerceAtMost(def.shownBytes)
            } else 0L
        }
        PackKind.TINYASR_LOMBALO -> {
            val tmp = File(ModelStore.modelsDir(context), "lombalo.tzf.tmp")
            if (tmp.exists()) tmp.length().coerceAtMost(def.shownBytes) else 0L
        }
        else -> {
            val dir = dir(context, def)
            def.files.sumOf { pf ->
                val target = File(dir, pf.rel)
                val tmp = File(dir, pf.rel + ".tmp")
                when {
                    target.exists() && sizeOk(target.length(), pf.bytes) -> pf.bytes
                    tmp.exists() -> tmp.length().coerceAtMost(pf.bytes)
                    else -> 0L
                }
            }
        }
    }

    /** 0..1 fraction of the pack already downloaded (partial state). */
    fun partialFraction(context: Context, def: PackDef): Float {
        val total = def.shownBytes
        if (total <= 0L) return 0f
        return (partialBytes(context, def).toFloat() / total).coerceIn(0f, 1f)
    }

    /**
     * Blocking download of a generic pack. Progress reports
     * (percent, bytesDone) across all files. Verifies each file's
     * size (±1% / 1 MB tolerance) and, for ONNX files, the protobuf
     * magic byte 0x08 in the first bytes. Start/success/failure are
     * written to ErrLog with host and duration (v0.7).
     */
    fun download(
        context: Context,
        def: PackDef,
        onProgress: (percent: Int, bytesDone: Long) -> Unit
    ): Result<Unit> {
        val startedAt = System.currentTimeMillis()
        ErrLog.log(context, "download", "شروع دانلود ${def.id} — حجم کل ${def.shownBytes} بایت")
        fun finishLog(success: Boolean, mirror: Boolean, error: String?) {
            val secs = (System.currentTimeMillis() - startedAt) / 1000
            if (success) {
                ErrLog.log(
                    context, "download",
                    "دانلود ${def.id} موفق — هاست: ${if (mirror) "hf-mirror" else "اصلی"} — مدت: ${secs} ثانیه"
                )
            } else {
                ErrLog.log(context, "download", "دانلود ${def.id} ناموفق — خطا: $error")
            }
        }
        return try {
            when (def.kind) {
                PackKind.TINYASR_STOCK -> {
                    val r = ModelStore.download(context) { pct ->
                        onProgress(pct, pct * def.shownBytes / 100)
                    }.map { }
                    if (r.isSuccess) mirrorUsed[def.id] = Downloader.lastSuccessUsedMirror
                    finishLog(r.isSuccess, Downloader.lastSuccessUsedMirror,
                        r.exceptionOrNull()?.message)
                    return r
                }
                PackKind.TINYASR_LOMBALO -> {
                    val r = ModelStore.downloadLombalo(context) { pct ->
                        onProgress(pct, pct * def.shownBytes / 100)
                    }.map { }
                    if (r.isSuccess) mirrorUsed[def.id] = Downloader.lastSuccessUsedMirror
                    finishLog(r.isSuccess, Downloader.lastSuccessUsedMirror,
                        r.exceptionOrNull()?.message)
                    return r
                }
                else -> Unit
            }
            val dir = dir(context, def)
            val total = def.totalBytes.coerceAtLeast(1L)
            var doneBefore = 0L
            var mirror = false
            for (pf in def.files) {
                val tmp = File(dir, pf.rel + ".tmp")
                if (Downloader.fetch(context, pf.url, tmp, pf.bytes,
                        extraFallbacks = pf.fallbacks) { frac ->
                        val done = doneBefore + (frac * pf.bytes).toLong()
                        onProgress((done * 100 / total).toInt(), done)
                    }
                ) mirror = true
                if (!sizeOk(tmp.length(), pf.bytes)) {
                    val got = tmp.length()
                    tmp.delete()
                    throw IOException("حجم فایل ${pf.rel} با مخزن مطابقت ندارد ($got)")
                }
                if (pf.rel.endsWith(".onnx")) checkOnnxMagic(tmp)
                val target = File(dir, pf.rel)
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) throw IOException("ذخیره ${pf.rel} نشد")
                doneBefore += pf.bytes
            }
            if (def.kind == PackKind.VOSK) {
                unzip(File(dir, def.files[0].rel), dir)
                File(dir, def.files[0].rel).delete()
                if (!voskModelDir(context).isDirectory) {
                    throw IOException("استخراج مدل Vosk کامل نشد")
                }
            }
            if (!isReady(context, def)) throw IOException("راستی‌آزمایی پک کامل نشد")
            // v0.9.6: a fresh Shenava download clears the broken flag.
            if (def.id == ID_SHENAVA) SpeechSettings.setShenavaBroken(context, false)
            mirrorUsed[def.id] = mirror
            onProgress(100, total)
            finishLog(true, mirror, null)
            Result.success(Unit)
        } catch (e: Exception) {
            finishLog(false, false, e.message)
            Result.failure(e)
        }
    }

    private fun checkOnnxMagic(f: File) {
        FileInputStream(f).use { fis ->
            val b = fis.read()
            if (b != 0x08) throw IOException("قالب ONNX معتبر نیست (${f.name})")
        }
    }

    private fun unzip(zip: File, destDir: File) {
        ZipInputStream(BufferedInputStream(FileInputStream(zip), 64 * 1024)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val out = File(destDir, entry.name)
                if (!out.canonicalPath.startsWith(destDir.canonicalPath)) {
                    throw IOException("مسیر نامعتبر در زیپ")
                }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                }
                entry = zis.nextEntry
            }
        }
    }

}
