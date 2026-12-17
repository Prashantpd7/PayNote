package dev.quickupi

import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

class PendingPaymentsActivity : ComponentActivity() {
    private lateinit var content: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var permissions: DetectionPermissions
    private var renderedState = ""
    private val refresh = object : Runnable { override fun run() { render(); handler.postDelayed(this,2000) } }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content = column().apply { setPadding(dp(24),dp(24),dp(24),dp(24)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(android.graphics.Color.parseColor("#F4F8F6")); addView(content) })
        permissions = DetectionPermissions(this)
        lifecycle.addObserver(permissions)
    }
    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    private fun message(text: String) { AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK",null).show() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun date(value: Long) = Instant.ofEpochMilli(value).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    private fun render() {
        val store = DetectionStore(this)
        val rows = store.pending().sortedByDescending { it.time }
        val on = DetectionNotifications.access(this)
        val health=getSharedPreferences("detection_health",MODE_PRIVATE)
        val outcome=health.getString("lastOutcome","").orEmpty()
        val state = "$on|${DetectionPreference.enabled(this)}|${DetectionRuntime.connected}|$outcome|${health.getLong("lastEvent",0)}|${rows.map { it.fields.toString() + it.payment.toString() }}"
        if(state == renderedState) return
        renderedState = state
        val scroll = content.parent as ScrollView
        val position = scroll.scrollY
        content.removeAllViews()
        content.addView(ImageButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48),dp(48))
            contentDescription="Back"; setImageResource(R.drawable.ic_back)
            imageTintList=android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#104D40"))
            val background=android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,background,true)
            setBackgroundResource(background.resourceId)
            setOnClickListener { finish() }
        })
        content.label("Pending payments").apply {
            textSize=32f; typeface=android.graphics.Typeface.create("sans-serif-medium",0)
            setTextColor(android.graphics.Color.parseColor("#163B30"))
            setPadding(0,dp(24),0,dp(16))
        }
        content.addView(Switch(this).apply {
            text="Payment detection"; textSize=18f; setTextColor(android.graphics.Color.parseColor("#163B30"))
            typeface=android.graphics.Typeface.create("sans-serif-medium",0)
            layoutParams=LinearLayout.LayoutParams(-1,dp(64))
            showText=false; switchPadding=dp(16)
            isChecked=DetectionPreference.enabled(this@PendingPaymentsActivity) && on
            thumbTintList=android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),intArrayOf(android.graphics.Color.parseColor("#104D40"),android.graphics.Color.parseColor("#80938B")))
            setOnCheckedChangeListener { _,enabled ->
                DetectionPreference.set(this@PendingPaymentsActivity,enabled)
                permissions.refresh()
            }
        })
        if(DetectionPreference.enabled(this) && !on) content.label("PayNote cannot detect payments — notification access is off.")
        else if(DetectionPreference.enabled(this) && !DetectionRuntime.connected) content.label("Connecting to Android notification access… If this continues, turn notification access off and on in Android settings.")
        if(DetectionPreference.enabled(this) && outcome == "reward") content.label("${health.getString("lastSource", "Payment app")}: reward alert received. It contains no payment confirmation. A payment-success or bank debit notification is needed.")
        if(DetectionPreference.enabled(this) && outcome == "retry") content.label("Could not save the last alert. Reopen PayNote to retry available notifications.")
        if(rows.isEmpty()) content.label("No pending payments. Payments appear when your UPI app or bank sends a readable payment notification. Reward alerts cannot confirm a payment.")
        for(d in rows) {
            val card = LayoutInflater.from(this).inflate(R.layout.payment_row,content,false)
            card.findViewById<TextView>(R.id.rowNote).text = d.reason.ifBlank { d.payee.ifBlank { "Check details" } }
            card.findViewById<TextView>(R.id.rowAmount).text = d.amount?.let { "₹${decimal(it)}" } ?: "Amount needed"
            card.findViewById<TextView>(R.id.rowMeta).text = date(d.time)
            card.findViewById<TextView>(R.id.rowApp).text = d.source
            card.findViewById<TextView>(R.id.rowPaymentStatus).text =
                if(d.amount == null) "Check details" else d.category.ifBlank { "Choose category" }
            card.findViewById<View>(R.id.rowTap).setOnClickListener { edit(d) }
            card.findViewById<ImageButton>(R.id.editExpense).setOnClickListener { edit(d) }
            card.findViewById<ImageButton>(R.id.deleteExpense).setOnClickListener {
                AlertDialog.Builder(this).setMessage("Remove this detected payment? It will not be added again from the same notification.")
                    .setNegativeButton("Cancel",null).setPositiveButton("Remove") { _,_ -> runCatching { store.dismiss(d.id) }.onFailure { message(friendly(it)) }; render() }.show()
            }
            card.findViewById<Button>(R.id.updateExpense).apply {
                text = if(d.payment?.waitingSync == true) "Waiting to update" else "Update"
                setOnClickListener {
                    expenseWorker.execute {
                        val result = runCatching {
                            check(NotionSync(this@PendingPaymentsActivity).connected) { "Connect Notion from the home screen first." }
                            val id = store.confirm(d.id)
                            scheduleSyncRetry(this@PendingPaymentsActivity)
                            updateExpenses(this@PendingPaymentsActivity,listOf(id))
                        }
                        runOnUiThread { if(!isDestroyed) { result.onFailure { message(friendly(it)) }; render() } }
                    }
                }
            }
            content.addView(card)
        }
        scroll.post { scroll.scrollTo(0,position) }
    }
    private fun edit(d: Detection) {
        val form = column().apply { setPadding(24,16,24,16) }
        form.label("Used for.."); val reason = form.input(d.reason,"Reason")
        form.label("Amount (₹)"); val amount = form.input(d.amount?.let(::decimal).orEmpty(),"Amount",android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        var time = d.time
        form.label("Date")
        lateinit var dateButton: Button
        dateButton = form.button(date(time)) {
            datePicker(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()) { date ->
                val original = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
                time = java.time.LocalDate.parse(date).atTime(original.toLocalTime()).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                dateButton.text=date(time)
            }
        }
        val sections = column(); form.addView(sections)
        val fields = ExpenseFields(sections,NotionSync(this).schema,d.category,JSONObject(d.fields.optString("extra","{}")),null)
        val dialog = AlertDialog.Builder(this).setTitle("Edit detected payment").setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton("Cancel",null).setPositiveButton("Save",null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val paise = runCatching { amount.text.toString().toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
            if(paise == null || paise <= 0) { amount.error="Enter a positive amount."; return@setOnClickListener }
            val store = DetectionStore(this)
            store.save(d.id,d.fields.put("edited",true).put("amount",paise).put("reason",reason.text.toString())
                .put("category",fields.category).put("time",time).put("extra",fields.extras().toString()))
            if(d.payment != null) {
                Payments(this).use {
                    it.edit(d.payment.copy(amount=paise,note=reason.text.toString(),category=fields.category,extra=fields.extras().toString(),time=time,localDate=date(time)))
                }
                if(d.payment.canSync) scheduleSyncRetry(this)
            }
            dialog.dismiss(); render()
        } }
        dialog.show()
    }
}
