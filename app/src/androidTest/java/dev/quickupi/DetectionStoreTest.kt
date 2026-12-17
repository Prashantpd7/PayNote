package dev.quickupi

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DetectionStoreTest {
    @Test fun bankInboxDoesNotWaitForNotionAndRewardsAreIgnored() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        DetectionPreference.set(context,true)
        val listener=PaymentNotificationListener()
        android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",android.content.Context::class.java)
            .apply { isAccessible=true }.invoke(listener,context)
        val stamp=System.currentTimeMillis()
        fun posted(pkg: String,notification: android.app.Notification,id: Int) = android.service.notification.StatusBarNotification(
            pkg,pkg,id,"fixture",android.os.Process.myUid(),0,0,notification,android.os.Process.myUserHandle(),stamp)
        val before=DetectionStore(context).pendingCount()
        listener.onNotificationPosted(posted("com.google.android.apps.nbu.paisa.user",
            android.app.Notification.Builder(context,"test").setContentTitle("You earned a reward").setContentText("You won ₹1 cashback").build(),811))
        detectionWorker.submit {}.get(10,java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(before,DetectionStore(context).pendingCount())
        assertEquals("reward",context.getSharedPreferences("detection_health",android.content.Context.MODE_PRIVATE).getString("lastOutcome",""))
        val gate=java.util.concurrent.CountDownLatch(1)
        val started=java.util.concurrent.CountDownLatch(1)
        expenseWorker.execute { started.countDown(); gate.await(15,java.util.concurrent.TimeUnit.SECONDS) }
        assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS))
        try {
            val alert=android.app.Notification.Builder(context,"test").setContentTitle("HDFC Bank")
                .setStyle(android.app.Notification.InboxStyle().addLine("Rs.1.00 debited to Friend Ref $stamp"))
                .setSmallIcon(android.R.drawable.ic_dialog_info).build()
            listener.onNotificationPosted(posted("com.hdfcbank.android.now",alert,812))
            detectionWorker.submit {}.get(5,java.util.concurrent.TimeUnit.SECONDS)
            val detected=DetectionStore(context).pending().first { it.reference == stamp.toString() }
            assertEquals(100L,detected.amount)
            assertEquals("Friend",detected.payee)
            assertFalse(detected.payment!!.canSync)
            DetectionStore(context).dismiss(detected.id)
        } finally { gate.countDown() }
    }
    @Test fun learnsCategoryAndTypicalReasonWithoutInventingCategory() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "Learning${System.currentTimeMillis()}"
        val store = DetectionStore(context)
        assertTrue(store.suggestions(name).isEmpty())
        Payments(context).use { db ->
            db.record(Payee("",name),10000,"Lunch","Food",resultStatus=Status.SUCCESS)
            db.record(Payee("",name),10000,"Lunch","Food",resultStatus=Status.SUCCESS)
            db.record(Payee("",name),10000,"Dinner","Food",resultStatus=Status.SUCCESS)
        }
        val suggestion = store.suggestions("$name Store").first()
        assertEquals("Food",suggestion.category)
        assertEquals("Lunch",suggestion.note)
    }
    @Test fun versionSixMigrationPreservesExistingRows() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        android.database.sqlite.SQLiteDatabase.create(null).use { sql ->
            sql.execSQL("CREATE TABLE payments(id INTEGER PRIMARY KEY, message TEXT)")
            sql.execSQL("INSERT INTO payments VALUES(1,'Existing expense')")
            Payments(context).use { it.onUpgrade(sql,6,7) }
            sql.rawQuery("SELECT message FROM payments WHERE id=1",null).use {
                assertTrue(it.moveToFirst()); assertEquals("Existing expense",it.getString(0))
            }
            sql.rawQuery("SELECT COUNT(*) FROM detected_expenses",null).use { assertTrue(it.moveToFirst()); assertEquals(0,it.getInt(0)) }
            sql.rawQuery("SELECT COUNT(*) FROM detection_hashes",null).use { assertTrue(it.moveToFirst()); assertEquals(0,it.getInt(0)) }
        }
    }
    @Test fun syntheticWhitelistedNotificationAndInlineReply() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        context.getSharedPreferences("notion",android.content.Context.MODE_PRIVATE).edit().clear().commit()
        NotionTokenStore(context).clear()
        val listener = PaymentNotificationListener()
        android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",android.content.Context::class.java)
            .apply { isAccessible=true }.invoke(listener,context)
        val stamp = System.currentTimeMillis()
        val name = "Notification Shop $stamp"
        val notification = android.app.Notification.Builder(context,"test").setContentTitle("₹250 paid to $name")
            .setContentText("UPI Ref $stamp").setSmallIcon(android.R.drawable.ic_dialog_info).build()
        val sbn = android.service.notification.StatusBarNotification("com.phonepe.app","com.phonepe.app",921,"fixture",android.os.Process.myUid(),0,0,notification,android.os.Process.myUserHandle(),stamp)
        listener.onNotificationPosted(sbn)
        detectionWorker.submit {}.get(10,java.util.concurrent.TimeUnit.SECONDS)
        val d = DetectionStore(context).pending().first { it.reference == stamp.toString() }
        assertEquals(25000L,d.amount)
        assertEquals(name,d.payee)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        fun awaitNotification(category: String? = null): android.service.notification.StatusBarNotification {
            repeat(50) {
                manager.activeNotifications.firstOrNull { posted -> posted.tag == "detected-${d.id}" &&
                    (category == null || posted.notification.actions?.any { it.title.toString() == category } == true) }?.let { return it }
                Thread.sleep(100)
            }
            error("Detected-payment notification was not delivered with expected category $category")
        }
        val posted = awaitNotification()
        val reply = posted.notification.actions.first { it.title.toString() == "Add reason" }
        val fill = android.content.Intent()
        android.app.RemoteInput.addResultsToIntent(reply.remoteInputs,fill,android.os.Bundle().apply { putCharSequence("reason","Lunch") })
        reply.actionIntent.send(context,0,fill)
        instrumentation.waitForIdleSync()
        var updated = false
        repeat(30) { if(DetectionStore(context).get(d.id)?.reason == "Lunch") updated=true; if(!updated) Thread.sleep(100) }
        assertTrue(updated)
        Payments(context).use { db -> db.edit(db.get(d.payment!!.id)!!.copy(category="Food")) }
        DetectionNotifications.show(context,DetectionStore(context).get(d.id)!!)
        val categoryAction = awaitNotification("Food")
            .notification.actions.first { it.title.toString() == "Food" }
        categoryAction.actionIntent.send()
        var confirmed = false
        repeat(50) {
            if(DetectionStore(context).get(d.id)?.payment?.status == Status.SUCCESS) confirmed=true
            if(!confirmed) Thread.sleep(100)
        }
        assertTrue("Category action confirms without opening an activity",confirmed)
        expenseWorker.submit {}.get(10,java.util.concurrent.TimeUnit.SECONDS)
        val api = AutoSyncAndDeleteTest.FakeNotionServer(context)
        api.connectTestTable(context)
        try {
            Payments(context).use { db ->
                assertTrue(api.update(db,d.payment!!.id,api.testSchema))
                assertFalse(api.update(db,d.payment.id,api.testSchema))
                assertEquals(1,api.createCount)
            }
            assertFalse(DetectionStore(context).pending().any { it.id == d.id })
        } finally {
            context.getSharedPreferences("notion",android.content.Context.MODE_PRIVATE).edit().clear().commit()
            NotionTokenStore(context).clear()
            DetectionNotifications.cancel(context,d.id)
        }
    }
    @Test fun permissionOffShowsWarning() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(DetectionNotifications.access(context))
        context.getSharedPreferences("detection_health",android.content.Context.MODE_PRIVATE).edit().putBoolean("setupSeen",true).commit()
        androidx.test.core.app.ActivityScenario.launch(PendingPaymentsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                fun texts(view: android.view.View): List<String> = when(view) {
                    is android.view.ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
                    is android.widget.TextView -> listOf(view.text.toString())
                    else -> emptyList()
                }
                assertTrue(texts(activity.window.decorView).any { it.contains("notification access is off") })
            }
        }
    }
    @Test fun updateCreatesExactlyOneMockNotionRow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val api = AutoSyncAndDeleteTest.FakeNotionServer(context)
        api.connectTestTable(context)
        try {
            val store = DetectionStore(context)
            val stamp = System.currentTimeMillis()
            val detected = store.accept(DetectedPayment(12700,"Test Shop $stamp","REF$stamp",stamp),"PhonePe","mock-$stamp")!!
            val paymentId = store.confirm(detected.id,"Food")
            Payments(context).use { db ->
                assertTrue(api.update(db,paymentId,api.testSchema))
                assertFalse(api.update(db,paymentId,api.testSchema))
                assertEquals(1,api.createCount)
                assertTrue(db.get(paymentId)!!.notionSynced)
            }
            assertFalse(store.pending().any { it.id == detected.id })
        } finally {
            context.getSharedPreferences("notion",android.content.Context.MODE_PRIVATE).edit().clear().commit()
            NotionTokenStore(context).clear()
        }
    }
    @Test fun dedupeDismissAndIncompletePersistence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = DetectionStore(context)
        val time = System.currentTimeMillis()
        val ref = "TEST${time}"
        val a = store.accept(DetectedPayment(25000,"Sharma Store",ref,time),"PhonePe","test-$time")!!
        val b = store.accept(DetectedPayment(25000,"Sharma",ref,time+1000),"Bank SMS","sms-$time")!!
        assertEquals(a.id,b.id)
        assertEquals(1,store.pending().count { it.reference == ref })
        assertFalse(a.payment!!.canSync)
        store.dismiss(a.id)
        assertNull(store.accept(DetectedPayment(25000,"Sharma Store",ref,time+2000),"PhonePe","again-$time"))
        assertFalse(store.pending().any { it.id == a.id })
        val incomplete = store.accept(DetectedPayment(null,"","",time),"BHIM","incomplete-$time")!!
        assertNull(incomplete.amount)
        assertNull(incomplete.payment)
        assertNotNull(DetectionStore(context).get(incomplete.id))
        store.dismiss(incomplete.id)
    }
    @Test fun unrelatedPackagesAreRejectedBeforeParsing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull(PaymentNotificationSources.name(context,"example.unrelated"))
        assertNull(PaymentNotificationSources.name(context,context.packageName))
        assertEquals("PhonePe",PaymentNotificationSources.name(context,"com.phonepe.app"))
    }
}
