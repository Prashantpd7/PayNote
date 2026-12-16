package dev.quickupi

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.*
import androidx.core.widget.doAfterTextChanged
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal class ExpenseUi(
    private val activity: Activity,
    private val db: Payments,
    private val changed: () -> Unit
) {
    val api = NotionSync(activity)
    private var active = 0
    val busy get() = active > 0
    // Rows that are updating right now. Only these rows show "Working…".
    private val syncingIds = mutableSetOf<Long>()
    fun syncing(id: Long) = id in syncingIds
    private val retryHandler = Handler(Looper.getMainLooper())
    private var retryDelayMs = 5_000L
    private val retryRunnable = Runnable { syncPending() }
    internal var lastEditorDialog: AlertDialog? = null
    var historyLoading = false
        private set
    var historyError = ""
        private set
    var historyFromCache = true
        private set
    private var historyRefreshedAt = api.cachedHistoryTime()
    var notionPayments: List<Payment> = api.cachedTransactions()
        private set

    fun status() {
        val ok = api.connected
        val key = api.hasKey
        // Green only when the key, the page and the table all work.
        val color = Color.parseColor(if (ok) "#096343" else if (key) "#8A5A00" else "#A43334")
        activity.findViewById<Button>(R.id.notion).apply {
            text = when {
                ok -> "Connected"
                busy -> "Connecting…"
                key -> "Pending"
                else -> "Not connected"
            }
            setTextColor(color)
            setBackgroundResource(if (ok) R.drawable.pill_on else R.drawable.pill_off)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(color)
            isEnabled = !busy
        }
    }

    private fun <T> run(task: () -> T, done: (T) -> Unit) {
        active++
        status()
        changed()
        expenseWorker.execute {
            val result = runCatching(task)
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    status()
                    result.onSuccess(done).onFailure { message(friendly(it)) }
                    changed()
                }
            }
        }
    }
    fun message(value: String) {
        AlertDialog.Builder(activity).setMessage(value).setPositiveButton("OK",null).show().shade()
    }
    private fun box() = activity.column().apply {
        val pad = (20 * resources.displayMetrics.density).toInt()
        setPadding(pad,0,pad,0)
    }

    fun connect() {
        when {
            api.connected -> connectedDialog()
            api.hasKey -> pendingDialog()
            else -> keyDialog()
        }
    }
    // The key is saved but no table works: not connected is not enough, so say Pending.
    private fun pendingDialog() {
        AlertDialog.Builder(activity).setTitle("Pending")
            .setMessage("This API key has no page yet. Add a page in Notion, share it with this connection, then choose it here.")
            .setNegativeButton("Close", null)
            .setPositiveButton("Choose page") { _,_ -> discover(api.key) }
            .setNeutralButton("Disconnect") { _,_ -> confirmDisconnect() }.show().shade()
    }
    private fun connectedDialog() {
        // Connected: the page name, a refresh icon and a way to disconnect.
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(18), dp(24), 0)
        }
        header.addView(TextView(activity).apply { text = "Notion connected"; textSize = 20f },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val refresh = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_refresh)
            background = null
            contentDescription = "Refresh from Notion"
            setPadding(0, 0, 0, 0)
        }
        header.addView(refresh, LinearLayout.LayoutParams(dp(24), dp(24)))
        val dialog = AlertDialog.Builder(activity).setCustomTitle(header)
            .setMessage(api.name.ifBlank { "Page name not available" })
            .setNegativeButton("Close", null)
            .setPositiveButton("Disconnect") { _,_ -> confirmDisconnect() }.create()
        refresh.setOnClickListener {
            // Read the page again, without a message. A missing table is added again.
            dialog.dismiss()
            checked()
        }
        dialog.shade().show()
    }

    /** Read Notion again in the background. The pill shows the result. */
    private fun checked() = refresh(silent = false)

    private fun confirmDisconnect() {
        AlertDialog.Builder(activity).setTitle("Disconnect Notion?")
            .setMessage("Your payments stay in this app. Notion is not changed.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Disconnect") { _,_ ->
                stopRetries()
                api.disconnect()
                notionPayments = emptyList()
                // No page is connected now, so no card can claim it is on Notion.
                for (p in db.all()) db.setLinked(p.id, null, "")
                status()
                changed()
            }.show().shade()
    }
    private fun keyDialog() {
        val form = box()
        val key = form.input("", "Notion API key",InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        key.isSaveEnabled = false
        key.importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        val dialog = AlertDialog.Builder(activity).setTitle("Connect to Notion").setView(form)
            .setNegativeButton("Cancel",null).setPositiveButton("Connect") { _,_ -> discover(key.text.toString().trim()) }.create()
        dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        // Small help link for someone who has no key yet.
        val pad = (activity.resources.displayMetrics.density * 20).toInt()
        form.addView(TextView(activity).apply {
            text = "No API key yet? See how to create one"
            textSize = 14f
            setTextColor(Color.parseColor("#0A6B57"))
            setPadding(pad, (14 * activity.resources.displayMetrics.density).toInt(), pad, 0)
            setOnClickListener {
                dialog.dismiss()
                activity.startActivity(android.content.Intent(activity, NotionGuideActivity::class.java))
            }
        })
        dialog.shade().show()
    }
    private fun discover(key: String) {
        run({ api.discover(key) }) { items ->
            if (items.isEmpty()) {
                AlertDialog.Builder(activity).setTitle("No shared pages yet")
                    .setMessage("Share a page with this connection and enable Read, Insert and Update content in Notion. Then refresh.")
                    .setPositiveButton("Refresh") { _,_ -> discover(key) }
                    .setNeutralButton("Paste page link") { _,_ ->
                        val input = EditText(activity).apply { hint = "Notion page link" }
                        AlertDialog.Builder(activity).setTitle("Shared page").setView(input)
                            .setPositiveButton("Continue") { _,_ ->
                                runCatching { api.pageFromLink(input.text.toString()) }.onSuccess { choose(key,it) }.onFailure { message(friendly(it)) }
                            }.setNegativeButton("Cancel",null).show().shade()
                    }.setNegativeButton("Cancel",null).show().shade()
            } else pick(key,items)
        }
    }
    private fun pick(key: String, items: List<Destination>) {
        if (items.size == 1) choose(key,items.single())
        else AlertDialog.Builder(activity).setTitle("Choose your expense table or page")
            .setItems(items.map { (if (it.database.isEmpty()) "Page · " else "Table · ") + it.name.ifBlank { "Untitled" } }.toTypedArray()) { _,i -> choose(key,items[i]) }
            .setNegativeButton("Cancel",null).show().shade()
    }
    private fun choose(key: String, target: Destination) {
        if (target.database.isEmpty()) {
            run({ api.children(key,target) }) { existing ->
                if (existing.isEmpty()) finishConnect(key,target) else pick(key,existing)
            }
        } else finishConnect(key,target)
    }
    private fun finishConnect(key: String, target: Destination) {
        // After connecting, read the table so every card shows its real state, then auto-sync waiting ones.
        run({ api.connect(key, target); api.transactions(db) }) {
            notionPayments = it
            historyFromCache = false
            historyRefreshedAt = System.currentTimeMillis()
            Toast.makeText(activity, "Connected to your expense table.", Toast.LENGTH_SHORT).show()
            syncPending()
        }
    }

    fun refresh(silent: Boolean = false, force: Boolean = false) {
        if (!api.hasKey || historyLoading) return
        // Brief app switches should not queue repeated full-table refreshes.
        if (!force && silent && historyError.isEmpty() && System.currentTimeMillis() - historyRefreshedAt in 0..30_000) return
        historyLoading = true
        historyError = ""
        active++
        status()
        changed()
        expenseWorker.execute {
            val result = runCatching { api.refresh(background = silent); api.transactions(db) }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    historyLoading = false
                    result.onSuccess {
                        notionPayments = it
                        historyFromCache = false
                        historyRefreshedAt = System.currentTimeMillis()
                        syncPending()
                    }.onFailure {
                        historyError = if (it is ApiFailure && it.code in setOf(401, 403, 404))
                            "Check your Notion connection. Tap to retry."
                        else "Could not refresh Notion. Tap to retry."
                    }
                    status()
                    changed()
                }
            }
        }
    }

    fun add(name: String, done: (Boolean) -> Unit) = run({ api.addCategory(name) }) { done(true) }
    fun sync(ids: List<Long>) = runSync(ids, silent = false)
    fun autoSync(ids: List<Long>) = runSync(ids, silent = true)

    fun syncPending() {
        if (!api.connected) return
        val waiting = db.waitingIds()
        if (waiting.isNotEmpty()) runSync(waiting, silent = true)
    }

    fun addToNotion(p: Payment) {
        db.requeueRemoved(p.id)
        if (!api.connected) { changed(); connect(); return }
        changed()
        autoSync(listOf(p.id))
    }

    fun stopRetries() {
        retryHandler.removeCallbacks(retryRunnable)
    }

    private fun scheduleInAppRetryIfNeeded() {
        retryHandler.removeCallbacks(retryRunnable)
        if (!api.connected || db.waitingIds().isEmpty()) {
            retryDelayMs = 5_000L
            return
        }
        retryHandler.postDelayed(retryRunnable, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
    }

    private fun runSync(ids: List<Long>, silent: Boolean) {
        if (!api.connected) {
            if (!silent) connect()
            return
        }
        val targets = ids.distinct().filter { it !in syncingIds }
        if (targets.isEmpty()) return
        syncingIds.addAll(targets)
        active++
        status()
        changed()
        expenseWorker.execute {
            val result = runCatching {
                updateExpenses(activity.applicationContext, targets)
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    syncingIds.removeAll(targets.toSet())
                    val changedPages = targets.mapNotNull { db.get(it)?.notionPageId }.toSet()
                    notionPayments = notionPayments.filterNot { it.notionPageId in changedPages }
                    if (result.isSuccess && db.waitingIds().isEmpty()) retryDelayMs = 5_000L
                    scheduleInAppRetryIfNeeded()
                    status()
                    if (!silent) {
                        result.onSuccess { text -> if ("waiting" in text) Toast.makeText(activity, text, Toast.LENGTH_LONG).show() }
                            .onFailure { Toast.makeText(activity, cardSyncMessage(it), Toast.LENGTH_LONG).show() }
                    }
                    changed()
                }
            }
        }
    }

    fun deletePayment(p: Payment, fromNotion: Boolean, fromApp: Boolean) {
        if (p.notionOnly) {
            if (!fromNotion || fromApp) {
                message("Notion transactions are cloud-only. Choose Delete from Notion to remove this transaction.")
                return
            }
            active++
            status()
            changed()
            expenseWorker.execute {
                val result = runCatching {
                    check(api.connected) { "Connect to Notion before deleting this payment there." }
                    api.trashTransaction(requireNotNull(p.notionPageId))
                    api.transactions()
                }
                activity.runOnUiThread {
                    if (!activity.isDestroyed && !activity.isFinishing) {
                        active--
                        status()
                        result.onSuccess {
                            notionPayments = it
                            Toast.makeText(activity, "Deleted from Notion.", Toast.LENGTH_SHORT).show()
                        }.onFailure { message(friendly(it)) }
                        changed()
                    }
                }
            }
            return
        }
        if (syncing(p.id)) {
            message("Wait for the Notion update to finish before deleting this payment.")
            return
        }
        active++
        status()
        changed()
        expenseWorker.execute {
            val result = runCatching { dev.quickupi.deletePayment(db, api, p.id, fromNotion, fromApp) }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    status()
                    result.onSuccess {
                        if (fromNotion) notionPayments = notionPayments.filterNot { it.notionPageId == p.notionPageId }
                        val text = when {
                            fromNotion && fromApp -> "Deleted from Notion and PayNote."
                            fromNotion -> "Deleted from Notion. Payment kept in PayNote."
                            else -> "Deleted from PayNote. Payment kept in Notion."
                        }
                        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
                        if (fromApp && !fromNotion) refresh(silent = false)
                    }.onFailure { message(friendly(it)) }
                    changed()
                }
            }
        }
    }

    internal var lastAddExpenseDialog: AlertDialog? = null

    fun addExpense(saved: () -> Unit) {
        if (api.schema.length() == 0) {
            message("Connect your Notion expense table first to load its categories.")
            return
        }
        val form = box()
        form.label("Used for..")
        val reason = form.input("", "What was this expense for?")
        form.label("Amount (₹)")
        val amount = form.input("", "0.00", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        reason.doAfterTextChanged { reason.error = null }
        amount.doAfterTextChanged { amount.error = null }
        form.label("Date")
        var day = LocalDate.now().toString()
        lateinit var date: Button
        date = form.button(day) { activity.datePicker(day) { day = it; date.text = it } }
        form.label("Category")
        val fields = ExpenseFields(activity.column().also(form::addView), api.schema, "", JSONObject(),
            if (api.connected) ::add else null)
        form.label("Records an expense only. No payment will be made.")
        val dialog = AlertDialog.Builder(activity).setTitle("Add expense")
            .setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton("Cancel", null).setPositiveButton("Update on Notion", null).create()
        lastAddExpenseDialog = dialog
        dialog.shade().show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val paise = runCatching { amount.text.toString().toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
            var valid = true
            if (reason.text.isBlank()) { reason.error = "Enter what this expense is for."; valid = false }
            if (paise == null || paise <= 0) { amount.error = "Enter a positive amount with up to two decimal places."; valid = false }
            if (!fields.fieldsFilled()) { fields.markMissing(); valid = false }
            if (!valid) return@setOnClickListener
            val timestamp = LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val id = try {
                db.record(Payee("", "Manual entry"), paise!!, reason.text.toString().trim(),
                    fields.category, fields.extras().toString(), "Manual entry", time = timestamp, manualSync = true)
            } catch (_: android.database.SQLException) {
                message("Could not save this expense. Check your storage and try again.")
                return@setOnClickListener
            }
            dialog.dismiss()
            saved()
            changed()
            autoSync(listOf(id))
            if (!api.connected) {
                Toast.makeText(activity, "Expense saved. Connect Notion to upload it.", Toast.LENGTH_LONG).show()
                connect()
            }
        }
    }

    private fun statusLabel(status: Status): String = paymentStatusLabel(status)

    internal var lastPaymentStatusDialog: AlertDialog? = null

    fun paymentStatusMenu(p: Payment) {
        val options = listOf(Status.SUCCESS, Status.PENDING, Status.NOT_DONE, Status.FAILED, Status.UNKNOWN)
        lastPaymentStatusDialog = AlertDialog.Builder(activity).setTitle("Payment status · check your UPI app")
            .setItems((options.map(::statusLabel) + "Update on Notion").toTypedArray()) { _, index ->
                if (index == options.size) addToNotion(p)
                else {
                    db.setStatus(p.id, options[index])
                    changed()
                    if (db.get(p.id)?.canSync == true) autoSync(listOf(p.id))
                }
            }.setNegativeButton("Cancel", null).show().also { it.shade() }
    }


    fun editor(p: Payment) {
        val form = box()
        form.label("Used for..")
        val reason = form.input(p.note, "Reason")
        form.label("Amount (₹)")
        val amount = form.input(decimal(p.amount), "Amount", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        form.label("Date")
        var day = p.localDate
        lateinit var date: Button
        date = form.button(day) { activity.datePicker(day) { day = it; date.text = it } }
        var chosenStatus = p.status
        // Exact order: Used for.. → Amount (₹) → Date → Choose category box (no label) → Payment status → Extra Notion fields.
        lateinit var fields: ExpenseFields
        fields = ExpenseFields(
            activity.column().also(form::addView),
            api.schema,
            p.category,
            JSONObject(p.extra),
            if (api.connected) ::add else null,
            afterCategory = if (p.notionOnly) null else { box ->
                box.label("Payment status")
                val statusOptions = listOf(Status.SUCCESS, Status.UNKNOWN, Status.PENDING, Status.NOT_DONE, Status.FAILED)
                lateinit var statusButton: Button
                statusButton = box.button(statusLabel(chosenStatus)) {
                    AlertDialog.Builder(activity).setTitle("Payment status")
                        .setItems(statusOptions.map(::statusLabel).toTypedArray()) { _, i ->
                            chosenStatus = statusOptions[i]
                            statusButton.text = statusLabel(chosenStatus)
                        }.show().shade()
                }
            }
        )
        val dialog = AlertDialog.Builder(activity).setTitle("Edit payment")
            .setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        lastEditorDialog = dialog
        dialog.shade().show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val paise = runCatching { amount.text.toString().toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
            if (paise == null || paise <= 0) { amount.error = "Enter a positive amount."; return@setOnClickListener }
            val zone = ZoneId.systemDefault()
            val originalTime = Instant.ofEpochMilli(p.time).atZone(zone).toLocalTime()
            val timestamp = if (day == p.localDate) p.time else LocalDate.parse(day).atTime(originalTime).atZone(zone).toInstant().toEpochMilli()
            val updated = p.copy(
                note = reason.text.toString().trim(),
                amount = paise,
                localDate = day,
                time = timestamp,
                status = chosenStatus,
                category = fields.category,
                extra = fields.extras().toString()
            )
            if (p.notionOnly) {
                dialog.dismiss()
                run({ api.updateTransaction(updated); api.transactions() }) {
                    notionPayments = it
                }
                return@setOnClickListener
            }
            db.edit(updated)
            dialog.dismiss()
            if (db.get(updated.id)?.canSync == true) {
                val missing = missingExpenseField(updated, api.schema)
                if (missing != null) {
                    db.markSyncIssue(updated.id, "$missing is not filled.", waiting = false)
                    changed()
                    return@setOnClickListener
                }
            }
            changed()
            if (db.get(updated.id)?.canSync == true) {
                autoSync(listOf(updated.id))
            }
        }
    }
}
