package dev.quickupi

import android.Manifest
import android.app.DatePickerDialog
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.activity.result.contract.ActivityResultContracts
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.OnBackPressedCallback
import java.time.LocalDate
import java.time.ZoneId
import kotlin.concurrent.thread
import org.json.JSONArray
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
    private data class PendingPayment(
        val payee: Payee,
        val amount: Long,
        val note: String,
        val category: String,
        val extra: String,
        val upiApp: String,
        val createdAt: Long,
        val committedId: Long = 0L
    )

    private var selected: Payee? = null
    private val pendingCountHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pendingCountRefresh = object : Runnable {
        override fun run() {
            val count = DetectionStore(this@MainActivity).pendingCount()
            findViewById<TextView>(R.id.pendingCount).apply { text=count.toString(); visibility=if(count == 0) View.GONE else View.VISIBLE }
            pendingCountHandler.postDelayed(this,2000)
        }
    }
    private var pendingAttempt: PendingPayment? = null
    private var awaitingExternalApp = false
    private lateinit var expenses: ExpenseUi
    private lateinit var fields: ExpenseFields
    private var fieldSchema = ""
    private var networkRegistered = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                if (!isDestroyed && !isFinishing && ::expenses.isInitialized) {
                    expenses.syncPending()
                }
            }
        }
    }

    private enum class Page { HOME, SCAN, NUMBER, PAY, HISTORY }
    private lateinit var pages: ViewFlipper
    private var page = Page.HOME
    private var historyQuery = ""
    private var historyMonth: YearMonth? = null
    internal var lastHistoryMonthDialog: AlertDialog? = null
    private var report = ReportRange()
    private var senderLabel = ""
    private var cameraRequested = false
    private var upiApp: UpiApp? = null
    private var qrToSave: String? = null
    internal var lastNativePaymentDialog: AlertDialog? = null
    private val saveOriginalQr = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val recipient = qrToSave?.let(Payee::parse)
        qrToSave = null
        if (uri != null && recipient != null) {
            val resolver = contentResolver
            thread {
                val saved = runCatching {
                    val bitmap = originalQrImage(recipient)
                    try {
                        requireNotNull(resolver.openOutputStream(uri)).use {
                            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally { bitmap.recycle() }
                }.isSuccess
                runOnUiThread {
                    if (!isDestroyed) toast(if (saved) "QR saved. Select it from your UPI app's scanner."
                        else "Could not save this QR. Use the original image or scan it directly.")
                }
            }
        }
    }
    internal var lastDeleteOptionsDialog: AlertDialog? = null
    internal var lastDeleteConfirmationDialog: AlertDialog? = null
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (page == Page.SCAN) {
            if (granted) camera.start() else hint("Allow camera access or pick a QR image.")
        }
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (page == Page.SCAN) {
            if (uri != null) camera.scanFile(uri)
            else if (allowed(Manifest.permission.CAMERA)) camera.start()
            else hint("Pick a QR image or allow camera access.")
        }
    }
    private val cameraSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (page == Page.SCAN && allowed(Manifest.permission.CAMERA)) camera.start()
    }
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) exportPdf() else toast("Downloads permission is needed to save the PDF.")
    }
    private val paymentResult = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val status = returnedPaymentStatus(result.data)
        val attempt = pendingAttempt
        val returnedId = attempt?.committedId?.takeIf { it > 0 }
            ?: getSharedPreferences("payment_return", MODE_PRIVATE).getLong("id", 0)
        if (returnedId > 0 && status != null) {
            try {
                if (db.applyAppResult(returnedId, status) && db.get(returnedId)?.canSync == true) {
                    expenses.autoSync(listOf(returnedId))
                }
            } catch (_: android.database.SQLException) {
                toast("Could not update payment. Check its status in history.")
            }
        }
        // RESULT_OK/CANCELED alone does not establish whether money moved.
        // Keep the durable attempt association for apps that deliver a late callback.
        awaitingExternalApp = false
        pendingAttempt = null
        pay.isEnabled = true
        updatePayState()
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<Button>(R.id.openPending).setOnClickListener { startActivity(Intent(this,PendingPaymentsActivity::class.java)) }
        qrToSave = savedInstanceState?.getString("qrToSave")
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
        expenses = ExpenseUi(this, db, changed = {
            refresh()
            if (fieldSchema != expenses.api.schema.toString()) renderFields(fields.category,fields.extras())
        })
        expenses.status()
        findViewById<Button>(R.id.notion).setOnClickListener { expenses.connect() }
        renderFields(savedInstanceState?.getString("draftCategory").orEmpty(),JSONObject(savedInstanceState?.getString("draftExtra") ?: "{}"))
        savedInstanceState?.let {
            val id = it.getString("upi")
            if (id != null) selected = it.getString("originalQr")?.let(Payee::parse) ?: Payee(id, it.getString("name") ?: id)
            val pendingId = it.getString("pendingPayeeId")
            if (pendingId != null) {
                pendingAttempt = PendingPayment(
                    payee = Payee(pendingId, it.getString("pendingPayeeName") ?: pendingId),
                    amount = it.getLong("pendingAmount"),
                    note = it.getString("pendingNote").orEmpty(),
                    category = it.getString("pendingCategory").orEmpty(),
                    extra = it.getString("pendingExtra") ?: "{}",
                    upiApp = it.getString("pendingUpiApp").orEmpty(),
                    createdAt = it.getLong("pendingCreatedAt"),
                    committedId = it.getLong("pendingCommittedId")
                )
            }
            awaitingExternalApp = it.getBoolean("awaitingExternalApp")
            page = Page.valueOf(it.getString("page") ?: Page.HOME.name).takeIf { restored -> restored == Page.HOME || restored == Page.HISTORY } ?: Page.HOME
            historyQuery = it.getString("historyQuery").orEmpty()
            historyMonth = it.getString("historyMonth")?.let { value -> runCatching { YearMonth.parse(value) }.getOrNull() }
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
        findViewById<Button>(R.id.pickImage).setOnClickListener {
            camera.stop()
            try {
                pickImage.launch("image/*")
            } catch (_: ActivityNotFoundException) {
                hint("No image picker available. Tap Rescan to use the camera.")
            }
        }
        findViewById<Button>(R.id.reset).setOnClickListener { startCamera() }
        findViewById<Button>(R.id.lookup).setOnClickListener { checkNumber() }
        findViewById<EditText>(R.id.mobile).setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) { checkNumber(); true } else false
        }
        pay.isEnabled = pendingAttempt == null
        val watcher = object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { updatePayState() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        }
        amount.addTextChangedListener(watcher)
        note.addTextChangedListener(watcher)
        findViewById<Button>(R.id.chooseApp).setOnClickListener { chooseUpiApp() }
        pay.setOnClickListener { initiate() }
        findViewById<Button>(R.id.nativePay).setOnClickListener { showNativePaymentHelp() }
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
        setupHistoryControls()
        lifecycle.addObserver(DetectionPermissions(this))
        show(page, restoring = savedInstanceState != null)
    }

    override fun onStart() {
        super.onStart()
        pendingCountHandler.post(pendingCountRefresh)
        registerNetworkRetry()
        expenses.refresh(silent = true)
        expenses.syncPending()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        val count = DetectionStore(this).pending().size
        findViewById<TextView>(R.id.pendingCount).apply { text=count.toString(); visibility=if(count == 0) View.GONE else View.VISIBLE }
        val detectionHealth = getSharedPreferences("detection_health",MODE_PRIVATE)
        val access = DetectionNotifications.access(this)
        if(detectionHealth.getBoolean("wasEnabled",false) && !access) DetectionNotifications.health(this)
        detectionHealth.edit().putBoolean("wasEnabled",access).apply()
        val attempt = pendingAttempt ?: return
        if (attempt.committedId > 0L) {
            pendingAttempt = null
            awaitingExternalApp = false
            pay.isEnabled = true
            updatePayState()
            refresh()
        } else {
            // Returned without leaving PayNote (for example, cancelled the chooser sheet).
            clearPending()
        }
    }

    override fun onStop() {
        pendingCountHandler.removeCallbacks(pendingCountRefresh)
        super.onStop()
        unregisterNetworkRetry()
    }

    private fun registerNetworkRetry() {
        if (networkRegistered) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        if (runCatching { cm.registerDefaultNetworkCallback(networkCallback) }.isSuccess) {
            networkRegistered = true
        }
    }

    private fun unregisterNetworkRetry() {
        if (!networkRegistered) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(networkCallback) }
        networkRegistered = false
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
        pay.alpha = if (pendingAttempt == null && formReady()) 1f else 0.45f
        findViewById<Button>(R.id.nativePay).isEnabled = pendingAttempt == null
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
                findViewById<Button>(R.id.nativePay).visibility = if (recipient.isMobile) View.GONE else View.VISIBLE
                applyUpiApp()
                if (!restoring) {
                    amount.setText(recipient.fixedAmount?.let(::decimal).orEmpty())
                    amount.error = null
                    note.text.clear()
                    note.error = null
                    renderFields()
                }
                amount.isEnabled = recipient.fixedAmount == null
                if (recipient.isSignedQr) {
                    findViewById<TextView>(R.id.payHint).apply {
                        visibility = View.VISIBLE
                        text = "This QR's payment details are protected. Your expense note stays in PayNote. Confirm the amount in your UPI app before paying."
                    }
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

    private fun initiate(inApp: Boolean = false) {
        if (pendingAttempt != null) return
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
        val uri = if (recipient.isMobile) null else try {
            recipient.paymentUri(paid, message)
        } catch (e: IllegalArgumentException) {
            amount.error = e.message
            return
        }
        pendingAttempt = PendingPayment(
            payee = recipient,
            amount = paid,
            note = message,
            category = fields.category,
            extra = fields.extras().toString(),
            upiApp = app?.name.orEmpty(),
            createdAt = System.currentTimeMillis()
        )
        awaitingExternalApp = false
        pay.isEnabled = false
        updatePayState()
        if (inApp) {
            openForDirectPayment(recipient, app)
            return
        }
        if (recipient.isMobile) {
            payByNumber(recipient, app)
            return
        }
        requireNotNull(uri)
        if (app == null) return fallback(uri, recipient)
        for (direct in UpiApps.paymentIntents(app, uri)) {
            if (direct.resolveActivity(packageManager) == null) continue
            try {
                launchExternalPayment(direct)
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        appNotOpened(app, uri, recipient)
    }

    private fun showNativePaymentHelp() {
        val recipient = selected ?: return
        if (pendingAttempt != null) return
        val builder = AlertDialog.Builder(this)
            .setTitle("Pay inside your UPI app")
            .setMessage("If the payment link is declined, first check that the earlier attempt failed and no money was debited.\n\nOpen your UPI app and scan the original QR, or select its saved image in the scanner. For a personal transfer you can also paste the copied UPI ID. Confirm the recipient and amount there.\n\nSaving the QR keeps its original payment details; it does not add the amount or expense note entered here. Image payments may have lower limits.\n\nReturn to PayNote and confirm the actual payment status. Opening the app does not confirm payment.")
            .setPositiveButton("Open UPI app") { _, _ -> initiate(inApp = true) }
            .setNegativeButton("Cancel", null)
        if (recipient.originalQr != null) builder.setNeutralButton("Save original QR") { _, _ ->
            qrToSave = recipient.originalQr
            saveOriginalQr.launch("PayNote-original-QR.png")
        }
        lastNativePaymentDialog = builder.show().also { it.shade() }
    }

    private fun openForDirectPayment(recipient: Payee, app: UpiApp?) {
        val launch = app?.let { packageManager.getLaunchIntentForPackage(it.pkg) }
        if (launch == null) {
            clearPending()
            toast("Choose an installed UPI app first.")
            return
        }
        copyId(recipient)
        try {
            // Launch the app's home screen, not another payment deep link.
            launchExternalPackage(launch)
        } catch (_: RuntimeException) {
            clearPending()
            toast("Could not open ${app.name}. Open it from your home screen.")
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
        // Copy the mobile number, then open the chosen UPI app. History is recorded only after leaving PayNote.
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(recipient.identifierLabel, recipient.id))
        if (app == null) return numberNotOpened("No UPI app found",
            "The mobile number is copied. Install PhonePe, Google Pay or another UPI app in Play Store, then pay.")
        val launch = packageManager.getLaunchIntentForPackage(app.pkg)
        if (launch == null) return numberNotOpened("${app.name} did not open",
            "${app.name} could not open. The mobile number is copied.")
        try {
            launchExternalPackage(launch)
        } catch (e: ActivityNotFoundException) {
            numberNotOpened("${app.name} did not open", "The mobile number is copied. ${app.name} could not open.")
        } catch (e: SecurityException) {
            numberNotOpened("${app.name} did not open", "The mobile number is copied. ${app.name} could not open.")
        }
    }

    private fun launchExternalPackage(intent: Intent) {
        awaitingExternalApp = true
        try {
            startActivity(intent)
            commitPendingAttempt()
        } catch (e: RuntimeException) {
            awaitingExternalApp = false
            throw e
        }
    }

    private fun launchExternalPayment(intent: Intent) {
        awaitingExternalApp = true
        try {
            paymentResult.launch(intent)
            commitPendingAttempt()
        } catch (e: RuntimeException) {
            awaitingExternalApp = false
            throw e
        }
    }

    private fun commitPendingAttempt(resultStatus: Status = Status.UNKNOWN): Long {
        val attempt = pendingAttempt ?: return 0L
        if (attempt.committedId > 0) return attempt.committedId
        return try {
            val id = db.record(
                payee = attempt.payee,
                paise = attempt.amount,
                note = attempt.note,
                category = attempt.category,
                extra = attempt.extra,
                upiApp = attempt.upiApp,
                time = attempt.createdAt,
                resultStatus = resultStatus
            )
            awaitingExternalApp = false
            pendingAttempt = attempt.copy(committedId = id)
            getSharedPreferences("payment_return", MODE_PRIVATE).edit().putLong("id", id).commit()
            show(Page.HISTORY)
            if (resultStatus == Status.SUCCESS) {
                expenses.autoSync(listOf(id))
            }
            id
        } catch (_: android.database.SQLException) {
            toast("Could not save this payment. Check your storage and try again.")
            0L
        }
    }

    private fun clearPending() {
        awaitingExternalApp = false
        pendingAttempt = null
        pay.isEnabled = true
        updatePayState()
        refresh()
    }

    private fun numberNotOpened(title: String, message: String) {
        clearPending()
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK", null).show().shade()
    }

    private fun appNotOpened(app: UpiApp, uri: Uri, recipient: Payee) {
        val enabled = UpiApps.isEnabled(this, app.pkg)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (enabled) "${app.name} could not open this payment" else "${app.name} is turned off or sleeping")
            .setMessage(
                if (enabled) "${app.name} did not accept the direct UPI payment link on this phone. You can open ${app.name} with the UPI ID copied, or choose another UPI app."
                else "${app.name} cannot open payment links while it is disabled or in deep sleep. Open App settings to enable it, or choose another UPI app."
            )
            .setNeutralButton("Other UPI apps") { _, _ -> fallback(uri, recipient) }
            .setNegativeButton("Cancel") { _, _ -> clearPending() }
            .setOnCancelListener { clearPending() }
        if (!enabled) {
            dialog.setPositiveButton("App settings") { _, _ ->
                clearPending()
                runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.pkg, null)))
                }.onFailure { toast("Open App settings for ${app.name} to enable it.") }
            }
        } else {
            packageManager.getLaunchIntentForPackage(app.pkg)?.let { launch ->
                dialog.setPositiveButton("Open ${app.name}") { _, _ ->
                    copyId(recipient)
                    try {
                        launchExternalPackage(launch)
                    } catch (_: RuntimeException) {
                        clearPending()
                        toast("Could not open ${app.name}.")
                    }
                }
            }
        }
        dialog.show().shade()
    }

    private fun fallback(uri: Uri, recipient: Payee) {
        copyId(recipient)
        val generic = Intent(Intent.ACTION_VIEW, uri)
        try {
            if (generic.resolveActivity(packageManager) == null) throw ActivityNotFoundException()
            launchExternalPayment(Intent.createChooser(generic, "Pay using UPI"))
        } catch (e: RuntimeException) {
            clearPending()
            toast("No UPI app available. ${recipient.identifierLabel} copied.")
        }
    }

    private fun copyId(payee: Payee) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(payee.identifierLabel, payee.id))
        toast("${payee.identifierLabel} copied to clipboard.")
    }

    private fun confirmDelete(row: Payment) {
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val options = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), 0)
        }
        val fromNotion = CheckBox(this).apply {
            text = "Delete from Notion"
            minHeight = dp(48)
        }
        val fromApp = CheckBox(this).apply {
            text = "Delete from PayNote"
            minHeight = dp(48)
            visibility = if (row.notionOnly) View.GONE else View.VISIBLE
        }
        fromNotion.isChecked = row.notionOnly
        options.addView(fromNotion, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        options.addView(fromApp, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val dialog = AlertDialog.Builder(this)
            .setTitle("Delete payment")
            .setMessage(if (row.notionOnly) "This transaction exists only in Notion." else "Choose where to delete this payment.")
            .setView(options)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue", null)
            .create()
        lastDeleteOptionsDialog = dialog
        dialog.show()
        val continueButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun updateContinueState() {
            continueButton.isEnabled = fromNotion.isChecked || fromApp.isChecked
        }
        fromNotion.setOnCheckedChangeListener { _, _ -> updateContinueState() }
        fromApp.setOnCheckedChangeListener { _, _ -> updateContinueState() }
        updateContinueState()
        continueButton.setOnClickListener {
            val deleteFromNotion = fromNotion.isChecked
            val deleteFromApp = fromApp.isChecked
            dialog.dismiss()
            confirmDelete(row, deleteFromNotion, deleteFromApp)
        }
        dialog.shade()
    }

    private fun confirmDelete(row: Payment, fromNotion: Boolean, fromApp: Boolean) {
        val message = when {
            row.notionOnly -> "This transaction will be deleted from Notion."
            fromNotion && fromApp -> "This payment will be deleted from Notion and PayNote."
            fromNotion -> "This payment will be deleted from Notion and kept in PayNote."
            else -> "This payment will be deleted from PayNote and kept in Notion."
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Confirm deletion?")
            .setMessage(message)
            .setNegativeButton("No", null)
            .setPositiveButton("Yes, delete") { _, _ ->
                expenses.deletePayment(row, fromNotion, fromApp)
            }
            .create()
        lastDeleteConfirmationDialog = dialog
        dialog.show()
        dialog.shade()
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
        if (!p.notionOnly || p.payee.name != "Notion transaction") {
            add("Paid to", p.payee.name)
            if (p.payee.id.isNotBlank()) add(p.payee.identifierLabel, p.payee.id)
        }
        add("Date and time", if (p.time == 0L) "" else dateTime(p.time))
        if (!p.notionOnly || p.upiApp.isNotBlank()) add("UPI app", p.upiApp.ifBlank { "App not recorded" })
        if (!p.notionOnly || p.status != Status.UNKNOWN) {
            add("Status", paymentStatusLabel(p.status))
            add("Status source", when (p.resultOrigin) {
                "user" -> "Confirmed by you"
                "upi_app" -> "Reported by UPI app (not bank verified)"
                else -> "No verified payment result"
            })
        }
        val extras = runCatching { JSONObject(p.extra) }.getOrDefault(JSONObject())
        for (field in expenses.api.schema.extraFields()) {
            val id = field.optString("id")
            if (!extras.has(id)) continue
            val raw = extras.opt(id) ?: continue
            val value = when (field.optString("type")) {
                "multi_select" -> runCatching {
                    val values = JSONArray(raw.toString())
                    (0 until values.length()).joinToString(", ") { values.optString(it) }
                }.getOrDefault(raw.toString())
                "checkbox" -> if (raw == true || raw.toString() == "true") "Yes" else "No"
                else -> raw.toString()
            }
            add(field.optString("name"), value)
        }
        add("Notion", when {
            p.notionSynced -> "Updated on Notion ✓"
            p.notionRemoved -> "Not on Notion"
            p.syncError.isNotBlank() -> p.syncError
            else -> "Not updated"
        })
        AlertDialog.Builder(this).setTitle("Payment details")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Close", null).show().shade()
    }

    private fun setupHistoryControls() {
        val search = findViewById<EditText>(R.id.historySearch)
        val list = findViewById<ListView>(R.id.historyList)
        findViewById<SwipeRefreshLayout>(R.id.historyRefresh).apply {
            setColorSchemeColors(android.graphics.Color.parseColor("#075747"))
            setOnRefreshListener {
                hideKeyboard()
                expenses.refresh(force = true, silent = true)
                refresh()
            }
        }
        search.setText(historyQuery)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                historyQuery = s.toString()
                refresh()
                list.setSelection(0)
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        search.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(); true } else false
        }
        findViewById<View>(R.id.clearHistorySearch).setOnClickListener { search.text.clear() }
        findViewById<View>(R.id.clearHistoryFilters).setOnClickListener {
            historyMonth = null
            search.text.clear()
            hideKeyboard()
            search.clearFocus()
            refresh()
            list.setSelection(0)
        }
        findViewById<View>(R.id.historyMonth).setOnClickListener {
            hideKeyboard()
            search.clearFocus()
            val months = history.allRows.map { YearMonth.from(paymentDate(it)) }.distinct().sortedDescending()
            val labels = listOf("All months") + months.map { it.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)) }
            val selectedIndex = historyMonth?.let { months.indexOf(it) + 1 } ?: 0
            lastHistoryMonthDialog = AlertDialog.Builder(this).setTitle("Filter by month")
                .setSingleChoiceItems(labels.toTypedArray(), selectedIndex) { dialog, index ->
                    historyMonth = if (index == 0) null else months[index - 1]
                    refresh()
                    list.setSelection(0)
                    dialog.dismiss()
                }.setNegativeButton("Cancel", null).show().also { it.shade() }
        }
        findViewById<View>(R.id.addExpense).setOnClickListener {
            hideKeyboard()
            expenses.addExpense {
                historyMonth = null
                search.text.clear()
                search.clearFocus()
                refresh()
            }
        }
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) hideKeyboard()
            }
            override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {
                val scrolled = first > 0 || (view?.getChildAt(0)?.top ?: 0) < -16
                findViewById<View>(R.id.historyTop).visibility = if (scrolled && total > 0) View.VISIBLE else View.INVISIBLE
            }
        })
        findViewById<View>(R.id.historyTop).setOnClickListener {
            hideKeyboard()
            list.setSelection(0)
        }
        findViewById<View>(R.id.historyLoadingRow).setOnClickListener {
            if (!expenses.historyLoading) expenses.refresh(silent = false)
        }
    }

    private fun updateHistoryControls() {
        val search = findViewById<EditText>(R.id.historySearch)
        val filtered = historyQuery.isNotEmpty() || historyMonth != null
        findViewById<View>(R.id.clearHistorySearch).visibility = if (historyQuery.isNotEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.clearHistoryFilters).visibility = if (filtered) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.historyMonth).apply {
            text = historyMonth?.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)) ?: "All months"
            isSelected = historyMonth != null
            contentDescription = "Filter by month, $text"
        }
    }

    private fun refresh() {
        history.reload(db.all(), expenses.notionPayments)
        history.notifyDataSetChanged()
        updateHistoryControls()
        val loading = expenses.historyLoading
        val swipe = findViewById<SwipeRefreshLayout>(R.id.historyRefresh)
        if (!loading && swipe.isRefreshing) swipe.isRefreshing = false
        val error = expenses.historyError
        val cached = expenses.historyFromCache && expenses.notionPayments.isNotEmpty()
        findViewById<View>(R.id.historyLoadingRow).visibility = if (!swipe.isRefreshing && (loading || error.isNotEmpty() || cached)) View.VISIBLE else View.GONE
        findViewById<View>(R.id.historyProgress).visibility = if (loading) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.historyLoadingText).text = when {
            loading && history.allRows.isEmpty() -> "Loading Notion history…"
            loading -> "Showing saved history · refreshing Notion…"
            error.isNotEmpty() -> if (history.allRows.isNotEmpty()) "Showing saved history. $error" else error
            else -> "Showing saved Notion history · tap to refresh"
        }
        findViewById<TextView>(R.id.empty).apply {
            visibility = if (history.rows.isEmpty() && !loading) View.VISIBLE else View.GONE
            text = when {
                historyQuery.isNotBlank() || historyMonth != null -> "No matching payments. Try another search or clear the filters."
                error.isNotEmpty() -> "Your Notion history could not be loaded. Tap the message above to retry."
                else -> "No payments recorded yet. Tap + to add an expense."
            }
        }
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
        val rows = history.allRows.filter { report.includes(it.time) }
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
        outState.putString("historyQuery", historyQuery)
        outState.putString("historyMonth", historyMonth?.toString())
        outState.putString("draftCategory",fields.category)
        outState.putString("draftExtra",fields.extras().toString())
        outState.putString("upi", selected?.id)
        outState.putString("name", selected?.name)
        outState.putString("originalQr", selected?.originalQr)
        outState.putString("qrToSave", qrToSave)
        pendingAttempt?.let {
            outState.putString("pendingPayeeId", it.payee.id)
            outState.putString("pendingPayeeName", it.payee.name)
            outState.putLong("pendingAmount", it.amount)
            outState.putString("pendingNote", it.note)
            outState.putString("pendingCategory", it.category)
            outState.putString("pendingExtra", it.extra)
            outState.putString("pendingUpiApp", it.upiApp)
            outState.putLong("pendingCreatedAt", it.createdAt)
            outState.putLong("pendingCommittedId", it.committedId)
        }
        outState.putBoolean("awaitingExternalApp", awaitingExternalApp)
        outState.putString("page", page.name)
        outState.putString("from", report.from?.toString())
        outState.putString("until", report.through?.toString())
        outState.putString("sender", senderLabel)
        outState.putBoolean("cameraRequested", cameraRequested)
    }

    override fun onDestroy() {
        unregisterNetworkRetry()
        expenses.stopRetries()
        camera.close()
        db.close()
        super.onDestroy()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private inner class History : BaseAdapter() {
        var rows = emptyList<Payment>()
        var allRows = emptyList<Payment>()
        private var entries = emptyList<Any>()
        private var groups = emptyMap<YearMonth,List<Payment>>()
        fun reload(localPayments: List<Payment>, notionPayments: List<Payment>) {
            val localOverrides = localPayments.filter { !it.notionSynced && it.source == expenses.api.source }
                .mapNotNull { it.notionPageId }.toSet()
            val remote = notionPayments.filterNot { it.notionPageId in localOverrides }
            val notionPageIds = remote.mapNotNull { it.notionPageId }.toSet()
            allRows = (localPayments.filterNot {
                it.source == expenses.api.source && it.notionPageId?.let(notionPageIds::contains) == true
            } + remote).sortedWith(compareByDescending<Payment> { it.time }.thenByDescending { it.id })
            rows = filterHistory(allRows, historyQuery, historyMonth)
            groups = rows.groupBy { row ->
                val date = runCatching { LocalDate.parse(row.localDate) }.getOrElse {
                    java.time.Instant.ofEpochMilli(row.time).atZone(ZoneId.systemDefault()).toLocalDate()
                }
                YearMonth.from(date)
            }.toSortedMap(reverseOrder())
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
                return this@MainActivity.column().apply {
                    setPadding(0, dp(if (position == 0) 2 else 16), 0, dp(6))
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        addView(TextView(context).apply {
                            text = month
                            textSize = 15f
                            setTextColor(android.graphics.Color.parseColor("#5A6F67"))
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                        addView(TextView(context).apply {
                            text = "₹${sum.setScale(2).toPlainString()}"
                            textSize = 15f
                            gravity = android.view.Gravity.END
                            setTextColor(android.graphics.Color.parseColor("#5A6F67"))
                            setTypeface(typeface, android.graphics.Typeface.BOLD)
                        }, LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ))
                    }, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                }
            }
            val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.payment_row, parent, false)
            val row = item as Payment
            val editButton = view.findViewById<ImageButton>(R.id.editExpense)
            val updateButton = view.findViewById<Button>(R.id.updateExpense)
            editButton.visibility = View.VISIBLE
            editButton.setOnClickListener { expenses.editor(row) }
            view.findViewById<ImageButton>(R.id.deleteExpense).apply {
                contentDescription = "Delete payment"
                isEnabled = !expenses.syncing(row.id)
                setOnClickListener { confirmDelete(row) }
            }
            updateButton.apply {
                val syncingNow = expenses.syncing(row.id)
                val missing = if (row.canSync && !row.notionSynced && !row.notionRemoved)
                    missingExpenseField(row, expenses.api.schema) else null
                val colorHex: String
                var backgroundRes = R.drawable.notion_waiting
                var clickable = false
                var action: (() -> Unit)? = null
                text = when {
                    syncingNow -> {
                        colorHex = "#8A5A00"
                        backgroundRes = R.drawable.notion_waiting
                        "Updating on Notion…"
                    }
                    row.notionSynced -> {
                        colorHex = "#096343"
                        backgroundRes = R.drawable.notion_updated
                        "Updated on Notion ✓"
                    }
                    row.status != Status.SUCCESS && !row.manualSync -> {
                        colorHex = "#A43334"
                        backgroundRes = R.drawable.notion_attention
                        clickable = true
                        action = { expenses.paymentStatusMenu(row) }
                        paymentStatusLabel(row.status) + " · tap"
                    }
                    row.notionRemoved -> {
                        colorHex = "#A14F4F"
                        backgroundRes = R.drawable.notion_attention
                        clickable = true
                        action = { expenses.addToNotion(row) }
                        "Update on Notion"
                    }
                    !expenses.api.connected -> {
                        colorHex = "#8A5A00"
                        clickable = true
                        action = { expenses.connect() }
                        if (expenses.api.hasKey) "Waiting — finish Notion setup" else "Waiting — connect Notion to update"
                    }
                    missing != null -> {
                        colorHex = "#A43334"
                        backgroundRes = R.drawable.notion_attention
                        clickable = true
                        action = { expenses.editor(row) }
                        "$missing is not filled."
                    }
                    row.syncError.isNotBlank() -> {
                        colorHex = "#A43334"
                        backgroundRes = R.drawable.notion_attention
                        clickable = true
                        action = { expenses.sync(listOf(row.id)) }
                        row.syncError
                    }
                    else -> {
                        colorHex = "#8A5A00"
                        clickable = true
                        action = { expenses.sync(listOf(row.id)) }
                        "Waiting to update on Notion…"
                    }
                }
                setTextColor(android.graphics.Color.parseColor(colorHex))
                setBackgroundResource(backgroundRes)
                gravity = android.view.Gravity.CENTER
                isEnabled = clickable
                isClickable = clickable
                setOnClickListener { action?.invoke() }
            }
            view.setBackgroundResource(
                if (row.notionSynced) R.drawable.card_done else R.drawable.card_attention
            )
            // The card shows only the reason, the amount, the time and the app.
            // A tap on this part opens the full details.
            view.findViewById<View>(R.id.rowTap).setOnClickListener { details(row) }
            view.findViewById<TextView>(R.id.rowAmount).text = "₹${decimal(row.amount)}"
            view.findViewById<TextView>(R.id.rowNote).text = row.note.ifBlank { "No reason" }
            view.findViewById<TextView>(R.id.rowMeta).text = dateTime(row.time)
            view.findViewById<TextView>(R.id.rowPaymentStatus).apply {
                visibility = if (row.notionOnly || row.isManualEntry || (!row.canSync && !row.notionSynced)) View.GONE else View.VISIBLE
                text = paymentStatusLabel(row.status) + when (row.resultOrigin) {
                    "user" -> " · confirmed by you"
                    "upi_app" -> " · reported by app"
                    else -> ""
                }
                isEnabled = !expenses.syncing(row.id)
                setOnClickListener { expenses.paymentStatusMenu(row) }
            }
            // The UPI app that made this payment, for example PhonePe or Google Pay.
            view.findViewById<TextView>(R.id.rowApp).text =
                if (row.notionOnly) "Notion" else row.upiApp.ifBlank { "App not recorded" }
            return view
        }
    }
}
