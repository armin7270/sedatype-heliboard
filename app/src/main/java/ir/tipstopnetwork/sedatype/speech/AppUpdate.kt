// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update (0.3.1, Armin's request).
 *
 * Source is only the public rolling `latest` release of
 * armin7270/sedatype-heliboard — the same release CI publishes
 * (version.json + app-debug.apk). No token anywhere in the app.
 * CI now also publishes the APK SHA-256 and size inside version.json
 * (and as app-debug.apk.sha256), so downloads are verified before
 * the system installer opens. Installation itself is always the
 * system installer with the user's own confirmation — never silent.
 */
data class RemoteVersion(
    val versionCode: Long,
    val versionName: String,
    val sha256: String?,
    val apkSize: Long?,
)

object AppUpdateLogic {

    const val VERSION_URL =
        "https://github.com/armin7270/sedatype-heliboard/releases/download/latest/version.json"
    const val APK_URL =
        "https://github.com/armin7270/sedatype-heliboard/releases/download/latest/app-debug.apk"

    /**
     * Parse CI's version.json:
     * {"versionCode": 7, "versionName": "0.3.1",
     *  "sha256": "…", "apkSize": 12345}
     * sha256/apkSize are optional (older releases did not publish
     * them). Pure regex parsing so it is unit-tested on the JVM
     * without org.json. Returns null on anything malformed — the UI
     * then says "check failed", never "up to date".
     */
    fun parseVersionJson(json: String): RemoteVersion? {
        val code = Regex(""""versionCode"\s*:\s*(\d+)""")
            .find(json)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val name = Regex(""""versionName"\s*:\s*"([^"]+)"""")
            .find(json)?.groupValues?.get(1)?.trim().orEmpty()
        if (code <= 0 || name.isEmpty()) return null
        val sha = Regex(""""sha256"\s*:\s*"([0-9a-fA-F]{64})"""")
            .find(json)?.groupValues?.get(1)?.lowercase()
        val size = Regex(""""apkSize"\s*:\s*(\d+)""")
            .find(json)?.groupValues?.get(1)?.toLongOrNull()
        return RemoteVersion(code, name, sha, size)
    }

    fun isUpdateAvailable(remote: RemoteVersion, installedVersionCode: Long): Boolean =
        remote.versionCode > installedVersionCode

    /** Auto-check at most every 6 hours (0.3.2): the 0.3.1 log
     *  showed four checks within a minute, one per control-center
     *  open. The manual button always checks. */
    const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

    fun shouldAutoCheck(lastCheckMs: Long, nowMs: Long): Boolean =
        lastCheckMs <= 0L || nowMs - lastCheckMs >= AUTO_CHECK_INTERVAL_MS
}

object AppUpdater {

    enum class InstallResult { OPENED, NEED_PERMISSION, FAILED }

    fun installedVersionCode(ctx: Context): Long {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
    }

    fun installedVersionName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"

    // --- Auto-check throttle cache (0.3.2) -------------------------
    private fun cachePrefs(ctx: Context) =
        ctx.getSharedPreferences("sedatype_update", Context.MODE_PRIVATE)

    fun lastAutoCheckMs(ctx: Context): Long =
        cachePrefs(ctx).getLong("last_check_ms", 0L)

    fun cachedRemote(ctx: Context): RemoteVersion? {
        val p = cachePrefs(ctx)
        val code = p.getLong("remote_code", 0L)
        val name = p.getString("remote_name", null)
        if (code <= 0 || name.isNullOrEmpty()) return null
        return RemoteVersion(
            code, name,
            p.getString("remote_sha256", null),
            p.getLong("remote_size", -1L).takeIf { it > 0 },
        )
    }

    fun saveCheckResult(ctx: Context, remote: RemoteVersion) {
        cachePrefs(ctx).edit()
            .putLong("last_check_ms", System.currentTimeMillis())
            .putLong("remote_code", remote.versionCode)
            .putString("remote_name", remote.versionName)
            .putString("remote_sha256", remote.sha256)
            .putLong("remote_size", remote.apkSize ?: -1L)
            .apply()
    }

    /** Blocking; call on IO. Failure is a Result, never a crash. */
    fun check(): Result<RemoteVersion> = runCatching {
        val conn = (URL(AppUpdateLogic.VERSION_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SedaType-update-check")
        }
        try {
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            AppUpdateLogic.parseVersionJson(body)
                ?: error("version.json parse failed")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Blocking download with progress (0..100, -1 = unknown length).
     * Verifies size and SHA-256 when the release publishes them; a
     * mismatch deletes the file and fails. Call on IO.
     */
    fun download(
        ctx: Context,
        remote: RemoteVersion,
        onProgress: (Int) -> Unit,
    ): Result<File> = runCatching {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "SedaType-${remote.versionName}.apk")
        val part = File(dir, target.name + ".part")
        val conn = (URL(AppUpdateLogic.APK_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SedaType-update-download")
        }
        try {
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            val total = conn.contentLengthLong
            var done = 0L
            var lastPercent = -2
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    val cap = remote.apkSize ?: (100L * 1024 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        done += n
                        check(done <= cap) { "download exceeds expected size" }
                        out.write(buf, 0, n)
                        val percent = if (total > 0) ((done * 100) / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        check(part.length() > 0) { "empty download" }
        if (remote.apkSize != null && part.length() != remote.apkSize) {
            val got = part.length()
            part.delete()
            error("size mismatch: got=$got expected=${remote.apkSize}")
        }
        // 0.3.8 audit: CI always publishes sha256; no hash, no install.
        check(remote.sha256 != null) { "sha256 not published" }
        when (FileChecksum.verify(part, remote.sha256)) {
            FileChecksum.Result.OK -> Unit
            else -> {
                part.delete()
                error("sha256 mismatch")
            }
        }
        if (target.exists()) target.delete()
        check(part.renameTo(target)) { "rename failed" }
        ErrLog.log(ctx, "update",
            "downloaded version=${remote.versionName} code=${remote.versionCode} " +
            "bytes=${target.length()} sha256=${if (remote.sha256 != null) "verified" else "not-published"}")
        target
    }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            ctx.packageManager.canRequestPackageInstalls()

    /** Open the system installer; the user confirms there. */
    fun install(ctx: Context, apk: File): InstallResult {
        if (!canInstall(ctx)) {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return InstallResult.NEED_PERMISSION
        }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.updateprovider", apk
            )
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }
            )
            ErrLog.log(ctx, "update", "installer opened file=${apk.name}")
            InstallResult.OPENED
        }.getOrElse {
            ErrLog.log(ctx, "update", "installer failed: ${it.message}")
            InstallResult.FAILED
        }
    }
}
