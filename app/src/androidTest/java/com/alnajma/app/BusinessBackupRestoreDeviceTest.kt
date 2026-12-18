package com.alnajma.app

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BusinessBackupRestoreDeviceTest {
    @Test
    fun testEmptyDatabaseCanBeBackedUpAndRestoredWithoutDemoReseeding() {
        val isolated = isolatedContext("empty")
        val database = ProductDb(isolated)
        database.writableDatabase
        val service = BusinessBackupService(isolated, database)
        val archive = File(isolated.cacheDir, "empty.zip")
        service.createBackup(archive, "1.0.0", 4L)
        database.addCustom("Accessories", "temporary item", "", "", null)
        val prepared = service.prepareRestore(archive, 5L)
        var active = database
        val counts = service.commitRestore(prepared, active) { active = it }
        assertEquals(0, counts.products)
        assertEquals(0, counts.invoices)
        assertEquals(0, active.count())
        active.close()
    }

    @Test
    fun testInventoryInvoiceSettingsAndPdfRoundTripPreservesIdsAndLinks() {
        val isolated = isolatedContext("linked")
        val database = ProductDb(isolated)
        database.writableDatabase
        val product = database.addCustom("Satellite", "Twin LNB", "LN-2", "2 outputs", 4.5, 2.0)
        val pdf = File(isolated.cacheDir, "shared/invoice.pdf").apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.4\nAL NAJMA invoice".toByteArray())
        }
        val invoiceId = database.saveInvoice(
            "AN-TEST-1", "Backup Customer", "18 Dec 2026", "+965 55500000", "Kuwait", "+965 66995128", "+965 66679720",
            "KWD", listOf(InvoiceLine(product, 2, 4.5)), 1.0, 0.0, pdf.absolutePath
        )
        val service = BusinessBackupService(isolated, database)
        val archive = File(isolated.cacheDir, "business.zip")
        service.createBackup(archive, "1.0.0", 4L)

        database.addCustom("Accessories", "newer item", "", "", 1.0)
        val prepared = service.prepareRestore(archive, 5L)
        var active = database
        val counts = service.commitRestore(prepared, active) { active = it }
        assertEquals(1, counts.products)
        assertEquals(1, counts.invoices)
        assertEquals(1, counts.invoiceItems)
        assertEquals(1, counts.invoicePdfs)
        assertEquals(product.id, active.all().single().id)
        val restoredInvoice = active.invoices().single()
        assertEquals(invoiceId, restoredInvoice.id)
        assertEquals(product.id, restoredInvoice.items.single().product.id)
        assertEquals(2, restoredInvoice.items.single().qty)
        assertTrue(File(restoredInvoice.pdfPath).readBytes().decodeToString().startsWith("%PDF-1.4"))
        assertFalse(active.all().any { it.name == "newer item" })
        active.close()
    }

    @Test
    fun testRestoreFailureAfterDatabaseSwapRollsBackPriorBusinessData() {
        val isolated = isolatedContext("rollback")
        var database = ProductDb(isolated)
        database.addCustom("Accessories", "original", "", "", 1.0)
        val service = BusinessBackupService(isolated, database)
        val archive = File(isolated.cacheDir, "rollback.zip")
        service.createBackup(archive, "1.0.0", 4L)
        database.addCustom("Accessories", "should remain", "", "", 2.0)
        val prepared = service.prepareRestore(archive, 5L)
        var active = database
        var injectFailure = true
        val failure = runCatching {
            service.commitRestore(prepared, active) { reopened ->
                active = reopened
                if (injectFailure) { injectFailure = false; error("simulated restore interruption") }
            }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals(2, active.count())
        assertTrue(active.all().any { it.name == "original" })
        assertTrue(active.all().any { it.name == "should remain" })
        active.close()
    }

    private fun isolatedContext(label: String): Context {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "backup-test-$label-${System.nanoTime()}")
        check(root.mkdirs())
        return IsolatedDatabaseContext(InstrumentationRegistry.getInstrumentation().targetContext, root)
    }

    private class IsolatedDatabaseContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = File(root, "databases/$name").apply { parentFile?.mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences("backup_test_${root.name}_$name", mode)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }
}
