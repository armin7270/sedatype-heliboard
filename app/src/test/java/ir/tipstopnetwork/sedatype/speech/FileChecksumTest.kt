// SPDX-License-Identifier: GPL-3.0-only
package ir.tipstopnetwork.sedatype.speech

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** SHA-256 model integrity: known hash, mismatch, unknown, missing. */
class FileChecksumTest {

    private fun tempFile(content: String): File =
        File.createTempFile("sedatype-checksum", ".bin").apply {
            writeText(content)
            deleteOnExit()
        }

    @Test
    fun knownHashVerifiesOk() {
        // SHA-256("abc") is a published test vector.
        val f = tempFile("abc")
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            FileChecksum.sha256Hex(f)
        )
        assertEquals(
            FileChecksum.Result.OK,
            FileChecksum.verify(
                f,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            )
        )
    }

    @Test
    fun wrongHashIsMismatch() {
        val f = tempFile("abc")
        assertEquals(
            FileChecksum.Result.MISMATCH,
            FileChecksum.verify(f, "0".repeat(64))
        )
    }

    @Test
    fun noPinnedHashIsUnknownNeverOk() {
        val f = tempFile("abc")
        assertEquals(FileChecksum.Result.UNKNOWN, FileChecksum.verify(f, null))
        assertEquals(FileChecksum.Result.UNKNOWN, FileChecksum.verify(f, "  "))
    }

    @Test
    fun missingOrEmptyFileIsMissing() {
        assertEquals(
            FileChecksum.Result.MISSING,
            FileChecksum.verify(File("/nonexistent/sedatype-model.tzf"), null)
        )
        assertEquals(
            FileChecksum.Result.MISSING,
            FileChecksum.verify(tempFile(""), null)
        )
    }
}
