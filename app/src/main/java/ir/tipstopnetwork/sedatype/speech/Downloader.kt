package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/**
 * Robust shared downloader (v0.4.1, reworked in v0.7).
 *
 * Why this exists: HttpURLConnection's automatic redirect handling
 * is unreliable for HuggingFace `resolve` URLs, which 302 to a
 * CDN/Xet cas-bridge host (sometimes through more than one hop),
 * and HF is barely reachable from Iran. On top of that, the big
 * packs (574–667 MB) arrive over slow connections that drop
 * mid-stream — the old 3-attempts-per-host budget was hopeless.
 *
 * v0.7 behaviour:
 *  - redirects are followed MANUALLY (301/302/303/307/308, relative
 *    Location resolved, max 8 hops), re-sending Range on every hop,
 *  - a partial destination file is RESUMED with
 *    `Range: bytes=<len>-`; if a host answers a ranged request with
 *    200 (Range ignored, file would restart from zero), that host
 *    is marked NON-RESUMABLE for the rest of the process, the event
 *    is written to ErrLog, and later attempts prefer other hosts,
 *  - IN-SESSION AUTO-RETRY: up to 15 attempts per host with
 *    exponential backoff (2 s doubling, capped at 30 s), always
 *    keeping the partial file — the download only ends on success
 *    or after every attempt on every host failed,
 *  - host order is set by the callers (v0.9.5): Google Drive is
 *    the primary host for every pack file (fast + unfiltered from
 *    Iran, resumable), with hf-mirror.com / jsDelivr as the first
 *    fallback and the original HuggingFace/GitHub/alphacephei URL
 *    as the last resort, passed via `extraFallbacks`,
 *  - HuggingFace URLs are symmetric since v0.9.4: when an HF host
 *    is passed in directly, the other HF host is added as an
 *    automatic fallback, always with the identical path,
 *  - 20 s connect timeout, 30 s read timeout: a stalled read throws
 *    and is retried instead of hanging forever,
 *  - host switches and resume events (with byte offset) are written
 *    to ErrLog when a context is supplied.
 *
 * Blocking — call from a background thread. Returns true when the
 * file was fetched via the mirror host. Throws IOException after
 * all hosts/attempts fail; the partial file is left in place so a
 * later attempt resumes where it stopped.
 */
object Downloader {

    @Volatile var lastSuccessUsedMirror: Boolean = false
        private set

    private const val MAX_HOPS = 8
    private const val MAX_ATTEMPTS_PER_HOST = 15
    private const val BACKOFF_START_MS = 2_000L
    private const val BACKOFF_CAP_MS = 30_000L

    /** Hosts that ignored a Range request during this process lifetime. */
    private val nonResumableHosts =
        Collections.synchronizedSet(HashSet<String>())

    /** Last resume offset logged per file, so retries don't flood ErrLog. */
    private val lastLoggedResume =
        Collections.synchronizedMap(HashMap<String, Long>())

    fun fetch(
        context: Context?,
        url: String,
        dest: File,
        expectedTotal: Long = -1L,
        extraFallbacks: List<String> = emptyList(),
        expectedSha256: String? = null,
        onFraction: ((Float) -> Unit)? = null
    ): Boolean {
        val candidates = ArrayList<Pair<String, Boolean>>() // url, isMirror
        // v0.9.4: hf-mirror.com is the PRIMARY host for HuggingFace
        // files (much faster from Iran); the candidates below are
        // symmetric — whichever HF host was passed in, the other one
        // is added as the fallback.
        candidates.add(url to url.startsWith("https://hf-mirror.com/"))
        if (url.startsWith("https://huggingface.co/")) {
            candidates.add(
                ("https://hf-mirror.com/" + url.removePrefix("https://huggingface.co/")) to true
            )
        } else if (url.startsWith("https://hf-mirror.com/")) {
            candidates.add(
                ("https://huggingface.co/" + url.removePrefix("https://hf-mirror.com/")) to false
            )
        }
        for (extra in extraFallbacks) {
            if (extra != url) candidates.add(extra to extra.startsWith("https://hf-mirror.com/"))
        }
        // Prefer hosts that still honour Range; non-resumable hosts
        // go last (they restart big files from zero on every drop).
        val ordered = candidates.sortedBy { (u, _) ->
            if (hostOf(u) in nonResumableHosts) 1 else 0
        }
        var lastError: Exception? = null
        var backoffMs = BACKOFF_START_MS
        var firstAttempt = true
        for ((candidate, isMirror) in ordered) {
            val host = hostOf(candidate)
            for (attempt in 1..MAX_ATTEMPTS_PER_HOST) {
                if (Thread.currentThread().isInterrupted) {
                    throw IOException("دانلود متوقف شد")
                }
                if (!firstAttempt) {
                    if (attempt == 1 && context != null) {
                        ErrLog.log(context, "download", "تعویض هاست → $host (${dest.name})")
                    }
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        throw IOException("دانلود متوقف شد")
                    }
                    backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_CAP_MS)
                }
                firstAttempt = false
                try {
                    val rangeIgnored = downloadOnce(context, candidate, dest, expectedTotal, onFraction)
                    if (rangeIgnored && nonResumableHosts.add(host) && context != null) {
                        ErrLog.log(context, "download", "هاست $host رزیوم را پشتیبانی نمی‌کند")
                    }
                    // Checksum gate (step 2): a host serving different
                    // bytes than the pinned SHA-256 is rejected, the
                    // corrupt file deleted, and the NEXT host tried —
                    // never extract unverified model bytes.
                    if (FileChecksum.verify(dest, expectedSha256) ==
                        FileChecksum.Result.MISMATCH
                    ) {
                        if (context != null) {
                            ErrLog.log(
                                context, "download",
                                "checksum mismatch from $host (${dest.name}) — trying next host"
                            )
                        }
                        dest.delete()
                        lastError = IOException("سلامت فایل دانلودشده تأیید نشد")
                        break // next host; retrying this one cannot heal bytes
                    }
                    lastSuccessUsedMirror = isMirror
                    return isMirror
                } catch (e: Exception) {
                    lastError = e
                    // Range not satisfiable and sizes disagree: the
                    // partial is stale/corrupt — drop it so the next
                    // attempt starts clean.
                    if (e is HttpStatusException && e.code == 416) runCatching { dest.delete() }
                    // A 4xx (other than 408/416/429) will not heal by
                    // retrying the same host — move to the next host.
                    if (e is HttpStatusException && e.code in 400..499 &&
                        e.code != 408 && e.code != 416 && e.code != 429
                    ) break
                }
            }
        }
        throw IOException(lastError?.message ?: "دانلود ناموفق بود")
    }

    private fun hostOf(url: String): String = try {
        URL(url).host
    } catch (_: Exception) { url }

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /** Returns true when a ranged (resume) request was answered with 200. */
    private fun downloadOnce(
        context: Context?,
        url: String,
        dest: File,
        expectedTotal: Long,
        onFraction: ((Float) -> Unit)?
    ): Boolean {
        var currentUrl = url
        var hops = 0
        var rangeIgnored = false
        while (true) {
            val resumeFrom = if (dest.exists()) dest.length() else 0L
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "SedaType-Android/0.7")
                if (resumeFrom > 0L) setRequestProperty("Range", "bytes=$resumeFrom-")
            }
            try {
                val code = conn.responseCode
                if (code in intArrayOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("ریدایرکت بدون مقصد (HTTP $code)")
                    if (++hops > MAX_HOPS) throw IOException("ریدایرکت‌های بیش از حد")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code == 416 && expectedTotal > 0L && resumeFrom == expectedTotal) {
                    onFraction?.invoke(1f) // already fully downloaded
                    return rangeIgnored
                }
                if (code != 200 && code != 206) throw HttpStatusException(code)

                val append = code == 206 && resumeFrom > 0L
                if (resumeFrom > 0L && code == 200) rangeIgnored = true
                if (append && context != null &&
                    lastLoggedResume[dest.absolutePath] != resumeFrom
                ) {
                    lastLoggedResume[dest.absolutePath] = resumeFrom
                    ErrLog.log(
                        context, "download",
                        "ادامه دانلود ${dest.name} از بایت $resumeFrom"
                    )
                }
                val base = if (append) resumeFrom else 0L
                val total = when {
                    conn.contentLengthLong > 0L -> base + conn.contentLengthLong
                    expectedTotal > 0L -> expectedTotal
                    else -> -1L
                }
                var done = base
                BufferedInputStream(conn.inputStream, 64 * 1024).use { input ->
                    FileOutputStream(dest, append).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            done += n
                            if (total > 0L) {
                                onFraction?.invoke((done.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                        fos.flush()
                    }
                }
                if (total > 0L && done < total) {
                    // Stream ended early (silent truncation): retrying
                    // resumes from the partial file.
                    throw IOException("دانلود ناتمام ماند ($done از $total بایت)")
                }
                return rangeIgnored
            } finally {
                conn.disconnect()
            }
        }
    }
}
