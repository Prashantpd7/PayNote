package dev.quickupi

import android.Manifest
import android.app.DatePickerDialog
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread
import org.json.JSONObject
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : ComponentActivity() {
    private lateinit var db: Payments
    private lateinit var camera: QrCamera
    private lateinit var amount: EditText
    private lateinit var note: EditText
    private lateinit var pay: Button
    private lateinit var export: Button
    private lateinit var history: History
    private var selected: Payee? = null
    private var pending = 0L
    private lateinit var expenses: ExpenseUi
    private lateinit var fields: ExpenseFields
    private var fieldSchema = ""
    private var notificationRow = 0L
    private val notifyPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it && notificationRow > 0) expenseNotification(this,notificationRow)
        notificationRow = 0
    }

    private enum class Page { HOME, SCAN, NUMBER, PAY, HISTORY }
    private lateinit var pages: ViewFlipper
    private var page = Page.HOME
    private var report = ReportRange()
    private var senderLabel = ""
    private var cameraRequested = false
    private var upiApp: UpiApp? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (page == Page.SCAN) {
            if (granted) camera.start() else hint("Allow camera access or pick a QR image.")
        }
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null && page == Page.SCAN) {
            camera.scanFile(uri)
        }
    }
    private val cameraSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (page == Page.SCAN && allowed(Manifest.permission.CAMERA)) camera.start()
    }
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) exportPdf() else toast("Downloads permission is needed to save the PDF.")
    }
    private val paymentResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val status = returnedStatus(it.data?.getStringExtra("response"))
        val returnedId = pending
        if (pending != 0L) {
            try {
                db.setStatus(pending, status ?: Status.UNKNOWN)
            } catch (e: android.database.SQLException) {
                toast("Could not update payment. Check its status in history.")
            }
        }
        pending = 0
        pay.isEnabled = true
        updatePayState()
        refresh()
        if (returnedId > 0 && status == Status.SUCCESS) {
            notificationRow = returnedId
            if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS))
                notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else expenseNotification(this,returnedId)
            AlertDialog.Builder(this).setTitle("Payment successful — Update on Notion?")
                .setNegativeButton("Not now",null).setPositiveButton("Update on Notion") { _,_ -> expenses.sync(listOf(returnedId)) }.show().shade()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        db = Payments(this)
        val list = findViewById<ListView>(R.id.historyList)
        pages = findViewById(R.id.pages)
        history = History()
        list.adapter = history
        // A tap on the top of a card shows every detail. The card buttons do the work.
        amount = findViewById(R.id.amount)
        note = findViewById(R.id.note)
        pay = findViewById(R.id.pay)
        export = findViewById(R.id.export)
        expenses = ExpenseUi(this,db) {
            refresh()
            if (fieldSchema != expenses.api.schema.toString()) renderFields(fields.category,fields.extras())
        }
        expenses.status()
        findViewById<Button>(R.id.notion).setOnClickListener { expenses.connect() }
        renderFields(savedInstanceState?.getString("draftCategory").orEmpty(),JSONObject(savedInstanceState?.getString("draftExtra") ?: "{}"))
        savedInstanceState?.let {
            notificationRow = it.getLong("notificationRow")
            val id = it.getString("upi")
            if (id != null) selected = Payee(id, it.getString("name") ?: id)
            pending = it.getLong("pending")
            page = Page.valueOf(it.getString("page") ?: Page.HOME.name)
            report = ReportRange(it.getString("from")?.let(LocalDate::parse), it.getString("until")?.let(LocalDate::parse))
            senderLabel = it.getString("sender").orEmpty()
            cameraRequested = it.getBoolean("cameraRequested")
        }
        camera = QrCamera(this, findViewById(R.id.preview), ::hint) { recipient ->
            if (page == Page.SCAN) {
                selected = recipient
                show(Page.PAY)
            }
        }
        findViewById<Button>(R.id.scan).setOnClickListener { show(Page.SCAN) }
        findViewById<Button>(R.id.number).setOnClickListener { show(Page.NUMBER) }
        findViewById<Button>(R.id.openHistory).setOnClickListener { show(Page.HISTORY) }
        listOf(R.id.scanBack, R.id.numberBack, R.id.payClose, R.id.historyBack).forEach { id ->
            findViewById<View>(id).setOnClickListener { show(Page.HOME) }
        }
        findViewById<Button>(R.id.pickImage).setOnClickListener { pickImage.launch("image/*") }
        findViewById<Button>(R.id.reset).setOnClickListener { startCamera() }
        findViewById<Button>(R.id.lookup).setOnClickListener { checkNumber() }
        findViewById<EditText>(R.id.mobile).setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { checkNumber(); true } else false
        }
        pay.isEnabled = pending == 0L
        val watcher = object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { updatePayState() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }
        amount.addTextChangedListener(watcher)
        note.addTextChangedListener(watcher)
        findViewById<Button>(R.id.chooseApp).setOnClickListener { chooseUpiApp() }
        pay.setOnClickListener { initiate() }
        export.setOnClickListener { selectRange() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val recipient = selected
                if (page == Page.PAY && recipient?.isMobile == true) {
                    show(Page.NUMBER)
                    findViewById<EditText>(R.id.mobile).setText(recipient.id)
                } else if (page == Page.HOME) finish() else show(Page.HOME)
            }
        })
        show(page, restoring = savedInstanceState != null)
    }

    override fun onStart() {
        super.onStart()
        expenses.refresh(silent = true)
        refresh()
    }

    private fun renderFields(category: String = "", extras: JSONObject = JSONObject()) {
        val schema = expenses.api.schema
        fieldSchema = schema.toString()
        fields = ExpenseFields(findViewById(R.id.expenseFields),schema,category,extras,
            if (expenses.api.connected) expenses::add else null, ::updatePayState)
        updatePayState()
    }

    /** Amount in paise, or null when the amount is not a valid positive value. */
    private fun amountPaise(): Long? {
        val value = amount.text.toString().toBigDecimalOrNull() ?: return null
        if (value.scale() > 2) return null
        return runCatching { value.movePointRight(2).longValueExact() }.getOrNull()
    }

    /** True when amount, Used for.., the category and every extra section are filled. */
    private fun formReady(): Boolean {
        val paise = amountPaise()
        return paise != null && paise > 0 && note.text.toString().isNotBlank() && fields.fieldsFilled()
    }

    /** The pay button looks switched off until every section is filled. It stays tappable so a
     *  tap can mark the empty sections in red. */
    private fun updatePayState() {
        if (!::pay.isInitialized) return
        pay.alpha = if (pending == 0L && formReady()) 1f else 0.45f
    }

    private fun show(next: Page, restoring: Boolean = false) {
        if (page == Page.SCAN && next != Page.SCAN) camera.stop()
        hideKeyboard()
        page = next
        pages.displayedChild = next.ordinal
        when (next) {
            Page.HOME -> selected = null
            Page.SCAN -> {
                if (restoring && !allowed(Manifest.permission.CAMERA)) hint("Allow camera access or pick a QR image.")
                else startCamera()
            }
            Page.NUMBER -> if (!restoring) {
                findViewById<EditText>(R.id.mobile).text.clear()
            }
            Page.PAY -> {
                val recipient = selected ?: return show(Page.HOME)
                findViewById<TextView>(R.id.payee).text = recipient.name
                findViewById<TextView>(R.id.payeeId).apply {
                    text = recipient.id
                    visibility = if (recipient.isMobile) View.GONE else View.VISIBLE
                }
                // Both flows open the UPI app the user picked. The number flow also copies the number.
                upiApp = UpiApps.selected(this)
                findViewById<TextView>(R.id.payHint).visibility = if (recipient.isMobile) View.VISIBLE else View.GONE
                applyUpiApp()
                if (!restoring) {
                    amount.text.clear()
                    amount.error = null
                    note.text.clear()
                    note.error = null
                    renderFields()
                }
                updatePayState()
            }
            Page.HISTORY -> refresh()
        }
    }

    private fun hideKeyboard() {
        currentFocus?.let { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun checkNumber() {
        val mobile = findViewById<EditText>(R.id.mobile)
        val recipient = Payee.fromMobile(mobile.text.toString())
        if (recipient == null) {
            mobile.error = "Enter a 10-digit Indian mobile number."
            return
        }
        mobile.error = null
        selected = recipient
        show(Page.PAY)
    }

    private fun startCamera() {
        if (allowed(Manifest.permission.CAMERA)) camera.start()
        else if (cameraRequested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            AlertDialog.Builder(this).setMessage("Allow camera access in Settings, or pick a saved QR image.")
                .setNegativeButton("Cancel", null).setPositiveButton("Settings") { _, _ ->
                    cameraSettings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }.show().shade()
        } else {
            cameraRequested = true
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun hint(value: String) {
        val label = findViewById<TextView>(R.id.scannerHint)
        if (label.text != value) label.text = value
    }

    private fun initiate() {
        if (pending != 0L) return
        val recipient = selected ?: return toast("Scan a UPI QR code or enter a payee first.")
        // Every section must be filled. Empty ones get a red mark.
        var ready = true
        val paise = amountPaise()
        if (paise == null || paise <= 0) {
            amount.error = "Enter a positive amount with up to two decimal places."
            ready = false
        } else amount.error = null
        if (note.text.toString().isBlank()) {
            note.error = "Enter what this payment is for."
            ready = false
        } else note.error = null
        if (!fields.fieldsFilled()) ready = false
        if (!ready) {
            fields.markMissing()
            updatePayState()
            return
        }
        val paid = paise!!
        val message = note.text.toString()
        val app = upiApp ?: UpiApps.selected(this).also { upiApp = it }
        pending = try {
            db.record(recipient, paid, message, fields.category, fields.extras().toString(), app?.name.orEmpty())
        } catch (e: android.database.SQLException) {
            return toast("Could not save this payment. Please try again.")
        }
        pay.isEnabled = false
        updatePayState()
        refresh()
        if (recipient.isMobile) {
            payByNumber(recipient, app)
            return
        }
        val uri = recipient.paymentUri(paid, message)
        if (app == null) return fallback(uri, recipient)
        val direct = Intent(Intent.ACTION_VIEW, uri).setPackage(app.pkg)
        try {
            paymentResult.launch(direct)
        } catch (e: ActivityNotFoundException) {
            fallback(uri, recipient)
        } catch (e: SecurityException) {
            fallback(uri, recipient)
        }
    }

    /** Shows the saved UPI app on the pay button. */
    private fun applyUpiApp() {
        val name = upiApp?.name
        findViewById<Button>(R.id.chooseApp).text =
            if (name == null) "Choose UPI app" else "$name · tap to change"
        val recipient = selected ?: return
        if (recipient.isMobile) {
            pay.text = if (name == null) "Copy number" else "Copy number and open $name"
            findViewById<TextView>(R.id.payHint).text = if (name == null)
                "Paste the number in your UPI app and pay there."
            else "Paste the number in $name and pay there."
        } else {
            pay.text = if (name == null) "Pay via UPI app" else "Pay via $name"
        }
    }

    /** Lists only the UPI apps that are installed on this phone. The choice is saved. */
    private fun chooseUpiApp() {
        val apps = UpiApps.installed(this)
        if (apps.isEmpty()) {
            AlertDialog.Builder(this).setTitle("No UPI app found")
                .setMessage("Install PhonePe, Google Pay, Paytm or another UPI app, then try again.")
                .setPositiveButton("OK", null).show().shade()
            return
        }
        val labels = apps.map { if (it.pkg == upiApp?.pkg) "${it.name} (selected)" else it.name }
        AlertDialog.Builder(this).setTitle("Choose UPI app to pay").setItems(labels.toTypedArray()) { _, i ->
            UpiApps.select(this, apps[i])
            upiApp = apps[i]
            applyUpiApp()
        }.setNegativeButton("Cancel", null).show().shade()
    }

    // PhonePe publishes no route that opens its pay-to-mobile-number screen with the number
    // filled in, and a UPI intent (upi://pay) needs a VPA, not a mobile number. So the number
    // is copied to the clipboard in the background and PhonePe is opened. Nothing on screen
    // explains the copy: there is no "copy number" page.
    private fun payByNumber(recipient: Payee, app: UpiApp?) {
        // The payment row is already saved by initiate(). Copy, then open the chosen UPI app.
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(recipient.identifierLabel, recipient.id))
        if (app == null) return numberNotOpened("No UPI app found",
            "The mobile number is copied. Install PhonePe, Google Pay or another UPI app in Play Store, then pay.")
        val launch = packageManager.getLaunchIntentForPackage(app.pkg)
        // An app that does not open is not a payment failure: keep the saved row as Unknown.
        if (launch == null) return numberNotOpened("${app.name} did not open",
            "${app.name} could not open. The mobile number is copied. This payment is saved in History.")
        try {
            paymentResult.launch(launch)
        } catch (e: ActivityNotFoundException) {
            numberNotOpened("${app.name} did not open", "The mobile number is copied. This payment is saved in History.")
        } catch (e: SecurityException) {
            numberNotOpened("${app.name} did not open", "The mobile number is copied. This payment is saved in History.")
        }
    }

    private fun numberNotOpened(title: String, message: String) {
        val id = pending
        if (id != 0L) {
            try {
                db.setStatus(id, Status.UNKNOWN)
            } catch (e: android.database.SQLException) {
                // The row stays saved either way.
            }
        }
        pending = 0
        pay.isEnabled = true
        updatePayState()
        refresh()
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK", null).show().shade()
    }

    private fun fallback(uri: Uri, recipient: Payee) {
        copyId(recipient)
        val generic = Intent(Intent.ACTION_VIEW, uri)
        try {
            if (generic.resolveActivity(packageManager) == null) throw ActivityNotFoundException()
            paymentResult.launch(Intent.createChooser(generic, "Pay using UPI"))
        } catch (e: RuntimeException) {
            db.setStatus(pending, Status.FAILED)
            pending = 0
            pay.isEnabled = true
            refresh()
            toast("No UPI app available. ${recipient.identifierLabel} copied.")
        }
    }

    private fun copyId(payee: Payee) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(payee.identifierLabel, payee.id))
        toast("${payee.identifierLabel} copied to clipboard.")
    }

    private fun confirmDelete(row: Payment) {
        AlertDialog.Builder(this).setTitle("Delete this payment?")
            .setMessage("${row.payee.name} · ₹${decimal(row.amount)} will be removed from history. Notion is not changed.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                db.delete(row.id)
                refresh()
            }.show().shade()
    }

    /** Every detail of one payment, shown when the card is tapped. */
    private fun details(p: Payment) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val box = column().apply { setPadding(dp(20), dp(4), dp(20), 0) }
        fun add(name: String, value: String, big: Boolean = false) {
            box.label(name).apply {
                textSize = 12f
                setTextColor(android.graphics.Color.parseColor("#5A6F67"))
                setPadding(0, dp(14), 0, 0)
            }
            box.addView(TextView(this).apply {
                text = value.ifBlank { "—" }
                textSize = if (big) 20f else 15f
                setTextColor(android.graphics.Color.parseColor("#163B30"))
                setPadding(0, dp(2), 0, 0)
            })
        }
        add("Reason", p.note)
        add("Amount", "₹${decimal(p.amount)}", true)
        add("Category", p.category)
        add("Paid to", p.payee.name)
        add(p.payee.identifierLabel, p.payee.id)
        add("Date and time", dateTime(p.time))
        add("UPI app", p.upiApp.ifBlank { "App not recorded" })
        add("Notion", if (p.notionSynced) "Updated on Notion" else "Not updated")
        AlertDialog.Builder(this).setTitle("Payment details")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Close", null).show().shade()
    }

    private fun refresh() {
        history.reload(db.all())
        history.notifyDataSetChanged()
        findViewById<View>(R.id.empty).visibility = if (history.rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun selectRange() {
        val today = LocalDate.now()
        val presets = ReportRange.presets(today)
        AlertDialog.Builder(this).setTitle("Statement period")
            .setItems((presets.keys + "Custom dates…").toTypedArray()) { _, i ->
                if (i < presets.size) selectSender(presets.values.elementAt(i))
                else pickDate("Start date", today.withDayOfMonth(1), null, today) { start ->
                    pickDate("End date", today, start, today) { end -> selectSender(ReportRange(start, end)) }
                }
            }.show().shade()
    }

    private fun pickDate(title: String, initial: LocalDate, min: LocalDate?, max: LocalDate, picked: (LocalDate) -> Unit) {
        val dialog = DatePickerDialog(this, { _, year, month, day -> picked(LocalDate.of(year, month + 1, day)) },
            initial.year, initial.monthValue - 1, initial.dayOfMonth)
        val zone = ZoneId.systemDefault()
        min?.let { dialog.datePicker.minDate = it.atStartOfDay(zone).toInstant().toEpochMilli() }
        dialog.datePicker.maxDate = max.atStartOfDay(zone).toInstant().toEpochMilli()
        dialog.setTitle(title)
        dialog.shade().show()
    }

    private fun selectSender(period: ReportRange) {
        val input = EditText(this).apply {
            hint = "Sender name (optional)"
            setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
            setText(senderLabel)
        }
        val box = FrameLayout(this).apply {
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, 0, inset, 0)
            addView(input)
        }
        AlertDialog.Builder(this).setTitle("Download statement").setMessage(period.label)
            .setView(box).setNegativeButton("Cancel", null).setPositiveButton("Download PDF") { _, _ ->
                report = period
                senderLabel = input.text.toString().trim()
                if (Build.VERSION.SDK_INT < 29 && !allowed(Manifest.permission.WRITE_EXTERNAL_STORAGE))
                    storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                else exportPdf()
            }.show().shade()
    }

    private fun exportPdf() {
        if (!export.isEnabled) return
        export.isEnabled = false
        val rows = history.rows.filter { report.includes(it.time) }
        val period = report.label
        val sender = senderLabel
        val context = applicationContext
        thread(name = "statement-export") {
            val message = try {
                "Saved ${Statement.save(context, rows, period, sender)} in Downloads."
            } catch (e: Exception) { "Could not save PDF. Check available storage and Downloads access." }
            runOnUiThread {
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                if (!isDestroyed) export.isEnabled = true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("draftCategory",fields.category)
        outState.putString("draftExtra",fields.extras().toString())
        outState.putLong("notificationRow",notificationRow)
        outState.putString("upi", selected?.id)
        outState.putString("name", selected?.name)
        outState.putLong("pending", pending)
        outState.putString("page", page.name)
        outState.putString("from", report.from?.toString())
        outState.putString("until", report.through?.toString())
        outState.putString("sender", senderLabel)
        outState.putBoolean("cameraRequested", cameraRequested)
    }

    override fun onDestroy() {
        camera.close()
        db.close()
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private inner class History : BaseAdapter() {
        var rows = emptyList<Payment>()
        private var entries = emptyList<Any>()
        private var groups = emptyMap<YearMonth,List<Payment>>()
        fun reload(payments: List<Payment>) {
            rows = payments
            groups = rows.groupBy { YearMonth.from(LocalDate.parse(it.localDate)) }.toSortedMap(reverseOrder())
            entries = buildList {
                for ((month,group) in groups) { add(month); addAll(group) }
            }
        }

        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = (entries[position] as? Payment)?.id ?: -1
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (entries[position] is YearMonth) 0 else 1
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = getItem(position)
            if (item is YearMonth) {
                val group = groups.getValue(item)
                val month = item.format(DateTimeFormatter.ofPattern("MMMM yyyy",Locale.ENGLISH))
                val sum = group.sumOf { java.math.BigDecimal.valueOf(it.amount,2) }
                val density = resources.displayMetrics.density
                fun dp(value: Int) = (value * density).toInt()
                val eligible = group.filter { !it.notionSynced }.map { it.id }
                return this@MainActivity.column().apply {
                    setPadding(0, dp(16), 0, dp(8))
                    // Month and its total on the left, one small button on the right.
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        addView(TextView(context).apply {
                            text = "$month   ·   ₹${sum.setScale(2).toPlainString()}"
                            textSize = 15f
                            setTextColor(android.graphics.Color.parseColor("#5A6F67"))
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        addView(Button(context).apply {
                            text = "Update all"
                            textSize = 12f
                            isAllCaps = false
                            minWidth = 0
                            minHeight = 0
                            setPadding(dp(16), 0, dp(16), 0)
                            setTextColor(android.graphics.Color.parseColor("#104D40"))
                            setBackgroundResource(R.drawable.card)
                            stateListAnimator = null
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT, dp(34))
                            isEnabled = eligible.isNotEmpty() && !expenses.monthBusy
                            setOnClickListener { expenses.syncMonth(eligible) }
                        })
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
            }
            val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.payment_row, parent, false)
            val row = item as Payment
            // Once the card is on Notion it is finished: the update button stays, switched off.
            val editButton = view.findViewById<Button>(R.id.editExpense)
            val updateButton = view.findViewById<Button>(R.id.updateExpense)
            editButton.visibility = if (row.notionSynced) View.GONE else View.VISIBLE
            editButton.setOnClickListener { expenses.editor(row) }
            view.findViewById<ImageButton>(R.id.deleteExpense).setOnClickListener { confirmDelete(row) }
            updateButton.apply {
                // Only this card shows "Working…" while it updates.
                text = when {
                    row.notionSynced -> "Updated on Notion"
                    expenses.syncing(row.id) -> "Working…"
                    else -> "Update on Notion"
                }
                isEnabled = !row.notionSynced && !expenses.syncing(row.id)
                setOnClickListener { expenses.sync(listOf(row.id)) }
            }
            // An updated card has a very light green border. Others stay plain.
            view.setBackgroundResource(if (row.notionSynced) R.drawable.card_done else R.drawable.card)
            // The card shows only the reason, the amount, the time and the app.
            // A tap on this part opens the full details.
            view.findViewById<View>(R.id.rowTap).setOnClickListener { details(row) }
            view.findViewById<TextView>(R.id.rowAmount).text = "₹${decimal(row.amount)}"
            view.findViewById<TextView>(R.id.rowNote).text = row.note.ifBlank { "No reason" }
            view.findViewById<TextView>(R.id.rowMeta).text = dateTime(row.time)
            // The UPI app that made this payment, for example PhonePe or Google Pay.
            view.findViewById<TextView>(R.id.rowApp).text = row.upiApp.ifBlank { "App not recorded" }
            return view
        }
    }
}
