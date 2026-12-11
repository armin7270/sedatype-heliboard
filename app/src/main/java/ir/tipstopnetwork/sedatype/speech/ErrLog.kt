package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny persistent error/event log (v0.5).
 *
 * This project suffered from bug reports that could not be verified
 * from outside the device. ErrLog ends that: download failures,
 * engine errors and IME fallback activations are appended (with a
 * timestamp) to errlog.txt in app-private storage, shown in the
 * app's «گزارش وضعیت و خطاها» section and shareable from there.
 *
 * Hard rule: logging must NEVER throw — every entry point swallows
 * all failures, so a broken log can never break the keyboard.
 */
object ErrLog {

    private const val FILE_NAME = "errlog.txt"
    private const val MAX_BYTES = 64 * 1024
    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun log(context: Context, tag: String, message: String) {
        try {
            synchronized(lock) {
                val f = File(context.filesDir, FILE_NAME)
                f.appendText("${fmt.format(Date())} | $tag | $message\n")
                if (f.length() > MAX_BYTES) {
                    // Keep the file bounded: last 200 lines only.
                    val kept = f.readLines().takeLast(200)
                    f.writeText(kept.joinToString("\n") + "\n")
                }
            }
        } catch (_: Throwable) { /* never throw */ }
    }

    /** The most recent [maxLines] entries, oldest first. */
    fun recent(context: Context, maxLines: Int = 20): List<String> = try {
        val f = File(context.filesDir, FILE_NAME)
        if (f.exists()) f.readLines().filter { it.isNotBlank() }.takeLast(maxLines)
        else emptyList()
    } catch (_: Throwable) { emptyList() }

    /** Wipe the log (user action from the live-log screen). */
    fun clear(context: Context) {
        try {
            synchronized(lock) { File(context.filesDir, FILE_NAME).delete() }
        } catch (_: Throwable) { /* never throw */ }
    }

    /** Full shareable report: header info + every recorded entry. */
    fun fullText(context: Context, header: String): String = try {
        val entries = recent(context, 500)
        buildString {
            append(header)
            append("\n--- رویدادها ---\n")
            if (entries.isEmpty()) append("(خالی)\n")
            else entries.forEach { append(it).append('\n') }
        }
    } catch (_: Throwable) { header }
}
