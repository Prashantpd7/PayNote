package dev.quickupi

import android.app.*
import android.content.*
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

internal object PaymentNotificationSources {
    val packages = mapOf(
        "com.phonepe.app" to "PhonePe", "com.google.android.apps.nbu.paisa.user" to "Google Pay",
        "net.one97.paytm" to "Paytm", "in.org.npci.upiapp" to "BHIM",
        "in.amazon.mShop.android.shopping" to "Amazon Pay", "com.dreamplug.androidapp" to "CRED",
        "com.whatsapp" to "WhatsApp", "com.sbi.lotusintouch" to "YONO SBI",
        "com.sbi.SBIFreedomPlus" to "YONO Lite", "com.snapwork.hdfc" to "HDFC Bank",
        "com.hdfcbank.android.now" to "HDFC Bank",
        "com.csam.icici.bank.imobile" to "ICICI iMobile", "com.axis.mobile" to "Axis Bank",
        "com.msf.kbank.mobile" to "Kotak", "com.Version1" to "PNB ONE",
        "com.bankofbaroda.mconnect" to "Bank of Baroda", "com.canarabank.mobility" to "Canara Bank",
        "com.infrasoft.uboi" to "Union Bank")
    fun name(context: Context, pkg: String): String? = packages[pkg]
        ?: if(pkg == Telephony.Sms.getDefaultSmsPackage(context)) "Bank SMS" else null
}

// Parsing/storage must not wait behind a Notion HTTP request on expenseWorker.
internal val detectionWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

internal object DetectionRuntime {
    @Volatile var connected = false
    private var lastRebind = 0L
    fun reconnect(context: Context) {
        if(connected || !DetectionPreference.enabled(context) || !DetectionNotifications.access(context)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if(now-lastRebind < 30000 && lastRebind != 0L) return
        lastRebind=now
        runCatching { NotificationListenerService.requestRebind(ComponentName(context,PaymentNotificationListener::class.java)) }
    }
    fun event(context: Context, source: String, outcome: String) {
        // Only a fixed outcome code, allowlisted source name and timestamp. Never text/amount/OTP.
        context.getSharedPreferences("detection_health",Context.MODE_PRIVATE).edit()
            .putString("lastSource",source).putString("lastOutcome",outcome).putLong("lastEvent",System.currentTimeMillis()).apply()
    }
}

internal data class NotificationPaymentText(val text: String,val time: Long? = null)
internal fun notificationPaymentTexts(notification: Notification): List<NotificationPaymentText> {
    if(notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return emptyList()
    val extras=notification.extras
    val title=extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()
        ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val lines=extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { NotificationPaymentText("$title\n$it") }.orEmpty()
    val messages=runCatching { androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.messages.orEmpty()
        .map { NotificationPaymentText("${it.sender ?: title}\n${it.text}",it.timestamp.takeIf { stamp -> stamp > 0 }) } }.getOrDefault(emptyList())
    if(messages.isNotEmpty()) return messages.takeLast(20).distinct()
    if(lines.isNotEmpty()) return lines.takeLast(20).distinct()
    return listOf(NotificationPaymentText(listOf(title,extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
        .filterNotNull().distinct().joinToString("\n")))
}

class PaymentNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        DetectionRuntime.connected=true
        getSharedPreferences("detection_health",MODE_PRIVATE).edit().putBoolean("connected",true).apply()
        runCatching { activeNotifications?.forEach(::onNotificationPosted) }
    }
    override fun onListenerDisconnected() {
        DetectionRuntime.connected=false
        getSharedPreferences("detection_health",MODE_PRIVATE).edit().putBoolean("connected",false).apply()
        DetectionNotifications.health(this)
        runCatching { requestRebind(ComponentName(this,PaymentNotificationListener::class.java)) }
    }
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if(!DetectionPreference.enabled(this)) return
        val source = PaymentNotificationSources.name(this,sbn.packageName) ?: return
        val texts = notificationPaymentTexts(sbn.notification)
        texts.forEachIndexed { index,text -> process(sbn,source,text,index) }
    }
    override fun onDestroy() {
        DetectionRuntime.connected=false
        super.onDestroy()
    }
    private fun process(sbn: StatusBarNotification,source: String,entry: NotificationPaymentText,index: Int) {
        val text=entry.text
        val parsed = DetectedPaymentParser.parse(text,entry.time ?: sbn.postTime)
        if(parsed == null) {
            DetectionRuntime.event(this,source,if(DetectedPaymentParser.rewardOnly(text)) "reward" else "no_payment_details")
            return
        }
        // SMS and chat apps also carry arbitrary conversations. Bank sender IDs allow
        // incomplete debit alerts to reach review without accepting ordinary messages.
        val title = text.substringBefore('\n')
        val bankSender = Regex("(?i)\\b(?:[a-z]{2}-)?(?:hdfcbk|icicib|sbiupi|sbiinb|sbiatm|sbipsg|axisbn|axisbk|kotakb|pnbbnk|bobtxn|canbnk|unionb)(?:-[a-z])?\\b").containsMatchIn(title)
        if(source == "Bank SMS" && ((!text.contains("debited",true) && !text.contains("sent",true)) || (!bankSender && parsed.reference.isBlank()))) return
        if(source == "WhatsApp" && (!text.contains("debited",true) || parsed.reference.isBlank())) return
        detectionWorker.execute {
            if(!DetectionPreference.enabled(this)) return@execute
            try {
                val detection = DetectionStore(this).accept(parsed,source,"${sbn.key}:$index") ?: return@execute
                getSharedPreferences("detection_health",MODE_PRIVATE).edit().putLong("last",System.currentTimeMillis()).apply()
                DetectionRuntime.event(this,source,"detected")
                DetectionNotifications.show(this,detection)
            } catch (_: Exception) {
                DetectionRuntime.event(this,source,"retry")
                DetectionNotifications.health(this)
            }
        }
    }
}

class DetectionBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action != Intent.ACTION_BOOT_COMPLETED) return
        scheduleSyncRetry(context)
        if(DetectionNotifications.access(context)) runCatching {
            NotificationListenerService.requestRebind(ComponentName(context,PaymentNotificationListener::class.java))
        }
    }
}

internal object DetectionNotifications {
    fun access(context: Context): Boolean {
        val component = ComponentName(context,PaymentNotificationListener::class.java)
        if(android.os.Build.VERSION.SDK_INT >= 27) return (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .isNotificationListenerAccessGranted(component)
        return Settings.Secure.getString(context.contentResolver,"enabled_notification_listeners")
            .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component }
    }
    private fun manager(context: Context) = (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).apply {
        createNotificationChannel(NotificationChannel("detected","Detected payments",NotificationManager.IMPORTANCE_DEFAULT))
    }
    fun cancel(context: Context,id: Long) = manager(context).cancel("detected-$id",1)
    fun open(context: Context) = PendingIntent.getActivity(context,0,Intent(context,PendingPaymentsActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun health(context: Context) {
        if(!DetectionPreference.enabled(context)) return
        val body = if(access(context)) "PayNote cannot detect payments — reconnect notification access." else "PayNote cannot detect payments — notification access is off."
        runCatching { manager(context).notify("detection-health",1,Notification.Builder(context,"detected")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle(body).setContentIntent(open(context)).build()) }
    }
    fun show(context: Context,d: Detection) {
        val builder = Notification.Builder(context,"detected").setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(if(d.amount != null && d.payee.isNotBlank()) "₹${decimal(d.amount!!)} paid to ${d.payee}" else "Check details")
            .setContentText(d.reason.ifBlank { "Review the detected payment in PayNote." }).setContentIntent(open(context)).setOnlyAlertOnce(true)
        val choices = (listOf(d.category) + DetectionStore(context).suggestions(d.payee).map { it.category }).filter { it.isNotBlank() }.distinct().take(2)
        choices.forEach { category ->
            val intent = Intent(context,DetectionActionReceiver::class.java).setAction("category").setData(android.net.Uri.parse("paynote://detection/${d.id}/${android.net.Uri.encode(category)}"))
                .putExtra("id",d.id).putExtra("category",category)
            builder.addAction(Notification.Action.Builder(null,category,PendingIntent.getBroadcast(context,0,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
        }
        val reply = Intent(context,DetectionActionReceiver::class.java).setAction("reason").setData(android.net.Uri.parse("paynote://reason/${d.id}")).putExtra("id",d.id)
        builder.addAction(Notification.Action.Builder(null,"Add reason",PendingIntent.getBroadcast(context,0,reply,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE))
            .addRemoteInput(RemoteInput.Builder("reason").setLabel("Reason for payment").build()).build())
        runCatching { manager(context).notify("detected-${d.id}",1,builder.build()) }
    }
}

class DetectionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        val pending = goAsync()
        expenseWorker.execute {
            try {
                val store = DetectionStore(context)
                val id = intent.getLongExtra("id",0)
                val d = store.get(id) ?: return@execute
                if(d.dismissed || d.payment?.notionSynced == true) return@execute
                if(intent.action == "reason") {
                    val reason = RemoteInput.getResultsFromIntent(intent)?.getCharSequence("reason")?.toString()?.trim()?.take(280) ?: return@execute
                    store.save(id,d.fields.put("reason",reason))
                    d.payment?.let { p -> Payments(context).use { it.edit(p.copy(note=reason)) } }
                    store.get(id)?.let { DetectionNotifications.show(context,it) }
                } else if(intent.action == "category") {
                    val category = intent.getStringExtra("category") ?: return@execute
                    val paymentId = store.confirm(id,category)
                    scheduleSyncRetry(context)
                    DetectionNotifications.cancel(context,id)
                    runCatching { updateExpenses(context,listOf(paymentId)) }
                }
            } catch (_: Exception) {
                storeFailure(context,intent.getLongExtra("id",0))
            } finally { pending.finish() }
        }
    }
    private fun storeFailure(context: Context,id: Long) { DetectionStore(context).get(id)?.let { DetectionNotifications.show(context,it) } }
}
