package dev.quickupi

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputType
import android.widget.*
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal class ExpenseUi(private val activity: Activity, private val db: Payments, private val changed: () -> Unit) {
    val api = NotionSync(activity)
    private var active = 0
    val busy get() = active > 0
    // Rows that are updating right now. Only these rows show "Working…".
    private val syncingIds = mutableSetOf<Long>()
    fun syncing(id: Long) = id in syncingIds
    // The month button waits only for its own job, not for a single card.
    private var monthActive = 0
    val monthBusy get() = monthActive > 0

    fun status() {
        val ok = api.connected
        val key = api.hasKey
        // Green only when the key, the page and the table all work.
        val color = Color.parseColor(if (ok) "#096343" else if (key) "#8A5A00" else "#A43334")
        activity.findViewById<Button>(R.id.notion).apply {
            text = when {
                busy -> "Working…"
                ok -> "Connected"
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
    private fun checked() {
        runQuiet({ api.refresh(); api.verify(db) }) {
            Toast.makeText(activity, "Checked the Notion page.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun <T> runQuiet(task: () -> T, done: (T) -> Unit) {
        active++
        status()
        expenseWorker.execute {
            val result = runCatching(task)
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    // A failed check means the connection is not usable now.
                    if (result.isFailure) api.markUnready()
                    result.onSuccess(done)
                    status()
                    changed()
                }
            }
        }
    }
    private fun confirmDisconnect() {
        AlertDialog.Builder(activity).setTitle("Disconnect Notion?")
            .setMessage("Your payments stay in this app. Notion is not changed.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Disconnect") { _,_ ->
                api.disconnect()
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
        // After connecting, read the table so every card shows its real state.
        run({ api.connect(key,target); api.verify(db) }) {
            Toast.makeText(activity,"Connected to your expense table.",Toast.LENGTH_SHORT).show()
        }
    }
    fun refresh(silent: Boolean = false) {
        if (!api.hasKey) return
        // Never a pop-up here: the pill is the only status.
        runQuiet({ api.refresh(); api.verify(db) }) {
            if (!silent) Toast.makeText(activity,"Expense fields refreshed.",Toast.LENGTH_SHORT).show()
        }
    }
    fun add(name: String, done: (Boolean) -> Unit) = run({ api.addCategory(name) }) { done(true) }
    fun sync(ids: List<Long>) = runSync(ids, false)
    fun syncMonth(ids: List<Long>) = runSync(ids, true)
    private fun runSync(ids: List<Long>, month: Boolean) {
        if (!api.connected) { connect(); return }
        val targets = ids.distinct().filter { it !in syncingIds }
        if (targets.isEmpty()) return
        syncingIds.addAll(targets)
        active++
        if (month) monthActive++
        status()
        changed()
        expenseWorker.execute {
            val result = runCatching {
                updateExpenses(activity.applicationContext, targets).also { runCatching { api.verify(db) } }
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    active--
                    if (month) monthActive--
                    syncingIds.removeAll(targets.toSet())
                    status()
                    // No pop-up when all cards go through: the card border shows it.
                    result.onSuccess { text -> if ("waiting" in text) message(text) }
                        .onFailure { message(friendly(it)) }
                    changed()
                }
            }
        }
    }

    fun editor(p: Payment) {
        val form = box()
        form.label("Used for..")
        val reason = form.input(p.note,"Reason")
        form.label("Amount (₹)")
        val amount = form.input(decimal(p.amount),"Amount",InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        var day = p.localDate
        lateinit var date: Button
        date = form.button(day) { activity.datePicker(day) { day = it; date.text = it } }
        // Order: Used for.. → Amount → Date → Choose category box.
        val fields = ExpenseFields(activity.column().also(form::addView),api.schema,p.category,JSONObject(p.extra),if(api.connected) ::add else null)
        val dialog = AlertDialog.Builder(activity).setTitle("Edit payment").setView(ScrollView(activity).apply { addView(form) })
            .setNegativeButton("Cancel",null).setPositiveButton("Save",null).create()
        dialog.shade().show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val paise = runCatching { amount.text.toString().toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
            if (paise == null || paise <= 0) { amount.error = "Enter a positive amount."; return@setOnClickListener }
            val zone = ZoneId.systemDefault()
            val originalTime = Instant.ofEpochMilli(p.time).atZone(zone).toLocalTime()
            val timestamp = if (day == p.localDate) p.time else LocalDate.parse(day).atTime(originalTime).atZone(zone).toInstant().toEpochMilli()
            db.edit(p.copy(note=reason.text.toString(),amount=paise,localDate=day,time=timestamp,
                category=fields.category,extra=fields.extras().toString()))
            dialog.dismiss()
            changed()
        }
    }
}
