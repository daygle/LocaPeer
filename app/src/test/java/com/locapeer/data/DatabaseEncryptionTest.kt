package com.locapeer.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DatabaseEncryptionTest {
    @Test fun `recognises an unencrypted SQLite file by its header`() {
        val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        assertTrue(DatabaseEncryption.isPlaintextSqliteHeader(header + ByteArray(84)))
        assertFalse(DatabaseEncryption.isPlaintextSqliteHeader(ByteArray(100) { (it * 37).toByte() }))
        assertFalse(DatabaseEncryption.isPlaintextSqliteHeader(header.copyOf(10)))
    }

    @Test fun `empty or short files are not treated as unencrypted databases`() {
        val file = File.createTempFile("dbheader", null)
        try {
            assertFalse(DatabaseEncryption.isPlaintextSqlite(file))
            file.writeBytes("SQLite".toByteArray())
            assertFalse(DatabaseEncryption.isPlaintextSqlite(file))
            file.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(84))
            assertTrue(DatabaseEncryption.isPlaintextSqlite(file))
        } finally {
            file.delete()
        }
    }

    @Test fun `raw key literal is SQLCipher's x-quoted hex of all 32 bytes`() {
        val key = ByteArray(32) { (it - 16).toByte() }
        val literal = DatabaseEncryption.rawKeyLiteral(key)
        assertEquals(64 + 3, literal.length)
        assertEquals("x'f0f1f2", literal.take(8))
        assertTrue(literal.endsWith("0f'"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `raw key literal rejects a key of the wrong size`() {
        DatabaseEncryption.rawKeyLiteral(ByteArray(16))
    }

    @Test fun `erase deletes database sidecars and key files`() {
        val root = File.createTempFile("locapeer-erase", null).apply { delete(); mkdirs() }
        try {
            val db = File(root, "app.db")
            val noBackup = File(root, "no_backup").apply { mkdirs() }
            val targets = listOf(
                db,
                File(db.path + "-wal"),
                File(db.path + "-shm"),
                File(db.path + "-journal"),
                File(db.path + ".enc-tmp"),
                File(noBackup, "db_key.bin"),
                File(noBackup, "db_key.bin.tmp"),
            )
            targets.forEach { it.writeBytes(byteArrayOf(1, 2, 3)) }
            assertTrue(DatabaseEncryption.deleteDatabaseEraseFiles(db, noBackup).isEmpty())
            assertTrue(targets.none { it.exists() })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `erase reports database files that remain`() {
        val root = File.createTempFile("locapeer-erase", null).apply { delete(); mkdirs() }
        try {
            val db = File(root, "app.db").apply { writeBytes(byteArrayOf(1)) }
            val noBackup = File(root, "no_backup").apply { mkdirs() }
            val blocked = File(noBackup, "db_key.bin").apply { mkdirs() }
            File(blocked, "child").writeBytes(byteArrayOf(1))
            assertEquals(listOf(blocked), DatabaseEncryption.deleteDatabaseEraseFiles(db, noBackup))
            assertFalse(db.exists())
            assertTrue(blocked.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `pending sidecar data is detected from a non-empty wal or journal`() {
        val db = File.createTempFile("locapeer", ".db")
        try {
            assertFalse(DatabaseEncryption.hasPendingSidecarData(db))
            // A truncated (zero-length) WAL and the shared-memory file hold no data.
            File(db.path + "-wal").writeBytes(ByteArray(0))
            File(db.path + "-shm").writeBytes(ByteArray(32))
            assertFalse(DatabaseEncryption.hasPendingSidecarData(db))
            File(db.path + "-wal").writeBytes(ByteArray(4096))
            assertTrue(DatabaseEncryption.hasPendingSidecarData(db))
            File(db.path + "-wal").writeBytes(ByteArray(0))
            File(db.path + "-journal").writeBytes(ByteArray(512))
            assertTrue(DatabaseEncryption.hasPendingSidecarData(db))
        } finally {
            listOf("", "-wal", "-shm", "-journal").forEach { File(db.path + it).delete() }
        }
    }

    @Test fun `an exported copy is only usable when it is non-empty and encrypted`() {
        val copy = File.createTempFile("locapeer-enc", ".tmp")
        try {
            copy.writeBytes(ByteArray(0))
            assertFalse(DatabaseEncryption.isExportedCopyUsable(copy))
            // A plaintext SQLite file means the export wrote nothing encrypted.
            copy.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(4096))
            assertFalse(DatabaseEncryption.isExportedCopyUsable(copy))
            copy.writeBytes(ByteArray(4096) { (it * 31).toByte() })
            assertTrue(DatabaseEncryption.isExportedCopyUsable(copy))
            assertFalse(DatabaseEncryption.isExportedCopyUsable(File(copy.path + ".missing")))
        } finally {
            copy.delete()
        }
    }

    private fun dbFile(contents: ByteArray): java.io.File =
        java.io.File.createTempFile("locapeer", ".db").apply { deleteOnExit(); writeBytes(contents) }

    private val plaintextHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(84)
    private val rawKey = byteArrayOf(1, 2, 3)

    @Test fun `a successful conversion opens the database with the real key`() {
        val key = DatabaseEncryption.keyAfterConversion(dbFile(plaintextHeader), rawKey) { }
        assertArrayEquals(rawKey, key)
    }

    @Test fun `a failed conversion opens the untouched plaintext database instead of crashing`() {
        val key = DatabaseEncryption.keyAfterConversion(dbFile(plaintextHeader), rawKey) {
            error("uncheckpointed WAL")
        }
        assertEquals(0, key.size)
        assertTrue(DatabaseEncryption.unencryptedFallback.value)
    }

    @Test fun `a conversion that fails once is retried in the same launch`() {
        var calls = 0
        val key = DatabaseEncryption.keyAfterConversion(dbFile(plaintextHeader), rawKey) {
            if (++calls == 1) error("transient")
        }
        assertEquals(2, calls)
        assertArrayEquals(rawKey, key)
        assertFalse(DatabaseEncryption.unencryptedFallback.value)
    }

    @Test(expected = IllegalStateException::class)
    fun `a failure after the file stopped being plaintext is not hidden`() {
        DatabaseEncryption.keyAfterConversion(dbFile(ByteArray(100) { 7 }), rawKey) {
            error("failed after the swap")
        }
    }
}
