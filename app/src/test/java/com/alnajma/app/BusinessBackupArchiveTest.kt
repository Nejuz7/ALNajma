package com.alnajma.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BusinessBackupArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun createsAndValidatesPortableArchiveWithInvoicePdf() {
        val db = File(temp.root, "db.snapshot").apply { writeBytes("sqlite-snapshot".toByteArray()) }
        val pdf = File(temp.root, "invoice.pdf").apply { writeBytes("%PDF-1.4\ninvoice".toByteArray()) }
        val output = File(temp.root, "business.zip")
        BusinessBackupArchive.create(
            output, db,
            """{"catalogue_seed":{"version":{"type":"int","value":6}},"catalogue_sync":{"last_sync":{"type":"long","value":1730000000000}}}""",
            listOf(BackupSourceFile(23L, pdf)), "1.0.0", 4L, 6
        )

        val extracted = BusinessBackupArchive.extractAndValidate(output, File(temp.root, "restore"))
        try {
            assertEquals(23L, extracted.invoiceFiles.keys.single())
            assertEquals(db.readBytes().toList(), extracted.databaseFile.readBytes().toList())
            assertEquals(pdf.readBytes().toList(), extracted.invoiceFiles.getValue(23L).readBytes().toList())
            assertTrue(extracted.preferencesFile.readText().contains("catalogue_seed"))
            assertEquals(6, extracted.manifest.databaseVersion)
        } finally { extracted.cleanup() }
    }

    @Test fun emptyInvoiceListProducesValidBackupArchive() {
        val db = File(temp.root, "db.snapshot").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val output = File(temp.root, "empty.zip")
        BusinessBackupArchive.create(
            output, db,
            """{"catalogue_seed":{},"catalogue_sync":{}}""",
            emptyList(), "1.0.0", 4L, 6
        )
        val extracted = BusinessBackupArchive.extractAndValidate(output, File(temp.root, "restore-empty"))
        try { assertTrue(extracted.invoiceFiles.isEmpty()) }
        finally { extracted.cleanup() }
    }

    @Test fun rejectsCorruptedEntryAndWrongApplication() {
        val db = File(temp.root, "db.snapshot").apply { writeBytes("sqlite-snapshot".toByteArray()) }
        val valid = File(temp.root, "valid.zip")
        BusinessBackupArchive.create(valid, db, """{"catalogue_seed":{},"catalogue_sync":{}}""", emptyList(), "1.0.0", 4L, 6)
        val corrupted = File(temp.root, "corrupted.zip")
        rewriteArchive(valid, corrupted, BusinessBackupArchive.DATABASE_ENTRY) { bytes -> bytes.apply { this[0] = (this[0].toInt() xor 1).toByte() } }
        assertFalse(runCatching { BusinessBackupArchive.extractAndValidate(corrupted, File(temp.root, "bad")) }.isSuccess)

        val wrongApp = File(temp.root, "wrong-app.zip")
        rewriteArchive(valid, wrongApp, "manifest.json") { bytes ->
            String(bytes).replace("com.alnajma.app", "com.other.app").toByteArray()
        }
        assertFalse(runCatching { BusinessBackupArchive.extractAndValidate(wrongApp, File(temp.root, "wrong")) }.isSuccess)
    }

    @Test fun failedBackupLeavesPreviousArchiveUntouched() {
        val output = File(temp.root, "previous.zip").apply { writeBytes("old-good-backup".toByteArray()) }
        val missingDb = File(temp.root, "missing.db")
        assertFalse(runCatching {
            BusinessBackupArchive.create(output, missingDb, "{}", emptyList(), "1.0.0", 4L, 6)
        }.isSuccess)
        assertEquals("old-good-backup", output.readText())
        assertTrue(temp.root.listFiles().orEmpty().none { it.name.endsWith(".partial") })
    }

    private fun rewriteArchive(source: File, output: File, changedPath: String, mutate: (ByteArray) -> ByteArray) {
        ZipInputStream(FileInputStream(source)).use { input -> ZipOutputStream(FileOutputStream(output)).use { zip ->
            while (true) {
                val entry = input.nextEntry ?: break
                zip.putNextEntry(ZipEntry(entry.name))
                val bytes = input.readBytes()
                zip.write(if (entry.name == changedPath) mutate(bytes) else bytes)
                zip.closeEntry()
            }
        } }
    }
}
