package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Cloud polish (v0.9) — «پالایش ابری املا و نگارش».
 *
 * Why text-level? Android's SpeechRecognizer is MIC-ONLY: there is
 * no API to re-run Google's recognizer over a recorded buffer, so an
 * offline dictation cannot be "re-heard" by the cloud. What CAN be
 * polished is its TEXT: after an offline engine delivers its final
 * transcript, the text (only the text — never audio) is sent to the
 * Gemini API for spelling / punctuation / ZWNJ correction, using
 * the USER'S OWN Google AI Studio key.
 *
 * Hard rules:
 *  - Opt-in (toggle default OFF) + user-supplied key required.
 *  - The key is NEVER logged and never appears in any message; only
 *    the x-goog-api-key header carries it.
 *  - The dictated text content is NEVER logged either — only its
 *    length and the outcome class.
 *  - Any failure, timeout or empty answer → original text, silently.
 *  - From Iran the API needs a VPN; failures there are expected and
 *    harmless by design.
 */
object TextPolisher {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SedaType-Polish").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    // Cheapest current Flash first (verified 2026-12-10:
    // gemini-2.5-flash is deprecated and auto-routes to
    // gemini-3.5-flash-lite; 2.0-flash kept as last resort).
    // A model is only skipped to the next on HTTP 404.
    private val MODELS = listOf("gemini-3.5-flash-lite", "gemini-2.5-flash", "gemini-2.0-flash")

    private const val TIMEOUT_MS = 15_000

    private const val PROMPT =
        "متن زیر خروجی تایپ صوتی فارسی است. فقط غلط‌های املایی و نگارشی و نیم‌فاصله‌ها را اصلاح کن؛ " +
            "علائم نگارشی (نقطه، ؟، !) را هم بر اساس معنای جمله درست کن؛ " +
            "معنی و کلمات را تغییر نده، چیزی اضافه یا کم نکن. فقط متن اصلاح‌شده را برگردان، بدون هیچ توضیح:\n"

    /** True when polish should be attempted for an offline final. */
    fun shouldPolish(context: Context, text: String): Boolean {
        if (text.isBlank()) return false
        if (!SpeechSettings.isPolishEnabled(context)) return false
        if (SpeechSettings.getGeminiKey(context) == null) return false
        return isNetworkUp(context)
    }

    /**
     * Attempt the polish. [callback] is invoked on the MAIN thread
     * exactly once: (possibly-polished text, applied). On any
     * problem the original text comes back with applied=false.
     */
    fun polish(context: Context, text: String, callback: (String, Boolean) -> Unit) {
        val appContext = context.applicationContext
        if (!shouldPolish(appContext, text)) {
            mainHandler.post { callback(text, false) }
            return
        }
        val key = SpeechSettings.getGeminiKey(appContext)!!
        executor.execute {
            val result = runCatching { requestPolish(appContext, key, text) }
            val polished = result.getOrNull()
            val applied = !polished.isNullOrBlank() && polished.trim() != text.trim()
            if (polished == null) {
                ErrLog.log(
                    appContext, "polish",
                    "پالایش ناموفق (${result.exceptionOrNull()?.javaClass?.simpleName ?: "?"}) — " +
                        "متن اصلی (${text.length} نویسه) نگه داشته شد"
                )
            } else {
                ErrLog.log(
                    appContext, "polish",
                    "پالایش انجام شد: ${text.length} → ${polished.length} نویسه، اعمال: $applied"
                )
            }
            mainHandler.post { callback(if (applied) polished!!.trim() else text, applied) }
        }
    }

    /** Blocking Gemini call. Returns the corrected text or null. Key/text never logged. */
    private fun requestPolish(context: Context, key: String, text: String): String? {
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().apply {
                    put("text", PROMPT + text)
                }))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.0)
                put("maxOutputTokens", 2048)
            })
        }.toString()

        var lastError: Exception? = null
        for (model in MODELS) {
            val url = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-goog-api-key", key)
            }
            try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == 404) {
                    // Model retired/unknown for this key: try the next.
                    lastError = Exception("HTTP 404 ($model)")
                    continue
                }
                if (code !in 200..299) throw Exception("HTTP $code")
                val response = conn.inputStream.bufferedReader(Charsets.UTF_8)
                    .use { it.readText() }
                val parsed = parseResponse(response)
                if (parsed != null) return parsed
                lastError = Exception("پاسخ خالی")
            } catch (e: Exception) {
                // Only 404 falls through to the next model (handled in
                // the try body above); network/auth errors will not
                // heal by switching models — bail out immediately.
                throw e
            } finally {
                conn.disconnect()
            }
        }
        throw lastError ?: Exception("پالایش ناموفق")
    }

    private fun parseResponse(response: String): String? = runCatching {
        val root = JSONObject(response)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            parts.getJSONObject(i).optString("text").let { if (it.isNotEmpty()) sb.append(it) }
        }
        sb.toString().trim().ifBlank { null }
    }.getOrNull()

    private fun isNetworkUp(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        false
    }
}
