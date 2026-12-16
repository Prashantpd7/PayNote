package dev.quickupi

import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PaymentStatusTest {
    @Test fun missingAmbiguousAndMalformedReturnsNeverBecomeSuccess() {
        assertNull(returnedPaymentStatus(null))
        assertNull(returnedPaymentStatus(Intent()))
        assertNull(returnedStatus("responseCode=00"))
        assertNull(returnedStatus("Status=SUCCESS&Status=FAILURE"))
        assertNull(returnedStatus("Status=SUCCESS&status=SUCCESS"))
        assertNull(returnedStatus("Status=unknown"))
        assertEquals(Status.SUCCESS, returnedStatus("Status=SuCcEsS&txnId=test"))
        assertEquals(Status.PENDING, returnedStatus("Status=SUBMITTED"))
        assertEquals(Status.FAILED, returnedStatus("Status=FAILURE"))
        assertEquals(Status.SUCCESS, returnedPaymentStatus(Intent().putExtra("Status", "SUCCESS")))
        assertEquals(Status.PENDING, returnedPaymentStatus(Intent().putExtra("response", "Status=PENDING")))
        assertNull(returnedPaymentStatus(Intent().putExtra("response", "Status=SUCCESS").putExtra("status", "FAILED")))
        assertNull(returnedPaymentStatus(Intent().putExtra("Status", 123)))
    }

    @Test fun returnAndManualConfirmationPolicySurvivesRestart() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        try {
            val id = Payments(context).use { db ->
                db.record(Payee("test@bank", "Test"), 100, "Test", "Food")
            }
            Payments(context).use { db ->
                assertEquals(Status.UNKNOWN, db.get(id)!!.status)
                assertTrue(db.waitingIds().isEmpty())
                assertFalse(db.applyAppResult(id, null))
                assertTrue(db.applyAppResult(id, Status.PENDING))
                assertTrue(db.waitingIds().isEmpty())
                assertTrue(db.applyAppResult(id, Status.FAILED))
                assertTrue(db.waitingIds().isEmpty())
                assertTrue(db.applyAppResult(id, Status.SUCCESS))
                assertEquals(listOf(id), db.waitingIds())
                assertEquals("upi_app", db.get(id)!!.resultOrigin)
                assertFalse(db.applyAppResult(id, Status.SUCCESS))
                db.setStatus(id, Status.NOT_DONE)
                assertTrue(db.waitingIds().isEmpty())
                assertFalse(db.applyAppResult(id, Status.SUCCESS))
                assertEquals(Status.NOT_DONE, db.get(id)!!.status)
                db.setStatus(id, Status.SUCCESS)
                assertEquals(listOf(id), db.waitingIds())
                assertEquals("user", db.get(id)!!.resultOrigin)
                db.setStatus(id, Status.UNKNOWN)
                db.requeueRemoved(id)
            }
            Payments(context).use { db ->
                assertEquals(listOf(id), db.waitingIds())
                assertTrue(db.get(id)!!.manualSync)
                assertEquals(Status.UNKNOWN, db.get(id)!!.status)
                db.edit(db.get(id)!!.copy(status = Status.FAILED))
                assertEquals("user", db.get(id)!!.resultOrigin)
                assertTrue(db.get(id)!!.canSync)
            }
        } finally { context.deleteDatabase("quickupi.db") }
    }

    @Test fun upgradeStopsLegacyUnverifiedAutoSyncWithoutDeletingRecords() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val file = context.getDatabasePath("quickupi.db")
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""CREATE TABLE payments (
                id INTEGER PRIMARY KEY,payee_name TEXT,upi_id TEXT,amount INTEGER,message TEXT,
                timestamp INTEGER,status TEXT,category TEXT,notion_page_id TEXT,notion_synced INTEGER,
                result TEXT,extra TEXT,source TEXT,marker TEXT,revision INTEGER,local_date TEXT,upi_app TEXT,
                notion_removed INTEGER,sync_error TEXT,waiting_sync INTEGER)""")
            db.execSQL("CREATE TABLE payment_sequence(last_id INTEGER NOT NULL)")
            db.execSQL("INSERT INTO payment_sequence VALUES(3)")
            for ((index, status) in listOf("UNKNOWN", "PENDING", "SUCCESS").withIndex()) {
                db.execSQL("""INSERT INTO payments VALUES(?, 'Test','test@bank',100,'Test',1000,'INITIATED',
                    'Food',null,0,?,'{}','','',0,'2026-12-16','PhonePe',0,'',1)""", arrayOf(index + 1, status))
            }
            db.version = 5
        }
        try {
            Payments(context).use { db ->
                assertEquals(3, db.all().size)
                assertEquals(listOf(3L), db.waitingIds())
                assertFalse(db.get(1)!!.waitingSync)
                assertFalse(db.get(2)!!.waitingSync)
                assertFalse(db.get(1)!!.manualSync)
            }
        } finally { context.deleteDatabase("quickupi.db") }
    }
}
