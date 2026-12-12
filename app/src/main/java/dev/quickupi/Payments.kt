package dev.quickupi

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class Status { SUCCESS, INITIATED, FAILED, UNKNOWN, PENDING }

data class Payee(val id: String, val name: String) {
    companion object {
        private val address = Regex("[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+")
        private val mobile = Regex("[6-9][0-9]{9}")
        fun fromMobile(input: String): Payee? {
            val number = input.trim().replace(" ", "").replace("-", "").removePrefix("+91")
            return if (mobile.matches(number)) Payee(number, number) else null
        }

        fun parse(raw: String): Payee? {
            val uri = Uri.parse(raw)
            if (!uri.scheme.equals("upi", true) || !uri.encodedAuthority.equals("pay", true)
                || !uri.encodedPath.isNullOrEmpty() || uri.fragment != null) return null
            val id = uri.getQueryParameters("pa").singleOrNull()?.trim() ?: return null
            val name = uri.getQueryParameter("pn")?.trim().orEmpty()
            return fromDetails(id, name)
        }

        fun fromDetails(id: String, name: String): Payee? {
            if (id.length > 255 || !address.matches(id)) return null
            if (name.length > 256 || name.any { it.isISOControl() }) return null
            return Payee(id, name.ifBlank { id })
        }
    }

    val isMobile: Boolean get() = mobile.matches(id)
    val identifierLabel: String get() = if (isMobile) "Mobile number" else "UPI ID"

    fun paymentUri(paise: Long, note: String): Uri {
        require(!isMobile) { "A QR payment requires a UPI address." }
        return Uri.Builder()
        .scheme("upi").authority("pay").appendQueryParameter("pa", id)
        .appendQueryParameter("pn", name).appendQueryParameter("am", String.format(Locale.US, "%.2f", BigDecimal.valueOf(paise, 2)))
        .appendQueryParameter("tn", note).appendQueryParameter("cu", "INR").build()
    }
}

fun decimal(paise: Long): String = BigDecimal.valueOf(paise, 2).toPlainString()

fun dateTime(time: Long): String = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a", Locale.ENGLISH)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))

data class Payment(val id: Long, val payee: Payee, val amount: Long, val note: String,
                   val time: Long, val status: Status, val category: String = "",
                   val notionPageId: String? = null, val notionSynced: Boolean = false,
                   val extra: String = "{}", val source: String = "", val marker: String = "",
                   val revision: Long = 0, val localDate: String = "", val upiApp: String = "",
                   val notionRemoved: Boolean = false, val syncError: String = "",
                   val waitingSync: Boolean = false, val notionOnly: Boolean = false)

class Payments(context: Context) : SQLiteOpenHelper(context.applicationContext, "quickupi.db", null, 5) {
    override fun onCreate(db: SQLiteDatabase) {
        // Store rupees as integer paise for exact sums.
        db.execSQL("""CREATE TABLE payments (
            id INTEGER PRIMARY KEY, payee_name TEXT NOT NULL, upi_id TEXT NOT NULL,
            amount INTEGER NOT NULL CHECK(amount > 0), message TEXT NOT NULL,
            timestamp INTEGER NOT NULL, status TEXT NOT NULL
            CHECK(status IN ('SUCCESS','INITIATED','FAILED')),
            category TEXT NOT NULL DEFAULT '', notion_page_id TEXT,
            notion_synced INTEGER NOT NULL DEFAULT 0)""")
        addExpenseFields(db)
        addAutoSyncFields(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE payments ADD COLUMN category TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE payments ADD COLUMN notion_page_id TEXT")
            db.execSQL("ALTER TABLE payments ADD COLUMN notion_synced INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) addExpenseFields(db)
        if (oldVersion < 4) db.execSQL("ALTER TABLE payments ADD COLUMN upi_app TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 5) addAutoSyncFields(db)
    }

    private fun addExpenseFields(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE payment_sequence(last_id INTEGER NOT NULL)")
        db.execSQL("INSERT INTO payment_sequence SELECT COALESCE(MAX(id),0) FROM payments")
        db.execSQL("ALTER TABLE payments ADD COLUMN result TEXT NOT NULL DEFAULT 'UNKNOWN'")
        db.execSQL("ALTER TABLE payments ADD COLUMN extra TEXT NOT NULL DEFAULT '{}'")
        db.execSQL("ALTER TABLE payments ADD COLUMN source TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE payments ADD COLUMN marker TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE payments ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE payments ADD COLUMN local_date TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE payments ADD COLUMN upi_app TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE payments SET result=CASE WHEN status='INITIATED' THEN 'UNKNOWN' ELSE status END, local_date=date(timestamp/1000,'unixepoch','localtime')")
    }

    private fun addAutoSyncFields(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE payments ADD COLUMN notion_removed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE payments ADD COLUMN sync_error TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE payments ADD COLUMN waiting_sync INTEGER NOT NULL DEFAULT 0")
    }

    fun record(
        payee: Payee,
        paise: Long,
        note: String,
        category: String = "",
        extra: String = "{}",
        upiApp: String = "",
        time: Long = System.currentTimeMillis(),
        resultStatus: Status = Status.UNKNOWN
    ): Long {
        val sql = writableDatabase
        sql.beginTransaction()
        try {
            val localDate = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            sql.execSQL("UPDATE payment_sequence SET last_id=last_id+1")
            val id = android.database.DatabaseUtils.longForQuery(sql, "SELECT last_id FROM payment_sequence", null)
            sql.insertOrThrow("payments", null, ContentValues().apply {
                put("id", id)
                put("payee_name", payee.name)
                put("upi_id", payee.id)
                put("amount", paise)
                put("message", note)
                put("timestamp", time)
                put("local_date", localDate)
                put("status", Status.INITIATED.name)
                put("result", resultStatus.name)
                put("category", category)
                put("extra", extra)
                put("upi_app", upiApp)
                put("waiting_sync", if (resultStatus != Status.FAILED) 1 else 0)
            })
            sql.setTransactionSuccessful()
            return id
        } finally { sql.endTransaction() }
    }

    fun setStatus(id: Long, status: Status) {
        writableDatabase.execSQL(
            """UPDATE payments SET result=?,revision=revision+1,notion_synced=0,sync_error='',
               waiting_sync=CASE WHEN ?!='FAILED' OR notion_page_id IS NOT NULL THEN 1 ELSE 0 END
               WHERE id=?""",
            arrayOf(status.name, status.name, id)
        )
    }

    fun edit(p: Payment) {
        writableDatabase.execSQL(
            """UPDATE payments SET amount=?,message=?,timestamp=?,local_date=?,result=?,
               category=?,extra=?,revision=revision+1,notion_synced=0,notion_removed=0,sync_error='',
               waiting_sync=CASE WHEN ?!='FAILED' OR notion_page_id IS NOT NULL THEN 1 ELSE 0 END
               WHERE id=?""",
            arrayOf(p.amount, p.note, p.time, p.localDate, p.status.name, p.category, p.extra,
                p.status.name, p.id)
        )
    }

    fun reserve(p: Payment, source: String, marker: String) {
        writableDatabase.execSQL("UPDATE payments SET source=?,marker=? WHERE id=?", arrayOf(source,marker,p.id))
    }

    fun link(id: Long, page: String, source: String) {
        writableDatabase.execSQL("UPDATE payments SET notion_page_id=?,source=?,marker='',notion_removed=0 WHERE id=?", arrayOf(page,source,id))
    }

    /** Set what Notion really holds for this payment: its row id, or null when the row is absent. */
    fun setLinked(id: Long, page: String?, source: String, keepWaiting: Boolean = false) {
        writableDatabase.execSQL(
            """UPDATE payments SET notion_page_id=?,source=?,notion_synced=?,marker='',
               notion_removed=CASE WHEN ? IS NOT NULL THEN 0 ELSE notion_removed END,
               waiting_sync=CASE WHEN ? IS NOT NULL THEN 0 ELSE waiting_sync END,
               sync_error=CASE WHEN ? IS NOT NULL THEN '' ELSE sync_error END
               WHERE id=?""",
            arrayOf<Any?>(
                page,
                source,
                if (page != null && !keepWaiting) 1 else 0,
                page,
                if (page != null && !keepWaiting) page else null,
                if (page != null && !keepWaiting) page else null,
                id
            )
        )
    }

    fun markUpdated(p: Payment) {
        writableDatabase.execSQL(
            "UPDATE payments SET notion_synced=1,notion_removed=0,sync_error='',waiting_sync=0 WHERE id=? AND revision=?",
            arrayOf(p.id, p.revision)
        )
    }

    fun markSyncIssue(id: Long, error: String, waiting: Boolean) {
        writableDatabase.execSQL(
            "UPDATE payments SET sync_error=?,waiting_sync=? WHERE id=?",
            arrayOf(error, if (waiting) 1 else 0, id)
        )
    }

    fun markRemovedFromNotion(id: Long, byUser: Boolean) {
        writableDatabase.execSQL(
            "UPDATE payments SET notion_page_id=NULL,source='',notion_synced=0,notion_removed=?,sync_error='',waiting_sync=0,marker='' WHERE id=?",
            arrayOf(if (byUser) 1 else 0, id)
        )
    }

    fun requeueRemoved(id: Long) {
        writableDatabase.execSQL(
            "UPDATE payments SET notion_removed=0,sync_error='',waiting_sync=1 WHERE id=?",
            arrayOf(id)
        )
    }

    fun waitingIds(): List<Long> = readableDatabase.rawQuery(
        """SELECT id FROM payments
           WHERE notion_removed=0
             AND (
               (result!='FAILED' AND notion_synced=0 AND (waiting_sync=1 OR sync_error=''))
               OR (result='FAILED' AND notion_page_id IS NOT NULL)
             )
           ORDER BY timestamp DESC,id DESC""",
        null
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) }
    }

    fun delete(id: Long) {
        writableDatabase.delete("payments", "id=?", arrayOf(id.toString()))
    }

    fun get(id: Long): Payment? = query(" WHERE id=?",arrayOf(id.toString())).singleOrNull()
    fun all(): List<Payment> = query(" ORDER BY timestamp DESC,id DESC",null)
    private fun query(clause: String, args: Array<String>?): List<Payment> = readableDatabase.rawQuery(
        """SELECT id,upi_id,payee_name,amount,message,timestamp,result,category,notion_page_id,notion_synced,
           extra,source,marker,revision,local_date,upi_app,notion_removed,sync_error,waiting_sync FROM payments""" + clause, args
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(Payment(cursor.getLong(0),
                Payee(cursor.getString(1), cursor.getString(2)), cursor.getLong(3),
                cursor.getString(4), cursor.getLong(5), Status.valueOf(cursor.getString(6)),
                cursor.getString(7).orEmpty(),
                if (cursor.isNull(8)) null else cursor.getString(8),
                cursor.getInt(9) == 1, cursor.getString(10), cursor.getString(11), cursor.getString(12),
                cursor.getLong(13), cursor.getString(14), cursor.getString(15),
                cursor.getInt(16) == 1, cursor.getString(17).orEmpty(), cursor.getInt(18) == 1))
        }
    }
}

fun returnedStatus(response: String?): Status? {
    if (response.isNullOrBlank()) return null
    val fields = response.trim().removePrefix("?").split('&')
    val value = fields.firstOrNull { it.substringBefore('=').equals("status", true) }
        ?.substringAfter('=') ?: response
    return when (Uri.decode(value).trim().uppercase(Locale.ROOT)) {
        "SUCCESS" -> Status.SUCCESS
        "SUBMITTED", "PENDING" -> Status.PENDING
        "FAILURE", "FAILED" -> Status.FAILED
        else -> null
    }
}
