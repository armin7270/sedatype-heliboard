package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * Buffer-based transcription for the non-tinyasr packs (v0.4).
 *
 * Each function takes the FULL recorded utterance (16 kHz mono float
 * PCM) and returns the final text, or null/empty on failure. Used by
 * [RecordedBufferEngine] — since v0.8 that means the whisper.cpp
 * packs only; the sherpa/Vosk packs stream live through the shared
 * recognizer/model accessors below instead.
 *
 * Recognizers / contexts / models are cached per pack (model loading
 * is the expensive part); transcription itself is sequential.
 *
 * v0.9.10 MEMORY DIET made OfflineRecognizers per-call; that
 * cured the PSS creep but every segment/final pass reloaded the
 * 131 MB Shenava encoder — Armin's 0.9.35 log: loadMs up to
 * 4788, rtf up to 2.12 on short dictations, replacements landing
 * seconds late («همه تایپ صوتی گیج می‌زنه»). v0.9.37 caches
 * exactly ONE offline recognizer for the dictation session
 * (warmed up in parallel while he speaks, reused by every
 * segment + final pass, loadMs=0 cached=1 after the first) and
 * [closePack] evicted it at session end, so nothing stayed
 * resident between sessions. Eviction never blocks the UI
 * thread: if a pass is running, it is deferred to that pass's
 * end.
 *
 * v0.9.38 «سریع‌تر و بهتر، در حد بمب»: the recognizer now stays
 * WARM across dictation sessions (Armin's 0.9.36 log: loadMs
 * 1464–4788 whenever a session boundary forced a reload, rtf
 * up to 2.12 on short dictations; PSS sat ~180 MB with room to
 * spare). It is preloaded when the voice panel opens (and when
 * the keyboard shows), reused by every segment/final/rescue
 * pass with loadMs=0 cached=1, and evicted ONLY on memory
 * pressure ([onTrimMemory]), after [IDLE_EVICT_MS] without a
 * pass, or on an explicit [closePack] (pack switch / destroy).
 */
object PackTranscribers {

    private val sherpaOnlineCache = HashMap<String, OnlineRecognizer>()
    private val whisperCtxCache = HashMap<String, Long>()
    private var voskModel: org.vosk.Model? = null
    private var voskModelPath: String? = null

    // v0.9.37: one cached offline recognizer (see class doc).
    private val transcribeLock = ReentrantLock()
    private class CachedOffline(
        val packId: String,
        val whisper: Boolean,
        val threads: Int,
        val recognizer: OfflineRecognizer
    )
    private var offlineCache: CachedOffline? = null
    private val pendingEvict = HashSet<String>()

    // v0.9.38 keep-warm bookkeeping (see class doc).
    @Volatile private var lastOfflineUseMs = 0L
    @Volatile private var appContextRef: Context? = null
    private val idleHandler =
        android.os.Handler(android.os.Looper.getMainLooper())
    private val idleEvictRunnable = Runnable {
        val idleMs = android.os.SystemClock.elapsedRealtime() -
            lastOfflineUseMs
        if (offlineCache != null && idleMs >= IDLE_EVICT_MS - 1_000L) {
            val id = offlineCache?.packId ?: return@Runnable
            appContextRef?.let {
                ErrLog.log(
                    it, "accel",
                    "accel: pack=$id evict=idle idleMs=$idleMs keepWarm=0"
                )
            }
            closePack(id)
        } else if (offlineCache != null) {
            scheduleIdleEvict()
        }
    }

    /** (Re)arm the idle eviction; called on every offline use. */
    private fun touchOffline(context: Context) {
        appContextRef = context.applicationContext
        lastOfflineUseMs = android.os.SystemClock.elapsedRealtime()
        scheduleIdleEvict()
    }

    private fun scheduleIdleEvict() {
        idleHandler.removeCallbacks(idleEvictRunnable)
        idleHandler.postDelayed(idleEvictRunnable, IDLE_EVICT_MS)
    }

    /**
     * v0.9.38: memory pressure is one of only three eviction
     * triggers for the warm recognizer (idle timeout and
     * explicit closePack are the others). RUNNING_LOW (10) and
     * anything stronger drops it immediately; the next pass
     * reloads transparently.
     */
    fun onTrimMemory(level: Int) {
        if (level < android.content.ComponentCallbacks2
                .TRIM_MEMORY_RUNNING_LOW
        ) return
        val id = offlineCache?.packId ?: return
        appContextRef?.let {
            ErrLog.log(
                it, "accel",
                "accel: pack=$id evict=trimMemory level=$level keepWarm=0"
            )
        }
        closePack(id)
    }

    /** True while the offline recognizer is resident (log/tests). */
    fun isOfflineWarm(packId: String): Boolean =
        offlineCache?.packId == packId

    private const val IDLE_EVICT_MS = 10 * 60_000L

    /** Transcribe [samples] with the given pack. tinyasr-family packs are NOT handled here. */
    fun transcribe(
        context: Context, def: PackDef, samples: FloatArray,
        whisper: Boolean = false,
        // v0.9.33: intra-op threads for the offline pass.
        // 0 = default (4 — the big-core count of Armin's
        // Dimensity 920; the hybrid segment pass asks for 3
        // because tinyasr is still decoding live beside it).
        threads: Int = 0
    ): String? {
        val appContext = context.applicationContext
        transcribeLock.lock()
        try {
            return runCatching {
                when (def.kind) {
                    PackKind.SHERPA_OFFLINE ->
                        sherpaOffline(appContext, def, samples, whisper, threads)
                    PackKind.SHERPA_ONLINE -> sherpaOnline(appContext, def, samples)
                    PackKind.WHISPER -> whisper(appContext, def, samples)
                    PackKind.VOSK -> vosk(appContext, samples)
                    else -> null
                }
            }.getOrNull()?.trim()?.ifEmpty { null }
        } finally {
            // Deferred eviction (closePack while this pass ran).
            val evict = synchronized(pendingEvict) {
                val copy = pendingEvict.toList()
                pendingEvict.clear()
                copy
            }
            for (id in evict) closePackInternal(id)
            transcribeLock.unlock()
        }
    }

    /**
     * v0.9.37: load (or reuse) the cached offline recognizer
     * ahead of the first pass — the hybrid engine queues this on
     * its worker at dictation start so the ~seconds-long model
     * load overlaps his speech instead of delaying the final
     * replacement. No-op for non-offline packs.
     */
    fun warmUpOffline(
        context: Context, def: PackDef,
        whisper: Boolean = false, threads: Int = 4
    ) {
        if (def.kind != PackKind.SHERPA_OFFLINE) return
        // v0.9.38: already warm with this exact config — silent
        // cache hit (warmUp runs on every keyboard show / panel
        // open; logging each one would flood the diagnostics).
        offlineCache?.let { c ->
            if (c.packId == def.id && c.whisper == whisper &&
                c.threads == threads
            ) {
                touchOffline(context)
                return
            }
        }
        val appContext = context.applicationContext
        transcribeLock.lock()
        try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val got = offlineRecognizer(appContext, def, whisper, threads)
            ErrLog.log(
                appContext, "accel",
                "accel: pack=${def.id} warmup=" +
                    if (got == null) "failed"
                    else "loadMs=${got.second} cached=${if (got.third) 1 else 0} " +
                        "totalMs=${android.os.SystemClock.elapsedRealtime() - t0}"
            )
        } catch (e: Throwable) {
            ErrLog.log(appContext, "engine", "warmup ${def.id}: ${e.message}")
        } finally {
            val evict = synchronized(pendingEvict) {
                val copy = pendingEvict.toList()
                pendingEvict.clear()
                copy
            }
            for (id in evict) closePackInternal(id)
            transcribeLock.unlock()
        }
    }

    /**
     * Release and forget the cached native handles of one pack
     * (v0.4.1 close ordering). Called from an engine's worker AFTER
     * its queued work has drained; @Synchronized with [transcribe],
     * so a handle is never closed mid-transcription. The pack is
     * transparently recreated on its next use.
     */
    fun closePack(packId: String) {
        // v0.9.37: never block the caller (the IME UI thread at
        // onFinishInputView) behind a running pass — defer the
        // eviction to that pass's end instead.
        if (!transcribeLock.tryLock()) {
            synchronized(pendingEvict) { pendingEvict.add(packId) }
            return
        }
        try {
            closePackInternal(packId)
        } finally {
            transcribeLock.unlock()
        }
    }

    /** Caller holds [transcribeLock]. */
    private fun closePackInternal(packId: String) {
        if (offlineCache?.packId == packId) {
            runCatching { offlineCache?.recognizer?.release() }
            offlineCache = null
        }
        synchronized(this) {
            runCatching { sherpaOnlineCache.remove(packId)?.release() }
        }
        val wKeys = whisperCtxCache.keys.filter { it.contains("/packs/$packId/") }
        for (k in wKeys) {
            val ctx = whisperCtxCache.remove(k) ?: 0L
            if (ctx != 0L) runCatching { WhisperNative.nativeFree(ctx) }
        }
        if (packId == Packs.ID_VOSK) {
            runCatching { voskModel?.close() }
            voskModel = null
            voskModelPath = null
        }
    }

    @Synchronized
    fun closeAll() {
        for (def in Packs.ALL) closePack(def.id)
    }

    /**
     * Shared ONLINE recognizer for a sherpa pack (v0.8): the live
     * streaming engines drive it directly, so it is created once and
     * cached exactly like the buffer path did. [closePack] releases
     * it; the next call recreates it. Returns null on load failure.
     */
    @Synchronized
    fun sherpaOnlineRecognizer(context: Context, def: PackDef): OnlineRecognizer? {
        // v0.9.6 defense-in-depth: OFFLINE models (Shenava) must
        // never reach OnlineRecognizer — the native layer aborts on
        // a full-context encoder and kills the process.
        if (def.kind == PackKind.SHERPA_OFFLINE) {
            ErrLog.log(context, "engine", "رد ساخت OnlineRecognizer برای مدل آفلاین ${def.id}")
            return null
        }
        sherpaOnlineCache[def.id]?.let { return it }
        val appContext = context.applicationContext
        return runCatching {
            val dir = Packs.dir(appContext, def)
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                        joiner = File(dir, "joiner.int8.onnx").absolutePath
                    ),
                    tokens = File(dir, "tokens.txt").absolutePath,
                    // v0.9.33: 2 → 4 threads (big cores). The
                    // Nemotron encoder is 658 MB int8 — CPU EP
                    // per the quantized-model guidance, same
                    // reasoning as the offline pass below.
                    numThreads = 4,
                    debug = false,
                    provider = "cpu",
                    modelType = "nemo_transducer"
                ),
                decodingMethod = "greedy_search",
                enableEndpoint = true
            )
            OnlineRecognizer(null, config).also {
                sherpaOnlineCache[def.id] = it
                ErrLog.log(
                    appContext, "accel",
                    "accel: pack=${def.id} provider=cpu threads=4 (online)"
                )
                ErrLog.log(appContext, "engine", "بارگذاری مدل sherpa-online: ${def.id}")
                ExitInfo.logMemory(appContext, "بعد از بارگذاری ${def.id}")
            }
        }.getOrNull()
    }

    /** Shared Vosk model (v0.8), cached like the buffer path had it. */
    @Synchronized
    fun voskModel(context: Context): org.vosk.Model? {
        val appContext = context.applicationContext
        val path = Packs.voskModelDir(appContext).absolutePath
        if (voskModel != null && voskModelPath == path) return voskModel
        return runCatching {
            runCatching { voskModel?.close() }
            org.vosk.Model(path).also {
                voskModel = it
                voskModelPath = path
                ErrLog.log(appContext, "engine", "بارگذاری مدل vosk")
                ExitInfo.logMemory(appContext, "بعد از بارگذاری vosk")
            }
        }.getOrNull()
    }

    // ------------------------------------------------------------ sherpa-onnx

    /**
     * v0.9.37: the ONE cached offline recognizer. Returns
     * (recognizer, loadMs, wasCached) or null when the pack
     * files are not exact. Caller holds [transcribeLock].
     * Provider stays "cpu" deliberately (v0.9.33 verdict: int8
     * model, NNAPI compile cost + uncatchable MediaTek driver
     * abort risk); 4 intra-op threads across the big cores.
     */
    private fun offlineRecognizer(
        context: Context, def: PackDef,
        whisper: Boolean, threads: Int
    ): Triple<OfflineRecognizer, Long, Boolean>? {
        touchOffline(context)
        val numThreads = if (threads > 0) threads else 4
        offlineCache?.let { c ->
            if (c.packId == def.id && c.whisper == whisper &&
                c.threads == numThreads
            ) {
                return Triple(c.recognizer, 0L, true)
            }
            runCatching { c.recognizer.release() }
            offlineCache = null
        }
        // v0.9.6: validate exact file sizes BEFORE the native call.
        if (!Packs.strictReady(context, def)) {
            if (def.id == Packs.ID_SHENAVA) {
                SpeechSettings.setShenavaBroken(context, true)
            }
            ErrLog.log(context, "engine", "حجم فایل‌های ${def.id} دقیق نیست — بارگذاری نشد")
            return null
        }
        val loadStart = android.os.SystemClock.elapsedRealtime()
        val recognizer = try {
            val dir = Packs.dir(context, def)
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(dir, "encoder.int8.onnx").absolutePath,
                        decoder = File(dir, "decoder.int8.onnx").absolutePath,
                        joiner = File(dir, "joiner.int8.onnx").absolutePath
                    ),
                    tokens = File(dir, "tokens.txt").absolutePath,
                    // v0.9.28 «حالت نجوا»: whisper segments get
                    // modified beam search (maxActivePaths 8).
                    numThreads = numThreads,
                    debug = false,
                    provider = "cpu",
                    modelType = "nemo_transducer"
                ),
                decodingMethod = if (whisper) {
                    "modified_beam_search"
                } else {
                    "greedy_search"
                },
                maxActivePaths = if (whisper) 8 else 4
            )
            OfflineRecognizer(null, config)
        } catch (e: Throwable) {
            if (def.id == Packs.ID_SHENAVA) {
                SpeechSettings.setShenavaBroken(context, true)
            }
            ErrLog.log(context, "engine", "بارگذاری مدل ${def.id} ناموفق: ${e.message}")
            throw e
        }
        if (def.id == Packs.ID_SHENAVA) {
            SpeechSettings.setShenavaBroken(context, false)
        }
        val loadMs = android.os.SystemClock.elapsedRealtime() - loadStart
        offlineCache = CachedOffline(def.id, whisper, numThreads, recognizer)
        ErrLog.log(context, "engine", "بارگذاری مدل sherpa-offline: ${def.id} loadMs=$loadMs cached=1")
        ExitInfo.logMemory(context, "بعد از بارگذاری ${def.id}")
        return Triple(recognizer, loadMs, false)
    }

    private fun sherpaOffline(
        context: Context, def: PackDef, samples: FloatArray,
        whisper: Boolean = false,
        threads: Int = 0
    ): String {
        val numThreads = if (threads > 0) threads else 4
        val (recognizer, loadMs, wasCached) =
            offlineRecognizer(context, def, whisper, numThreads)
                ?: return ""
        val decodeStart = android.os.SystemClock.elapsedRealtime()
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            recognizer.decode(stream)
            val text = recognizer.getResult(stream).text
            val decodeMs =
                android.os.SystemClock.elapsedRealtime() - decodeStart
            val audioMs = samples.size * 1000L / 16000L
            ErrLog.log(
                context, "accel",
                "accel: pack=${def.id} provider=cpu " +
                    "threads=$numThreads loadMs=$loadMs " +
                    "cached=${if (wasCached) 1 else 0} " +
                    "decodeMs=$decodeMs audioMs=$audioMs " +
                    "rtf=${if (audioMs > 0) {
                        String.format(
                            java.util.Locale.US, "%.2f",
                            (loadMs + decodeMs).toDouble() / audioMs
                        )
                    } else "n/a"}"
            )
            return text
        } finally {
            stream.release()
            // v0.9.38: recognizer stays WARM across sessions;
            // eviction only on trim/idle/closePack (class doc).
        }
    }

    private fun sherpaOnline(context: Context, def: PackDef, samples: FloatArray): String {
        val recognizer = sherpaOnlineRecognizer(context, def) ?: return ""
        val stream = recognizer.createStream()
        try {
            // Feed the recorded buffer in ~0.5 s chunks, then finalize.
            var offset = 0
            val chunk = 8000
            while (offset < samples.size) {
                val len = minOf(chunk, samples.size - offset)
                stream.acceptWaveform(samples.copyOfRange(offset, offset + len), 16000)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                offset += len
            }
            stream.inputFinished()
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    // ------------------------------------------------------------ whisper.cpp

    private fun whisper(context: Context, def: PackDef, samples: FloatArray): String? {
        val modelFile = Packs.file(context, def, def.files[0].rel)
        val key = modelFile.absolutePath
        var ctx = whisperCtxCache[key] ?: 0L
        if (ctx == 0L) {
            ctx = WhisperNative.nativeInit(key)
            if (ctx == 0L) return null
            whisperCtxCache[key] = ctx
            ErrLog.log(context, "engine", "بارگذاری مدل whisper: ${def.id}")
            ExitInfo.logMemory(context, "بعد از بارگذاری ${def.id}")
        }
        // whisper's window is 30 s; longer utterances are chunked at
        // fixed 30 s boundaries (silence-exact chunking is a future
        // refinement — dictation bursts are normally far shorter).
        if (samples.size <= 30 * 16000) {
            return WhisperNative.nativeTranscribe(ctx, samples)
        }
        val parts = ArrayList<String>()
        var offset = 0
        while (offset < samples.size) {
            val len = minOf(30 * 16000, samples.size - offset)
            val text = WhisperNative.nativeTranscribe(
                ctx, samples.copyOfRange(offset, offset + len)
            )
            if (!text.isNullOrBlank()) parts.add(text.trim())
            offset += len
        }
        return parts.joinToString(" ").ifEmpty { null }
    }

    // ------------------------------------------------------------ Vosk

    private fun vosk(context: Context, samples: FloatArray): String? {
        val model = voskModel(context) ?: return null
        val recognizer = org.vosk.Recognizer(model, 16000.0f)
        try {
            // Vosk's Java API consumes little-endian PCM bytes.
            val bytes = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val v = (samples[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            var offset = 0
            val chunk = 8000 * 2
            while (offset < bytes.size) {
                val len = minOf(chunk, bytes.size - offset)
                recognizer.acceptWaveForm(bytes.copyOfRange(offset, offset + len), len)
                offset += len
            }
            // A short silence tail flushes the final segment.
            recognizer.acceptWaveForm(ByteArray(16000), 16000)
            val json = recognizer.getFinalResult()
            return JSONObject(json).optString("text").takeIf { it.isNotEmpty() }
        } finally {
            recognizer.close()
        }
    }
}
