package com.alnajma.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal data class BackupSourceFile(val invoiceId: Long, val file: File)
internal data class BackupEntry(val path: String, val size: Long, val sha256: String, val kind: String, val invoiceId: Long? = null)
internal data class BackupManifest(
    val createdAt: Long,
    val appVersionName: String,
    val appVersionCode: Long,
    val databaseVersion: Int,
    val entries: List<BackupEntry>
)
internal data class ExtractedBusinessBackup(
    val manifest: BackupManifest,
    val databaseFile: File,
    val preferencesFile: File,
    val invoiceFiles: Map<Long, File>,
    val stagingDirectory: File
) {
    fun cleanup() { stagingDirectory.deleteRecursively() }
}

/** Portable, bounded ZIP archive containing a database image, whitelisted settings and invoice PDFs. */
internal object BusinessBackupArchive {
    const val FORMAT_NAME = "ALNAJMA_BUSINESS_BACKUP"
    const val FORMAT_VERSION = 1
    const val DATABASE_VERSION = 6
    const val DATABASE_ENTRY = "database/alnajma.db"
    const val PREFERENCES_ENTRY = "preferences/settings.json"
    const val MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L
    const val MAX_EXPANDED_BYTES = 1024L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 1024 * 1024
    private const val MAX_ENTRY_COUNT = 10_005

    fun create(
        outputFile: File,
        databaseSnapshot: File,
        preferencesJson: String,
        invoiceFiles: List<BackupSourceFile>,
        appVersionName: String,
        appVersionCode: Long,
        databaseVersion: Int,
        createdAt: Long = System.currentTimeMillis()
    ): BackupManifest {
        require(databaseSnapshot.isFile) { "Database snapshot is missing." }
        require(databaseVersion == DATABASE_VERSION) { "Unsupported database version." }
        require(invoiceFiles.map { it.invoiceId }.distinct().size == invoiceFiles.size) { "Duplicate invoice PDF references." }
        require(invoiceFiles.size + 2 <= MAX_ENTRY_COUNT) { "Too many files for one backup." }
        val parent = outputFile.absoluteFile.parentFile ?: error("Backup destination is invalid.")
        check(parent.exists() || parent.mkdirs()) { "Could not create backup staging folder." }
        val partial = File(parent, ".${outputFile.name}.${UUID.randomUUID()}.partial")
        val sources = mutableListOf(
            BackupEntry(DATABASE_ENTRY, databaseSnapshot.length(), sha256(databaseSnapshot), "database"),
            BackupEntry(PREFERENCES_ENTRY, preferencesJson.toByteArray(Charsets.UTF_8).size.toLong(), sha256(preferencesJson.toByteArray(Charsets.UTF_8)), "preferences")
        )
        invoiceFiles.sortedBy { it.invoiceId }.forEach { source ->
            require(source.invoiceId > 0L && source.file.isFile) { "Invoice PDF is missing." }
            require(source.file.length() > 4L && source.file.length() <= MAX_ARCHIVE_BYTES) { "Invoice PDF size is invalid." }
            val header = ByteArray(5)
            FileInputStream(source.file).use { input -> require(input.read(header) == header.size && String(header, Charsets.US_ASCII) == "%PDF-") { "Invoice attachment is not a PDF." } }
            val path = "invoices/${source.invoiceId}.pdf"
            sources += BackupEntry(path, source.file.length(), sha256(source.file), "invoice_pdf", source.invoiceId)
        }
        val expanded = sources.fold(0L) { total, source ->
            require(source.size in 0..MAX_EXPANDED_BYTES - total) { "Business data is too large for one backup." }
            total + source.size
        }
        val manifest = BackupManifest(createdAt, appVersionName, appVersionCode, databaseVersion, sources)
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(partial))).use { zip ->
                writeEntry(zip, "manifest.json", manifestJson(manifest).toByteArray(Charsets.UTF_8).inputStream())
                writeEntry(zip, DATABASE_ENTRY, FileInputStream(databaseSnapshot))
                writeEntry(zip, PREFERENCES_ENTRY, preferencesJson.toByteArray(Charsets.UTF_8).inputStream())
                invoiceFiles.sortedBy { it.invoiceId }.forEach { writeEntry(zip, "invoices/${it.invoiceId}.pdf", FileInputStream(it.file)) }
            }
            require(partial.length() in 1..MAX_ARCHIVE_BYTES) { "Backup archive size is invalid." }
            replaceFile(partial, outputFile)
            return manifest
        } catch (failure: Exception) {
            partial.delete()
            throw failure
        }
    }

    fun extractAndValidate(archive: File, stagingParent: File): ExtractedBusinessBackup {
        require(archive.isFile && archive.length() in 1..MAX_ARCHIVE_BYTES) { "Select a valid AL NAJMA backup archive." }
        val staging = File(stagingParent, "restore-${UUID.randomUUID()}")
        check(staging.mkdirs()) { "Could not create restore staging folder." }
        try {
            ZipFile(archive).use { zip ->
                val enumerated = zip.entries().asSequenceCompat().toList()
                require(enumerated.isNotEmpty() && enumerated.size <= MAX_ENTRY_COUNT) { "Backup archive has an invalid file list." }
                require(enumerated.first().name == "manifest.json" && !enumerated.first().isDirectory) { "Backup metadata is missing." }
                require(enumerated.map { it.name }.distinct().size == enumerated.size) { "Backup contains duplicate file names." }
                val manifestBytes = zip.getInputStream(enumerated.first()).use { readBounded(it, MAX_MANIFEST_BYTES.toLong()) }
                val manifest = parseManifest(String(manifestBytes, Charsets.UTF_8))
                val listed = manifest.entries.associateBy { it.path }
                require(listed.size == manifest.entries.size) { "Backup metadata contains duplicate entries." }
                require(enumerated.size == manifest.entries.size + 1) { "Backup contains unlisted files." }
                var expanded = 0L
                val extracted = mutableMapOf<String, File>()
                for (entry in enumerated.drop(1)) {
                    require(!entry.isDirectory && safeEntryPath(entry.name)) { "Backup contains an unsafe file path." }
                    val record = listed[entry.name] ?: error("Backup contains an unlisted file.")
                    require(entry.size == record.size && entry.size >= 0L) { "Backup file size does not match its metadata." }
                    require(record.size in 0..MAX_EXPANDED_BYTES - expanded) { "Backup expands beyond the supported size." }
                    expanded += record.size
                    val target = File(staging, entry.name)
                    val canonicalRoot = staging.canonicalPath + File.separator
                    require(target.canonicalPath.startsWith(canonicalRoot)) { "Backup contains an unsafe file path." }
                    target.parentFile?.let { require(it.exists() || it.mkdirs()) }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var written = 0L
                    zip.getInputStream(entry).use { input -> FileOutputStream(target).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            written += count
                            require(written <= record.size && written <= MAX_EXPANDED_BYTES) { "Backup entry exceeds its declared size." }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    } }
                    val actualDigest = digest.digest().toHex()
                    require(written == record.size && actualDigest == record.sha256) { "Backup integrity check failed for ${entry.name}." }
                    extracted[entry.name] = target
                }
                val database = extracted[DATABASE_ENTRY] ?: error("Backup database is missing.")
                val preferences = extracted[PREFERENCES_ENTRY] ?: error("Backup settings are missing.")
                val invoiceFiles = manifest.entries.filter { it.kind == "invoice_pdf" }.associate { record ->
                    record.invoiceId!! to (extracted[record.path] ?: error("An invoice PDF is missing."))
                }
                return ExtractedBusinessBackup(manifest, database, preferences, invoiceFiles, staging)
            }
        } catch (failure: Exception) {
            staging.deleteRecursively()
            if (failure is IllegalArgumentException) throw failure
            throw IllegalArgumentException(failure.message ?: "Backup archive is invalid.", failure)
        }
    }

    private fun parseManifest(json: String): BackupManifest {
        val root = JSONObject(json)
        require(root.getString("format") == FORMAT_NAME) { "This is not an AL NAJMA backup." }
        require(root.getInt("formatVersion") == FORMAT_VERSION) { "Backup format version is not supported." }
        require(root.getString("applicationId") == "com.alnajma.app") { "Backup belongs to a different application." }
        val dbVersion = root.getInt("databaseVersion")
        require(dbVersion == DATABASE_VERSION) { "Backup database version $dbVersion is not compatible with this app." }
        val jsonEntries = root.getJSONArray("entries")
        require(jsonEntries.length() in 2 until MAX_ENTRY_COUNT) { "Backup metadata has an invalid entry count." }
        val entries = (0 until jsonEntries.length()).map { index ->
            val item = jsonEntries.getJSONObject(index)
            val path = item.getString("path")
            val kind = item.getString("kind")
            val size = item.getLong("size")
            val digest = item.getString("sha256").lowercase()
            require(safeEntryPath(path) && size >= 0L && digest.matches(Regex("^[0-9a-f]{64}$"))) { "Backup metadata contains an invalid entry." }
            val invoiceId = if (item.has("invoiceId")) item.getLong("invoiceId") else null
            when (kind) {
                "database" -> require(path == DATABASE_ENTRY && invoiceId == null) { "Backup database entry is invalid." }
                "preferences" -> require(path == PREFERENCES_ENTRY && invoiceId == null) { "Backup settings entry is invalid." }
                "invoice_pdf" -> require(path.matches(Regex("^invoices/[1-9][0-9]*\\.pdf$")) && invoiceId != null && invoiceId > 0L && path == "invoices/$invoiceId.pdf") { "Invoice attachment metadata is invalid." }
                else -> error("Backup contains an unknown data type.")
            }
            BackupEntry(path, size, digest, kind, invoiceId)
        }
        require(entries.count { it.kind == "database" } == 1 && entries.count { it.kind == "preferences" } == 1) { "Backup database/settings metadata is incomplete." }
        require(entries.filter { it.kind == "invoice_pdf" }.mapNotNull { it.invoiceId }.distinct().size == entries.count { it.kind == "invoice_pdf" }) { "Backup has duplicate invoice attachments." }
        entries.fold(0L) { total, entry ->
            require(entry.size in 0..MAX_EXPANDED_BYTES - total) { "Backup expands beyond the supported size." }
            total + entry.size
        }
        return BackupManifest(root.getLong("createdAt"), root.getString("appVersionName"), root.getLong("appVersionCode"), dbVersion, entries)
    }

    private fun manifestJson(manifest: BackupManifest) = JSONObject().apply {
        put("format", FORMAT_NAME)
        put("formatVersion", FORMAT_VERSION)
        put("createdAt", manifest.createdAt)
        put("applicationId", "com.alnajma.app")
        put("appVersionName", manifest.appVersionName)
        put("appVersionCode", manifest.appVersionCode)
        put("databaseVersion", manifest.databaseVersion)
        put("entries", JSONArray().apply {
            manifest.entries.forEach { entry -> put(JSONObject().apply {
                put("path", entry.path); put("size", entry.size); put("sha256", entry.sha256); put("kind", entry.kind)
                entry.invoiceId?.let { put("invoiceId", it) }
            }) }
        })
    }.toString(2)

    private fun safeEntryPath(path: String): Boolean =
        path == DATABASE_ENTRY || path == PREFERENCES_ENTRY || path.matches(Regex("^invoices/[1-9][0-9]*\\.pdf$"))

    private fun writeEntry(zip: ZipOutputStream, name: String, input: InputStream) {
        input.use { source ->
            zip.putNextEntry(ZipEntry(name))
            source.copyTo(zip, 16 * 1024)
            zip.closeEntry()
        }
    }

    private fun readBounded(input: InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= max) { "Backup metadata is too large." }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun sha256(file: File): String = FileInputStream(file).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().toHex()
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private fun replaceFile(source: File, target: File) {
        val old = if (target.exists()) File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.previous") else null
        if (old != null) check(target.renameTo(old)) { "Could not preserve the previous backup file." }
        if (!source.renameTo(target)) {
            if (old != null) old.renameTo(target)
            error("Could not finalize the backup archive.")
        }
        old?.delete()
    }

    private fun java.util.Enumeration<out ZipEntry>.asSequenceCompat(): Sequence<ZipEntry> = sequence {
        while (hasMoreElements()) yield(nextElement())
    }
}
