// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * SHA-256 integrity check for downloaded model files.
 *
 * Pure JVM (no Android types) so it is unit-tested directly. An
 * expected hash of null/blank means "no trusted hash known yet" and
 * verifies as [Result.UNKNOWN] — never as OK. Hashes are only ever
 * pinned in code when they were computed from the real upstream file
 * or published by upstream; they are never guessed.
 */
object FileChecksum {

    enum class Result { OK, MISMATCH, UNKNOWN, MISSING }

    /** Lowercase hex SHA-256 of [file], streamed (models are ~30 MB). */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(file: File, expectedSha256: String?): Result {
        if (!file.exists() || file.length() == 0L) return Result.MISSING
        val expected = expectedSha256?.trim()?.lowercase().orEmpty()
        if (expected.isEmpty()) return Result.UNKNOWN
        return if (sha256Hex(file) == expected) Result.OK else Result.MISMATCH
    }
}
