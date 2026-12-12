package dev.quickupi

import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class StatementAndUpiTest {

    @Test
    fun statementIncludesCategoryAndExtraFieldsAndRendersValidPdf() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val schema = JSONObject().put(
            "Payment Mode",
            JSONObject().put("id", "mode_1").put("name", "Payment Mode").put("type", "select")
        ).put(
            "Tags",
            JSONObject().put("id", "tags_1").put("name", "Tags").put("type", "multi_select")
        ).put(
            "Reimbursable",
            JSONObject().put("id", "reimb_1").put("name", "Reimbursable").put("type", "checkbox")
        )
        val extra = JSONObject()
            .put("mode_1", "UPI")
            .put("tags_1", JSONArray().put("Work").put("Travel"))
            .put("reimb_1", true)
            .toString()

        val payment = Payment(
            id = 1L,
            payee = Payee("9818198075@kotakbank", "REENA ."),
            amount = 10000L,
            note = "For fun",
            time = 1797074700000L,
            status = Status.SUCCESS,
            category = "Extra",
            extra = extra,
            localDate = "2026-12-12",
            upiApp = "Google Pay"
        )

        assertEquals(
            listOf("Date & Time", "Receiver", "Amount (₹)", "Category", "App", "Message / Note"),
            Statement.columns
        )

        val cells = Statement.rowCells(payment, schema)
        assertEquals(6, cells.size)
        assertEquals("REENA .\n9818198075@kotakbank", cells[1])
        assertEquals("100.00", cells[2])
        assertEquals("Extra", cells[3])
        assertEquals("Google Pay", cells[4])
        assertTrue(cells[5].contains("For fun"))
        assertTrue(cells[5].contains("Payment Mode: UPI"))
        assertTrue(cells[5].contains("Tags: Work, Travel"))
        assertTrue(cells[5].contains("Reimbursable: Yes"))

        val pdfFile = File(context.cacheDir, "statement-test.pdf")
        try {
            val doc = PdfDocument()
            try {
                Statement.render(doc, listOf(payment), "All dates", "Tester", schema)
                pdfFile.outputStream().use { doc.writeTo(it) }
            } finally {
                doc.close()
            }
            assertTrue(pdfFile.length() > 0)
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertEquals(1, renderer.pageCount)
                    renderer.openPage(0).use { page ->
                        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bitmap.recycle()
                    }
                }
            }
        } finally {
            pdfFile.delete()
        }
    }

    @Test
    fun upiAppsBuildDirectPackageScopedIntentsWithFallbackSchemes() {
        val payee = Payee("9818198075@kotakbank", "REENA .")
        val upiUri = payee.paymentUri(10000L, "For fun")

        val gpay = UpiApp(
            "com.google.android.apps.nbu.paisa.user",
            "Google Pay",
            listOf(UpiRoute("tez", "upi", "/pay"), UpiRoute("gpay", "upi", "/pay"))
        )
        val gpayIntents = UpiApps.paymentIntents(gpay, upiUri)
        assertEquals(3, gpayIntents.size)
        assertEquals(Intent.ACTION_VIEW, gpayIntents[0].action)
        assertEquals("com.google.android.apps.nbu.paisa.user", gpayIntents[0].`package`)
        assertEquals("upi", gpayIntents[0].data?.scheme)
        assertEquals("tez", gpayIntents[1].data?.scheme)
        assertEquals("upi", gpayIntents[1].data?.authority)
        assertEquals("/pay", gpayIntents[1].data?.path)
        assertEquals(upiUri.encodedQuery, gpayIntents[1].data?.encodedQuery)
        assertEquals("gpay", gpayIntents[2].data?.scheme)

        val amazon = UpiApp(
            "in.amazon.mShop.android.shopping",
            "Amazon Pay",
            listOf(UpiRoute("amazonpay", "upi", "/pay"), UpiRoute("amazonpay", "pay"))
        )
        val amazonIntents = UpiApps.paymentIntents(amazon, upiUri)
        assertEquals(3, amazonIntents.size)
        assertEquals("in.amazon.mShop.android.shopping", amazonIntents[1].`package`)
        assertEquals("amazonpay", amazonIntents[1].data?.scheme)
        assertEquals("upi", amazonIntents[1].data?.authority)
        assertEquals("/pay", amazonIntents[1].data?.path)
        assertEquals("9818198075@kotakbank", amazonIntents[1].data?.getQueryParameter("pa"))
        assertEquals("100.00", amazonIntents[1].data?.getQueryParameter("am"))
        assertEquals("For fun", amazonIntents[1].data?.getQueryParameter("tn"))
        assertEquals("pay", amazonIntents[2].data?.authority)
        assertTrue(amazonIntents[2].data?.path.isNullOrEmpty())

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(UpiApps.isEnabled(context, "dev.quickupi.nonexistent.package"))
        assertTrue(UpiApps.isEnabled(context, context.packageName))
    }

    @Test
    fun statementHandlesEmptyCategoryAndNoteGracefully() {
        val payment = Payment(
            id = 2L,
            payee = Payee("9876543210", "9876543210"),
            amount = 5000L,
            note = "",
            time = 1797074700000L,
            status = Status.UNKNOWN,
            category = "",
            localDate = "2026-12-12",
            upiApp = ""
        )
        val cells = Statement.rowCells(payment)
        assertEquals("9876543210", cells[1])
        assertEquals("50.00", cells[2])
        assertEquals("—", cells[3])
        assertEquals("—", cells[4])
        assertEquals("—", cells[5])
    }

    @Test
    fun recordAlwaysAddsEveryPaymentAttemptForQrAndMobile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val db = Payments(context)
        try {
            val qrPayee = Payee("9818198075@kotakbank", "REENA .")
            val mobilePayee = Payee.fromMobile("9876543210")!!
            val baseTime = 1797074700000L

            val first = db.record(qrPayee, 10000L, "For fun", "Extra", "{}", "PhonePe", time = baseTime)
            val second = db.record(qrPayee, 10000L, "For fun", "Extra", "{}", "PhonePe", time = baseTime + 5_000L)
            val mobileFirst = db.record(mobilePayee, 5000L, "Lunch", "Food", "{}", "Google Pay", time = baseTime + 10_000L)
            val mobileSecond = db.record(mobilePayee, 5000L, "Lunch", "Food", "{}", "PhonePe", time = baseTime + 20_000L)

            assertTrue(first != second)
            assertTrue(mobileFirst != mobileSecond)
            assertEquals(4, db.all().size)
        } finally {
            db.close()
            context.deleteDatabase("quickupi.db")
        }
    }

    @Test
    fun notionConnectResolvesPageNameImmediatelyAndPreservesPaymentsAcrossKeyChanges() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val db = Payments(context)
        val fakeApi = object : NotionSync(context) {
            var activeKey = ""
            override fun call(method: String, path: String, key: String, payload: JSONObject?): JSONObject {
                require(key.isNotBlank()) { "Connect Notion first." }
                activeKey = key
                return when {
                    method == "GET" && path == "databases/db-1" -> JSONObject()
                        .put("parent", JSONObject().put("type", "page_id").put("page_id", "page-1"))
                        .put("title", JSONArray())
                    method == "GET" && path == "data_sources/ds-1" -> JSONObject()
                        .put("title", JSONArray())
                        .put(
                            "properties",
                            JSONObject()
                                .put("Used for..", JSONObject().put("id", "p1").put("name", "Used for..").put("type", "title"))
                                .put("Amount", JSONObject().put("id", "p2").put("name", "Amount").put("type", "number"))
                                .put("Date", JSONObject().put("id", "p3").put("name", "Date").put("type", "date"))
                                .put("Category", JSONObject().put("id", "p4").put("name", "Category").put("type", "select")
                                    .put("select", JSONObject().put("options", JSONArray())))
                        )
                    method == "GET" && path == "pages/page-1" -> JSONObject()
                        .put(
                            "properties",
                            JSONObject().put(
                                "title",
                                JSONObject().put("type", "title").put(
                                    "title",
                                    JSONArray().put(JSONObject().put("plain_text", "Personal Expenses"))
                                )
                            )
                        )
                    method == "GET" && path == "views?database_id=db-1" -> JSONObject().put("results", JSONArray())
                    method == "POST" && path == "data_sources/ds-1/query" -> {
                        val results = JSONArray()
                        if (key == "secret_key_two") {
                            results.put(
                                JSONObject().put("id", "notion-row-1").put(
                                    "properties",
                                    JSONObject()
                                        .put("Used for..", JSONObject().put("title", JSONArray().put(JSONObject().put("plain_text", "Dinner"))))
                                        .put("Date", JSONObject().put("date", JSONObject().put("start", "2026-12-12")))
                                        .put("Amount", JSONObject().put("number", 250.0))
                                )
                            )
                        }
                        JSONObject().put("results", results).put("has_more", false)
                    }
                    else -> JSONObject()
                }
            }

        }
        try {
            fakeApi.disconnect()
            val payee = Payee("9818198075@kotakbank", "REENA .")
            val syncedId = db.record(payee, 25000L, "Dinner", "Food", "{}", "PhonePe", time = 1797074700000L, resultStatus = Status.SUCCESS)
            val unsyncedId = db.record(payee, 10000L, "Coffee", "Food", "{}", "Google Pay", time = 1797074800000L, resultStatus = Status.SUCCESS)

            // Connect API key 1 -> page name must resolve immediately without calling refresh()
            fakeApi.connect("secret_key_one", Destination("ds-1", "", "db-1"))
            assertTrue(fakeApi.connected)
            assertEquals("Personal Expenses", fakeApi.name)
            fakeApi.verify(db)
            assertEquals(2, db.all().size)

            // Disconnect API key 1 and unlink -> both payments remain in history
            fakeApi.disconnect()
            for (p in db.all()) db.setLinked(p.id, null, "")
            assertEquals(2, db.all().size)
            assertFalse(db.get(syncedId)!!.notionSynced)
            assertFalse(db.get(unsyncedId)!!.notionSynced)

            // Connect API key 2 -> both payments remain, matching one shows synced, non-matching shows unsynced
            fakeApi.connect("secret_key_two", Destination("ds-1", "", "db-1"))
            assertEquals("Personal Expenses", fakeApi.name)
            fakeApi.verify(db)
            assertEquals(2, db.all().size)
            assertTrue(db.get(syncedId)!!.notionSynced)
            assertFalse(db.get(unsyncedId)!!.notionSynced)
        } finally {
            fakeApi.disconnect()
            db.close()
            context.deleteDatabase("quickupi.db")
        }
    }

    @Test
    fun notionTransactionsAreReadForHistoryWithoutWritingThemToLocalPayments() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val schema = JSONObject()
            .put("Used for..", JSONObject().put("id", "title-id").put("name", "Used for..").put("type", "title"))
            .put("Amount", JSONObject().put("id", "amount-id").put("name", "Amount").put("type", "number"))
            .put("Date", JSONObject().put("id", "date-id").put("name", "Date").put("type", "date"))
            .put("Category", JSONObject().put("id", "category-id").put("name", "Category").put("type", "select")
                .put("select", JSONObject().put("options", JSONArray().put(JSONObject().put("name", "Food")))))
            .put("Tags", JSONObject().put("id", "tags-id").put("name", "Tags").put("type", "rich_text"))
        context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit()
            .putString("source", "source-id")
            .putBoolean("ready", true)
            .putString("schema", schema.toString())
            .commit()
        NotionTokenStore(context).write("test-token")

        var updatePayload: JSONObject? = null
        val api = object : NotionSync(context) {
            override fun call(method: String, path: String, key: String, payload: JSONObject?): JSONObject {
                if (method == "POST" && path == "data_sources/source-id/query") {
                    val properties = JSONObject()
                        .put("Used for..", JSONObject().put("title", JSONArray().put(JSONObject().put("plain_text", "Lunch"))))
                        .put("Amount", JSONObject().put("number", 125.5))
                        .put("Date", JSONObject().put("date", JSONObject().put("start", "2026-12-12")))
                        .put("Category", JSONObject().put("select", JSONObject().put("name", "Food")))
                        .put("Tags", JSONObject().put("rich_text", JSONArray().put(JSONObject().put("plain_text", "Work"))))
                    return JSONObject().put("results", JSONArray().put(JSONObject().put("id", "remote-page")
                        .put("properties", properties))).put("has_more", false)
                }
                if (method == "PATCH" && path == "pages/remote-page") {
                    updatePayload = payload
                    return JSONObject()
                }
                error("Unexpected API call: $method $path")
            }
        }
        val db = Payments(context)
        try {
            val rows = api.transactions()
            assertEquals(1, rows.size)
            assertEquals("Lunch", rows.single().note)
            assertEquals(12550L, rows.single().amount)
            assertEquals("Work", JSONObject(rows.single().extra).getString("tags-id"))
            assertTrue(rows.single().notionOnly)
            assertEquals(0, db.all().size)

            api.updateTransaction(rows.single().copy(note = "Updated lunch"))
            assertEquals("Updated lunch", updatePayload!!.getJSONObject("properties")
                .getJSONObject("title-id").getJSONArray("title").getJSONObject(0)
                .getJSONObject("text").getString("content"))
            assertEquals(0, db.all().size)
        } finally {
            db.close()
            api.disconnect()
            context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteDatabase("quickupi.db")
        }
    }
}
