package ir.tipstopnetwork.sedatype.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.LongBuffer

/**
 * Neural post-processing passes (v0.9.19) — downloadable, optional,
 * and strictly downstream of the ASR engines.
 *
 * Pass 1 — PerSpaCor space/ZWNJ correction. The model
 * (PerSpaCor/HooshvareLab-bert-fa-zwnj-base, GPL-3.0 — the license
 * is declared in the HuggingFace card metadata) is a BERT token
 * classifier fine-tuned on Bijankhan/Peykare: it consumes the
 * segment's characters with every separator REMOVED and predicts,
 * per character, which separator follows it (0 = none, 1 = space,
 * 2 = ZWNJ). That contract is replicated from the authors'
 * reference implementation (PerSpaCor_components/corrector.py):
 * one token per character via the BERT vocab, [CLS]/[SEP] around
 * the sequence, argmax over 3 labels, then text regeneration.
 *
 * The pass runs ONLY on closed segments and finals (never on live
 * partials), inside [FinalTextPipeline], after the deterministic
 * cleaner and before the lexicon. Two safety rails keep it inside
 * the project's conservative policy:
 *
 *  - PROTECTION: the separator slots INSIDE a protected token are
 *    pinned to the token's original separators, so the model can
 *    never split or re-space it. Protected = the lexicon
 *    corrector's protected set (loanwords, colloquial forms, tech
 *    terms), any canonical lexicon entry, built-in proper nouns,
 *    learned personal-dictionary forms, any token the lexicon has
 *    a whole-token resolution for (form/confusion/typo/suffix —
 *    splitting آسیاتگ would destroy its confusion fix), and any
 *    token containing Latin letters or digits. Additionally the
 *    pass is INSERT-ONLY: an original separator (space or ZWNJ)
 *    is never removed or converted — separator removal is how
 *    the raw model merges clitics into neighbours (روبا، گاشتباه
 *    in the FP32 reference tests). The character sequence itself
 *    is invariant by construction (the model only moves
 *    separators).
 *  - FALLBACK: pack absent / model failure / timeout → the input
 *    text is returned untouched, i.e. exact v0.9.18 behaviour.
 *
 * The native runtime is ONNX Runtime: the Java API classes and
 * the JNI bridge come from the onnxruntime-android 1.28.0 AAR
 * (extracted in CI like sherpa-onnx). v0.9.19 wrongly let the
 * bridge ride on sherpa's libonnxruntime.so: that build exports
 * OrtGetApiBase only as VERS_1.28.2 while the bridge requires
 * VERS_1.28.0, so dlopen failed on device and the pass silently
 * disabled itself. Since v0.9.21 the APK also ships Microsoft's
 * own runtime as libonnxruntime_ms.so (SONAME renamed and the
 * bridge's DT_NEEDED repointed in CI with patchelf), sherpa's
 * library stays untouched, and [createSession] loads
 * onnxruntime_ms explicitly before touching the Java API. The
 * session is created lazily on the first final of a
 * voice session and closed by [close] when the speech engines
 * are released (ModeSpeechEngine.releaseEngines), so the ~110 MB
 * of weights never sit resident while the user is just typing.
 *
 * Pass 2 — punctuation restoration (PersianPunc, MIT) is NOT
 * shipped: its HuggingFace repo is download-gated, so neither we
 * nor users can fetch it openly. [applyPunctuation] is the
 * reserved pipeline slot and currently returns its input.
 */
object NeuralTextPasses {

    private const val MODEL_FILE = "zwnj.int8.onnx"
    private const val VOCAB_FILE = "vocab.txt"
    private const val MAX_TEXT_CHARS = 2000
    private const val CHUNK_CHARS = 508
    private const val RETRY_AFTER_MS = 5 * 60_000L

    private const val SEP_NONE = 0
    private const val SEP_SPACE = 1
    private const val SEP_ZWNJ = 2

    private const val ZWNJ_CH = '‌'
    private const val PUNCT_END = "،.؟!؛:"

    @Volatile private var session: OrtSession? = null
    @Volatile private var vocab: HashMap<String, Int>? = null
    @Volatile private var failedAt = 0L
    // v0.9.33: which execution provider the live session runs
    // on ("xnnpack" or "cpu"), logged at creation and per pass.
    @Volatile private var providerName = "cpu"

    // ---------------------------------------------------------------
    // Public passes
    // ---------------------------------------------------------------

    /**
     * PerSpaCor ZWNJ/space pass. Returns [text] unchanged when the
     * pack is not downloaded or anything fails. Serialized: finals
     * arrive on several worker threads but the session is shared.
     */
    @Synchronized
    fun applyZwnj(context: Context, text: String): String {
        if (text.length < 4 || text.length > MAX_TEXT_CHARS) return text
        val def = Packs.byId(Packs.ID_ZWNJ)
        if (!Packs.strictReady(context, def)) return text
        val sess = session ?: createSession(context, def) ?: return text
        val v = vocab ?: return text
        return try {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val out = runZwnjPass(context, sess, v, text)
            ErrLog.log(
                context, "accel",
                "accel: pack=zwnj provider=$providerName " +
                    "passMs=${android.os.SystemClock.elapsedRealtime() - t0} " +
                    "chars=${text.length}"
            )
            out
        } catch (t: Throwable) {
            ErrLog.log(context, "neural", "zwnj pass failed: ${t.message}")
            text
        }
    }

    /**
     * Reserved punctuation-restoration slot (PersianPunc). The
     * model repo is gated on HuggingFace, so v0.9.19 ships this
     * as a no-op; the pipeline position (after the lexicon) is
     * where its output will land once an openly downloadable
     * build exists.
     */
    fun applyPunctuation(context: Context, text: String): String = text

    /** Release the ONNX session (voice-session end). Idempotent. */
    @Synchronized
    fun close() {
        runCatching { session?.close() }
        session = null
    }

    // ---------------------------------------------------------------
    // Session / vocab
    // ---------------------------------------------------------------

    private fun createSession(context: Context, def: PackDef): OrtSession? {
        val now = System.currentTimeMillis()
        if (now - failedAt < RETRY_AFTER_MS) return null
        return try {
            // v0.9.21: load Microsoft's renamed runtime FIRST so
            // the JNI bridge's DT_NEEDED (libonnxruntime_ms.so)
            // resolves to it — never to sherpa's libonnxruntime.so,
            // whose OrtGetApiBase carries the wrong symbol version.
            System.loadLibrary("onnxruntime_ms")
            val dir = Packs.dir(context, def)
            val v = HashMap<String, Int>()
            File(dir, VOCAB_FILE).bufferedReader().useLines { lines ->
                lines.forEachIndexed { idx, line -> if (line.isNotEmpty()) v[line] = idx }
            }
            require(v.containsKey("[CLS]") && v.containsKey("[SEP]") && v.containsKey("[UNK]")) {
                "vocab ناقص است"
            }
            // v0.9.33 hardware acceleration, safe edition:
            // try the XNNPACK execution provider first (SIMD
            // CPU kernels — this session is cached for the
            // whole voice session, unlike the per-call Shenava
            // recognizer, so there is no per-pass compile
            // cost). Any failure — EP not compiled into the
            // AAR, graph partition error — is a catchable
            // OrtException here and falls back to a plain CPU
            // session in the same call, so the pass can never
            // die from the accelerator. NNAPI is deliberately
            // NOT attempted: dynamic sequence lengths plus a
            // MediaTek/HyperOS driver make a native abort
            // (uncatchable, the v0.9.6 lesson) a real risk for
            // a pass that already runs in tens of ms.
            // XNNPACK guidance: its own threadpool does the
            // work, ORT intra-op pool stays at 1 to avoid
            // contention; CPU fallback uses 4 intra-op threads
            // (big cores) instead of the old 2.
            val modelPath = File(dir, MODEL_FILE).absolutePath
            val env = OrtEnvironment.getEnvironment()
            var provider = "xnnpack"
            val sess = try {
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(1)
                    setInterOpNumThreads(1)
                    addXnnpack(mapOf("intra_op_num_threads" to "4"))
                }
                env.createSession(modelPath, opts)
            } catch (t: Throwable) {
                ErrLog.log(
                    context, "accel",
                    "accel: pack=zwnj provider=xnnpack failed " +
                        "(${t.message}) — fallback cpu"
                )
                provider = "cpu"
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                }
                env.createSession(modelPath, opts)
            }
            vocab = v
            session = sess
            providerName = provider
            ErrLog.log(
                context, "neural",
                "zwnj: session=ok vocab=${v.size} provider=$provider"
            )
            sess
        } catch (t: Throwable) {
            failedAt = now
            ErrLog.log(context, "neural", "zwnj session create failed: ${t.message}")
            null
        }
    }

    // ---------------------------------------------------------------
    // The pass itself
    // ---------------------------------------------------------------

    private fun runZwnjPass(
        context: Context,
        sess: OrtSession,
        v: Map<String, Int>,
        text: String
    ): String {
        // Strip separators exactly like the reference labeler:
        // every whitespace char except line breaks, plus ZWNJ,
        // is removed; the separator that followed each kept char
        // is remembered (first one wins — cleaner output never
        // stacks separators anyway).
        val chars = ArrayList<Char>(text.length)
        val origSepAfter = ArrayList<Int>()
        var prevKept = -1
        for (c in text) {
            if (isStrippedSeparator(c)) {
                if (prevKept >= 0 && origSepAfter[prevKept] == SEP_NONE) {
                    origSepAfter[prevKept] = if (c == ZWNJ_CH) SEP_ZWNJ else SEP_SPACE
                }
            } else {
                chars.add(c)
                origSepAfter.add(SEP_NONE)
                prevKept = chars.size - 1
            }
        }
        if (chars.size < 2) return text

        val pinned = pinnedSlots(context, text, chars.size)
        val labels = predict(sess, v, chars)

        var inserted = 0
        val sb = StringBuilder(text.length + 8)
        for (k in chars.indices) {
            sb.append(chars[k])
            // Safety rails on the model's prediction — the pass
            // is INSERT-ONLY:
            //  - a slot pinned by protection keeps its original
            //    separator;
            //  - an original separator (space OR ZWNJ) is never
            //    removed or converted — separator removal is how
            //    the raw model merges clitics into neighbours
            //    (روبا، گاشتباه in the FP32 tests) and strips
            //    valid ZWNJs (سایت‌ها→سایتها); space→ZWNJ
            //    conversion is the deterministic cleaner's job,
            //    already done upstream;
            //  - the model may only INSERT a separator where the
            //    input had none (ASR-merged residue tokens).
            val sep = when {
                pinned[k] -> origSepAfter[k]
                origSepAfter[k] != SEP_NONE -> origSepAfter[k]
                else -> labels[k]
            }
            if (sep != SEP_NONE && origSepAfter[k] == SEP_NONE && !pinned[k]) inserted++
            when (sep) {
                SEP_SPACE -> sb.append(' ')
                SEP_ZWNJ -> sb.append(ZWNJ_CH)
            }
        }
        // v0.9.21: per-run acceptance evidence for the device
        // diagnostics log — proves the neural pass really ran.
        ErrLog.log(context, "neural", "zwnj: inserted=$inserted")
        return sb.toString().trim { it == ' ' || it == '\t' || it == ZWNJ_CH }
    }

    private fun predict(
        sess: OrtSession,
        v: Map<String, Int>,
        chars: List<Char>
    ): IntArray {
        val env = OrtEnvironment.getEnvironment()
        val labels = IntArray(chars.size)
        val clsId = (v["[CLS]"] ?: 101).toLong()
        val sepId = (v["[SEP]"] ?: 102).toLong()
        val unkId = (v["[UNK]"] ?: 100).toLong()
        var start = 0
        while (start < chars.size) {
            val n = minOf(CHUNK_CHARS, chars.size - start)
            val len = (n + 2).toLong()
            val ids = LongArray(n + 2)
            val mask = LongArray(n + 2) { 1L }
            val types = LongArray(n + 2)
            ids[0] = clsId
            ids[n + 1] = sepId
            for (k in 0 until n) ids[k + 1] = tokenId(v, chars[start + k], sepId, unkId)
            val shape = longArrayOf(1L, len)
            OnnxTensor.createTensor(env, LongBuffer.wrap(ids), shape).use { tIds ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(mask), shape).use { tMask ->
                    OnnxTensor.createTensor(env, LongBuffer.wrap(types), shape).use { tTypes ->
                        sess.run(
                            mapOf(
                                "input_ids" to tIds,
                                "attention_mask" to tMask,
                                "token_type_ids" to tTypes
                            )
                        ).use { result ->
                            @Suppress("UNCHECKED_CAST")
                            val logits = result[0].value as Array<Array<FloatArray>>
                            val rows = logits[0]
                            for (k in 0 until n) {
                                val row = rows[k + 1]
                                var best = 0
                                if (row[1] > row[best]) best = 1
                                if (row[2] > row[best]) best = 2
                                labels[start + k] = best
                            }
                        }
                    }
                }
            }
            start += n
        }
        return labels
    }

    /**
     * The reference tokenizer encodes ONE character at a time and
     * takes its first (only) piece: a single char is either in the
     * vocab as-is or [UNK]. Chars the basic tokenizer erases
     * (line-break whitespace) encode to [SEP]'s slot — mirrored
     * here. The model's tokenizer_config sets do_lower_case=false,
     * so no case folding is applied.
     */
    private fun tokenId(v: Map<String, Int>, c: Char, sepId: Long, unkId: Long): Long {
        if (c == '\n' || c == '\r' || c == '' || c == '') return sepId
        // Format chars (ZWJ, bidi marks, BOM…) are erased by the
        // reference basic tokenizer, landing on the same slot.
        if (Character.getType(c) == Character.FORMAT.toInt()) return sepId
        return (v[c.toString()] ?: unkId.toInt()).toLong()
    }

    // ---------------------------------------------------------------
    // Protection
    // ---------------------------------------------------------------

    /**
     * Separator slots (indexed by stripped-char position; slot k
     * is the separator AFTER char k) that the model may not move:
     * the internal slots of every protected token in [text].
     */
    private fun pinnedSlots(context: Context, text: String, charsSize: Int): BooleanArray {
        val pinned = BooleanArray(charsSize)
        var strippedIdx = 0 // stripped index of the next kept char
        var i = 0
        val n = text.length
        while (i < n) {
            if (isBoundary(text[i])) {
                // '\n'/'\r' are boundaries for tokenizing but are
                // NOT stripped by the labeler — they occupy a slot
                // in the stripped char sequence.
                if (!isStrippedSeparator(text[i])) strippedIdx++
                i++
                continue
            }
            var j = i
            while (j < n && !isBoundary(text[j])) j++
            // Token = text[i, j). Its kept chars occupy a
            // consecutive run of stripped indices starting here.
            val tokenStart = strippedIdx
            var kept = 0
            for (k in i until j) if (!isStrippedSeparator(text[k])) kept++
            strippedIdx += kept
            // Core = token minus trailing punctuation/ZWNJ (the
            // part the lexicon corrector would look up).
            var end = j - i
            val token = text.substring(i, j)
            while (end > 0 && (token[end - 1] in PUNCT_END || token[end - 1] == ZWNJ_CH)) end--
            val core = token.substring(0, end)
            if (core.isNotEmpty() && isProtectedForNeural(context, core)) {
                var coreKept = 0
                for (k in 0 until end) if (!isStrippedSeparator(token[k])) coreKept++
                val spanEnd = tokenStart + coreKept
                for (s in tokenStart until spanEnd - 1) pinned[s] = true
            }
            i = j
        }
        return pinned
    }

    private fun isProtectedForNeural(context: Context, core: String): Boolean {
        if (core.any {
                it in 'a'..'z' || it in 'A'..'Z' || it.isDigit()
            }
        ) return true
        return LexiconCorrector.isProtectedToken(context, core) ||
            LexiconCorrector.isLexiconResolved(context, core)
    }

    private fun isStrippedSeparator(c: Char): Boolean {
        if (c == ZWNJ_CH) return true
        if (c == '\n' || c == '\r' || c == '' || c == '') return false
        return c.isWhitespace() || Character.isSpaceChar(c)
    }

    private fun isBoundary(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r'
}
