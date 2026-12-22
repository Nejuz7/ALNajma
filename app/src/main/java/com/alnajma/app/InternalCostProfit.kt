package com.alnajma.app

import android.app.AlertDialog
import android.content.ContentValues
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** Internal-only cost and profit tools. This class never participates in customer PDF generation. */
internal object InternalCostProfitUi {
    private data class ItemCostRow(
        val id: Long,
        val name: String,
        val model: String,
        val quantity: Int,
        val sellingPrice: Double,
        val purchaseCost: Double?
    )

    private data class ExpenseDraft(
        var description: String,
        var amount: Double
    )

    fun show(activity: MainActivity, db: ProductDb, invoice: SavedInvoice, onSaved: () -> Unit) {
        val rows = loadItemRows(db, invoice.id)
        val expenses = loadExpenses(db, invoice.id).toMutableList()
        val costInputs = linkedMapOf<Long, EditText>()
        val expenseInputs = mutableListOf<Pair<EditText, EditText>>()
        val navy = Color.rgb(5, 20, 42)
        val cyan = Color.rgb(0, 190, 245)
        val muted = Color.rgb(105, 125, 148)

        fun label(value: String, size: Float = 13f, bold: Boolean = false): TextView =
            TextView(activity).apply {
                text = value
                textSize = size
                setTextColor(if (bold) navy else muted)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(activity, 4), 0, dp(activity, 4))
            }

        fun amountField(hint: String, value: String = ""): EditText = EditText(activity).apply {
            this.hint = hint
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(value)
            textSize = 14f
            setTextColor(navy)
            setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 7))
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 12))
        }
        val scroll = ScrollView(activity)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(activity, 520)))

        body.addView(label("${invoice.invoiceNo}  •  ${invoice.customer}", 16f, true))
        body.addView(label("Internal business figures only. These values are not included in customer invoices or shared PDFs."))
        body.addView(label("PRODUCT PURCHASE COSTS", 14f, true).apply { setTextColor(cyan) })

        rows.forEach { row ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                setBackgroundColor(Color.rgb(241, 246, 251))
            }
            card.addView(label(row.name + if (row.model.isBlank()) "" else "  •  ${row.model}", 14f, true))
            card.addView(label("Qty ${row.quantity}  •  Selling ${fmt(row.sellingPrice)} ${invoice.currency}"))
            val field = amountField("Purchase cost per unit", row.purchaseCost?.let(::fmt).orEmpty())
            costInputs[row.id] = field
            card.addView(field, LinearLayout.LayoutParams(-1, dp(activity, 44)))
            body.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(activity, 8) })
        }

        body.addView(label("ADDITIONAL JOB EXPENSES", 14f, true).apply { setTextColor(cyan) })
        val expenseContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        body.addView(expenseContainer)
        var refreshSummary: () -> Unit = {}

        fun addExpenseRow(description: String = "", amount: Double? = null) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val desc = EditText(activity).apply {
                hint = "Expense description"
                setSingleLine(true)
                setText(description)
                textSize = 13f
                setTextColor(navy)
            }
            val value = amountField("Amount", amount?.let(::fmt).orEmpty())
            row.addView(desc, LinearLayout.LayoutParams(0, dp(activity, 46), 1.4f))
            row.addView(value, LinearLayout.LayoutParams(0, dp(activity, 46), 1f).apply {
                leftMargin = dp(activity, 6)
            })
            val remove = Button(activity).apply {
                text = "×"
                contentDescription = "Remove expense"
                setOnClickListener {
                    expenseInputs.removeAll { it.first === desc }
                    expenseContainer.removeView(row)
                    refreshSummary()
                }
            }
            row.addView(remove, LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44)))
            expenseInputs += desc to value
            expenseContainer.addView(row)
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshSummary()
                override fun afterTextChanged(s: Editable?) = Unit
            }
            desc.addTextChangedListener(watcher)
            value.addTextChangedListener(watcher)
        }

        expenses.forEach { addExpenseRow(it.description, it.amount) }
        val addExpense = Button(activity).apply {
            text = "+ Add expense"
            isAllCaps = false
            setOnClickListener { addExpenseRow(); refreshSummary() }
        }
        body.addView(addExpense)

        val summary = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            setBackgroundColor(Color.rgb(231, 241, 250))
        }
        val summaryText = label("", 14f, true)
        summary.addView(label("PROFIT SUMMARY", 14f, true).apply { setTextColor(cyan) })
        summary.addView(summaryText)
        body.addView(summary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(activity, 12) })

        refreshSummary = {
            val knownProductCost = rows.sumOf { row ->
                val cost = costInputs[row.id]?.text?.toString()?.trim()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                cost * row.quantity
            }
            val extraCost = expenseInputs.sumOf { (_, amount) ->
                amount.text.toString().trim().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
            }
            val totalCost = knownProductCost + extraCost
            val profit = invoice.total - totalCost
            val margin = if (invoice.total > 0.0) profit / invoice.total * 100.0 else 0.0
            val missing = costInputs.values.count { it.text.isNullOrBlank() }
            summaryText.text = buildString {
                append("Revenue: ${fmt(invoice.total)} ${invoice.currency}\n")
                append("Entered product costs: ${fmt(knownProductCost)} ${invoice.currency}\n")
                append("Additional expenses: ${fmt(extraCost)} ${invoice.currency}\n")
                append("Total entered costs: ${fmt(totalCost)} ${invoice.currency}\n")
                append("Estimated gross profit: ${fmt(profit)} ${invoice.currency}\n")
                append("Profit margin: ${fmt(margin)}%")
                if (missing > 0) append("\n⚠ $missing product purchase cost(s) not entered; profit is incomplete.")
            }
        }
        costInputs.values.forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refreshSummary()
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        refreshSummary()

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Internal Cost & Profit")
            .setView(root)
            .setNegativeButton("Close", null)
            .setPositiveButton("Save internal figures", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsedCosts = mutableListOf<Pair<Long, Double?>>()
                for ((itemId, field) in costInputs) {
                    val raw = field.text.toString().trim()
                    val parsed = if (raw.isBlank()) null else raw.toDoubleOrNull()
                    if (raw.isNotBlank() && (parsed == null || !parsed.isFinite() || parsed < 0.0)) {
                        field.error = "Enter a valid non-negative cost"
                        return@setOnClickListener
                    }
                    parsedCosts += itemId to parsed
                }
                val parsedExpenses = mutableListOf<ExpenseDraft>()
                for ((description, amountField) in expenseInputs) {
                    val title = description.text.toString().trim()
                    val raw = amountField.text.toString().trim()
                    if (title.isBlank() && raw.isBlank()) continue
                    val amount = raw.toDoubleOrNull()
                    if (title.isBlank()) {
                        description.error = "Description required"
                        return@setOnClickListener
                    }
                    if (amount == null || !amount.isFinite() || amount < 0.0) {
                        amountField.error = "Enter a valid amount"
                        return@setOnClickListener
                    }
                    parsedExpenses += ExpenseDraft(title, amount)
                }
                try {
                    saveInternalFigures(db, invoice.id, parsedCosts, parsedExpenses)
                    dialog.dismiss()
                    onSaved()
                } catch (e: Exception) {
                    AlertDialog.Builder(activity)
                        .setTitle("Could not save internal figures")
                        .setMessage(e.localizedMessage ?: "Please try again.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
        dialog.show()
    }

    private fun loadItemRows(db: ProductDb, invoiceId: Long): List<ItemCostRow> {
        val result = mutableListOf<ItemCostRow>()
        val sql = """SELECT ii.id, ii.product_name, ii.model, ii.quantity, ii.unit_price,
            ic.purchase_cost_per_unit FROM invoice_items ii
            LEFT JOIN invoice_item_costs ic ON ic.invoice_item_id=ii.id
            WHERE ii.invoice_id=? ORDER BY ii.id"""
        db.readableDatabase.rawQuery(sql, arrayOf(invoiceId.toString())).use { c ->
            while (c.moveToNext()) {
                result += ItemCostRow(
                    c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(),
                    c.getInt(3), c.getDouble(4), if (c.isNull(5)) null else c.getDouble(5)
                )
            }
        }
        return result
    }

    private fun loadExpenses(db: ProductDb, invoiceId: Long): List<ExpenseDraft> {
        val result = mutableListOf<ExpenseDraft>()
        db.readableDatabase.rawQuery(
            "SELECT description, amount FROM invoice_expenses WHERE invoice_id=? ORDER BY id",
            arrayOf(invoiceId.toString())
        ).use { c -> while (c.moveToNext()) result += ExpenseDraft(c.getString(0).orEmpty(), c.getDouble(1)) }
        return result
    }

    private fun saveInternalFigures(
        db: ProductDb,
        invoiceId: Long,
        costs: List<Pair<Long, Double?>>,
        expenses: List<ExpenseDraft>
    ) {
        val database = db.writableDatabase
        database.beginTransaction()
        try {
            costs.forEach { (itemId, amount) ->
                val values = ContentValues().apply {
                    if (amount == null) putNull("purchase_cost_per_unit") else put("purchase_cost_per_unit", amount)
                    put("updated_at", System.currentTimeMillis())
                }
                database.insertWithOnConflict("invoice_item_costs", null, values.apply {
                    put("invoice_item_id", itemId)
                }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }
            database.delete("invoice_expenses", "invoice_id=?", arrayOf(invoiceId.toString()))
            expenses.forEach { expense ->
                database.insertOrThrow("invoice_expenses", null, ContentValues().apply {
                    put("invoice_id", invoiceId)
                    put("description", expense.description)
                    put("amount", expense.amount)
                    put("created_at", System.currentTimeMillis())
                })
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.3f", value)
    private fun dp(activity: MainActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}
