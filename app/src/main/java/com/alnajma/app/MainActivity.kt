package com.alnajma.app

import android.app.AlertDialog
import android.graphics.LinearGradient
import android.graphics.Shader
import android.app.DownloadManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Path
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.provider.DocumentsContract
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.content.Intent
import android.content.ContentValues
import android.widget.*
import android.text.Editable
import android.text.TextWatcher
import android.text.SpannableString
import android.text.Spanned
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.ceil
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

data class Product(
    val id: Long, val brand: String, val category: String, val name: String,
    val model: String, val resolution: String, val audio: String,
    val night: String, val network: String, val features: String,
    val wholesale: Double?, val retail: Double?, val sourceUrl: String
)

data class InvoiceLine(val product: Product, var qty: Int, var price: Double)
data class SavedInvoice(
    val id: Long, val invoiceNo: String, val customer: String, val date: String,
    val customerPhone: String, val address: String, val discountPercent: Double,
    val serviceCharge: Double, val currency: String, val total: Double, val pdfPath: String,
    val items: List<InvoiceLine>
)

// This is the SQLite schema version; it is independent of Gradle's app versionCode.
private const val ALNAJMA_DATABASE_VERSION = 7
private const val UPDATE_LOG_TAG = "ALNajmaUpdates"

class ProductDb(ctx: Context) : android.database.sqlite.SQLiteOpenHelper(ctx, "alnajma.db", null, ALNAJMA_DATABASE_VERSION) {
    private val appContext = ctx.applicationContext

    fun createConsistentBackupSnapshot(destination: File) {
        val database = writableDatabase
        val mode = database.rawQuery("PRAGMA journal_mode", null).use { c -> c.moveToFirst(); c.getString(0) }
        if (mode.equals("wal", true)) {
            val checkpoint = database.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { c ->
                c.moveToFirst(); Triple(c.getInt(0), c.getInt(1), c.getInt(2))
            }
            check(checkpoint.first == 0 && checkpoint.second == checkpoint.third) {
                "Could not checkpoint the database safely for backup."
            }
        }
        val source = appContext.getDatabasePath("alnajma.db")
        check(source.isFile) { "Application database is missing." }
        database.beginTransaction()
        try {
            val integrity = database.rawQuery("PRAGMA integrity_check", null).use { c -> c.moveToFirst(); c.getString(0) }
            check(integrity.equals("ok", true)) { "Application database integrity check failed." }
            FileInputStream(source).use { input -> FileOutputStream(destination).use { input.copyTo(it) } }
            check(destination.isFile && destination.length() > 0L) { "Database snapshot could not be created." }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
    }

    override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("""CREATE TABLE products(
            id INTEGER PRIMARY KEY AUTOINCREMENT, brand TEXT, category TEXT, name TEXT, model TEXT,
            resolution TEXT, audio TEXT, night TEXT, network TEXT, features TEXT,
            wholesale REAL DEFAULT 0, retail REAL DEFAULT 0, source_url TEXT DEFAULT '')""")
        createHistoryTables(db)
    }
    private fun createHistoryTables(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS invoices(
            id INTEGER PRIMARY KEY AUTOINCREMENT, customer TEXT, invoice_date TEXT,
            phone1 TEXT, phone2 TEXT, total REAL, currency TEXT, created_at INTEGER,
            invoice_no TEXT DEFAULT '', customer_phone TEXT DEFAULT '', address TEXT DEFAULT '',
            discount_percent REAL DEFAULT 0, service_charge REAL DEFAULT 0, pdf_path TEXT DEFAULT '')""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS invoice_items(
            id INTEGER PRIMARY KEY AUTOINCREMENT, invoice_id INTEGER, product_name TEXT,
            model TEXT, quantity INTEGER, unit_price REAL, line_total REAL,
            brand TEXT DEFAULT '', category TEXT DEFAULT '')""")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_invoice_customer ON invoices(customer)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_invoice_items_invoice ON invoice_items(invoice_id)")
        createInternalCostProfitTables(db)
    }
    private fun createInternalCostProfitTables(db: android.database.sqlite.SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS invoice_item_costs(
            invoice_item_id INTEGER PRIMARY KEY,
            purchase_cost_per_unit REAL,
            updated_at INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS invoice_expenses(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            invoice_id INTEGER NOT NULL,
            description TEXT NOT NULL,
            amount REAL NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_invoice_expenses_invoice ON invoice_expenses(invoice_id)")
    }
    override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createHistoryTables(db)
        if (oldVersion < 3) ensureColumn(db, "products", "source_url", "TEXT DEFAULT ''")
        if (oldVersion < 4) {
            ensureColumn(db, "invoices", "invoice_no", "TEXT DEFAULT ''")
            ensureColumn(db, "invoices", "customer_phone", "TEXT DEFAULT ''")
            ensureColumn(db, "invoices", "address", "TEXT DEFAULT ''")
            ensureColumn(db, "invoices", "discount_percent", "REAL DEFAULT 0")
            ensureColumn(db, "invoices", "service_charge", "REAL DEFAULT 0")
        }
        if (oldVersion < 5) {
            ensureColumn(db, "invoice_items", "brand", "TEXT DEFAULT ''")
            ensureColumn(db, "invoice_items", "category", "TEXT DEFAULT ''")
        }
        if (oldVersion < 6) ensureColumn(db, "invoices", "pdf_path", "TEXT DEFAULT ''")
        if (oldVersion < 7) createInternalCostProfitTables(db)
    }
    private fun ensureColumn(db: android.database.sqlite.SQLiteDatabase, table: String, column: String, definition: String) {
        val cursor = db.rawQuery("PRAGMA table_info($table)", null)
        val exists = cursor.use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(c.getColumnIndexOrThrow("name")) == column) found = true
            found
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
    }
    fun count(): Int {
        val c = readableDatabase.rawQuery("SELECT COUNT(*) FROM products", null)
        c.moveToFirst(); val n = c.getInt(0); c.close(); return n
    }
    // Catalogue refresh updates manufacturer specifications but deliberately preserves local prices.
    fun importDemo(ctx: Context): String {
        val arr = JSONArray(ctx.assets.open("catalogue_demo.json").bufferedReader().use { it.readText() })
        val db = writableDatabase
        var added = 0
        var updated = 0
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val brand = o.optString("brand")
                val model = o.optString("model")
                val exists = db.rawQuery("SELECT id FROM products WHERE brand=? AND model=?", arrayOf(brand, model))
                val found = exists.moveToFirst()
                val id = if (found) exists.getLong(0) else -1L
                exists.close()
                val v = ContentValues().apply {
                    put("brand", brand); put("category", o.optString("category"))
                    put("name", o.optString("name")); put("model", model)
                    put("resolution", o.optString("resolution")); put("audio", o.optString("audio"))
                    put("night", o.optString("night")); put("network", o.optString("network"))
                    put("features", o.optString("features"))
                    put("source_url", o.optString("source"))
                }
                if (!found) {
                    v.putNull("wholesale"); v.putNull("retail")
                    db.insert("products", null, v); added++
                } else {
                    db.update("products", v, "id=?", arrayOf(id.toString()))
                    updated++
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return "$added new products imported; $updated existing products refreshed. Your prices were preserved."
    }
    fun exportCatalogueJson(): String {
        val products = JSONArray()
        all().forEach { p ->
            products.put(JSONObject().apply {
                put("brand", p.brand); put("category", p.category); put("name", p.name); put("model", p.model)
                put("resolution", p.resolution); put("audio", p.audio); put("night", p.night)
                put("network", p.network); put("features", p.features)
                put("wholesale", p.wholesale ?: JSONObject.NULL); put("retail", p.retail ?: JSONObject.NULL)
                put("source", p.sourceUrl)
            })
        }
        return products.toString(2)
    }
    fun importCatalogueJson(json: String): Pair<Int, Int> {
        val products = JSONArray(json)
        val database = writableDatabase
        var added = 0
        var updated = 0
        database.beginTransaction()
        try {
            for (i in 0 until products.length()) {
                val item = products.getJSONObject(i)
                val brand = item.optString("brand").trim()
                val category = item.optString("category").trim()
                val name = item.optString("name").trim()
                val model = item.optString("model").trim()
                require(brand.isNotEmpty() && category.isNotEmpty() && name.isNotEmpty()) {
                    "Catalogue row ${i + 1} needs brand, category, and name."
                }
                val cursor = if (model.isBlank()) database.rawQuery(
                    "SELECT id FROM products WHERE brand=? AND category=? AND name=? AND model='' LIMIT 1",
                    arrayOf(brand, category, name)
                ) else database.rawQuery(
                    "SELECT id FROM products WHERE brand=? AND model=? LIMIT 1", arrayOf(brand, model)
                )
                val found = cursor.moveToFirst()
                val id = if (found) cursor.getLong(0) else -1L
                cursor.close()
                val values = ContentValues().apply {
                    put("brand", brand); put("category", category); put("name", name); put("model", model)
                    put("resolution", item.optString("resolution", "N/A")); put("audio", item.optString("audio", "N/A"))
                    put("night", item.optString("night", "N/A")); put("network", item.optString("network", "N/A"))
                    put("features", item.optString("features", "")); put("source_url", item.optString("source", ""))
                    optionalCataloguePrice(item, "wholesale").let { if (it == null) putNull("wholesale") else put("wholesale", it) }
                    optionalCataloguePrice(item, "retail").let { if (it == null) putNull("retail") else put("retail", it) }
                }
                if (found) {
                    database.update("products", values, "id=?", arrayOf(id.toString())); updated++
                } else {
                    database.insertOrThrow("products", null, values); added++
                }
            }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
        return added to updated
    }
    fun all(): List<Product> {
        val out = mutableListOf<Product>()
        val c = readableDatabase.rawQuery("SELECT * FROM products ORDER BY brand, category, model", null)
        while (c.moveToNext()) out.add(readProduct(c))
        c.close(); return out
    }
    private fun optionalCataloguePrice(item: JSONObject, key: String): Double? {
        val value = item.opt(key) ?: return null
        if (value === JSONObject.NULL || value.toString().isBlank()) return null
        return value.toString().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    }
    fun find(id: Long): Product? = all().firstOrNull { it.id == id }
    fun add(brand: String, category: String, name: String, model: String, specs: String) {
        val v = ContentValues().apply {
            put("brand", brand); put("category", category); put("name", name); put("model", model)
            put("resolution", specs); put("audio", "Not specified"); put("night", "Not specified")
            put("network", "Not specified"); put("features", "User added"); putNull("wholesale"); putNull("retail")
            put("source_url", "")
        }
        writableDatabase.insert("products", null, v)
    }
    fun addCustom(
        category: String, name: String, modelNumber: String, description: String,
        price: Double?, purchasePrice: Double? = null
    ): Product {
        val cleanCategory = category.trim().ifBlank { "Custom Devices" }
        val cleanName = name.trim()
        val model = modelNumber.trim()
        // Description is intentionally optional. Store an empty string when omitted.
        val cleanDescription = description.trim()
        require(cleanName.isNotEmpty()) { "Item name is required" }
        require(price == null || (price.isFinite() && price >= 0.0)) { "Selling price must be a valid non-negative amount" }
        require(purchasePrice == null || (purchasePrice.isFinite() && purchasePrice >= 0.0)) { "Purchase price must be a valid non-negative amount" }
        val v = ContentValues().apply {
            put("brand", "Custom"); put("category", cleanCategory); put("name", cleanName); put("model", model)
            put("resolution", "N/A"); put("audio", "N/A"); put("night", "N/A")
            put("network", "N/A"); put("features", cleanDescription)
            if (purchasePrice == null) putNull("wholesale") else put("wholesale", purchasePrice)
            if (price == null) putNull("retail") else put("retail", price)
            put("source_url", "")
        }
        val id = writableDatabase.insertOrThrow("products", null, v)
        return Product(id, "Custom", cleanCategory, cleanName, model, "N/A", "N/A", "N/A", "N/A", cleanDescription, purchasePrice, price, "")
    }
    fun updateCustom(
        id: Long, category: String, name: String, modelNumber: String, description: String,
        price: Double?, purchasePrice: Double? = null
    ) {
        val v = ContentValues().apply {
            put("category", category); put("name", name); put("model", modelNumber.trim()); put("features", description)
            if (price == null) putNull("retail") else put("retail", price)
            if (purchasePrice == null) putNull("wholesale") else put("wholesale", purchasePrice)
        }
        writableDatabase.update("products", v, "id=? AND brand='Custom'", arrayOf(id.toString()))
    }
    fun deleteCustom(id: Long): Int = writableDatabase.delete(
        "products", "id=? AND brand='Custom'", arrayOf(id.toString()))
    fun updatePrice(id: Long, wholesale: Double?, retail: Double?) {
        val v = ContentValues().apply {
            if (wholesale == null) putNull("wholesale") else put("wholesale", wholesale)
            if (retail == null) putNull("retail") else put("retail", retail)
        }
        writableDatabase.update("products", v, "id=?", arrayOf(id.toString()))
    }
    fun invoiceCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM invoices", null).use { c ->
        c.moveToFirst(); c.getInt(0)
    }
    fun totalSales(): Double = readableDatabase.rawQuery("SELECT COALESCE(SUM(total),0) FROM invoices", null).use { c ->
        c.moveToFirst(); c.getDouble(0)
    }
    private fun invoiceTotal(
        items: List<InvoiceLine>,
        serviceCharge: Double,
        discountPercent: Double
    ): Double {
        val subtotal = items.sumOf { it.qty * it.price }
        val service = serviceCharge.coerceAtLeast(0.0)
        val grossAmount = subtotal + service
        val discount = grossAmount *
                discountPercent.coerceIn(0.0, 100.0) / 100.0

        return grossAmount - discount
    }
    private fun invoiceValues(invoiceNo: String, customer: String, date: String, customerPhone: String,
                             address: String, phone1: String, phone2: String, currency: String,
                             items: List<InvoiceLine>, serviceCharge: Double, discountPercent: Double,
                             pdfPath: String) = ContentValues().apply {
        put("invoice_no", invoiceNo); put("customer", customer); put("invoice_date", date)
        put("customer_phone", customerPhone); put("address", address)
        put("phone1", phone1); put("phone2", phone2)
        put("total", invoiceTotal(items, serviceCharge, discountPercent)); put("currency", currency)
        put("service_charge", serviceCharge.coerceAtLeast(0.0))
        put("discount_percent", discountPercent.coerceIn(0.0, 100.0))
        put("pdf_path", pdfPath)
        put("created_at", System.currentTimeMillis())
    }
    private fun insertInvoiceItems(db: android.database.sqlite.SQLiteDatabase, invoiceId: Long, items: List<InvoiceLine>) {
        items.forEach { line ->
            val item = ContentValues().apply {
                put("invoice_id", invoiceId); put("product_name", line.product.name)
                put("model", line.product.model); put("brand", line.product.brand)
                put("category", line.product.category); put("quantity", line.qty)
                put("unit_price", line.price); put("line_total", line.qty * line.price)
            }
            db.insertOrThrow("invoice_items", null, item)
        }
    }
    fun saveInvoice(invoiceNo: String, customer: String, date: String, customerPhone: String,
                    address: String, phone1: String, phone2: String, currency: String,
                    items: List<InvoiceLine>, serviceCharge: Double, discountPercent: Double, pdfPath: String): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val invoiceId = db.insertOrThrow("invoices", null, invoiceValues(
                invoiceNo, customer, date, customerPhone, address, phone1, phone2, currency, items, serviceCharge, discountPercent, pdfPath
            ))
            insertInvoiceItems(db, invoiceId, items)
            db.setTransactionSuccessful()
            return invoiceId
        } finally { db.endTransaction() }
    }
    fun updateInvoice(id: Long, invoiceNo: String, customer: String, date: String, customerPhone: String,
                      address: String, phone1: String, phone2: String, currency: String,
                      items: List<InvoiceLine>, serviceCharge: Double, discountPercent: Double, pdfPath: String) {
        val db = writableDatabase
        val oldPath = db.rawQuery("SELECT pdf_path FROM invoices WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0).orEmpty() else ""
        }
        db.beginTransaction()
        try {
            // Preserve internal purchase costs for unchanged products when a saved
            // invoice is edited. Costs for replaced/new products remain unentered.
            val preservedCosts = mutableMapOf<String, MutableList<Double>>()
            db.rawQuery("""SELECT ii.brand, ii.model, ii.product_name, ic.purchase_cost_per_unit
                FROM invoice_items ii JOIN invoice_item_costs ic ON ic.invoice_item_id=ii.id
                WHERE ii.invoice_id=? ORDER BY ii.id""", arrayOf(id.toString())).use { c ->
                while (c.moveToNext()) {
                    if (!c.isNull(3)) {
                        val key = "${c.getString(0).orEmpty()}|${c.getString(1).orEmpty()}|${c.getString(2).orEmpty()}"
                        preservedCosts.getOrPut(key) { mutableListOf() }.add(c.getDouble(3))
                    }
                }
            }
            db.update("invoices", invoiceValues(invoiceNo, customer, date, customerPhone, address,
                phone1, phone2, currency, items, serviceCharge, discountPercent, pdfPath), "id=?", arrayOf(id.toString()))
            db.delete("invoice_item_costs", "invoice_item_id IN (SELECT id FROM invoice_items WHERE invoice_id=?)", arrayOf(id.toString()))
            db.delete("invoice_items", "invoice_id=?", arrayOf(id.toString()))
            insertInvoiceItems(db, id, items)
            val consumed = mutableMapOf<String, Int>()
            db.rawQuery("SELECT id, brand, model, product_name FROM invoice_items WHERE invoice_id=? ORDER BY id", arrayOf(id.toString())).use { c ->
                while (c.moveToNext()) {
                    val itemId = c.getLong(0)
                    val key = "${c.getString(1).orEmpty()}|${c.getString(2).orEmpty()}|${c.getString(3).orEmpty()}"
                    val values = preservedCosts[key]
                    val index = consumed[key] ?: 0
                    val cost = values?.getOrNull(index)
                    if (cost != null) {
                        db.insertOrThrow("invoice_item_costs", null, ContentValues().apply {
                            put("invoice_item_id", itemId)
                            put("purchase_cost_per_unit", cost)
                            put("updated_at", System.currentTimeMillis())
                        })
                        consumed[key] = index + 1
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (oldPath.isNotBlank() && oldPath != pdfPath) File(oldPath).delete()
    }
    fun deleteInvoice(id: Long) {
        val db = writableDatabase
        val pdfPath = db.rawQuery("SELECT pdf_path FROM invoices WHERE id=?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0).orEmpty() else ""
        }
        db.beginTransaction()
        try {
            db.delete("invoice_item_costs", "invoice_item_id IN (SELECT id FROM invoice_items WHERE invoice_id=?)", arrayOf(id.toString()))
            db.delete("invoice_expenses", "invoice_id=?", arrayOf(id.toString()))
            db.delete("invoice_items", "invoice_id=?", arrayOf(id.toString()))
            db.delete("invoices", "id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (pdfPath.isNotBlank()) File(pdfPath).delete()
    }
    fun invoices(customerName: String = ""): List<SavedInvoice> {
        val database = readableDatabase
        val out = mutableListOf<SavedInvoice>()
        val cursor = if (customerName.isBlank()) {
            database.rawQuery("SELECT * FROM invoices ORDER BY created_at DESC, id DESC", null)
        } else {
            database.rawQuery("SELECT * FROM invoices WHERE customer LIKE ? ORDER BY created_at DESC, id DESC",
                arrayOf("%$customerName%"))
        }
        val products = all().associateBy { "${it.brand}|${it.model}" }
        cursor.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(c.getColumnIndexOrThrow("id"))
                val lines = mutableListOf<InvoiceLine>()
                database.rawQuery("SELECT * FROM invoice_items WHERE invoice_id=? ORDER BY id", arrayOf(id.toString())).use { rows ->
                    while (rows.moveToNext()) {
                        val brand = rows.getString(rows.getColumnIndexOrThrow("brand")) ?: ""
                        val category = rows.getString(rows.getColumnIndexOrThrow("category")) ?: ""
                        val name = rows.getString(rows.getColumnIndexOrThrow("product_name")) ?: "Item"
                        val model = rows.getString(rows.getColumnIndexOrThrow("model")) ?: ""
                        val product = products["$brand|$model"] ?: Product(
                            0, brand, category, name, model, "N/A", "N/A", "N/A", "N/A", "", 0.0, 0.0, ""
                        )
                        lines.add(InvoiceLine(product,
                            rows.getInt(rows.getColumnIndexOrThrow("quantity")),
                            rows.getDouble(rows.getColumnIndexOrThrow("unit_price"))))
                    }
                }
                val invoiceNo = c.getString(c.getColumnIndexOrThrow("invoice_no")).orEmpty().ifBlank { "AN-$id" }
                out.add(SavedInvoice(
                    id, invoiceNo,
                    c.getString(c.getColumnIndexOrThrow("customer")).orEmpty(),
                    c.getString(c.getColumnIndexOrThrow("invoice_date")).orEmpty(),
                    c.getString(c.getColumnIndexOrThrow("customer_phone")).orEmpty(),
                    c.getString(c.getColumnIndexOrThrow("address")).orEmpty(),
                    c.getDouble(c.getColumnIndexOrThrow("discount_percent")),
                    c.getDouble(c.getColumnIndexOrThrow("service_charge")),
                    c.getString(c.getColumnIndexOrThrow("currency")).orEmpty(),
                    c.getDouble(c.getColumnIndexOrThrow("total")),
                    c.getString(c.getColumnIndexOrThrow("pdf_path")).orEmpty(), lines
                ))
            }
        }
        return out
    }
    private fun readProduct(c: android.database.Cursor) = Product(
        c.getLong(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("brand")) ?: "",
        c.getString(c.getColumnIndexOrThrow("category")) ?: "",
        c.getString(c.getColumnIndexOrThrow("name")) ?: "",
        c.getString(c.getColumnIndexOrThrow("model")) ?: "",
        c.getString(c.getColumnIndexOrThrow("resolution")) ?: "",
        c.getString(c.getColumnIndexOrThrow("audio")) ?: "",
        c.getString(c.getColumnIndexOrThrow("night")) ?: "",
        c.getString(c.getColumnIndexOrThrow("network")) ?: "",
        c.getString(c.getColumnIndexOrThrow("features")) ?: "",
        c.getColumnIndex("wholesale").let { if (c.isNull(it)) null else c.getDouble(it) },
        c.getColumnIndex("retail").let { if (c.isNull(it)) null else c.getDouble(it) },
        c.getString(c.getColumnIndexOrThrow("source_url")) ?: ""
    )
}


private class SkylineHeroView(context: Context) : View(context) {
    private val buildings = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(4, 35, 69) }
    private val windows = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 76, 128); alpha = 155 }
    private val light = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 190, 245); style = Paint.Style.STROKE; strokeWidth = 3f
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val blocks = listOf(0.38f to 0.37f, 0.47f to 0.62f, 0.55f to 0.44f,
            0.64f to 0.78f, 0.73f to 0.50f, 0.81f to 0.69f, 0.90f to 0.38f, 0.96f to 0.56f)
        blocks.forEach { (x, heightPart) ->
            val left = x * w
            val top = h * (1f - heightPart)
            val right = (left + w * 0.055f).coerceAtMost(w)
            canvas.drawRect(left, top, right, h, buildings)
            var wy = top + h * 0.045f
            while (wy < h - h * 0.045f) {
                canvas.drawRect(left + w * 0.014f, wy, left + w * 0.026f, wy + h * 0.022f, windows)
                canvas.drawRect(left + w * 0.034f, wy, left + w * 0.046f, wy + h * 0.022f, windows)
                wy += h * 0.075f
            }
        }
        val wave = Path().apply { moveTo(0f, h * 0.89f); quadTo(w * 0.50f, h * 0.98f, w, h * 0.66f) }
        canvas.drawPath(wave, light)
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var db: ProductDb
    private lateinit var content: LinearLayout
    private lateinit var titleView: TextView
    private val lines = mutableListOf<InvoiceLine>()
    private var currency = "KWD"
    private var customer = ""
    private var invoiceDate = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())
    private var phone1 = "+96566995128"
    private var phone2 = "+96566679720"
    private var customerPhone = ""
    private var customerAddress = ""
    private var currentInvoiceNo = ""
    private var editingInvoiceId: Long? = null
    private var discountPercent = 0.0
    private var serviceCharge = 0.0
    private var startupStartedAt = 0L
    private var darkUiActive = false
    private var activeScreen = "Home"
    private var lastHomeBackPress = 0L
    private val importCatalogueRequest = 7401
    private val exportCatalogueRequest = 7402
    private val installPermissionRequest = 7403
    private val installApkRequest = 7404
    private val backupExportRequest = 7405
    private val backupImportRequest = 7406
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val backupExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var updateStatusView: TextView? = null
    private var latestVersionView: TextView? = null
    private var lastCheckedView: TextView? = null
    private var releaseNotesView: TextView? = null
    private var updateProgressView: ProgressBar? = null
    private var updateActionButton: Button? = null
    private var availableRelease: GitHubRelease? = null
    private var verifiedUpdateFile: File? = null
    private var installedVersionCode = 0L
    private var updateBusy = false
    private var backupStatusView: TextView? = null
    private var lastBackupView: TextView? = null
    private var backupSizeView: TextView? = null
    private var backupBusy = false
    private var activeDownloadId = -1L
    private var activeDownloadManager: DownloadManager? = null
    private val downloadProgressPoll = object : Runnable {
        override fun run() {
            val manager = activeDownloadManager ?: return
            val id = activeDownloadId
            if (id < 0) return
            val query = DownloadManager.Query().setFilterById(id)
            manager.query(query)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> finishGitHubDownload(id)
                        DownloadManager.STATUS_FAILED -> failGitHubDownload(id)
                        DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PENDING,
                        DownloadManager.STATUS_PAUSED -> {
                            if (total > 0L) {
                                val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                updateProgressView?.isIndeterminate = false
                                updateProgressView?.progress = percent
                                updateActionButton?.text = "Downloading $percent%"
                            }
                            mainHandler.postDelayed(this, 350L)
                        }
                    }
                } else failGitHubDownload(id)
            } ?: failGitHubDownload(id)
        }
    }

    private val navy = Color.rgb(5, 20, 42)
    private val cyan = Color.rgb(0, 190, 245)
    private val ink = Color.rgb(22, 38, 60)
    private val muted = Color.rgb(91, 108, 130)
    private val paper = Color.rgb(243, 248, 253)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBackPress()
        })
        startupStartedAt = SystemClock.elapsedRealtime()
        showStartup()
        initializeApp()
    }

    private fun handleBackPress() {
        val insets = ViewCompat.getRootWindowInsets(window.decorView)
        if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
            WindowInsetsControllerCompat(window, window.decorView).hide(WindowInsetsCompat.Type.ime())
            return
        }
        if (activeScreen != "Home") {
            lastHomeBackPress = 0L
            showHome()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastHomeBackPress <= 2_000L) {
            finish()
        } else {
            lastHomeBackPress = now
            toast("Press back again to exit")
        }
    }

    private fun showStartup() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val root = FrameLayout(this).apply { setBackgroundColor(navy) }
        val artwork = ImageView(this).apply {
            setImageResource(R.drawable.alnajma_splash)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(artwork, FrameLayout.LayoutParams(-1, -1))
        val track = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.rgb(0, 30, 62))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.rgb(20, 81, 123))
            }
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(cyan)
            setPadding(0, 0, 0, 0)
        }
        root.addView(track)
        root.addView(progress)
        root.post {
            val image = artwork.drawable ?: return@post
            val imageW = image.intrinsicWidth.toFloat()
            val imageH = image.intrinsicHeight.toFloat()
            if (imageW <= 0f || imageH <= 0f || root.width == 0 || root.height == 0) return@post
            val scale = minOf(root.width / imageW, root.height / imageH)
            val shownW = imageW * scale
            val shownH = imageH * scale
            val left = (root.width - shownW) / 2f + shownW * 0.30f
            val top = (root.height - shownH) / 2f + shownH * 0.723f
            val barWidth = (shownW * 0.40f).toInt()
            val barHeight = dp(8)
            listOf(track, progress).forEach { view ->
                view.layoutParams = FrameLayout.LayoutParams(barWidth, barHeight).apply {
                    leftMargin = left.toInt()
                    topMargin = top.toInt()
                    gravity = Gravity.TOP or Gravity.LEFT
                }
            }
        }
        setContentView(root)
    }

    private fun initializeApp() {
        Thread {
            try {
                BusinessBackupService.recoverInterruptedRestore(applicationContext)
                val initializedDb = ProductDb(applicationContext)
                val cataloguePrefs = getSharedPreferences("catalogue_seed", MODE_PRIVATE)
                val restored = getSharedPreferences("backup_restore", MODE_PRIVATE).getBoolean("database_restored", false)
                if (!restored && (initializedDb.count() == 0 || cataloguePrefs.getInt("version", 0) < 6)) {
                    initializedDb.importDemo(applicationContext)
                    cataloguePrefs.edit().putInt("version", 6).apply()
                }
                val minimumSplashMs = 850L
                val remaining = (minimumSplashMs - (SystemClock.elapsedRealtime() - startupStartedAt)).coerceAtLeast(0L)
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!isFinishing) {
                        db = initializedDb
                        showHome()
                    }
                }, remaining)
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing) AlertDialog.Builder(this)
                        .setTitle("Unable to start AL Najma")
                        .setMessage("App data could not be initialized.\n${e.localizedMessage ?: "Please try again."}")
                        .setPositiveButton("Retry") { _, _ -> initializeApp() }
                        .setNegativeButton("Close") { _, _ -> finish() }
                        .setCancelable(false)
                        .show()
                }
            }
        }.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun base(title: String, dark: Boolean = false) {
        activeScreen = title
        darkUiActive = dark
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        WindowCompat.setDecorFitsSystemWindows(window, true)
        val pageColor = if (dark) navy else paper
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(pageColor) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(20, 18, 20, 16)
            setBackgroundColor(if (dark) Color.rgb(3, 14, 31) else navy)
        }
        titleView = TextView(this).apply { text = title; textSize = 23f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        header.addView(titleView)
        val subtitle = TextView(this).apply { text = "AL NAJMA  •  NETWORKING & SECURITY SYSTEMS"; textSize = 10f; setTextColor(0xFF57D8FF.toInt()); setPadding(0, 5, 0, 0) }
        header.addView(subtitle)
        root.addView(header)
        val scroll = ScrollView(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16, 16, 16, 22); setBackgroundColor(pageColor) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val navigation = bottomNavigation()
        root.addView(navigation, LinearLayout.LayoutParams(-1, dp(54)))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            header.setPadding(dp(20) + safe.left, dp(18) + safe.top, dp(20) + safe.right, dp(16))
            navigation.setPadding(0, 0, 0, safe.bottom)
            (navigation.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.height = dp(54) + safe.bottom
                navigation.layoutParams = it
            }
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun bottomNavigation(): LinearLayout = LinearLayout(this).apply {
        setBackgroundColor(Color.rgb(3, 14, 31)); orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        val destinations = listOf(
            Triple("Home", "home", { showHome() }),
            Triple("Calculator", "calculator", { showCalculator() }),
            Triple("Billing", "receipt", { showBilling() }),
            Triple("Inventory", "boxes", { showInventory() }),
            Triple("Catalogues", "grid", { showCatalogues() })
        )
        val selected = when {
            activeScreen.equals("Home", ignoreCase = true) -> "Home"
            activeScreen.contains("Calculator", ignoreCase = true) -> "Calculator"
            activeScreen.contains("Billing", ignoreCase = true) || activeScreen.contains("Invoice", ignoreCase = true) -> "Billing"
            activeScreen.contains("Inventory", ignoreCase = true) -> "Inventory"
            activeScreen.contains("Catalogue", ignoreCase = true) || activeScreen.contains("Catalog", ignoreCase = true) -> "Catalogues"
            else -> "Home"
        }
        destinations.forEach { (label, symbol, action) ->
            val chosen = label == selected
            val color = if (chosen) cyan else Color.rgb(137, 161, 190)
            val item = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                isSelected = chosen
                contentDescription = label
                setPadding(dp(2), dp(3), dp(2), dp(2))
                addView(BottomNavIconView(symbol, color), LinearLayout.LayoutParams(dp(23), dp(23)))
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 9f
                    setTextColor(color)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    includeFontPadding = false
                    setPadding(0, dp(2), 0, 0)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                })
                setOnClickListener { action() }
            }
            addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    private inner class BottomNavIconView(private val symbol: String, private val tint: Int) : View(this@MainActivity) {
        private val homeRoof = Path().apply { moveTo(3f, 10.5f); lineTo(12f, 3f); lineTo(21f, 10.5f) }
        private val receiptShape = Path().apply {
            moveTo(6f, 2.5f); lineTo(18f, 2.5f); lineTo(18f, 21.5f)
            lineTo(15f, 19.5f); lineTo(12f, 21.5f); lineTo(9f, 19.5f)
            lineTo(6f, 21.5f); close()
        }
        private val packageTop = Path().apply { moveTo(12f, 3f); lineTo(21f, 7.5f); lineTo(12f, 12f); lineTo(3f, 7.5f); close() }
        private val packageLeft = Path().apply { moveTo(3f, 7.5f); lineTo(3f, 17f); lineTo(12f, 21f); lineTo(12f, 12f) }
        private val packageRight = Path().apply { moveTo(21f, 7.5f); lineTo(21f, 17f); lineTo(12f, 21f) }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeWidth = 1.9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val unit = minOf(width, height).toFloat() / 24f
            val save = canvas.save()
            canvas.translate((width - 24f * unit) / 2f, (height - 24f * unit) / 2f)
            canvas.scale(unit, unit)
            when (symbol) {
                "home" -> {
                    canvas.drawPath(homeRoof, stroke)
                    canvas.drawRoundRect(5f, 9.5f, 19f, 21f, 1.5f, 1.5f, stroke)
                    canvas.drawRoundRect(10f, 14f, 14f, 21f, 1f, 1f, stroke)
                }
                "calculator" -> {
                    canvas.drawRoundRect(5f, 2.5f, 19f, 21.5f, 2f, 2f, stroke)
                    canvas.drawRoundRect(8f, 5.5f, 16f, 9f, 0.7f, 0.7f, stroke)
                    for (row in 0..2) for (col in 0..2) {
                        val x = 8f + col * 4f
                        val y = 12f + row * 3f
                        canvas.drawRoundRect(x, y, x + 1.6f, y + 1.6f, 0.4f, 0.4f, stroke)
                    }
                }
                "receipt" -> {
                    canvas.drawPath(receiptShape, stroke)
                    canvas.drawLine(9f, 8f, 15f, 8f, stroke)
                    canvas.drawLine(9f, 12f, 15f, 12f, stroke)
                    canvas.drawLine(9f, 16f, 13f, 16f, stroke)
                }
                "boxes" -> {
                    canvas.drawPath(packageTop, stroke)
                    canvas.drawPath(packageLeft, stroke)
                    canvas.drawPath(packageRight, stroke)
                    canvas.drawLine(12f, 3f, 12f, 12f, stroke)
                }
                "grid" -> {
                    for (row in 0..1) for (col in 0..1) {
                        val x = 3.5f + col * 9f
                        val y = 3.5f + row * 9f
                        canvas.drawRoundRect(x, y, x + 7f, y + 7f, 1.3f, 1.3f, stroke)
                    }
                }
            }
            canvas.restoreToCount(save)
        }
    }

    private fun text(s: String, size: Float = 14f, color: Int = ink, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s; textSize = size
            setTextColor(if (darkUiActive) when (color) {
                navy, ink -> Color.WHITE
                muted -> Color.rgb(157, 180, 207)
                else -> color
            } else color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 3, 0, 3)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(14, 13, 14, 13)
        background = GradientDrawable().apply {
            setColor(if (darkUiActive) Color.rgb(8, 26, 51) else Color.WHITE)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), if (darkUiActive) Color.rgb(21, 77, 125) else Color.rgb(222, 233, 245))
        }
        elevation = if (darkUiActive) 0f else 2f
    }
    private fun addCard(v: View, bottom: Int = 12) {
        val lp = LinearLayout.LayoutParams(-1, -2); lp.bottomMargin = bottom; content.addView(v, lp)
    }
    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label; isAllCaps = false; setTextColor(Color.WHITE)
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(0, 111, 231), cyan)).apply { cornerRadius = dp(10).toFloat() }
            setOnClickListener { onClick() }
        }
    private fun field(hint: String, value: String = "", inputType: Int = android.text.InputType.TYPE_CLASS_TEXT): EditText =
        EditText(this).apply {
            this.hint = hint; setText(value); textSize = 14f; setSingleLine(true); this.inputType = inputType
            setTextColor(if (darkUiActive) Color.WHITE else ink)
            setHintTextColor(if (darkUiActive) Color.rgb(151, 177, 205) else muted)
            background = GradientDrawable().apply {
                setColor(if (darkUiActive) Color.rgb(11, 36, 67) else Color.WHITE)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1), if (darkUiActive) Color.rgb(27, 91, 147) else Color.rgb(194, 216, 237))
            }
            setPadding(dp(12), dp(9), dp(12), dp(9))
        }

    private fun showHome() {
        activeScreen = "Home"
        lastHomeBackPress = 0L
        darkUiActive = true
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        // Draw edge-to-edge and apply system/cutout insets once to the home chrome.
        // On newer target SDKs decor fitting is enforced by the platform, so the
        // toolbar must reserve the real status-bar height itself.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(navy) }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(12), dp(8)); setBackgroundColor(Color.rgb(3, 14, 31))
        }
        val brandBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        val brand = TextView(this).apply {
            text = SpannableString("AL NAJMA").apply { setSpan(ForegroundColorSpan(cyan), 3, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
            textSize = 21f; letterSpacing = 0.06f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        }
        brandBlock.addView(brand)
        brandBlock.addView(TextView(this).apply {
            text = "NETWORKING & SECURITY SYSTEMS"; textSize = 9f; letterSpacing = 0.08f; setTextColor(0xFF8CE8FF.toInt())
        })
        header.addView(brandBlock, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(TextView(this).apply {
            text = "⚙"; textSize = 27f; gravity = Gravity.CENTER; contentDescription = "Settings"
            setTextColor(cyan); setPadding(dp(10), 0, dp(6), 0)
            setOnClickListener { showSettings() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(64)))

        val scroll = ScrollView(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(18)); setBackgroundColor(navy) }
        val hero = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(4, 42, 82), Color.rgb(5, 22, 46))).apply { cornerRadius = dp(18).toFloat() }
            clipToOutline = true
        }
        hero.addView(SkylineHeroView(this), FrameLayout.LayoutParams(-1, -1))
        val greeting = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(20), dp(18), 0) }
        greeting.addView(TextView(this).apply { text = "Hello,"; textSize = 22f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        greeting.addView(TextView(this).apply { text = "Welcome to AL NAJMA"; textSize = 15f; setTextColor(Color.rgb(210, 231, 252)) })
        hero.addView(greeting)
        content.addView(hero, LinearLayout.LayoutParams(-1, dp(162)).apply { bottomMargin = dp(14) })

        val rowOne = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowOne.addView(homeShortcut("▤", "New Invoice") { startNewInvoice() }, LinearLayout.LayoutParams(0, dp(108), 1f).apply { rightMargin = dp(6) })
        rowOne.addView(homeShortcut("▣", "Catalogue") { showCatalogues() }, LinearLayout.LayoutParams(0, dp(108), 1f).apply { leftMargin = dp(6) })
        content.addView(rowOne, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        val rowTwo = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowTwo.addView(homeShortcut("▦", "CCTV Storage\nCalculator") { showCalculator() }, LinearLayout.LayoutParams(0, dp(108), 1f).apply { rightMargin = dp(6) })
        rowTwo.addView(homeShortcut("▤", "Product Inventory") { showInventory() }, LinearLayout.LayoutParams(0, dp(108), 1f).apply { leftMargin = dp(6) })
        content.addView(rowTwo, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(13) })

        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stats.addView(statTile("Recent Invoices", db.invoiceCount().toString()), LinearLayout.LayoutParams(0, dp(72), 1f).apply { rightMargin = dp(6) })
        stats.addView(statTile("Total Sales", "KWD ${money(db.totalSales())}"), LinearLayout.LayoutParams(0, dp(72), 1f).apply { leftMargin = dp(6) })
        content.addView(stats, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        val quick = card()
        quick.addView(TextView(this).apply { text = "Quick Access"; textSize = 16f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        quick.addView(TextView(this).apply { text = "Cameras, routers, switches and installation accessories"; textSize = 12f; setTextColor(Color.rgb(157, 180, 207)); setPadding(0, dp(5), 0, dp(8)) })
        quick.addView(button("View Inventory  →") { showInventory() })
        quick.addView(button("Recent Invoices  →") { showInvoiceHistory() })
        content.addView(quick, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val homeNavigation = bottomNavigation()
        root.addView(homeNavigation, LinearLayout.LayoutParams(-1, dp(54)))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            header.setPadding(dp(20) + safe.left, dp(8) + safe.top, dp(12) + safe.right, dp(8))
            header.layoutParams = header.layoutParams.apply { height = dp(64) + safe.top }
            homeNavigation.setPadding(
                homeNavigation.paddingLeft, homeNavigation.paddingTop,
                homeNavigation.paddingRight, safe.bottom
            )
            homeNavigation.layoutParams = homeNavigation.layoutParams.apply { height = dp(54) + safe.bottom }
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun homeShortcut(icon: String, label: String, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(9), dp(10), dp(9), dp(9))
        background = GradientDrawable().apply {
            setColor(Color.rgb(8, 31, 59)); cornerRadius = dp(14).toFloat(); setStroke(dp(1), Color.rgb(20, 88, 146))
        }
        addView(TextView(this@MainActivity).apply { text = icon; textSize = 30f; setTextColor(cyan); gravity = Gravity.CENTER })
        addView(TextView(this@MainActivity).apply { text = label; textSize = 12f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD })
        setOnClickListener { onClick() }
    }

    private fun statTile(label: String, value: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            setColor(Color.rgb(8, 31, 59)); cornerRadius = dp(12).toFloat(); setStroke(dp(1), Color.rgb(20, 88, 146))
        }
        addView(TextView(this@MainActivity).apply { text = label; textSize = 10f; setTextColor(Color.rgb(167, 199, 228)) })
        addView(TextView(this@MainActivity).apply { text = value; textSize = 17f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
    }

    private fun showSettings() {
        base("Settings", dark = true)
        availableRelease = null
        verifiedUpdateFile = null
        updateBusy = false
        val info = card()
        info.addView(text("AL NAJMA", 19f, Color.WHITE, true))
        info.addView(text("Developer / maintainer: NejuZ", 13f, muted))
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        installedVersionCode = packageInfo.appVersionCodeCompat()
        val installedVersionName = packageInfo.versionName ?: "unknown"
        info.addView(text("Installed version: $installedVersionName ($installedVersionCode)", 13f, muted))
        addCard(info)

        val updates = card()
        updates.addView(text("Application updates", 17f, cyan, true))
        updates.addView(text("Current version: $installedVersionName ($installedVersionCode)", 13f, Color.WHITE))
        latestVersionView = text("Latest version: not checked", 13f, muted)
        updates.addView(latestVersionView)
        updateStatusView = text("Check GitHub for the latest published version.", 13f, muted)
        updates.addView(updateStatusView)
        releaseNotesView = text("Release notes: none", 12f, muted)
        updates.addView(releaseNotesView)
        updateProgressView = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        updates.addView(updateProgressView, LinearLayout.LayoutParams(-1, dp(8)).apply {
            topMargin = dp(6); bottomMargin = dp(4)
        })
        val prefs = getSharedPreferences("app_updates", MODE_PRIVATE)
        lastCheckedView = text("Last checked: ${prefs.getString("last_checked", "Never")}", 12f, muted)
        updates.addView(lastCheckedView)
        updateActionButton = button("Check for Updates") { beginGitHubUpdateCheck() }
        updates.addView(updateActionButton)
        addCard(updates)

        val backupPrefs = getSharedPreferences("backup_restore", MODE_PRIVATE)
        val lastAt = backupPrefs.getLong("last_backup_at", 0L)
        val savedBytes = backupPrefs.getLong("last_backup_size", 0L)
        val ar = isArabicUi()
        val backupCard = card()
        backupCard.addView(text(if (ar) "النسخ الاحتياطي والاستعادة" else "Backup & Restore", 17f, cyan, true))
        val lastRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lastRow.addView(BackupActionIcon("history", cyan), LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(8) })
        lastBackupView = text(
            if (lastAt == 0L) (if (ar) "آخر نسخة احتياطية: لا يوجد" else "Last backup: Never")
            else (if (ar) "آخر نسخة احتياطية: ${formatBackupDate(lastAt)}" else "Last backup: ${formatBackupDate(lastAt)}"),
            12f, Color.WHITE
        )
        lastRow.addView(lastBackupView)
        backupCard.addView(lastRow)
        backupSizeView = text(
            if (ar) "حجم الملف: ${if (savedBytes == 0L) "—" else formatBackupSize(savedBytes)}"
            else "Backup file size: ${if (savedBytes == 0L) "—" else formatBackupSize(savedBytes)}",
            12f, muted
        )
        backupCard.addView(backupSizeView)
        backupStatusView = text(if (ar) "حالة النسخ: جاهز" else "Backup status: Ready", 12f, muted)
        backupCard.addView(backupStatusView)
        backupCard.addView(backupAction("backup", if (ar) "نسخ احتياطي الآن" else "Backup Now") { beginBackupDocument() })
        backupCard.addView(backupAction("restore", if (ar) "استعادة نسخة احتياطية" else "Restore Backup") { chooseBackupToRestore() })
        backupCard.addView(backupAction("share", if (ar) "مشاركة النسخة الاحتياطية" else "Share Backup") { shareLatestBackup() })
        addCard(backupCard)
    }

    private fun isArabicUi(): Boolean {
        val language = if (Build.VERSION.SDK_INT >= 24) resources.configuration.locales[0].language else @Suppress("DEPRECATION") resources.configuration.locale.language
        return language.equals("ar", true)
    }

    private fun backupAction(symbol: String, label: String, action: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        contentDescription = label
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.rgb(0, 107, 220), Color.rgb(0, 184, 230))
        ).apply { cornerRadius = dp(11).toFloat() }
        addView(BackupActionIcon(symbol, Color.WHITE), LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(8) })
        addView(TextView(this@MainActivity).apply {
            text = label; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(6) }
    }

    private inner class BackupActionIcon(private val symbol: String, private val tint: Int) : View(this@MainActivity) {
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint; style = Paint.Style.STROKE; strokeWidth = 1.8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val scale = minOf(width, height).toFloat() / 24f
            val saved = canvas.save()
            canvas.translate((width - 24f * scale) / 2f, (height - 24f * scale) / 2f)
            canvas.scale(scale, scale)
            when (symbol) {
                "backup" -> {
                    canvas.drawArc(4f, 9f, 18f, 21f, 180f, 180f, false, pen)
                    canvas.drawArc(8f, 4f, 19f, 16f, 185f, 170f, false, pen)
                    canvas.drawLine(12f, 18f, 12f, 8f, pen); canvas.drawLine(9f, 11f, 12f, 8f, pen); canvas.drawLine(15f, 11f, 12f, 8f, pen)
                }
                "restore" -> {
                    canvas.drawRoundRect(3f, 8f, 21f, 20f, 4f, 4f, pen)
                    canvas.drawOval(3f, 5f, 21f, 11f, pen)
                    canvas.drawOval(3f, 14f, 21f, 20f, pen)
                    canvas.drawLine(7f, 10f, 17f, 10f, pen)
                    canvas.drawLine(7f, 15f, 17f, 15f, pen)
                }
                "history" -> {
                    canvas.drawCircle(12f, 12f, 9f, pen)
                    canvas.drawLine(12f, 6.5f, 12f, 12f, pen)
                    canvas.drawLine(12f, 12f, 16f, 14.5f, pen)
                    canvas.drawArc(2f, 2f, 10f, 10f, 180f, 100f, false, pen)
                }
                else -> {
                    canvas.drawRoundRect(4f, 3f, 20f, 21f, 2f, 2f, pen)
                    canvas.drawLine(8f, 8f, 16f, 8f, pen); canvas.drawLine(8f, 12f, 16f, 12f, pen); canvas.drawLine(8f, 16f, 14f, 16f, pen)
                }
            }
            canvas.restoreToCount(saved)
        }
    }

    private fun beginBackupDocument() {
        if (backupBusy) return
        val now = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_TITLE, "AL_NAJMA_Backup_$now.zip")
            }, backupExportRequest)
        } catch (failure: Exception) {
            showBackupStatus(backupErrorMessage(failure))
        }
    }

    private fun chooseBackupToRestore() {
        if (backupBusy) return
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/octet-stream"))
            }, backupImportRequest)
        } catch (failure: Exception) {
            showBackupStatus(backupErrorMessage(failure))
        }
    }

    private fun startBackup(uri: Uri) {
        if (backupBusy) return
        backupBusy = true
        showBackupStatus(if (isArabicUi()) "جارٍ إنشاء نسخة احتياطية…" else "Creating and validating backup…")
        val temp = File(cacheDir, "alnajma-backup-${System.currentTimeMillis()}.zip")
        backupExecutor.execute {
            try {
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                val service = BusinessBackupService(applicationContext, db)
                val result = service.createBackup(temp, packageInfo.versionName ?: "unknown", packageInfo.appVersionCodeCompat())
                try {
                    val output = contentResolver.openOutputStream(uri, "w") ?: error("The selected backup location could not be opened.")
                    output.use { destination ->
                        FileInputStream(result.archiveFile).use { input ->
                            val buffer = ByteArray(16 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                require(total <= BusinessBackupArchive.MAX_ARCHIVE_BYTES) { "Backup exceeded the supported file size." }
                                destination.write(buffer, 0, count)
                            }
                            require(total == result.byteSize) { "Backup copy ended before all bytes were written." }
                        }
                    }
                } catch (failure: Exception) {
                    runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
                    throw failure
                }
                val localBackup = File(filesDir, "backups/latest.zip")
                localBackup.parentFile?.let { require(it.exists() || it.mkdirs()) { "Could not prepare the local share copy." } }
                val localTemp = File(localBackup.parentFile, "latest-${System.currentTimeMillis()}.partial")
                FileInputStream(result.archiveFile).use { input -> FileOutputStream(localTemp).use { input.copyTo(it) } }
                replaceInternalBackup(localTemp, localBackup)
                val succeededAt = System.currentTimeMillis()
                val updated = getSharedPreferences("backup_restore", MODE_PRIVATE).edit()
                    .putLong("last_backup_at", succeededAt).putLong("last_backup_size", result.byteSize).commit()
                require(updated) { "Backup was saved, but backup history could not be updated." }
                mainHandler.post {
                    backupBusy = false
                    val ar = isArabicUi()
                    lastBackupView?.text = if (ar) "آخر نسخة احتياطية: ${formatBackupDate(succeededAt)}" else "Last backup: ${formatBackupDate(succeededAt)}"
                    backupSizeView?.text = if (ar) "حجم الملف: ${formatBackupSize(result.byteSize)}" else "Backup file size: ${formatBackupSize(result.byteSize)}"
                    val suffix = if (result.pdfsUnavailable > 0) {
                        if (ar) "؛ تعذر تضمين ${result.pdfsUnavailable} ملف فاتورة مفقود" else "; ${result.pdfsUnavailable} linked invoice PDF(s) were unavailable"
                    } else ""
                    showBackupStatus((if (ar) "اكتمل النسخ الاحتياطي: ${result.pdfsIncluded} ملف فاتورة" else "Backup completed: ${result.pdfsIncluded} invoice PDF(s) included") + suffix)
                    toast(if (ar) "تم حفظ النسخة الاحتياطية" else "AL NAJMA backup saved")
                }
            } catch (failure: Exception) {
                mainHandler.post { backupBusy = false; showBackupStatus(backupErrorMessage(failure)) }
            } finally { temp.delete() }
        }
    }

    private fun restoreFromDocument(uri: Uri) {
        if (backupBusy) return
        backupBusy = true
        showBackupStatus(if (isArabicUi()) "جارٍ التحقق من النسخة الاحتياطية…" else "Validating backup before restore…")
        val received = File(cacheDir, "restore-input-${System.currentTimeMillis()}.zip")
        backupExecutor.execute {
            var prepared: PreparedBusinessRestore? = null
            try {
                val input = contentResolver.openInputStream(uri) ?: error("The selected backup file could not be opened.")
                input.use { source -> FileOutputStream(received).use { target ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= BusinessBackupArchive.MAX_ARCHIVE_BYTES) { "Backup archive is too large." }
                        target.write(buffer, 0, count)
                    }
                } }
                require(received.length() > 0L) { "The selected backup file is empty." }
                val packageInfo = packageManager.getPackageInfo(packageName, 0)
                prepared = BusinessBackupService(applicationContext, db).prepareRestore(received, packageInfo.appVersionCodeCompat())
                val ready = prepared
                mainHandler.post { showRestoreConfirmation(ready) }
            } catch (failure: Exception) {
                prepared?.cleanup()
                mainHandler.post { backupBusy = false; showBackupStatus(backupErrorMessage(failure)) }
            } finally { received.delete() }
        }
    }

    private fun showRestoreConfirmation(prepared: PreparedBusinessRestore) {
        backupBusy = false
        val counts = prepared.counts
        val ar = isArabicUi()
        val message = if (ar) {
            "ستحل النسخة محل بيانات المنتجات والفواتير وبنودها والإعدادات وملفات PDF المرتبطة.\n\nالمنتجات: ${counts.products}\nالفواتير: ${counts.invoices}\nبنود الفواتير: ${counts.invoiceItems}\nملفات PDF: ${counts.invoicePdfs}\n\nتاريخ النسخة: ${formatBackupDate(prepared.extracted.manifest.createdAt)}"
        } else {
            "Restoring replaces current inventory, invoices, invoice items, included preferences and linked invoice PDFs.\n\nProducts: ${counts.products}\nInvoices: ${counts.invoices}\nInvoice items: ${counts.invoiceItems}\nInvoice PDFs: ${counts.invoicePdfs}\n\nBackup created: ${formatBackupDate(prepared.extracted.manifest.createdAt)}"
        }
        var committing = false
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (ar) "تأكيد استعادة البيانات" else "Confirm business data restore")
            .setMessage(message)
            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
            .setPositiveButton(if (ar) "استعادة واستبدال البيانات" else "Restore and replace data") { _, _ ->
                committing = true
                backupBusy = true
                showBackupStatus(if (ar) "جارٍ استعادة البيانات…" else "Restoring business data safely…")
                backupExecutor.execute {
                    try {
                        val service = BusinessBackupService(applicationContext, db)
                        val restoredCounts = service.commitRestore(prepared, db) { reopened -> db = reopened }
                        mainHandler.post {
                            backupBusy = false
                            showSettings()
                            showBackupStatus(if (ar) "تمت الاستعادة والتحقق من سلامة البيانات." else "Restore completed and database integrity was verified.")
                            toast(if (ar) "تمت استعادة ${restoredCounts.products} منتج و${restoredCounts.invoices} فاتورة" else "Restored ${restoredCounts.products} products and ${restoredCounts.invoices} invoices")
                        }
                    } catch (failure: Exception) {
                        mainHandler.post { backupBusy = false; showSettings(); showBackupStatus(backupErrorMessage(failure)) }
                    }
                }
            }.create()
        dialog.setOnDismissListener { if (!committing) prepared.cleanup() }
        dialog.show()
    }

    private fun shareLatestBackup() {
        val file = File(filesDir, "backups/latest.zip")
        if (!file.isFile) {
            showBackupStatus(if (isArabicUi()) "أنشئ نسخة احتياطية أولاً لمشاركتها." else "Create a backup before sharing it.")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "AL NAJMA business backup")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, if (isArabicUi()) "مشاركة النسخة الاحتياطية" else "Share AL NAJMA backup"))
            showBackupStatus(if (isArabicUi()) "تم تجهيز النسخة الاحتياطية للمشاركة." else "Backup is ready to share.")
        } catch (failure: Exception) { showBackupStatus(backupErrorMessage(failure)) }
    }

    private fun replaceInternalBackup(source: File, target: File) {
        val previous = if (target.exists()) File(target.parentFile, "latest-${System.currentTimeMillis()}.previous") else null
        if (previous != null) check(target.renameTo(previous)) { "Could not preserve the previous share backup." }
        if (!source.renameTo(target)) {
            if (previous != null) previous.renameTo(target)
            error("Could not finalize the share backup.")
        }
        previous?.delete()
    }

    private fun showBackupStatus(message: String) { backupStatusView?.text = message }

    private fun formatBackupDate(time: Long) = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(time))

    private fun formatBackupSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun backupErrorMessage(failure: Throwable): String {
        Log.w("ALNajmaBackup", "Backup/restore operation failed (${failure.javaClass.simpleName})")
        return if (isArabicUi()) {
            "تعذرت العملية. تحقّق من ملف النسخة والمساحة المتاحة، ثم حاول مجدداً. لم يتم استبدال قاعدة البيانات إلا بعد التحقق من النسخة."
        } else {
            failure.message?.takeIf { it.isNotBlank() } ?: "Backup operation failed. Existing data was not changed."
        }
    }

    private fun beginGitHubUpdateCheck() {
        if (updateBusy) return

        Log.i(UPDATE_LOG_TAG, "Starting GitHub update check")

        setUpdateBusy(true, "Checking for updates…")

        val checkedAt = SimpleDateFormat(
            "dd MMM yyyy, HH:mm",
            Locale.getDefault()
        ).format(Date())

        getSharedPreferences("app_updates", MODE_PRIVATE)
            .edit()
            .putString("last_checked", checkedAt)
            .apply()

        lastCheckedView?.text = "Last checked: $checkedAt"

        updateExecutor.execute {
            try {
                Log.i(UPDATE_LOG_TAG, "Requesting latest GitHub release")

                val release = GitHubReleaseClient().fetchLatest()

                Log.i(
                    UPDATE_LOG_TAG,
                    "GitHub release retrieved: ${release.versionName}, code=${release.versionCode}"
                )

                Log.i(UPDATE_LOG_TAG, "Checking installed signing certificate")

                val installedCert = installedCertificateSha256()

                if (
                    release.signingCertificateSha256 != null &&
                    release.signingCertificateSha256 != installedCert
                ) {
                    throw GitHubReleaseFailure(
                        GitHubReleaseFailure.Kind.INVALID_RELEASE,
                        "Release signing identity did not match"
                    )
                }

                Log.i(UPDATE_LOG_TAG, "Release signing certificate verified")

                mainHandler.post {
                    setUpdateBusy(false)

                    latestVersionView?.text =
                        "Latest version: ${release.name} · ${release.versionName} (${release.versionCode})"

                    releaseNotesView?.text =
                        "Release notes: ${release.releaseNotes.ifBlank { "No release notes provided." }}"

                    availableRelease = release

                    if (GitHubReleaseParser.hasUpdate(installedVersionCode, release.versionCode)) {
                        Log.i(UPDATE_LOG_TAG, "A newer version is available")

                        showUpdateStatus("Update available · published ${release.publishedAt}")

                        updateActionButton?.text = "Download Update"
                        updateActionButton?.setOnClickListener {
                            downloadAvailableUpdate()
                        }
                    } else {
                        Log.i(UPDATE_LOG_TAG, "Application is already up to date")

                        showUpdateStatus("You are using the latest version.")
                        resetUpdateCheckButton()
                    }
                }

            } catch (failure: Exception) {

                // Record the complete exception and stack trace in Android Logcat.
                Log.e(
                    UPDATE_LOG_TAG,
                    "GitHub update check failed: ${failure.message}",
                    failure
                )

                mainHandler.post {
                    setUpdateBusy(false)
                    lastCheckedView?.text = "Last checked: $checkedAt"
                    showUpdateStatus(failure.userUpdateMessage())
                }
            }
        }
    }

    private fun downloadAvailableUpdate() {
        val release = availableRelease ?: return
        if (updateBusy) return
        if (release.versionCode <= installedVersionCode) {
            showUpdateStatus("You are using the latest version.")
            return
        }
        try {
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val destinationDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IllegalStateException("App download storage is unavailable")
            File(destinationDir, "alnajma-${release.versionCode}.apk").delete()
            val request = DownloadManager.Request(Uri.parse(release.apkAsset.browserDownloadUrl))
                .setTitle("AL NAJMA update ${release.versionName}")
                .setDescription("Downloading update from GitHub Releases")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(false)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, "alnajma-${release.versionCode}.apk")
            activeDownloadManager = manager
            activeDownloadId = manager.enqueue(request)
            updateBusy = true
            updateActionButton?.isEnabled = false
            updateActionButton?.text = "Downloading…"
            updateProgressView?.apply { progress = 0; isIndeterminate = true; visibility = View.VISIBLE }
            showUpdateStatus("Downloading update from GitHub…")
            mainHandler.post(downloadProgressPoll)
        } catch (failure: Exception) {
            updateBusy = false
            updateActionButton?.isEnabled = true
            showUpdateStatus(failure.userUpdateMessage())
        }
    }

    private fun finishGitHubDownload(id: Long) {
        if (id != activeDownloadId) return
        mainHandler.removeCallbacks(downloadProgressPoll)
        val release = availableRelease ?: return failGitHubDownload(id)
        val uri = activeDownloadManager?.getUriForDownloadedFile(id)
            ?: return failGitHubDownload(id)
        val file = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "alnajma-${release.versionCode}.apk")
        try {
            val downloaded = contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(file).use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("Downloaded APK is unavailable")
            if (downloaded != file.length() || file.length() != release.apkAsset.size) {
                throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Downloaded APK size does not match the published asset")
            }
            val digest = FileInputStream(file).use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(16 * 1024)
                while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
                md.digest().joinToString("") { "%02x".format(it) }
            }
            if (digest != release.sha256) throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Downloaded APK checksum verification failed")
            verifyDownloadedApk(file, release)
            verifiedUpdateFile = file
            updateBusy = false
            updateProgressView?.visibility = View.GONE
            updateActionButton?.isEnabled = true
            updateActionButton?.text = "Install Update"
            updateActionButton?.setOnClickListener { installVerifiedUpdate() }
            showUpdateStatus("Download verified. Android will ask you to confirm installation.")
        } catch (failure: Exception) {
            file.delete()
            failGitHubDownload(id, failure)
        } finally {
            activeDownloadManager?.remove(id)
            activeDownloadId = -1L
        }
    }

    private fun failGitHubDownload(id: Long, failure: Exception? = null) {
        if (id != activeDownloadId) return
        mainHandler.removeCallbacks(downloadProgressPoll)
        activeDownloadManager?.remove(id)
        activeDownloadId = -1L
        updateBusy = false
        updateProgressView?.visibility = View.GONE
        updateActionButton?.isEnabled = true
        updateActionButton?.text = "Download Update"
        updateActionButton?.setOnClickListener { downloadAvailableUpdate() }
        showUpdateStatus(failure?.userUpdateMessage() ?: "Update download failed. Check your connection and try again.")
    }

    private fun verifyDownloadedApk(file: File, release: GitHubRelease) {
        val currentCert = installedCertificateSha256()
        if (release.signingCertificateSha256 != null && release.signingCertificateSha256 != currentCert) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Release signing certificate does not match the installed application")
        }
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val archive = packageManager.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Downloaded APK is invalid")
        if (archive.packageName != packageName || archive.appVersionCodeCompat() != release.versionCode ||
            archive.versionName != release.versionName) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "APK package or version does not match release metadata")
        }
        if (archive.appVersionCodeCompat() <= installedVersionCode) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "APK version is not newer than the installed version")
        }
        val signers: Array<Signature> = if (Build.VERSION.SDK_INT >= 28) {
            archive.signingInfo?.apkContentsSigners
                ?: throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "APK signing certificate is missing")
        } else {
            @Suppress("DEPRECATION") archive.signatures
                ?: throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "APK signing certificate is missing")
        }
        if (signers.size != 1 || signers.single().toByteArray().sha256Hex() != currentCert ||
            (release.signingCertificateSha256 != null && signers.single().toByteArray().sha256Hex() != release.signingCertificateSha256)) {
            throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "APK signing certificate verification failed")
        }
    }

    private fun installedCertificateSha256(): String {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val info = packageManager.getPackageInfo(packageName, flags)
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
                ?: throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Installed signing certificate is unavailable")
        } else {
            @Suppress("DEPRECATION") info.signatures
                ?: throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Installed signing certificate is unavailable")
        }
        if (signatures.size != 1) throw GitHubReleaseFailure(GitHubReleaseFailure.Kind.INVALID_RELEASE, "Unexpected installed signing identity")
        return signatures.single().toByteArray().sha256Hex()
    }

    private fun installVerifiedUpdate() {
        val apk = verifiedUpdateFile
        if (apk == null || !apk.isFile) {
            showUpdateStatus("Update download failed. Please download it again.")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            try {
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")),
                    installPermissionRequest
                )
            } catch (e: Exception) {
                Log.w(UPDATE_LOG_TAG, "Could not open APK install permission settings", e)
                showUpdateStatus("Allow AL NAJMA to install updates in Android Settings, then try again.")
            }
            return
        }
        launchPackageInstaller(apk)
    }

    private fun launchPackageInstaller(apk: File) {
        try {
            val apkUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = apkUri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_RETURN_RESULT, true)
            }
            startActivityForResult(intent, installApkRequest)
            showUpdateStatus("Waiting for Android installation confirmation…")
        } catch (e: Exception) {
            Log.w(UPDATE_LOG_TAG, "Could not open Android package installer", e)
            showUpdateStatus("Could not open the Android installer. Please try again.")
        }
    }

    private fun setUpdateBusy(busy: Boolean, message: String? = null) {
        updateBusy = busy
        updateActionButton?.isEnabled = !busy
        if (busy) updateActionButton?.text = "Please wait…"
        else if (updateActionButton?.text == "Please wait…") resetUpdateCheckButton()
        if (message != null) showUpdateStatus(message)
    }

    private fun resetUpdateCheckButton() {
        updateActionButton?.text = "Check for Updates"
        updateActionButton?.setOnClickListener { beginGitHubUpdateCheck() }
    }

    private fun showUpdateStatus(message: String) { updateStatusView?.text = message }

    private fun Exception.userUpdateMessage(): String = when (this) {
        is GitHubReleaseFailure -> when (kind) {
            GitHubReleaseFailure.Kind.NO_RELEASE -> "No published GitHub release is available yet."
            GitHubReleaseFailure.Kind.INVALID_RELEASE -> "GitHub release verification failed. The update was rejected."
            GitHubReleaseFailure.Kind.SERVICE_UNAVAILABLE -> "GitHub is unavailable right now. Check your connection and try again."
        }
        else -> "Update service is unavailable. Please try again later."
    }

    private fun ByteArray.sha256Hex(): String = MessageDigest.getInstance("SHA-256")
        .digest(this).joinToString("") { "%02x".format(it) }

    private fun PackageInfo.appVersionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else @Suppress("DEPRECATION") versionCode.toLong()

    private fun showCalculator() {
        base("CCTV Storage Calculator", dark = true)
        val c = card()
        c.addView(text("Recording parameters", 17f, cyan, true))
        fun spinner(options: List<String>): Spinner {
            val control = Spinner(this)
            control.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, options) {
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    TextView(this@MainActivity).apply {
                        text = getItem(position); textSize = 14f; setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
                    }
                override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                    TextView(this@MainActivity).apply {
                        text = getItem(position); textSize = 14f; setTextColor(Color.WHITE)
                        setBackgroundColor(Color.rgb(8, 26, 51)); setPadding(dp(14), dp(12), dp(14), dp(12))
                    }
            }
            control.background = GradientDrawable().apply {
                setColor(Color.rgb(11, 36, 67)); cornerRadius = dp(9).toFloat(); setStroke(dp(1), Color.rgb(27, 91, 147))
            }
            return control
        }
        fun addParameter(label: String, control: View) {
            c.addView(text(label, 12f, Color.rgb(190, 215, 240), true))
            c.addView(control, LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) })
        }
        val cameras = field("", "4", android.text.InputType.TYPE_CLASS_NUMBER)
        val resolution = spinner(listOf("2MP (1080P)", "3MP", "4MP", "5MP", "8MP (4K)"))
        val codec = spinner(listOf("H.265", "H.265+", "H.264"))
        val bitrate = field("", "4", android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val days = field("", "120", android.text.InputType.TYPE_CLASS_NUMBER)
        val hours = field("", "24", android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        addParameter("Number of Cameras", cameras)
        addParameter("Resolution", resolution)
        addParameter("Codec", codec)
        addParameter("Bitrate per Camera (Mbps)", bitrate)
        addParameter("Recording Days", days)
        addParameter("Recording Hours per Day", hours)

        val resultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(7, 45, 86), Color.rgb(6, 29, 56))).apply { cornerRadius = dp(14).toFloat() }
        }
        resultCard.addView(text("Estimated Storage", 16f, Color.WHITE, true).apply { gravity = Gravity.CENTER })
        val result = TextView(this).apply { textSize = 30f; setTextColor(cyan); gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD }
        resultCard.addView(result)
        val details = TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(190, 215, 240)); gravity = Gravity.CENTER }
        resultCard.addView(details)
        c.addView(resultCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(10) })
        c.addView(text("Bitrate already includes codec compression. FPS is a reference value and is not multiplied into the estimate.", 11f, Color.rgb(157, 180, 207)))

        fun calculate() {
            val n = cameras.text.toString().toDoubleOrNull() ?: 0.0
            val mbps = bitrate.text.toString().toDoubleOrNull() ?: 0.0
            val d = days.text.toString().toDoubleOrNull() ?: 0.0
            val h = hours.text.toString().toDoubleOrNull() ?: 0.0
            if (n <= 0 || mbps <= 0 || d <= 0 || h <= 0 || h > 24) {
                result.text = "Check values"
                details.text = "Recording hours must be from 1 to 24."
            } else {
                val gb = n * mbps * 1000000.0 / 8.0 * (h * 3600.0 * d) / 1_000_000_000.0
                val tb = gb / 1000.0
                val recommended = ceil(tb / 0.9 * 2.0) / 2.0
                result.text = String.format(Locale.US, "%.2f TB", tb)
                details.text = String.format(Locale.US, "≈ %,d GB  •  Recommended drive: %.1f TB", gb.toLong(), recommended)
            }
        }
        c.addView(button("▦   Calculate") { calculate() })
        addCard(c)
        calculate()
    }

    private fun showInventory() {
        base("Product Inventory")
        val search = field("Search: 8MP, 2MP audio, PoE, outdoor, model...")
        val brands = Spinner(this)
        val brandOptions = listOf("All brands") + db.all().map { it.brand }.distinct().sorted()
        brands.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, brandOptions)
        val cats = Spinner(this)
        cats.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("All categories") + db.all().map { it.category }.distinct().sorted())
        addCard(card().apply {
            addView(text("Search by product name, model or technical feature", 14f, navy, true))
            addView(search); addView(text("Brand", 12f, muted)); addView(brands)
            addView(text("Category", 12f, muted)); addView(cats)
            addView(button("＋ Add inventory item") { chooseCustomInventoryType() })
        })
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(results)
        fun refresh() {
            results.removeAllViews()
            val q = search.text.toString().trim().lowercase(Locale.ROOT)
            val brand = brands.selectedItem?.toString() ?: "All brands"
            val cat = cats.selectedItem?.toString() ?: "All categories"
            val found = db.all().filter { p ->
                val hay = listOf(p.brand,p.category,p.name,p.model,p.resolution,p.audio,p.night,p.network,p.features).joinToString(" ").lowercase(Locale.ROOT)
                val words = q.split(Regex("\\s+")).filter { it.isNotBlank() }
                (brand == "All brands" || p.brand.equals(brand, true)) &&
                (cat == "All categories" || p.category.equals(cat, true)) &&
                words.all { hay.contains(it) }
            }
            results.addView(text("${found.size} matching products", 13f, muted, true))
            found.forEach { p ->
                val item = card()
                item.addView(text("${p.brand} • ${p.category}", 11f, cyan, true))
                item.addView(text(p.name, 16f, navy, true))
                item.addView(text(p.model, 12f, muted))
                item.addView(text(listOf(p.resolution,p.audio,p.night,p.network).filter { it != "N/A" && it.isNotBlank() }.joinToString("  •  "), 12f))
                item.addView(text(p.features, 11f, muted))
                if (p.brand.equals("Custom", true)) {
                    val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    actions.addView(button("Edit") { editCustomItemDialog(p) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(4) })
                    actions.addView(button("Delete") { confirmDeleteCustomItem(p) }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(4) })
                    item.addView(actions)
                } else item.addView(button("View details / edit prices") { productDialog(p) })
                val itemLp = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 9 }
                results.addView(item, itemLp)
            }
            if (found.isEmpty()) results.addView(text("No matching products. Try fewer keywords or select All brands.", 13f, muted))
        }
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refresh() }
            override fun afterTextChanged(s: android.text.Editable?) {}
        }
        search.addTextChangedListener(watcher)
        brands.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { refresh() }
        }
        cats.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) { refresh() }
        }
        refresh()
    }

    private fun productDialog(p: Product) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 8, 20, 0) }
        box.addView(text("${p.brand} • ${p.model}", 16f, navy, true))
        box.addView(text("${p.name}\n${p.category}\n${p.resolution} • ${p.audio}\n${p.night} • ${p.network}\n${p.features}", 13f, muted))
        if (p.sourceUrl.isNotBlank()) {
            box.addView(text("Open manufacturer / catalogue details  ↗", 12f, cyan, true).apply {
                setOnClickListener {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(p.sourceUrl))) }
                    catch (_: Exception) { toast("No browser is available to open this source") }
                }
            })
        }
        val wholesale = field("Wholesale price (KWD)", p.wholesale?.toString().orEmpty(), android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val retail = field("Retail price (KWD)", p.retail?.toString().orEmpty(), android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        box.addView(wholesale); box.addView(retail)
        AlertDialog.Builder(this).setTitle("Product details").setView(box)
            .setPositiveButton("Save prices") { _, _ ->
                val wholesaleText = wholesale.text.toString().trim()
                val retailText = retail.text.toString().trim()
                val wholesaleValue = wholesaleText.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                val retailValue = retailText.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                if ((wholesaleText.isNotEmpty() && (wholesaleValue == null || wholesaleValue < 0)) ||
                    (retailText.isNotEmpty() && (retailValue == null || retailValue < 0))) {
                    toast("Enter valid non-negative prices, or leave them blank")
                } else {
                    db.updatePrice(p.id, wholesaleValue, retailValue)
                    toast("Prices saved locally")
                }
            }.setNegativeButton("Close", null).show()
    }

    private fun chooseCustomInventoryType() {
        AlertDialog.Builder(this).setTitle("Add to inventory")
            .setItems(arrayOf("Device", "Accessory", "Satellite item")) { _, which ->
                val category = when (which) {
                    1 -> "Accessories"
                    2 -> "Satellite"
                    else -> "Custom Devices"
                }
                showCustomItemForm(category, null)
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showCustomItemForm(category: String, product: Product?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        val nameField = field("Item name", product?.name.orEmpty())
        val modelField = field("Model number (optional)", product?.takeUnless { isInternalInvoiceModel(it) }?.model.orEmpty())
        val descriptionField = field("Description", product?.features.orEmpty()).apply {
            setSingleLine(false); minLines = 3; maxLines = 5; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val purchasePriceField = field("Purchase price (optional, KWD)", product?.wholesale?.toString().orEmpty(),
            android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val priceField = field("Selling price (optional, KWD)", product?.retail?.toString().orEmpty(),
            android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val itemType = when (category) { "Accessories" -> "Accessory"; "Satellite" -> "Satellite item"; else -> "Device" }
        box.addView(text("$itemType details", 14f, cyan, true))
        box.addView(nameField); box.addView(modelField); box.addView(descriptionField)
        box.addView(purchasePriceField); box.addView(priceField)
        AlertDialog.Builder(this).setTitle(if (product == null) "Add inventory item" else "Edit inventory item")
            .setView(box)
            .setPositiveButton(if (product == null) "Save" else "Save changes") { _, _ ->
                val name = nameField.text.toString().trim()
                val model = modelField.text.toString().trim()
                val description = descriptionField.text.toString().trim()
                val priceText = priceField.text.toString().trim()
                val price = priceText.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                val purchaseText = purchasePriceField.text.toString().trim()
                val purchasePrice = purchaseText.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                if (name.isBlank() ||
                    (priceText.isNotEmpty() && (price == null || !price.isFinite() || price < 0.0)) ||
                    (purchaseText.isNotEmpty() && (purchasePrice == null || !purchasePrice.isFinite() || purchasePrice < 0.0))) {
                    toast("Enter an item name and valid prices, or leave optional prices blank")
                } else {
                    if (product == null) db.addCustom(category, name, model, description, price, purchasePrice)
                    else db.updateCustom(product.id, category, name, model, description, price, purchasePrice)
                    toast(if (product == null) "Item added to inventory" else "Inventory item updated")
                    showInventory()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun editCustomItemDialog(product: Product) = showCustomItemForm(product.category, product)

    private fun confirmDeleteCustomItem(product: Product) {
        AlertDialog.Builder(this).setTitle("Delete inventory item?")
            .setMessage("${product.name} will be removed from your inventory.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                db.deleteCustom(product.id)
                toast("Inventory item deleted")
                showInventory()
            }.show()
    }

    private fun startNewInvoice() {
        editingInvoiceId = null
        lines.clear()
        customer = ""; customerPhone = ""; customerAddress = ""
        invoiceDate = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date())
        discountPercent = 0.0; serviceCharge = 0.0
        currentInvoiceNo = "AN-${System.currentTimeMillis().toString().takeLast(6)}"
        showBilling()
    }

    private fun showBilling() {
        base(if (editingInvoiceId == null) "Create Invoice" else "Edit Invoice", dark = true)
        if (currentInvoiceNo.isBlank()) currentInvoiceNo =
            "AN-${System.currentTimeMillis().toString().takeLast(6)}"
        val form = card()
        form.addView(text("●  Customer Details", 15f, cyan, true))
        val customerField = field("Customer name", customer)
        val customerPhoneField =
            field("Customer phone", customerPhone, android.text.InputType.TYPE_CLASS_PHONE)
        val addressField = field("Customer address", customerAddress)
        fun labelled(label: String, input: View) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(label, 11f, Color.rgb(173, 205, 234), true))
            addView(input, LinearLayout.LayoutParams(-1, dp(44)))
        }
        form.addView(labelled("Customer Name", customerField))
        form.addView(
            labelled("Phone Number", customerPhoneField),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        form.addView(
            labelled("Address", addressField),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        val dateField = field("", invoiceDate)
        val invoiceMeta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        invoiceMeta.addView(
            labelled("Invoice Date", dateField),
            LinearLayout.LayoutParams(0, -2, 1.2f).apply { rightMargin = dp(8) })
        invoiceMeta.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Invoice No.", 11f, Color.rgb(173, 205, 234), true))
            addView(TextView(this@MainActivity).apply {
                text = currentInvoiceNo; textSize = 14f; setTextColor(Color.WHITE); gravity =
                Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.rgb(11, 36, 67)); cornerRadius =
                    dp(9).toFloat(); setStroke(dp(1), Color.rgb(27, 91, 147))
                }
                setPadding(dp(12), 0, dp(12), 0)
            }, LinearLayout.LayoutParams(-1, dp(44)))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        form.addView(invoiceMeta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        val initialSubtotal = lines.sumOf { it.qty * it.price }
        val initialGross = initialSubtotal + serviceCharge

        val initialDiscountAmount =
            initialGross * discountPercent / 100.0

        val discountField = field(
            "Discount (KWD)",
            money(initialDiscountAmount),
            android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        )
        val serviceField = field(
            "Service charge (KWD)",
            if (serviceCharge == 0.0) "0.000" else serviceCharge.toString(),
            android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        )
        val charges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "Discount (KWD)" to discountField,
            "Service Charge (KWD)" to serviceField
        ).forEachIndexed { index, pair ->
            val input = labelled(pair.first, pair.second)
            charges.addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (index < 2) rightMargin = dp(6)
                if (index > 0) leftMargin = dp(6)
            })
        }
        form.addView(charges, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        addCard(form)
        val listCard = card()
        var refreshTotals: () -> Unit = {}
        val itemsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        itemsHeader.addView(text("Items", 16f, cyan, true), LinearLayout.LayoutParams(0, -2, 1f))
        val addItemButton = button("＋ Add Item") {}
        itemsHeader.addView(addItemButton)
        // Keep the running invoice total above the item list so it stays visible while editing.
        val linesView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val totals = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(5, 24, 48)); cornerRadius = dp(12).toFloat(); setStroke(
                dp(1),
                Color.rgb(21, 77, 125)
            )
            }
        }
        val subtotalView =
            TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(190, 215, 240)) }
        val discountView =
            TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(190, 215, 240)) }
        val serviceView =
            TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(190, 215, 240)) }
        val totalView = TextView(this).apply {
            textSize = 17f; setTextColor(cyan); typeface = Typeface.DEFAULT_BOLD
        }
        listOf(subtotalView, serviceView, discountView, totalView)
            .forEach { totals.addView(it) }
        listCard.addView(totals, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        listCard.addView(itemsHeader)
        listCard.addView(linesView)
        fun renderLines() {
            linesView.removeAllViews()
            lines.forEachIndexed { index, line ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(7, 25, 49)); cornerRadius = dp(11).toFloat()
                    }
                }
                row.addView(text("${index + 1}. ${line.product.name}", 13f, Color.WHITE, true))
                val details = invoiceProductDetails(line.product)
                val amounts =
                    "${line.qty} × ${money(line.price)} = ${money(line.qty * line.price)} $currency"
                row.addView(text(listOf(details, amounts).filter { it.isNotBlank() }
                    .joinToString("  •  "), 11f, Color.rgb(157, 180, 207)))
                val actions = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                }
                actions.addView(
                    button("Edit") { editLineDialog(line) { renderLines() } },
                    LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) })
                actions.addView(
                    button("Remove") { lines.remove(line); renderLines() },
                    LinearLayout.LayoutParams(0, dp(36), 1f).apply { leftMargin = dp(4) })
                row.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
                linesView.addView(
                    row,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            }
            refreshTotals()
        }

        fun watchTotals(field: EditText) {
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int
                ) {
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    refreshTotals()
                }

                override fun afterTextChanged(s: Editable?) {}
            })
        }
        watchTotals(discountField); watchTotals(serviceField)
        fun syncInvoiceForm() {
            customer = customerField.text.toString()
            invoiceDate = dateField.text.toString()
            customerPhone = customerPhoneField.text.toString()
            customerAddress = addressField.text.toString()
            serviceCharge = serviceField.text.toString()
                .toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0

            val subtotal = lines.sumOf { it.qty * it.price }
            val grossAmount = subtotal + serviceCharge

            val discountAmount = discountField.text.toString()
                .toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0

            val safeDiscount = discountAmount.coerceAtMost(grossAmount)

            discountPercent = if (grossAmount > 0.0) {
                safeDiscount / grossAmount * 100.0
            } else {
                0.0
            }
        }
        listCard.addView(button(if (editingInvoiceId == null) "Export PDF  ↗" else "Save corrections & export PDF  ↗") {
            syncInvoiceForm()
            exportPdf()
        })
        addCard(listCard)
        addItemButton.setOnClickListener {
            chooseProductDialog(
                onPick = { p -> addLineDialog(p) { renderLines() } },
                onCustomAdded = { renderLines() }
            )
        }
        refreshTotals = {
            serviceCharge = serviceField.text.toString()
                .toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0

            val subtotal = lines.sumOf { it.qty * it.price }
            val grossAmount = subtotal + serviceCharge

            val discountAmount = discountField.text.toString()
                .toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0

            val safeDiscount = discountAmount.coerceAtMost(grossAmount)

            discountPercent = if (grossAmount > 0.0) {
                safeDiscount / grossAmount * 100.0
            } else {
                0.0
            }

            val grandTotal = grossAmount - safeDiscount

            subtotalView.text =
                "Subtotal                         ${money(subtotal)} $currency"

            serviceView.text =
                "Service charges               ${money(serviceCharge)} $currency"

            discountView.text =
                "Discount (${String.format(Locale.US, "%.3f", discountPercent)}%)    −${
                    money(
                        safeDiscount
                    )
                } $currency"

            totalView.text =
                "Grand Total                    ${money(grandTotal)} $currency"
        }
        refreshTotals()
    }


    private fun showInvoiceHistory(customerName: String = "") {
        base("Invoice History", dark = true)
        val filter = field("Search customer or invoice number", customerName)
        addCard(card().apply {
            addView(text("Saved invoices", 17f, cyan, true))
            addView(text("Open a saved invoice to preview and share its PDF, edit corrections, make a corrected copy, or delete it.", 12f, Color.rgb(157, 180, 207)))
            addView(filter)
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(list)
        fun refresh() {
            list.removeAllViews()
            val query = filter.text.toString().trim().lowercase(Locale.ROOT)
            val records = db.invoices().filter { record ->
                query.isBlank() || record.customer.lowercase(Locale.ROOT).contains(query) || record.invoiceNo.lowercase(Locale.ROOT).contains(query)
            }
            list.addView(text("${records.size} saved invoices", 13f, Color.rgb(157, 180, 207), true))
            val linkedPaths = records.map { it.pdfPath }.filter { it.isNotBlank() }.toSet()
            val archivedPdfs = File(cacheDir, "shared").listFiles()
                ?.filter { file -> file.isFile && file.name.startsWith("AL_Najma_Invoice_") && file.extension.equals("pdf", true) && file.absolutePath !in linkedPaths }
                ?.filter { file -> query.isBlank() || file.name.lowercase(Locale.ROOT).contains(query) }
                ?.sortedByDescending { it.lastModified() }.orEmpty()
            if (records.isEmpty() && archivedPdfs.isEmpty()) {
                list.addView(card().apply { addView(text("No saved invoices match this search.", 14f, Color.WHITE, true)) })
            }
            records.forEach { record ->
                val item = card()
                item.addView(text("${record.invoiceNo}  •  ${record.date}", 13f, cyan, true))
                item.addView(text(record.customer.ifBlank { "Customer not entered" }, 16f, Color.WHITE, true))
                item.addView(text("${record.items.size} items  •  ${money(record.total)} ${record.currency}", 12f, Color.rgb(190, 215, 240)))
                item.addView(button("View / Share PDF") {
                    loadSavedInvoice(record, duplicate = false)
                    // Re-render from saved item data so older saved invoices also use
                    // sanitized custom labels and the current PDF background layers.
                    exportPdf(saveRecord = false)
                })
                item.addView(button("Internal Cost & Profit") {
                    InternalCostProfitUi.show(this, db, record) { showInvoiceHistory(customerName) }
                })
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                actions.addView(button("Edit") { loadSavedInvoice(record, duplicate = false); showBilling() },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(4) })
                actions.addView(button("Corrected Copy") { loadSavedInvoice(record, duplicate = true); showBilling() },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
                actions.addView(button("Delete") { confirmDeleteInvoice(record) },
                    LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(4) })
                item.addView(actions)
                addCard(item, 10)
            }
            if (archivedPdfs.isNotEmpty()) {
                list.addView(text("Archived invoice PDFs", 16f, cyan, true))
                list.addView(text("These PDFs were exported by an earlier app version. You can open, share, or delete them; their original editable item data was not saved.", 11f, Color.rgb(157, 180, 207)))
                archivedPdfs.forEach { file ->
                    val archiveCard = card()
                    val exportedAt = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(file.lastModified()))
                    archiveCard.addView(text(exportedAt, 13f, Color.WHITE, true))
                    archiveCard.addView(text(file.name, 10f, Color.rgb(157, 180, 207)))
                    archiveCard.addView(button("Open / Share archived PDF") { showInvoicePreview(file) })
                    archiveCard.addView(button("Delete archived PDF") {
                        AlertDialog.Builder(this).setTitle("Delete archived PDF?")
                            .setMessage("${file.name} will be removed from this phone.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Delete") { _, _ -> file.delete(); refresh() }.show()
                    })
                    addCard(archiveCard, 10)
                }
            }
        }
        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })
        refresh()
    }

    private fun loadSavedInvoice(record: SavedInvoice, duplicate: Boolean) {
        editingInvoiceId = if (duplicate) null else record.id
        currentInvoiceNo = if (duplicate) "AN-${System.currentTimeMillis().toString().takeLast(6)}" else record.invoiceNo
        customer = record.customer; invoiceDate = record.date; customerPhone = record.customerPhone
        customerAddress = record.address; discountPercent = record.discountPercent
        serviceCharge = record.serviceCharge; currency = record.currency
        lines.clear(); lines.addAll(record.items.map { InvoiceLine(it.product, it.qty, it.price) })
    }

    private fun confirmDeleteInvoice(record: SavedInvoice) {
        AlertDialog.Builder(this).setTitle("Delete invoice?")
            .setMessage("${record.invoiceNo} for ${record.customer.ifBlank { "this customer" }} will be permanently removed from invoice history.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                db.deleteInvoice(record.id)
                toast("Invoice deleted")
                showInvoiceHistory()
            }.show()
    }

    private fun chooseProductDialog(onPick: (Product) -> Unit, onCustomAdded: () -> Unit) {
        val products = db.all()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val search = field("Search name, model, brand, or category")
        box.addView(search, LinearLayout.LayoutParams(-1, dp(50)))
        val customButton = button("＋ Add custom invoice item") {}
        box.addView(customButton, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(6) })
        val list = ListView(this)
        val pickerSurface = if (darkUiActive) Color.rgb(5, 24, 48) else Color.WHITE
        list.setBackgroundColor(pickerSurface)
        list.cacheColorHint = pickerSurface
        list.divider = android.graphics.drawable.ColorDrawable(
            if (darkUiActive) Color.rgb(27, 91, 147) else Color.rgb(220, 230, 238)
        )
        list.dividerHeight = dp(1)
        box.addView(list, LinearLayout.LayoutParams(-1, dp(350)).apply { topMargin = dp(6) })
        val noMatches = text("No matching inventory items. Use Add custom invoice item to enter it manually.", 13f, Color.rgb(157, 180, 207))
        noMatches.gravity = Gravity.CENTER
        box.addView(noMatches, LinearLayout.LayoutParams(-1, dp(100)))
        list.emptyView = noMatches
        var visibleProducts = products
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1,
            products.map { "${it.brand}  •  ${it.name}  •  ${it.model}" }) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                (convertView as? TextView ?: TextView(this@MainActivity)).apply {
                    text = getItem(position)
                    textSize = 14f
                    setTextColor(if (darkUiActive) Color.WHITE else ink)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    minHeight = dp(48)
                    setBackgroundColor(if (darkUiActive) Color.rgb(7, 25, 49) else Color.WHITE)
                }
        }
        list.adapter = adapter
        val dialog = AlertDialog.Builder(this).setTitle("Search inventory")
            .setView(box).setNegativeButton("Close", null).create()
        list.setOnItemClickListener { _, _, position, _ ->
            val selected = visibleProducts.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            onPick(selected)
        }
        customButton.setOnClickListener {
            dialog.dismiss()
            addCustomInvoiceItemDialog(onCustomAdded)
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                visibleProducts = products.filter { product ->
                    val searchable = listOf(product.brand, product.category, product.name, product.model, product.features)
                        .joinToString(" ").lowercase(Locale.ROOT)
                    query.isBlank() || query.split(Regex("\\s+")).all(searchable::contains)
                }
                adapter.clear()
                adapter.addAll(visibleProducts.map { "${it.brand}  •  ${it.name}  •  ${it.model}" })
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        dialog.show()
    }

    private fun addCustomInvoiceItemDialog(onAdded: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), 0)
        }
        val name = field("Item or service name")
        val description = field("Description").apply {
            setSingleLine(false); minLines = 2; maxLines = 4; gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        val quantity = field("Quantity", "1", android.text.InputType.TYPE_CLASS_NUMBER)
        val price = field("Unit price (KWD)", "", android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val saveToInventory = CheckBox(this).apply {
            text = "Save this item to Inventory for future invoices"
            isChecked = true
            setTextColor(if (darkUiActive) Color.WHITE else ink)
        }
        val category = Spinner(this)
        val categories = listOf("Custom Devices", "Accessories", "Satellite")
        category.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, categories)
        box.addView(name); box.addView(description); box.addView(quantity); box.addView(price)
        box.addView(saveToInventory); box.addView(text("Inventory category (when saved)", 12f, cyan, true)); box.addView(category)

        val dialog = AlertDialog.Builder(this).setTitle("Custom invoice item")
            .setView(box).setNegativeButton("Cancel", null).setPositiveButton("Add to invoice", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val itemName = name.text.toString().trim()
                val itemDescription = description.text.toString().trim()
                val itemQuantity = quantity.text.toString().toIntOrNull() ?: 0
                val itemPrice = price.text.toString().trim().toDoubleOrNull()
                if (itemName.isBlank()) {
                    name.error = "Item name is required"
                    return@setOnClickListener
                }
                if (itemQuantity <= 0) {
                    quantity.error = "Enter a quantity greater than zero"
                    return@setOnClickListener
                }
                if (itemPrice == null || !itemPrice.isFinite() || itemPrice < 0.0) {
                    price.error = "Enter a valid unit price (0 or greater)"
                    toast("Unit price is required. Description can be left empty.")
                    return@setOnClickListener
                }
                val selectedCategory = category.selectedItem?.toString() ?: "Custom Devices"
                try {
                    val product = if (saveToInventory.isChecked) {
                        // addCustom accepts an empty description and persists it as an empty string.
                        db.addCustom(selectedCategory, itemName, "", itemDescription, itemPrice)
                    } else {
                        Product(0, "Custom", "Invoice Item", itemName, "ONE-OFF-${System.currentTimeMillis()}",
                            "N/A", "N/A", "N/A", "N/A", itemDescription, 0.0, itemPrice, "")
                    }
                    lines.add(InvoiceLine(product, itemQuantity, itemPrice))
                    dialog.dismiss()
                    onAdded()
                    toast(if (saveToInventory.isChecked) "Added to invoice and inventory" else "Added to this invoice")
                } catch (e: Exception) {
                    toast("Could not save custom item: ${e.message ?: "Please try again"}")
                }
            }
        }
        dialog.show()
    }

    private fun addLineDialog(p: Product, onDone: () -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 8, 20, 0) }
        box.addView(text(invoiceProductLabel(p), 14f, navy, true))
        val qty = field("Quantity", "1", android.text.InputType.TYPE_CLASS_NUMBER)
        val price = field("Unit selling price (KWD)", p.retail?.takeIf { it > 0 }?.toString().orEmpty(), android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        box.addView(qty); box.addView(price)
        val dialog = AlertDialog.Builder(this).setTitle("Add invoice item").setView(box)
            .setPositiveButton("Add", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val q = qty.text.toString().toIntOrNull() ?: 0
                val priceText = price.text.toString().trim()
                val pr = priceText.toDoubleOrNull()
                if (q <= 0 || pr == null || !pr.isFinite() || pr < 0.0) {
                    toast("Enter a valid quantity and unit price before adding this item")
                } else {
                    lines.add(InvoiceLine(p, q, pr))
                    dialog.dismiss()
                    onDone()
                }
            }
        }
        dialog.show()
    }

    private fun editLineDialog(line: InvoiceLine, onDone: () -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20,8,20,0) }
        val qty = field("Quantity", line.qty.toString(), android.text.InputType.TYPE_CLASS_NUMBER)
        val price = field("Unit price", line.price.toString(), android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        box.addView(qty); box.addView(price)
        val dialog = AlertDialog.Builder(this).setTitle("Edit invoice item").setView(box)
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val quantity = qty.text.toString().toIntOrNull() ?: 0
                val unitPrice = price.text.toString().trim().toDoubleOrNull()
                if (quantity <= 0 || unitPrice == null || !unitPrice.isFinite() || unitPrice < 0.0) {
                    toast("Enter a valid quantity and unit price")
                } else {
                    line.qty = quantity
                    line.price = unitPrice
                    dialog.dismiss()
                    onDone()
                }
            }
        }
        dialog.show()
    }


    private fun invoiceProductLabel(product: Product): String {
        val model = product.model.trim()
        return if (model.isNotEmpty() && !model.equals("N/A", true) && !isInternalInvoiceModel(product, model)) {
            "${product.name} ($model)"
        } else product.name
    }

    private fun isInternalInvoiceModel(product: Product, model: String = product.model.trim()): Boolean =
        product.brand.equals("Custom", true) &&
            (model.startsWith("CUSTOM-", true) || model.startsWith("ONE-OFF-", true))

    private fun invoiceProductDetails(product: Product): String = buildList {
        if (!product.brand.equals("Custom", true) && product.brand.isNotBlank()) add(product.brand)
        val model = product.model.trim()
        if (model.isNotBlank() && !model.equals("N/A", true) && !isInternalInvoiceModel(product, model)) add(model)
    }.joinToString("  •  ")

    private fun containsArabic(text: String): Boolean = text.any { character ->
        Character.UnicodeBlock.of(character)?.toString()?.startsWith("ARABIC") == true
    }

    private fun drawInvoiceText(
        canvas: Canvas,
        text: String,
        left: Float,
        right: Float,
        baseline: Float,
        paint: Paint,
        alignment: Layout.Alignment? = null
    ) {
        if (text.isEmpty() || right <= left) return
        val rtl = containsArabic(text)
        val resolvedAlignment = alignment ?: if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
        if (!rtl) {
            val measuredWidth = paint.measureText(text)
            val x = when (resolvedAlignment) {
                Layout.Alignment.ALIGN_CENTER -> left + (right - left - measuredWidth) / 2f
                Layout.Alignment.ALIGN_OPPOSITE -> right - measuredWidth
                else -> left
            }
            canvas.drawText(text, x, baseline, paint)
            return
        }
        val textPaint = TextPaint(paint)
        val layout = StaticLayout.Builder.obtain(
            text, 0, text.length, textPaint, (right - left).toInt().coerceAtLeast(1)
        ).setAlignment(resolvedAlignment)
            .setTextDirection(TextDirectionHeuristics.RTL)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate(left, baseline - layout.getLineBaseline(0))
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Draws an optional PNG from res/drawable-nodpi. Resource lookup is by name so
     * the project still compiles before the optional artwork files are added.
     * PNG pixels are drawn without tinting, preserving their original RGBA colours.
     */
    private fun drawInvoicePngIcon(
        canvas: Canvas,
        resourceName: String,
        centerX: Float,
        centerY: Float,
        width: Float,
        height: Float
    ) {
        val resourceId = resources.getIdentifier(resourceName, "drawable", packageName)
        if (resourceId == 0) return

        val bitmap = BitmapFactory.decodeResource(resources, resourceId) ?: return
        try {
            val destination = android.graphics.RectF(
                centerX - width / 2f,
                centerY - height / 2f,
                centerX + width / 2f,
                centerY + height / 2f
            )
            val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                isFilterBitmap = true
                isDither = true
            }
            canvas.drawBitmap(bitmap, null, destination, bitmapPaint)
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawInvoiceNetworkBackground(canvas: Canvas, pageWidth: Float, pageHeight: Float) {
        val networkLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(24, 64, 155, 215)
            strokeWidth = 0.65f
        }
        val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(34, 51, 145, 210)
            style = Paint.Style.FILL
        }
        val nodes = listOf(
            // Upper-right edge cluster, matching the original invoice reference.
            listOf(.43f to .00f, .56f to .035f, .68f to .00f, .81f to .055f, .94f to .015f,
                .51f to .13f, .64f to .16f, .77f to .12f, .90f to .19f, 1.00f to .22f,
                .59f to .27f, .73f to .25f, .86f to .32f, 1.00f to .37f),
            // Lower-left edge cluster.
            listOf(.00f to .48f, .13f to .53f, .26f to .49f, .39f to .57f, .03f to .65f,
                .17f to .68f, .31f to .72f, .43f to .80f, .00f to .83f, .15f to .90f,
                .30f to .89f, .43f to .98f)
        )
        nodes.forEach { cluster ->
            val points = cluster.map { (x, y) -> x * pageWidth to y * pageHeight }
            points.forEachIndexed { index, (x, y) ->
                if (index + 1 < points.size) canvas.drawLine(x, y, points[index + 1].first, points[index + 1].second, networkLine)
                if (index + 2 < points.size) canvas.drawLine(x, y, points[index + 2].first, points[index + 2].second, networkLine)
                canvas.drawCircle(x, y, 2.4f, nodePaint)
            }
        }
    }

    private fun drawInvoiceLogoWatermark(canvas: Canvas, pageWidth: Float) {
        try {
            val decodedLogo = BitmapFactory.decodeResource(resources, R.drawable.alnajma_logo) ?: return
            val logo = decodedLogo.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
            decodedLogo.recycle()
            val pixels = IntArray(logo.width * logo.height)
            logo.getPixels(pixels, 0, logo.width, 0, 0, logo.width, logo.height)
            for (index in pixels.indices) {
                val pixel = pixels[index]
                val red = Color.red(pixel)
                val green = Color.green(pixel)
                val blueChannel = Color.blue(pixel)
                val brightest = maxOf(red, green, blueChannel)
                val darkest = minOf(red, green, blueChannel)
                if (darkest > 248 && brightest - darkest < 12) {
                    pixels[index] = Color.TRANSPARENT
                } else {
                    pixels[index] = Color.argb(32, red, green, blueChannel)
                }
            }
            logo.setPixels(pixels, 0, logo.width, 0, 0, logo.width, logo.height)
            val width = 340f
            val height = width * logo.height / logo.width
            val left = (pageWidth - width) / 2f
            val top = 330f
            canvas.drawBitmap(logo, null,
                android.graphics.RectF(left, top, left + width, top + height),
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            logo.recycle()
        } catch (_: Exception) {}
    }

    private fun exportPdf(saveRecord: Boolean = true) {
        if (lines.isEmpty()) { toast("Add at least one product first"); return }
        if (lines.any { it.qty <= 0 || !it.price.isFinite() || it.price < 0.0 }) {
            toast("Every invoice item needs a valid quantity and unit price")
            return
        }

        val doc = PdfDocument()
        val pageWidth = 595
        val pageHeight = 930 // Taller portrait page; keep the same width.
        val designWidth = 1089f
        val scale = pageWidth / designWidth
        // Keep every page to 10 items so the table has consistent, readable spacing.
        val itemsPerPage = 10
        val pageItems = lines.chunked(itemsPerPage)
        // Track the real starting item number for each page.
        val pageOffsets = pageItems.indices.map { pageIndex ->
            pageItems.take(pageIndex).sumOf { it.size }
        }
        val navy = Color.rgb(3, 25, 61)
        val deepNavy = Color.rgb(2, 18, 45)
        val cyan = Color.rgb(0, 190, 239)
        val ink = Color.rgb(8, 35, 83)
        val grid = Color.rgb(151, 165, 184)
        val pale = Color.rgb(247, 250, 253)

        fun textPaint(size: Float, color: Int = ink, bold: Boolean = false): Paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size
                this.color = color
                typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD)
                    else Typeface.create("sans-serif", Typeface.NORMAL)
            }
        fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        fun stroke(color: Int, width: Float = 2f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = width
        }
        fun rounded(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int) {
            canvas.drawRoundRect(l, t, r, b, radius, radius, fill(color))
        }
        fun bilingual(
            canvas: Canvas,
            en: String,
            ar: String,
            left: Float,
            right: Float,
            y: Float,
            size: Float = 22f,
            bold: Boolean = false,
            color: Int = ink
        ) {
            drawInvoiceText(
                canvas, en, left, right, y,
                textPaint(size, color, bold),
                Layout.Alignment.ALIGN_CENTER
            )

            drawInvoiceText(
                canvas, ar, left, right, y + 27f,
                textPaint(size, color, bold),
                Layout.Alignment.ALIGN_CENTER
            )
        }

        // Draw monetary values with a small visual gap around the decimal point.
        // The underlying value remains the standard 3-decimal KWD string.
        fun drawMoneyText(
            canvas: Canvas,
            value: String,
            left: Float,
            right: Float,
            baseline: Float,
            paint: Paint,
            alignment: Layout.Alignment = Layout.Alignment.ALIGN_CENTER
        ) {
            val decimalIndex = value.lastIndexOf('.')
            if (decimalIndex <= 0 || decimalIndex == value.lastIndex) {
                drawInvoiceText(canvas, value, left, right, baseline, paint, alignment)
                return
            }
            val whole = value.substring(0, decimalIndex)
            val fraction = value.substring(decimalIndex + 1)
            val gap = 3.5f
            val wholeWidth = paint.measureText(whole)
            val dotWidth = paint.measureText(".")
            val fractionWidth = paint.measureText(fraction)
            val totalWidth = wholeWidth + gap + dotWidth + gap + fractionWidth
            val startX = when (alignment) {
                Layout.Alignment.ALIGN_CENTER -> left + (right - left - totalWidth) / 2f
                Layout.Alignment.ALIGN_OPPOSITE -> right - totalWidth
                else -> left
            }
            canvas.drawText(whole, startX, baseline, paint)
            val dotX = startX + wholeWidth + gap
            canvas.drawText(".", dotX, baseline, paint)
            canvas.drawText(fraction, dotX + dotWidth + gap, baseline, paint)
        }

        fun drawHeader(
            canvas: Canvas,
            logo: android.graphics.Bitmap?,
            wordmark: android.graphics.Bitmap?
        ) {
            // Dark navy header background
            canvas.drawRect(
                0f, 0f, designWidth, 340f,
                fill(deepNavy)
            )

            // LEFT: Main AL NAJMA emblem
            if (logo != null) {
                val logoHeight = 295f
                val logoWidth = logoHeight * logo.width / logo.height

                val destination = android.graphics.RectF(
                    -15f,
                    -15f,
                    -15f + logoWidth,
                    -15f + logoHeight
                )

                canvas.drawBitmap(
                    logo,
                    null,
                    destination,
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
            }

            // RIGHT: Complete branding banner
            if (wordmark != null) {
                val bannerWidth = 600f
                val bannerHeight =
                    bannerWidth * wordmark.height / wordmark.width

                val left = 460f
                val top = (260f - bannerHeight) / 2f + 43f

                val destination = android.graphics.RectF(
                    left,
                    top,
                    left + bannerWidth,
                    top + bannerHeight
                )

                canvas.drawBitmap(
                    wordmark,
                    null,
                    destination,
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                )
            }

            // Centered branch/location label, positioned just above the curved divider.
            val jahraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 14f
                color = Color.rgb(155, 185, 215)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }

            val jahraArabicPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 18f
                color = Color.rgb(155, 185, 215)
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }

            canvas.drawText(
                "AL JAHRA, KUWAIT",
                designWidth / 2f,
                300f,
                jahraPaint
            )

            canvas.drawText(
                "الجهراء، الكويت",
                designWidth / 2f,
                320f,
                jahraArabicPaint
            )

            // Existing cyan and white curved divider
            val curve = android.graphics.Path().apply {
                moveTo(0f, 270f)
                quadTo(545f, 405f, designWidth, 270f)
                lineTo(designWidth, 310f)
                quadTo(545f, 438f, 0f, 310f)
                close()
            }

            canvas.drawPath(curve, fill(cyan))

            val inner = android.graphics.Path().apply {
                moveTo(0f, 280f)
                quadTo(545f, 408f, designWidth, 280f)
                lineTo(designWidth, 306f)
                quadTo(545f, 432f, 0f, 306f)
                close()
            }

            canvas.drawPath(inner, fill(Color.WHITE))
        }

        fun drawCustomerSection(canvas: Canvas) {
            val titlePath = android.graphics.Path().apply {
                moveTo(285f, 360f); lineTo(804f, 360f); lineTo(770f, 418f)
                lineTo(319f, 418f); close()
            }
            canvas.drawPath(titlePath, fill(navy))
            drawInvoiceText(canvas, "INVOICE", 300f, 520f, 402f, textPaint(39f, Color.WHITE, true), Layout.Alignment.ALIGN_CENTER)
            drawInvoiceText(canvas, "فاتورة", 560f, 785f, 402f, textPaint(39f, Color.WHITE, true), Layout.Alignment.ALIGN_CENTER)
            canvas.drawLine(38f, 392f, 274f, 392f, stroke(cyan, 4f))
            canvas.drawLine(815f, 392f, 1050f, 392f, stroke(cyan, 4f))
            canvas.drawCircle(275f, 392f, 7f, fill(cyan))
            canvas.drawCircle(814f, 392f, 7f, fill(cyan))

            rounded(canvas, 34f, 435f, 1055f, 640f, 25f, Color.WHITE)
            rounded(canvas, 34f, 435f, 1055f, 488f, 22f, navy)
            drawInvoiceText(canvas, "Customer Details", 64f, 470f, 471f, textPaint(27f, Color.WHITE, true))
            drawInvoiceText(canvas, "بيانات العميل", 820f, 1025f, 471f, textPaint(27f, Color.WHITE, true), Layout.Alignment.ALIGN_OPPOSITE)
            canvas.drawRoundRect(34f, 435f, 1055f, 640f, 25f, 25f, stroke(ink, 2.5f))
            canvas.drawLine(575f, 488f, 575f, 620f, stroke(ink, 2f))

            val leftRows = listOf(
                Triple("Customer Name:", "اسم العميل:", 520f),
                Triple("Phone Number:", "رقم الهاتف:", 575f),
                Triple("Address:", "العنوان:", 615f)
            )
            leftRows.forEach { (en, ar, y) ->
                drawInvoiceText(canvas, en, 62f, 230f, y, textPaint(21f, ink, true))
                canvas.drawLine(235f, y + 5f, 420f, y + 5f, stroke(grid, 1.8f))
                drawInvoiceText(canvas, ar, 435f, 545f, y, textPaint(21f, ink, true), Layout.Alignment.ALIGN_OPPOSITE)
            }
            val invoiceNo = currentInvoiceNo.ifBlank { "AN-" + System.currentTimeMillis().toString().takeLast(6) }
            val rightRows = listOf(
                Triple("Invoice No:", "رقم الفاتورة:", 520f),
                Triple("Invoice Date:", "تاريخ الفاتورة:", 575f)
            )
            rightRows.forEachIndexed { i, row ->
                val (en, ar, y) = row
                drawInvoiceText(canvas, en, 600f, 735f, y, textPaint(21f, ink, true))
                val lineStart = 740f
                val lineEnd = 890f
                canvas.drawLine(lineStart, y + 5f, lineEnd, y + 5f, stroke(grid, 1.8f))
                drawInvoiceText(canvas, ar, 900f, 1030f, y, textPaint(21f, ink, true), Layout.Alignment.ALIGN_OPPOSITE)
                val v = if (i == 0) invoiceNo else invoiceDate
                drawInvoiceText(canvas, v, lineStart, lineEnd, y - 1f, textPaint(19f, ink), Layout.Alignment.ALIGN_CENTER)
            }
            drawInvoiceText(canvas, customer, 235f, 420f, 520f, textPaint(18f, ink), Layout.Alignment.ALIGN_CENTER)
            drawInvoiceText(canvas, customerPhone, 235f, 420f, 575f, textPaint(18f, ink), Layout.Alignment.ALIGN_CENTER)
            drawInvoiceText(canvas, customerAddress, 235f, 420f, 615f, textPaint(18f, ink), Layout.Alignment.ALIGN_CENTER)
        }

        fun drawTable(
            canvas: Canvas,
            pageItemsNow: List<InvoiceLine>,
            pageOffset: Int,
            tableTop: Float,
            showHeader: Boolean
        ): Float {
            val x = floatArrayOf(36f, 127f, 580f, 692f, 890f, 1053f)
            // Use the same row height on every page so the table reads as one
            // continuous table rather than changing density after a page break.
            val headerH = if (showHeader) 60f else 0f
            val rowH = 35f
            val displayedRowCount = maxOf(10, pageItemsNow.size)
            //val displayedRowCount = maxOf(10, pageItemsNow.size)
            //val displayedRowCount = pageItemsNow.size
            val tableBottom = tableTop + headerH + rowH * displayedRowCount

            rounded(canvas, x[0], tableTop, x.last(), tableBottom, 20f, Color.WHITE)
            if (showHeader) {
                rounded(canvas, x[0], tableTop, x.last(), tableTop + headerH, 18f, navy)
                val headers = listOf(
                    "No." to "م",
                    "Description" to "الوصف",
                    "Qty" to "الكمية",
                    "Unit Price (KWD)" to "سعر الوحدة (د.ك)",
                    "Total (KWD)" to "الإجمالي (د.ك)"
                )
                headers.forEachIndexed { i, pair ->
                    bilingual(
                        canvas,
                        pair.first,
                        pair.second,
                        x[i] + 4f,
                        x[i + 1] - 4f,
                        tableTop + 24f,
                        18f,
                        true,
                        Color.WHITE
                    )
                }
            }

            for (r in 0 until displayedRowCount) {
                val y1 = tableTop + headerH + r * rowH
                val y2 = y1 + rowH
                if (r % 2 == 1) canvas.drawRect(x[0], y1, x.last(), y2, fill(pale))
                canvas.drawLine(x[0], y2, x.last(), y2, stroke(grid, 1.5f))

                val baseline = y1 + 23f
                // Draw item values only for real invoice lines. Remaining rows are
                // intentionally blank so every page keeps a consistent 10-row table.
                if (r < pageItemsNow.size) {
                    val item = pageItemsNow[r]
                    drawInvoiceText(canvas, (pageOffset + r + 1).toString(), x[0], x[1], baseline,
                        textPaint(17f, ink, true), Layout.Alignment.ALIGN_CENTER)
                    drawInvoiceText(canvas, item.product.name, x[1] + 12f, x[2] - 8f,
                        y1 + 24f, textPaint(18f, ink, true))
                    drawInvoiceText(canvas, item.qty.toString(), x[2], x[3], baseline,
                        textPaint(19f, ink, true), Layout.Alignment.ALIGN_CENTER)
                    drawMoneyText(canvas, money(item.price), x[3] + 5f, x[4] - 5f, baseline,
                        textPaint(18f, ink, true), Layout.Alignment.ALIGN_CENTER)
                    drawMoneyText(canvas, money(item.qty * item.price), x[4] + 5f, x[5] - 5f, baseline,
                        textPaint(18f, ink, true), Layout.Alignment.ALIGN_CENTER)
                }
            }
            for (i in x.indices) canvas.drawLine(x[i], tableTop, x[i], tableBottom, stroke(grid, 1.6f))
            // Keep the outer border the same visual weight as the normal table grid.
            canvas.drawRoundRect(x[0], tableTop, x.last(), tableBottom, 20f, 20f, stroke(grid, 1.5f))
            return tableBottom
        }

        fun drawTotalsAndSignatures(canvas: Canvas) {
            val subtotal = lines.sumOf { it.qty * it.price }
            val service = serviceCharge.coerceAtLeast(0.0)
            val gross = subtotal + service
            val discount = gross * discountPercent / 100.0
            val grand = gross - discount
            val x1 = 430f
            val x2 = 1054f
            val top = 1080f
            val rowH = 35f
            rounded(canvas, x1, top, x2, top + rowH * 4f, 24f, Color.WHITE)
            val rows = listOf(
                Triple("Subtotal:", "المجموع الفرعي:", currency + " " + money(subtotal)),
                Triple("Service Charge:", "رسوم الخدمة:", currency + " " + money(service)),
                Triple("Discount:", "الخصم:", currency + " " + money(discount)),
                Triple("Grand Total:", "الإجمالي الكلي:", currency + " " + money(grand))
            )
            rows.forEachIndexed { i, row ->
                val y = top + i * rowH
                if (i == 3) rounded(canvas, x1, y, x2, y + rowH, 18f, navy)
                else if (i > 0) canvas.drawLine(x1 + 2f, y, x2 - 2f, y, stroke(grid, 1.2f))
                val color = if (i == 3) Color.WHITE else ink
                drawInvoiceText(canvas, row.first, x1 + 22f, x1 + 190f, y + 31f,
                    textPaint(if (i == 3) 25f else 21f, color, true))
                drawInvoiceText(canvas, row.second, x1 + 195f, x1 + 405f,
                    y + if (i == 3) 25f else 31f,
                    textPaint(if (i == 3) 23f else 20f, color, true),
                    Layout.Alignment.ALIGN_CENTER)
                drawMoneyText(canvas, row.third, x1 + 410f, x2 - 15f, y + 31f,
                    textPaint(if (i == 3) 25f else 21f, color, true), Layout.Alignment.ALIGN_OPPOSITE)
            }
            canvas.drawRoundRect(x1, top, x2, top + rowH * 4f, 24f, 24f, stroke(ink, 2.5f))
            canvas.drawLine(95f, 1255f, 465f, 1255f, stroke(ink, 2.2f))
            canvas.drawLine(625f, 1255f, 995f, 1255f, stroke(ink, 2.2f))
            bilingual(canvas, "Customer Signature", "توقيع العميل", 95f, 465f, 1280f, 19f, true)
            bilingual(canvas, "Authorized Signature", "توقيع المفوض", 625f, 995f, 1280f, 19f, true)
        }

        fun drawFooter(canvas: Canvas) {
            // Taller navy footer. The curved top sits below the signature captions.
            val wave = android.graphics.Path().apply {
                moveTo(0f, 1410f)
                quadTo(545f, 1360f, designWidth, 1410f)
                lineTo(designWidth, 1580f)
                lineTo(0f, 1580f)
                close()
            }
            canvas.drawPath(wave, fill(deepNavy))

            val cyanWave = android.graphics.Path().apply {
                moveTo(0f, 1410f)
                quadTo(545f, 1360f, designWidth, 1410f)
                lineTo(designWidth, 1418f)
                quadTo(545f, 1368f, 0f, 1418f)
                close()
            }
            canvas.drawPath(cyanWave, fill(cyan))

            val labels = listOf(
                "Networking" to "الشبكات",
                "SMATV" to "مركزي",
                "Intercom" to "إنتركم",
                "CCTV" to "كامير"
            )
            val centers = floatArrayOf(215f, 435f, 655f, 875f)

            labels.forEachIndexed { i, pair ->
                // Both language labels are inside the navy area and well above the phones.
                bilingual(
                    canvas,
                    pair.first,
                    pair.second,
                    centers[i] - 95f,
                    centers[i] + 95f,
                    1435f,
                    21f,
                    true,
                    Color.WHITE
                )

                if (i < labels.lastIndex) {
                    canvas.drawLine(
                        centers[i] + 110f,
                        1415f,
                        centers[i] + 110f,
                        1490f,
                        stroke(cyan, 2.2f)
                    )
                }
            }

            // Phone numbers have their own clear row below all service labels.
            drawInvoiceText(
                canvas,
                "+96566679720   |   +96566995128",
                120f,
                970f,
                1550f,
                textPaint(34f, Color.WHITE, true),
                Layout.Alignment.ALIGN_CENTER
            )
        }

        val logo = BitmapFactory.decodeResource(resources, R.drawable.alnajma_logo)
        val wordmark = BitmapFactory.decodeResource(resources, R.drawable.alnajma_invoice_wordmark)
        try {
            pageItems.forEachIndexed { pageIndex, itemsForPage ->
                val isFirstPage = pageIndex == 0
                val isFinalPage = pageIndex == pageItems.lastIndex

                // Use the same design coordinates on every page, but size
                // non-final pages to the content they actually contain.
                // This removes the large unused white area before the next page.
                val tableTop = if (isFirstPage) 660f else 0f
                val showHeader = isFirstPage
                val headerHeight = if (showHeader) 60f else 0f
                val rowHeight = 35f
                val tableBottomDesign =
                    tableTop + headerHeight + rowHeight * maxOf(10, itemsForPage.size)

                // Non-final pages end just below the final row, minimizing the
                // apparent gap between the end of one table segment and the next.
                // The final page stays full-height for totals, signatures and footer.
                val pageHeightForThisPage = if (isFinalPage) {
                    pageHeight
                } else {
                    // End the page at the table boundary, allowing only enough
                    // room for the thick separator stroke to remain visible.
                    kotlin.math.ceil((tableBottomDesign + 2.25f) * scale).toInt()
                }

                val page = doc.startPage(
                    PdfDocument.PageInfo.Builder(
                        pageWidth,
                        pageHeightForThisPage,
                        pageIndex + 1
                    ).create()
                )

                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                canvas.save()
                canvas.scale(scale, scale)

                // Branding and customer details appear only on the first page.
                if (pageIndex == 0) {
                    drawHeader(canvas, logo, wordmark)
                    drawCustomerSection(canvas)
                }

                // Continuation pages start near the top and contain item rows only.
                val tableBottom = drawTable(
                    canvas,
                    itemsForPage,
                    pageOffsets[pageIndex],
                    tableTop,
                    showHeader = showHeader
                )


// Draw totals/signatures immediately after the final table.
                // Anchor the footer independently to the bottom of the PDF page.
                if (pageIndex == pageItems.lastIndex) {
                    // Leave approximately 2–3 physical pixels between the table and totals.
                    // Design coordinates are scaled by 595 / 1089, so 5 design units
                    // render as about 2.7 PDF pixels.
                    val totalsShift = (tableBottom + 5f) - 1080f

                    // Move totals and signatures as one group, preserving their spacing.
                    canvas.save()
                    canvas.translate(0f, totalsShift)
                    drawTotalsAndSignatures(canvas)
                    canvas.restore()

                    // The design coordinates are scaled to pageWidth. Calculate the
                    // usable page height in design units and place the footer 20 units
                    // above the physical page edge, regardless of which page is final.
                    val pageDesignHeight = pageHeight.toFloat() / scale
                    val footerShift = pageDesignHeight - 1580f - 20f
                    canvas.save()
                    canvas.translate(0f, footerShift)
                    drawFooter(canvas)
                    canvas.restore()
                }

                canvas.restore()
                doc.finishPage(page)
            }
        } catch (e: Exception) {
            doc.close()
            logo?.recycle()
            wordmark?.recycle()
            toast("Could not generate invoice PDF: " + e.message)
            return
        }
        logo?.recycle()
        wordmark?.recycle()

        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val safeCustomer = customer.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
            .ifBlank { "Customer" }
        val safeInvoiceNo = currentInvoiceNo.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .ifBlank { "Invoice" }
        val file = File(dir, safeCustomer + "_" + safeInvoiceNo + ".pdf")
        try {
            FileOutputStream(file).use { doc.writeTo(it) }
            doc.close()
            if (saveRecord) {
                val existingId = editingInvoiceId
                if (existingId == null) {
                    editingInvoiceId = db.saveInvoice(currentInvoiceNo, customer, invoiceDate, customerPhone,
                        customerAddress, phone1, phone2, currency, lines, serviceCharge, discountPercent, file.absolutePath)
                } else {
                    db.updateInvoice(existingId, currentInvoiceNo, customer, invoiceDate, customerPhone,
                        customerAddress, phone1, phone2, currency, lines, serviceCharge, discountPercent, file.absolutePath)
                }
            }
            showInvoicePreview(file, false)
        } catch (e: Exception) {
            doc.close()
            toast("Could not save invoice PDF: " + e.message)
        }
    }

    private fun showInvoicePreview(file: File, arabic: Boolean = false) {
        try {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(descriptor)
            val pages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val previewBitmaps = mutableListOf<android.graphics.Bitmap>()
            for (pageIndex in 0 until renderer.pageCount) {
                val page = renderer.openPage(pageIndex)
                val scale = 2
                val preview = android.graphics.Bitmap.createBitmap(
                    page.width * scale, page.height * scale, android.graphics.Bitmap.Config.ARGB_8888
                )
                previewBitmaps += preview
                page.render(preview, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                val image = ImageView(this).apply {
                    setImageBitmap(preview)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                pages.addView(image, LinearLayout.LayoutParams(-1, -2))
                if (pageIndex < renderer.pageCount - 1) {
                    // Keep the scrolling preview visually continuous between pages.
                    pages.addView(View(this), LinearLayout.LayoutParams(-1, dp(1)))
                }
            }
            renderer.close()
            descriptor.close()

            val scroll = ScrollView(this).apply {
                setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(pages, FrameLayout.LayoutParams(-1, -2))
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle(if (arabic) "معاينة الفاتورة" else "Invoice preview")
                .setView(scroll)
                .setPositiveButton("Share PDF") { _, _ -> sharePdf(file) }
                .setNegativeButton("Close", null)
                .create()
            dialog.setOnDismissListener {
                for (childIndex in 0 until pages.childCount) {
                    (pages.getChildAt(childIndex) as? ImageView)?.setImageDrawable(null)
                }
                previewBitmaps.forEach { it.recycle() }
            }
            dialog.show()
        } catch (e: Exception) {
            toast("Invoice saved, but preview could not be opened: ${e.message}")
            sharePdf(file)
        }
    }

    private fun sharePdf(file: File) {
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"; putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "AL Najma quotation / invoice")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share AL Najma PDF"))
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == installPermissionRequest) {
            if (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()) {
                verifiedUpdateFile?.let { launchPackageInstaller(it) }
            } else {
                showUpdateStatus("Installation permission was not granted. The update was not installed.")
            }
            return
        }
        if (requestCode == installApkRequest) {
            when (resultCode) {
                RESULT_OK -> {
                    verifiedUpdateFile?.delete()
                    verifiedUpdateFile = null
                    availableRelease = null
                    showUpdateStatus("Update installed successfully.")
                    toast("AL NAJMA update installed")
                }
                RESULT_CANCELED -> showUpdateStatus("Installation was cancelled. The downloaded update is ready to install.")
                else -> showUpdateStatus("Installation failed. Your current app version and data are unchanged.")
            }
            return
        }
        if (requestCode == backupExportRequest) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) startBackup(uri)
            else showBackupStatus(if (isArabicUi()) "تم إلغاء النسخ الاحتياطي." else "Backup cancelled.")
            return
        }
        if (requestCode == backupImportRequest) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) restoreFromDocument(uri)
            else showBackupStatus(if (isArabicUi()) "تم إلغاء اختيار النسخة." else "Restore selection cancelled.")
            return
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            when (requestCode) {
                importCatalogueRequest -> {
                    val json = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: error("Could not read the selected catalogue file.")
                    val (added, updated) = db.importCatalogueJson(json)
                    saveCatalogueSyncTime()
                    toast("Catalogue merged: $added added, $updated updated.")
                    showCatalogues()
                }
                exportCatalogueRequest -> {
                    contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { it.write(db.exportCatalogueJson()) }
                        ?: error("Could not write the selected catalogue file.")
                    saveCatalogueSyncTime()
                    toast("Catalogue exported. Move this JSON file to another AL Najma device to sync it.")
                    showCatalogues()
                }
            }
        } catch (e: Exception) {
            AlertDialog.Builder(this).setTitle("Catalogue sync failed")
                .setMessage(e.localizedMessage ?: "The selected file could not be processed.")
                .setPositiveButton("OK", null).show()
        }
    }

    private fun saveCatalogueSyncTime() {
        getSharedPreferences("catalogue_sync", MODE_PRIVATE).edit()
            .putLong("last_sync", System.currentTimeMillis()).apply()
    }

    private fun pickCatalogueToImport() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
        }, importCatalogueRequest)
    }

    private fun pickCatalogueExportLocation() {
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "al_najma_catalogue.json")
        }, exportCatalogueRequest)
    }

    private fun showCatalogues() {
        base("Catalogue Manager")
        val intro = card()
        intro.addView(text("Sync catalogues across AL Najma devices", 17f, navy, true))
        intro.addView(text("Export your complete inventory as JSON, then open that file on another device to merge products, descriptions, source links, and KWD prices. Choose a shared Drive folder or transfer the file between devices.", 12f, muted))
        addCard(intro)
        val sync = card()
        sync.addView(text("Catalogue file sync", 17f, navy, true))
        sync.addView(button("Export catalogue JSON") { pickCatalogueExportLocation() })
        sync.addView(button("Import / merge catalogue JSON") { pickCatalogueToImport() })
        sync.addView(text("Imports merge by brand and model. Matching entries update their details and prices; items missing from the file stay in inventory.", 12f, muted))
        addCard(sync)
        val bundled = card()
        bundled.addView(text("Bundled catalogue update", 17f, navy, true))
        bundled.addView(text("Refresh the products included with this app build. This does not automatically download manufacturer catalogues.", 12f, muted))
        bundled.addView(button("Refresh bundled products") {
            val result = db.importDemo(this)
            saveCatalogueSyncTime()
            toast(result)
            showCatalogues()
        })
        bundled.addView(button("View offline inventory") { showInventory() })
        addCard(bundled)
        val status = card()
        status.addView(text("Local catalogue status", 15f, navy, true))
        status.addView(text("${db.count()} products stored locally", 13f, muted))
        val lastSync = getSharedPreferences("catalogue_sync", MODE_PRIVATE).getLong("last_sync", 0L)
        val lastSyncText = if (lastSync == 0L) "No file sync yet" else
            "Last sync: ${SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(lastSync))}"
        status.addView(text(lastSyncText, 11f, muted))
        addCard(status)
    }

    private fun money(v: Double) = String.format(Locale.US, "%.3f", v)
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
