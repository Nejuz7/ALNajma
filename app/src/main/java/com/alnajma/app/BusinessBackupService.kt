package com.alnajma.app

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

internal data class BackupCreationResult(
    val archiveFile: File,
    val byteSize: Long,
    val pdfsIncluded: Int,
    val pdfsUnavailable: Int
)

internal data class BackupRecordCounts(val products: Int, val invoices: Int, val invoiceItems: Int, val invoicePdfs: Int)
internal data class PreparedBusinessRestore(
    val extracted: ExtractedBusinessBackup,
    val preferences: JSONObject,
    val counts: BackupRecordCounts
) {
    fun cleanup() = extracted.cleanup()
}

/** Android database/preferences/file integration for the portable business archive. */
internal class BusinessBackupService(private val context: Context, private val database: ProductDb) {
    private val app = context.applicationContext

    fun createBackup(output: File, appVersionName: String, appVersionCode: Long): BackupCreationResult {
        val snapshot = File(app.cacheDir, "backup-${UUID.randomUUID()}.db")
        try {
            database.createConsistentBackupSnapshot(snapshot)
            val pdfResult = collectInvoicePdfs()
            val preferences = exportBusinessPreferences()
            val manifest = BusinessBackupArchive.create(
                output, snapshot, preferences.toString(), pdfResult.first,
                appVersionName, appVersionCode, BusinessBackupArchive.DATABASE_VERSION
            )
            val pdfCount = manifest.entries.count { it.kind == "invoice_pdf" }
            return BackupCreationResult(output, output.length(), pdfCount, pdfResult.second)
        } finally {
            snapshot.delete()
        }
    }

    fun prepareRestore(archive: File, installedVersionCode: Long): PreparedBusinessRestore {
        val extracted = BusinessBackupArchive.extractAndValidate(archive, File(app.cacheDir, "business-restore"))
        try {
            require(extracted.manifest.appVersionCode in 1..installedVersionCode) {
                "This backup was created by a newer AL NAJMA version. Update the app before restoring it."
            }
            val preferences = JSONObject(extracted.preferencesFile.readText(Charsets.UTF_8))
            validateBusinessPreferences(preferences)
            val counts = validateDatabase(extracted.databaseFile)
            val database = openReadOnly(extracted.databaseFile)
            database.close()
            extracted.invoiceFiles.forEach { (invoiceId, file) ->
                require(file.isFile && isPdf(file)) { "Invoice PDF $invoiceId failed validation." }
            }
            val invoiceIds = queryInvoiceIds(extracted.databaseFile)
            require(extracted.invoiceFiles.keys.all { it in invoiceIds }) {
                "Backup contains an invoice attachment with no matching invoice."
            }
            return PreparedBusinessRestore(extracted, preferences, counts.copy(invoicePdfs = extracted.invoiceFiles.size))
        } catch (failure: Exception) {
            extracted.cleanup()
            throw failure
        }
    }

    /** Replaces database, restored invoice files and allowlisted prefs with rollback on any failure. */
    fun commitRestore(
        prepared: PreparedBusinessRestore,
        currentDatabase: ProductDb,
        onDatabaseReopened: (ProductDb) -> Unit
    ): BackupRecordCounts {
        val liveDbFile = app.getDatabasePath("alnajma.db")
        val databaseDirectory = liveDbFile.parentFile ?: error("Database directory is unavailable.")
        val restoreId = UUID.randomUUID().toString()
        val stagedDb = File(databaseDirectory, "alnajma-$restoreId.stage")
        val rollbackDb = File(databaseDirectory, "alnajma-$restoreId.previous")
        val finalInvoiceDirectory = File(app.filesDir, "business-invoices")
        val stagedInvoiceDirectory = File(app.filesDir, "business-invoices-$restoreId.stage")
        val rollbackInvoiceDirectory = File(app.filesDir, "business-invoices-$restoreId.previous")
        val journalFile = File(app.filesDir, "backup_restore.transaction")
        val journalDirectory = File(app.filesDir, "restore-rollback-$restoreId")
        val businessPrefs = app.getSharedPreferences("catalogue_seed", Context.MODE_PRIVATE)
        val syncPrefs = app.getSharedPreferences("catalogue_sync", Context.MODE_PRIVATE)
        val restorePrefs = app.getSharedPreferences("backup_restore", Context.MODE_PRIVATE)
        val previousBusinessPrefs = businessPrefs.all.toMap()
        val previousSyncPrefs = syncPrefs.all.toMap()
        val hadRestoredMarker = restorePrefs.contains("database_restored")
        val previousRestoredMarker = restorePrefs.getBoolean("database_restored", false)
        var movedOldDatabase = false
        var movedOldInvoiceDirectory = false
        var movedNewInvoiceDirectory = false
        var movedNewDatabase = false
        var currentDatabaseClosed = false
        var reopened: ProductDb? = null
        var commitFinalized = false
        try {
            require(stagedInvoiceDirectory.mkdirs()) { "Could not stage restored invoice files." }
            prepared.extracted.invoiceFiles.forEach { (invoiceId, source) ->
                val target = File(stagedInvoiceDirectory, "invoice_$invoiceId.pdf")
                source.copyTo(target, overwrite = false)
                require(isPdf(target)) { "An invoice PDF could not be staged." }
            }
            FileInputStream(prepared.extracted.databaseFile).use { input -> FileOutputStream(stagedDb).use { input.copyTo(it) } }
            updateStagedPdfPaths(stagedDb, prepared.extracted.invoiceFiles.keys, finalInvoiceDirectory)
            val stagedCounts = validateDatabase(stagedDb)
            require(stagedCounts.products == prepared.counts.products && stagedCounts.invoices == prepared.counts.invoices &&
                stagedCounts.invoiceItems == prepared.counts.invoiceItems) { "Restored database records changed during validation." }

            require(!journalFile.exists()) { "A previous restore needs recovery. Restart AL NAJMA and retry." }
            snapshotSharedPreferences(journalDirectory)
            val hadInvoiceDirectory = finalInvoiceDirectory.exists()
            FileOutputStream(journalFile).use { stream ->
                stream.write(JSONObject().put("restoreId", restoreId).put("hadInvoiceDirectory", hadInvoiceDirectory).toString().toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            currentDatabase.close()
            currentDatabaseClosed = true
            val wal = File(liveDbFile.path + "-wal")
            val shm = File(liveDbFile.path + "-shm")
            require(!wal.exists() && !shm.exists()) { "Database is still busy. Close other AL NAJMA screens and retry." }
            require(liveDbFile.renameTo(rollbackDb)) { "Could not preserve the current database before restore." }
            movedOldDatabase = true
            if (finalInvoiceDirectory.exists()) {
                require(finalInvoiceDirectory.renameTo(rollbackInvoiceDirectory)) { "Could not preserve the current invoice files before restore." }
                movedOldInvoiceDirectory = true
            }
            require(stagedInvoiceDirectory.renameTo(finalInvoiceDirectory)) { "Could not activate restored invoice files." }
            movedNewInvoiceDirectory = true
            require(stagedDb.renameTo(liveDbFile)) { "Could not activate the restored database." }
            movedNewDatabase = true

            require(applyBusinessPreferences(businessPrefs, prepared.preferences.getJSONObject("catalogue_seed")) &&
                applyBusinessPreferences(syncPrefs, prepared.preferences.getJSONObject("catalogue_sync"))) {
                "Could not restore application settings."
            }
            require(restorePrefs.edit().putBoolean("database_restored", true).commit()) { "Could not save restore state." }
            reopened = ProductDb(app)
            val reopenedCounts = verifyLiveDatabase(reopened!!)
            require(reopenedCounts.products == prepared.counts.products && reopenedCounts.invoices == prepared.counts.invoices &&
                reopenedCounts.invoiceItems == prepared.counts.invoiceItems) { "Restored data did not pass the final verification." }
            onDatabaseReopened(reopened!!)
            require(journalFile.delete()) { "Could not finalize the restore transaction." }
            commitFinalized = true
            rollbackDb.delete()
            rollbackInvoiceDirectory.deleteRecursively()
            journalDirectory.deleteRecursively()
            return reopenedCounts.copy(invoicePdfs = prepared.counts.invoicePdfs)
        } catch (failure: Exception) {
            runCatching { reopened?.close() }
            if (movedNewDatabase) {
                liveDbFile.delete()
                File(liveDbFile.path + "-wal").delete()
                File(liveDbFile.path + "-shm").delete()
            }
            if (movedNewInvoiceDirectory) finalInvoiceDirectory.deleteRecursively()
            if (movedOldDatabase && rollbackDb.exists()) check(rollbackDb.renameTo(liveDbFile)) { "Restore failed and the previous database could not be put back." }
            if (movedOldInvoiceDirectory && rollbackInvoiceDirectory.exists()) {
                check(rollbackInvoiceDirectory.renameTo(finalInvoiceDirectory)) { "Restore failed and the previous invoice files could not be put back." }
            }
            restorePreferences(businessPrefs, previousBusinessPrefs)
            restorePreferences(syncPrefs, previousSyncPrefs)
            val markerEditor = restorePrefs.edit()
            if (hadRestoredMarker) markerEditor.putBoolean("database_restored", previousRestoredMarker) else markerEditor.remove("database_restored")
            markerEditor.commit()
            stagedDb.delete()
            stagedInvoiceDirectory.deleteRecursively()
            if (currentDatabaseClosed && liveDbFile.exists()) {
                val oldHelper = ProductDb(app)
                onDatabaseReopened(oldHelper)
            } else if (!currentDatabaseClosed) onDatabaseReopened(currentDatabase)
            if (journalFile.exists()) require(journalFile.delete()) { "Restore was rolled back but its recovery journal could not be cleared." }
            commitFinalized = true
            throw IllegalStateException(failure.message ?: "Restore failed. Existing business data was preserved.", failure)
        } finally {
            prepared.cleanup()
            stagedDb.delete()
            stagedInvoiceDirectory.deleteRecursively()
            if (commitFinalized) {
                rollbackDb.delete()
                rollbackInvoiceDirectory.deleteRecursively()
                journalDirectory.deleteRecursively()
            }
        }
    }

    private fun snapshotSharedPreferences(target: File) {
        require(target.mkdirs()) { "Could not stage the current application settings." }
        val sharedPreferencesDirectory = File(app.applicationInfo.dataDir, "shared_prefs")
        listOf("catalogue_seed", "catalogue_sync", "backup_restore").forEach { name ->
            val source = File(sharedPreferencesDirectory, "$name.xml")
            if (source.isFile) {
                FileInputStream(source).use { input -> FileOutputStream(File(target, "$name.xml")).use { input.copyTo(it); it.fd.sync() } }
            } else File(target, "$name.absent").writeText("absent")
        }
    }

    private fun collectInvoicePdfs(): Pair<List<BackupSourceFile>, Int> {
        val included = mutableListOf<BackupSourceFile>()
        var missing = 0
        val allowedRoots = listOf(File(app.cacheDir, "shared"), File(app.filesDir, "business-invoices"))
            .map { it.canonicalFile.path + File.separator }
        database.readableDatabase.rawQuery("SELECT id,pdf_path FROM invoices WHERE pdf_path IS NOT NULL AND pdf_path<>''", null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val path = cursor.getString(1)
                val file = runCatching { File(path).canonicalFile }.getOrNull()
                if (file == null || allowedRoots.none { file.path.startsWith(it) } || !file.isFile || !isPdf(file)) missing++
                else included += BackupSourceFile(id, file)
            }
        }
        return included to missing
    }

    private fun exportBusinessPreferences(): JSONObject {
        val seed = app.getSharedPreferences("catalogue_seed", Context.MODE_PRIVATE)
        val sync = app.getSharedPreferences("catalogue_sync", Context.MODE_PRIVATE)
        return JSONObject().apply {
            put("catalogue_seed", encodePreferences(seed, setOf("version")))
            put("catalogue_sync", encodePreferences(sync, setOf("last_sync")))
        }
    }

    private fun encodePreferences(preferences: SharedPreferences, allowed: Set<String>) = JSONObject().apply {
        allowed.forEach { key ->
            if (!preferences.contains(key)) return@forEach
            val value = preferences.all[key] ?: return@forEach
            val encoded = when (value) {
                is String -> JSONObject().put("type", "string").put("value", value)
                is Int -> JSONObject().put("type", "int").put("value", value)
                is Long -> JSONObject().put("type", "long").put("value", value)
                is Boolean -> JSONObject().put("type", "boolean").put("value", value)
                is Float -> JSONObject().put("type", "float").put("value", value.toDouble())
                is Set<*> -> JSONObject().put("type", "string_set").put("value", JSONArray(value.filterIsInstance<String>().sorted()))
                else -> error("An application setting has an unsupported type.")
            }
            put(key, encoded)
        }
    }

    private fun validateBusinessPreferences(root: JSONObject) {
        val exact = setOf("catalogue_seed", "catalogue_sync")
        require(root.keys().asSequence().toSet() == exact) { "Backup settings are incomplete or contain unsupported data." }
        validatePreferenceObject(root.getJSONObject("catalogue_seed"), setOf("version"))
        validatePreferenceObject(root.getJSONObject("catalogue_sync"), setOf("last_sync"))
    }

    private fun validatePreferenceObject(values: JSONObject, allowed: Set<String>) {
        values.keys().forEach { key ->
            require(key in allowed) { "Backup contains an unsupported application setting." }
            val item = values.getJSONObject(key)
            val type = item.getString("type")
            when (type) {
                "string" -> item.getString("value")
                "int" -> item.getInt("value")
                "long" -> item.getLong("value")
                "boolean" -> item.getBoolean("value")
                "float" -> require(item.getDouble("value").isFinite())
                "string_set" -> item.getJSONArray("value").let { arr -> (0 until arr.length()).forEach { arr.getString(it) } }
                else -> error("Backup setting type is not supported.")
            }
        }
    }

    private fun applyBusinessPreferences(target: SharedPreferences, values: JSONObject): Boolean {
        val editor = target.edit().clear()
        values.keys().forEach { key ->
            val item = values.getJSONObject(key)
            val value = item.get("value")
            when (item.getString("type")) {
                "string" -> editor.putString(key, value as String)
                "int" -> editor.putInt(key, (value as Number).toInt())
                "long" -> editor.putLong(key, (value as Number).toLong())
                "boolean" -> editor.putBoolean(key, value as Boolean)
                "float" -> editor.putFloat(key, (value as Number).toFloat())
                "string_set" -> {
                    val array = value as JSONArray
                    editor.putStringSet(key, (0 until array.length()).map { array.getString(it) }.toSet())
                }
            }
        }
        return editor.commit()
    }

    private fun restorePreferences(target: SharedPreferences, values: Map<String, *>) {
        val editor = target.edit().clear()
        values.forEach { (key, value) -> when (value) {
            is String -> editor.putString(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is Boolean -> editor.putBoolean(key, value)
            is Float -> editor.putFloat(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        } }
        check(editor.commit()) { "Could not roll back application settings." }
    }

    private fun validateDatabase(file: File): BackupRecordCounts {
        val database = openReadOnly(file)
        try {
            val version = database.rawQuery("PRAGMA user_version", null).use { c -> c.moveToFirst(); c.getInt(0) }
            require(version == BusinessBackupArchive.DATABASE_VERSION) { "Backup database version $version is not compatible." }
            val integrity = database.rawQuery("PRAGMA integrity_check", null).use { c -> c.moveToFirst(); c.getString(0) }
            require(integrity.equals("ok", true)) { "Backup database integrity check failed." }
            val tables = mutableSetOf<String>()
            database.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c -> while (c.moveToNext()) tables += c.getString(0) }
            require(setOf("products", "invoices", "invoice_items").all { it in tables }) { "Backup database is missing required tables." }
            require(hasColumns(database, "products", setOf("id", "brand", "category", "name", "model", "wholesale", "retail")) &&
                hasColumns(database, "invoices", setOf("id", "invoice_no", "customer", "pdf_path", "service_charge", "discount_percent")) &&
                hasColumns(database, "invoice_items", setOf("id", "invoice_id", "product_name", "quantity", "unit_price", "line_total"))) {
                "Backup database schema is incomplete."
            }
            val products = count(database, "products")
            val invoices = count(database, "invoices")
            val items = count(database, "invoice_items")
            val orphanItems = database.rawQuery("SELECT COUNT(*) FROM invoice_items i LEFT JOIN invoices v ON v.id=i.invoice_id WHERE v.id IS NULL", null).use { c -> c.moveToFirst(); c.getInt(0) }
            require(orphanItems == 0) { "Backup contains invoice items without a matching invoice." }
            return BackupRecordCounts(products, invoices, items, 0)
        } finally { database.close() }
    }

    private fun verifyLiveDatabase(database: ProductDb): BackupRecordCounts {
        val actual = validateDatabase(app.getDatabasePath("alnajma.db"))
        val pdfCount = database.readableDatabase.rawQuery("SELECT COUNT(*) FROM invoices WHERE pdf_path<>''", null).use { c -> c.moveToFirst(); c.getInt(0) }
        return actual.copy(invoicePdfs = pdfCount)
    }

    private fun updateStagedPdfPaths(databaseFile: File, invoiceIds: Set<Long>, finalDirectory: File) {
        val database = SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.beginTransaction()
            try {
                database.execSQL("UPDATE invoices SET pdf_path='' ")
                invoiceIds.forEach { id ->
                    val path = File(finalDirectory, "invoice_$id.pdf").absolutePath
                    val values = android.content.ContentValues().apply { put("pdf_path", path) }
                    val count = database.update("invoices", values, "id=?", arrayOf(id.toString()))
                    require(count == 1) { "Backup invoice PDF does not match a saved invoice." }
                }
                database.setTransactionSuccessful()
            } finally { database.endTransaction() }
        } finally { database.close() }
    }

    private fun queryInvoiceIds(databaseFile: File): Set<Long> {
        val database = openReadOnly(databaseFile)
        return try { database.rawQuery("SELECT id FROM invoices", null).use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } } }
        finally { database.close() }
    }

    private fun openReadOnly(file: File) = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
    private fun count(database: SQLiteDatabase, table: String): Int = database.rawQuery("SELECT COUNT(*) FROM $table", null).use { c -> c.moveToFirst(); c.getInt(0) }
    private fun hasColumns(database: SQLiteDatabase, table: String, expected: Set<String>): Boolean =
        database.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val found = mutableSetOf<String>(); while (c.moveToNext()) found += c.getString(c.getColumnIndexOrThrow("name")); found.containsAll(expected)
        }
    private fun isPdf(file: File): Boolean = runCatching {
        FileInputStream(file).use { input -> val header = ByteArray(5); input.read(header) == 5 && String(header, Charsets.US_ASCII) == "%PDF-" }
    }.getOrDefault(false)

    companion object {
        /** Roll back a restore interrupted by process death before SQLiteOpenHelper can create an empty DB. */
        fun recoverInterruptedRestore(context: Context) {
            val app = context.applicationContext
            val journal = File(app.filesDir, "backup_restore.transaction")
            if (!journal.isFile) return
            val record = JSONObject(journal.readText(Charsets.UTF_8))
            val restoreId = record.getString("restoreId")
            require(restoreId.matches(Regex("^[0-9a-fA-F-]{36}$"))) { "Restore recovery record is invalid." }
            val databaseFile = app.getDatabasePath("alnajma.db")
            val previousDatabase = File(databaseFile.parentFile, "alnajma-$restoreId.previous")
            val stagedDatabase = File(databaseFile.parentFile, "alnajma-$restoreId.stage")
            val invoiceDirectory = File(app.filesDir, "business-invoices")
            val previousInvoices = File(app.filesDir, "business-invoices-$restoreId.previous")
            val stagedInvoices = File(app.filesDir, "business-invoices-$restoreId.stage")
            if (previousDatabase.exists()) {
                File(databaseFile.path + "-wal").delete()
                File(databaseFile.path + "-shm").delete()
                databaseFile.delete()
                check(previousDatabase.renameTo(databaseFile)) { "Could not recover the previous AL NAJMA database." }
            } else check(databaseFile.isFile) { "The current AL NAJMA database and its recovery copy are missing." }
            if (previousInvoices.exists()) {
                invoiceDirectory.deleteRecursively()
                check(previousInvoices.renameTo(invoiceDirectory)) { "Could not recover the previous invoice files." }
            } else if (!record.optBoolean("hadInvoiceDirectory", false)) {
                invoiceDirectory.deleteRecursively()
            }
            val sharedPrefsDirectory = File(app.applicationInfo.dataDir, "shared_prefs")
            val snapshots = File(app.filesDir, "restore-rollback-$restoreId")
            listOf("catalogue_seed", "catalogue_sync", "backup_restore").forEach { name ->
                val target = File(sharedPrefsDirectory, "$name.xml")
                val source = File(snapshots, "$name.xml")
                if (source.isFile) {
                    val temporary = File(sharedPrefsDirectory, "$name.xml.restore")
                    FileInputStream(source).use { input -> FileOutputStream(temporary).use { input.copyTo(it); it.fd.sync() } }
                    if (target.exists()) check(target.delete()) { "Could not restore application settings." }
                    check(temporary.renameTo(target)) { "Could not restore application settings." }
                } else if (File(snapshots, "$name.absent").exists()) {
                    if (target.exists()) check(target.delete()) { "Could not restore application settings." }
                }
            }
            stagedDatabase.delete()
            stagedInvoices.deleteRecursively()
            check(journal.delete()) { "Could not clear the restore recovery record." }
            snapshots.deleteRecursively()
            previousDatabase.delete()
            previousInvoices.deleteRecursively()
        }
    }
}
