package dev.quickupi

import android.content.ContentValues
import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest

internal data class Detection(val id: Long, val fields: JSONObject, val payment: Payment?, val dismissed: Boolean) {
    val amount get() = payment?.amount ?: fields.optLong("amount").takeIf { it > 0 }
    val payee get() = payment?.payee?.name ?: fields.optString("payee")
    val time get() = payment?.time ?: fields.optLong("time")
    val category get() = payment?.category ?: fields.optString("category")
    val reason get() = payment?.note ?: fields.optString("reason")
    val source get() = fields.optString("source")
    val reference get() = fields.optString("reference")
}

internal class DetectionStore(private val context: Context) {
    fun pendingCount(): Int = Payments(context).use { db ->
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM detected_expenses d LEFT JOIN payments p ON p.id=d.payment_id WHERE d.dismissed=0 AND (d.payment_id IS NULL OR p.notion_synced=0)",null).use { it.moveToFirst(); it.getInt(0) }
    }
    fun all(): List<Detection> = Payments(context).use { db ->
        db.readableDatabase.rawQuery("SELECT id,fields,payment_id,dismissed FROM detected_expenses ORDER BY id DESC", null).use { c ->
            buildList { while(c.moveToNext()) {
                val payment = if(c.isNull(2)) null else db.get(c.getLong(2))
                add(Detection(c.getLong(0),JSONObject(c.getString(1)),payment,c.getInt(3) == 1 || (!c.isNull(2) && payment == null)))
            } }
        }
    }
    fun pending() = all().filter { !it.dismissed && it.payment?.notionSynced != true }
    fun get(id: Long) = all().firstOrNull { it.id == id }
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    fun accept(parsed: DetectedPayment, source: String, notificationKey: String): Detection? = synchronized(lock) {
        val fingerprint = hash("$source|$notificationKey|${parsed.amount}|${parsed.payee}|${parsed.reference}|${parsed.time}")
        val candidates = all()
        val predictions = suggestions(parsed.payee)
        Payments(context).use { db ->
            val sql = db.writableDatabase
            sql.beginTransaction()
            try {
                val seen = sql.rawQuery("SELECT detection_id FROM detection_hashes WHERE hash=?", arrayOf(fingerprint)).use { it.moveToFirst() }
                if(seen) return@synchronized null
                val existing = candidates.firstOrNull {
                    (parsed.reference.isNotBlank() && it.reference == parsed.reference) ||
                    ((parsed.reference.isBlank() || it.reference.isBlank()) && parsed.amount != null && parsed.amount == it.amount &&
                        parsed.payee.isNotBlank() && DetectedPaymentParser.normalized(parsed.payee) == DetectedPaymentParser.normalized(it.payee) &&
                        kotlin.math.abs(parsed.time - it.time) <= 120000)
                }
                val fields = existing?.fields ?: JSONObject().put("time", parsed.time).put("source", source)
                if(parsed.amount != null) fields.put("amount", parsed.amount)
                if(parsed.payee.isNotBlank() && (fields.optString("payee").isBlank() || (fields.optString("payee").contains('@') && !parsed.payee.contains('@')))) fields.put("payee", parsed.payee)
                if(parsed.reference.isNotBlank()) fields.put("reference", parsed.reference)
                if(existing == null) {
                    fields.put("category", predictions.firstOrNull()?.category.orEmpty())
                    fields.put("reason", predictions.firstOrNull()?.note ?: fields.optString("payee").takeIf { it.isNotBlank() }?.let { "Payment to $it" }.orEmpty())
                }
                val paymentId = existing?.payment?.id ?: if(existing?.dismissed != true && fields.optLong("amount") > 0 && fields.optString("payee").isNotBlank())
                    db.record(Payee("",fields.optString("payee")),fields.getLong("amount"),fields.optString("reason"),fields.optString("category"),upiApp=source,time=fields.getLong("time"),resultStatus=Status.UNKNOWN) else null
                val values = ContentValues().apply { put("fields", fields.toString()); if(paymentId != null) put("payment_id",paymentId) }
                val id = existing?.id ?: sql.insertOrThrow("detected_expenses", null, values)
                if(existing != null) sql.update("detected_expenses", values, "id=?", arrayOf(id.toString()))
                if(existing?.payment?.status == Status.UNKNOWN && !fields.optBoolean("edited")) {
                    sql.execSQL("UPDATE payments SET payee_name=? WHERE id=?",arrayOf(fields.optString("payee"),existing.payment.id))
                }
                sql.insertOrThrow("detection_hashes", null, ContentValues().apply { put("hash",fingerprint); put("detection_id",id) })
                sql.setTransactionSuccessful()
                if(existing?.dismissed == true || existing?.payment?.notionSynced == true) null else Detection(id, fields, paymentId?.let(db::get), false)
            } finally { sql.endTransaction() }
        }
    }
    fun suggestions(payee: String): List<Payment> {
        val key = DetectedPaymentParser.normalized(payee)
        if(key.length < 3) return emptyList()
        val cached = NotionSync(context).cachedTransactions()
        val local = Payments(context).use { it.all() }.filter { it.status == Status.SUCCESS }
        val edited = all().filter { !it.dismissed && it.fields.optBoolean("edited") && it.category.isNotBlank() }.map {
            it.payment ?: Payment(-it.id,Payee("",it.payee),it.amount ?: 0,it.reason,it.time,Status.UNKNOWN,it.category)
        }
        val history = (local + edited + cached).distinctBy { it.notionPageId ?: "local-${it.id}" }
        val exact = history.filter { it.category.isNotBlank() && DetectedPaymentParser.normalized(it.payee.name) == key }
        val repeatedWording = if(exact.isEmpty() && key.length >= 6) history.filter {
            it.category.isNotBlank() && DetectedPaymentParser.normalized(it.note).contains(key)
        }.groupBy { it.category }.values.filter { it.size >= 2 }.flatten() else emptyList()
        return (exact + repeatedWording)
            .groupBy { it.category }.values.sortedByDescending { it.size }.map { group ->
                group.groupBy { it.note.trim().lowercase(java.util.Locale.ROOT) }.values
                    .sortedWith(compareByDescending<List<Payment>> { it.size }.thenByDescending { it.maxOf { p -> p.time } })
                    .first().maxBy { it.time }
            }.take(2)
    }
    fun save(id: Long, fields: JSONObject) = synchronized(lock) {
        Payments(context).use { db -> db.writableDatabase.update("detected_expenses",ContentValues().apply { put("fields",fields.toString()) },"id=?",arrayOf(id.toString())) }
    }
    fun dismiss(id: Long) = synchronized(lock) {
        val detection = get(id) ?: return@synchronized
        Payments(context).use { db ->
            detection.payment?.let { p ->
                if(p.waitingSync) error("This payment is waiting to update. Wait for the update before removing it.")
                if(!p.notionSynced) db.delete(p.id)
            }
            db.writableDatabase.execSQL("UPDATE detected_expenses SET dismissed=1 WHERE id=?", arrayOf(id))
        }
        DetectionNotifications.cancel(context,id)
    }
    fun confirm(id: Long, category: String? = null): Long = synchronized(lock) {
        val d = requireNotNull(get(id))
        check(!d.dismissed) { "This payment was removed." }
        val amount = requireNotNull(d.amount) { "Amount is not filled." }
        val chosen = category ?: d.category
        require(chosen.isNotBlank()) { "Category is not filled." }
        require(d.reason.isNotBlank()) { "Used for.. is not filled." }
        Payments(context).use { db ->
            val extra = JSONObject(d.fields.optString("extra","{}"))
            extra.put("paynoteReference",d.reference)
            val candidate = Payment(0, Payee(d.fields.optString("upi"),d.payee), amount,d.reason,d.time,Status.SUCCESS,chosen,
                extra=extra.toString(),upiApp=d.source,
                localDate=java.time.Instant.ofEpochMilli(d.time).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString())
            missingExpenseField(candidate,NotionSync(context).schema)?.let { error("$it is not filled.") }
            db.writableDatabase.beginTransaction()
            try {
                val paymentId = d.payment?.id ?: db.record(candidate.payee,amount,d.reason,chosen,candidate.extra,d.source,d.time,Status.UNKNOWN)
                if(d.payment != null) db.edit(d.payment.copy(category=chosen,extra=candidate.extra))
                db.setStatus(paymentId,Status.SUCCESS,"user")
                db.writableDatabase.execSQL("UPDATE detected_expenses SET payment_id=? WHERE id=?",arrayOf(paymentId,id))
                db.writableDatabase.setTransactionSuccessful()
                paymentId
            } finally { db.writableDatabase.endTransaction() }
        }
    }
    companion object { private val lock = Any() }
}
