package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Anonymous contribution of learned spelling pairs
 * (v0.9.16, «مشارکت ناشناس») — strictly OPT-IN, OFF by
 * default (SpeechSettings.isContribEnabled).
 *
 * What is sent — and only this: the learned (wrong, right,
 * delta-count) pairs from [PersonalDictionary]. NEVER a
 * sentence, never full text, never a contact name, never a
 * device/account identifier. A personal-data guard
 * ([isSendable]) drops any token containing digits or
 * whitespace, and anything shorter than 2 or longer than 24
 * chars; the receiving Worker applies the same validation
 * again server-side.
 *
 * Only DELTAS are sent: the per-pair count already uploaded
 * is kept in a private prefs file, so a pair is never
 * double-counted upstream. The endpoint is user-configurable
 * in the app settings; the default is the project's own
 * Cloudflare Worker (sedatype-contrib, KV-backed).
 */
object ContributionClient {

    const val DEFAULT_ENDPOINT =
        "https://sedatype-contrib.delshekasteh7270.workers.dev/pairs"

    private const val PREFS = "sedatype_contrib"
    private const val SENT_PREFIX = "s/"
    private const val MAX_BATCH = 200

    private val sender = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-Contrib")
    }

    @Volatile private var sending = false

    /**
     * Send pending pair deltas in the background. No-op unless
     * the user opted in. [onDone] (success, pairsSent) fires on
     * the sender thread — UI callers must post to the UI thread.
     */
    fun flush(context: Context, onDone: ((Boolean, Int) -> Unit)? = null) {
        val app = context.applicationContext
        if (!SpeechSettings.isContribEnabled(app) || sending) {
            onDone?.invoke(false, 0)
            return
        }
        sending = true
        val submitted = runCatching {
            sender.execute {
                var ok = false
                var sentPairs = 0
                try {
                    val result = doFlush(app)
                    ok = result.first
                    sentPairs = result.second
                } catch (e: Exception) {
                    ErrLog.log(app, "contrib", "contrib flush failed: ${e.message}")
                } finally {
                    sending = false
                    onDone?.invoke(ok, sentPairs)
                }
            }
        }.isSuccess
        if (!submitted) {
            sending = false
            onDone?.invoke(false, 0)
        }
    }

    private fun doFlush(context: Context): Pair<Boolean, Int> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = ArrayList<PersonalDictionary.LearnedPair>()
        val deltas = HashMap<String, Int>()
        for (pair in PersonalDictionary.allPairs(context)) {
            if (!isSendable(pair.wrong) || !isSendable(pair.right)) continue
            val alreadySent = prefs.getInt(SENT_PREFIX + pair.wrong, 0)
            val delta = pair.count - alreadySent
            if (delta > 0) {
                pending.add(pair)
                deltas[pair.wrong] = delta
            }
            if (pending.size >= MAX_BATCH) break
        }
        if (pending.isEmpty()) return true to 0

        val arr = JSONArray()
        for (pair in pending) {
            arr.put(
                JSONObject()
                    .put("w", pair.wrong)
                    .put("r", pair.right)
                    .put("n", deltas[pair.wrong])
            )
        }
        val payload = JSONObject().put("pairs", arr).toString()
        val endpoint = SpeechSettings.getContribEndpoint(context)
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                ErrLog.log(context, "contrib", "contrib: HTTP $code from endpoint")
                return false to 0
            }
        } finally {
            conn.disconnect()
        }
        // Mark exactly what was acknowledged as sent.
        val ed = prefs.edit()
        for (pair in pending) {
            ed.putInt(SENT_PREFIX + pair.wrong, pair.count)
        }
        ed.apply()
        ErrLog.log(context, "contrib", "contrib: sent ${pending.size} pairs")
        return true to pending.size
    }

    /** Personal-data guard: only plain short single words ever leave the device. */
    private fun isSendable(w: String): Boolean =
        w.length in 2..24 && w.none { it.isDigit() } && w.none { it.isWhitespace() }
}
