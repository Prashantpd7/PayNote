package dev.quickupi

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class AutoSyncAndDeleteTest {
    internal class FakeNotionServer(context: Context) : NotionSync(context) {
        var offline = false
        var createCount = 0
        var patchCount = 0
        var nextId = 1
        val rows = linkedMapOf<String, JSONObject>()
        val trashedIds = mutableSetOf<String>()
        var lastTrashPayload: JSONObject? = null

        val testSchema: JSONObject = JSONObject()
            .put("Used for..", JSONObject().put("id", "p1").put("name", "Used for..").put("type", "title"))
            .put("Amount", JSONObject().put("id", "p2").put("name", "Amount").put("type", "number"))
            .put("Date", JSONObject().put("id", "p3").put("name", "Date").put("type", "date"))
            .put(
                "Category",
                JSONObject().put("id", "p4").put("name", "Category").put("type", "select").put(
                    "select",
                    JSONObject().put(
                        "options",
                        JSONArray()
                            .put(JSONObject().put("id", "c1").put("name", "Food").put("color", "green"))
                            .put(JSONObject().put("id", "c2").put("name", "Extra").put("color", "gray"))
                            .put(JSONObject().put("id", "c3").put("name", "Travel").put("color", "blue"))
                    )
                )
            )

        fun connectTestTable(ctx: Context) {
            NotionTokenStore(ctx).write("test-token-not-real")
            ctx.getSharedPreferences("notion", Context.MODE_PRIVATE).edit()
                .putString("database", "db-test")
                .putString("source", "ds-test")
                .putString("page", "page-test")
                .putString("name", "Test Expenses")
                .putString("schema", testSchema.toString())
                .putBoolean("ready", true)
                .commit()
        }

        override fun call(method: String, path: String, key: String, payload: JSONObject?): JSONObject {
            if (offline) throw IOException("No internet")
            return when {
                method == "GET" && path == "data_sources/ds-test" -> JSONObject()
                    .put("title", JSONArray())
                    .put("properties", testSchema)
                method == "GET" && path == "databases/db-test" -> JSONObject()
                    .put("parent", JSONObject().put("type", "page_id").put("page_id", "page-test"))
                    .put("title", JSONArray())
                method == "GET" && path == "pages/page-test" -> JSONObject()
                    .put(
                        "properties",
                        JSONObject().put(
                            "title",
                            JSONObject().put("type", "title").put(
                                "title",
                                JSONArray().put(JSONObject().put("plain_text", "Test Expenses"))
                            )
                        )
                    )
                method == "GET" && path == "views?database_id=db-test" -> JSONObject().put("results", JSONArray())
                method == "POST" && path == "data_sources/ds-test/query" -> {
                    val active = JSONArray()
                    for ((id, props) in rows) {
                        if (id in trashedIds) continue
                        active.put(JSONObject().put("id", id).put("in_trash", false).put("properties", props))
                    }
                    JSONObject().put("results", active).put("has_more", false)
                }
                method == "POST" && path == "pages" -> {
                    createCount++
                    val id = "row-${nextId++}"
                    val props = payload?.optJSONObject("properties") ?: JSONObject()
                    rows[id] = JSONObject(props.toString())
                    JSONObject().put("id", id)
                }
                method == "GET" && path.startsWith("pages/") -> {
                    val id = path.removePrefix("pages/")
                    val props = rows[id] ?: throw ApiFailure(404, "Not found")
                    JSONObject()
                        .put("id", id)
                        .put("in_trash", id in trashedIds)
                        .put("parent", JSONObject().put("data_source_id", "ds-test"))
                        .put("properties", props)
                }
                method == "PATCH" && path.startsWith("pages/") -> {
                    val id = path.removePrefix("pages/")
                    if (id !in rows) throw ApiFailure(404, "Not found")
                    if (payload?.optBoolean("in_trash") == true) {
                        trashedIds.add(id)
                        lastTrashPayload = JSONObject(payload.toString())
                    } else {
                        patchCount++
                        val newProps = payload?.optJSONObject("properties")
                        if (newProps != null) rows[id] = JSONObject(newProps.toString())
                    }
                    JSONObject().put("id", id)
                }
                else -> JSONObject()
            }
        }
    }

    @Test
    fun fullAutoSyncEditAndDeleteLifecycle() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val api = FakeNotionServer(context)
        api.disconnect()
        api.connectTestTable(context)
        val db = Payments(context)
        try {
            val payee = Payee("9818198075@kotakbank", "REENA .")

            // 1. New Success payment auto-updates once
            val pizzaId = db.record(payee, 10000L, "Pizza", "Food", "{}", "PhonePe", time = 1797074700000L, resultStatus = Status.SUCCESS)
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            var pizza = db.get(pizzaId)!!
            assertTrue(pizza.notionSynced)
            assertEquals("row-1", pizza.notionPageId)
            assertEquals(1, api.rows.size)
            assertEquals(100.0, api.rows["row-1"]!!.getJSONObject("Amount").getDouble("number"), 0.001)

            // 2. Pizza edit ₹100 -> ₹200 updates SAME row (no duplicate)
            db.edit(pizza.copy(amount = 20000L))
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            pizza = db.get(pizzaId)!!
            assertTrue(pizza.notionSynced)
            assertEquals("row-1", pizza.notionPageId)
            assertEquals(1, api.rows.size)
            assertEquals(200.0, api.rows["row-1"]!!.getJSONObject("Amount").getDouble("number"), 0.001)

            // 3. Edit category, reason, and date to another month -> same row updated
            db.edit(pizza.copy(note = "Pizza Party", category = "Extra", localDate = "2027-01-05"))
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            pizza = db.get(pizzaId)!!
            assertEquals("row-1", pizza.notionPageId)
            assertEquals(1, api.rows.size)
            assertEquals("Extra", api.rows["row-1"]!!.getJSONObject("Category").getJSONObject("select").getString("name"))
            assertEquals("2027-01-05", api.rows["row-1"]!!.getJSONObject("Date").getJSONObject("date").getString("start"))

            // Unknown and pending stay local, including calls made directly to the sync worker.
            val unknownId = db.record(payee, 5000L, "Taxi", "Travel", "{}", "PhonePe", time = 1797074800000L)
            val pendingId = db.record(payee, 6000L, "Metro", "Travel", "{}", "PhonePe", time = 1797074850000L, resultStatus = Status.PENDING)
            assertFalse(unknownId in db.waitingIds())
            assertFalse(pendingId in db.waitingIds())
            updateExpenses(context, listOf(unknownId, pendingId), api, scheduleRetry = {})
            assertFalse(db.get(unknownId)!!.notionSynced)
            assertFalse(db.get(pendingId)!!.notionSynced)
            assertEquals(1, api.rows.size)
            db.setStatus(unknownId, Status.SUCCESS)
            db.requeueRemoved(pendingId) // explicit upload without changing payment status
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertTrue(db.get(unknownId)!!.notionSynced)
            assertTrue(db.get(pendingId)!!.notionSynced)
            assertEquals(Status.PENDING, db.get(pendingId)!!.status)
            assertEquals(3, api.rows.size)

            // Failed stays local until explicitly uploaded. A status change never deletes Notion data.
            val failedId = db.record(payee, 3000L, "Bus", "Travel", "{}", "PhonePe", time = 1797074900000L, resultStatus = Status.FAILED)
            assertFalse(failedId in db.waitingIds())
            updateExpenses(context, listOf(failedId), api, scheduleRetry = {})
            assertNull(db.get(failedId)!!.notionPageId)
            db.requeueRemoved(failedId)
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertTrue(db.get(failedId)!!.notionSynced)
            assertEquals(Status.FAILED, db.get(failedId)!!.status)
            val retainedPageId = db.get(unknownId)!!.notionPageId!!
            db.edit(db.get(unknownId)!!.copy(status = Status.FAILED))
            assertFalse(unknownId in db.waitingIds())
            updateExpenses(context, listOf(unknownId), api, scheduleRetry = {})
            assertFalse(retainedPageId in api.trashedIds)
            assertEquals(retainedPageId, db.get(unknownId)!!.notionPageId)

            // 6. Blank category -> no half row sent, warning recorded; fill -> auto-updates
            val blankCatId = db.record(payee, 4000L, "Snacks", "", "{}", "Google Pay", time = 1797075000000L, resultStatus = Status.SUCCESS)
            val rowsBeforeBlank = api.createCount
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertEquals(rowsBeforeBlank, api.createCount)
            val blankRow = db.get(blankCatId)!!
            assertEquals("Category is not filled.", blankRow.syncError)
            assertFalse(blankRow.waitingSync)
            assertFalse(blankCatId in db.waitingIds())
            db.edit(blankRow.copy(category = "Food"))
            assertTrue(blankCatId in db.waitingIds())
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertTrue(db.get(blankCatId)!!.notionSynced)

            // 7. Offline -> waiting -> online -> updates once, no duplicate across DB reopen
            api.offline = true
            val offlineId = db.record(payee, 7500L, "Books", "Extra", "{}", "PhonePe", time = 1797075100000L, resultStatus = Status.SUCCESS)
            try {
                updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            } catch (_: IOException) {
            }
            val waitingRow = db.get(offlineId)!!
            assertTrue(waitingRow.waitingSync)
            assertEquals("Not updated — no internet. Will retry.", waitingRow.syncError)
            api.offline = false
            // Simulate app restart via new Payments instance
            Payments(context).use { reopenedDb ->
                val countBefore = api.createCount
                updateExpenses(context, reopenedDb.waitingIds(), api, scheduleRetry = {})
                assertEquals(countBefore + 1, api.createCount)
                assertTrue(reopenedDb.get(offlineId)!!.notionSynced)
                // Second pass must be a no-op
                updateExpenses(context, reopenedDb.waitingIds(), api, scheduleRetry = {})
                assertEquals(countBefore + 1, api.createCount)
            }

            // 8. Delete from PayNote only -> Notion row stays active
            val offlineNotionPage = db.get(offlineId)!!.notionPageId!!
            deletePayment(db, api, offlineId, fromNotion = false, fromApp = true)
            assertNull(db.get(offlineId))
            assertFalse(offlineNotionPage in api.trashedIds)
            assertNotNull(api.rows[offlineNotionPage])

            // 9. Delete from Notion only -> row stays in PayNote and is not recreated by sync
            val blankNotionPage = db.get(blankCatId)!!.notionPageId!!
            deletePayment(db, api, blankCatId, fromNotion = true, fromApp = false)
            assertTrue(blankNotionPage in api.trashedIds)
            val afterTrash = db.get(blankCatId)!!
            assertNull(afterTrash.notionPageId)
            assertFalse(afterTrash.notionSynced)
            assertTrue(afterTrash.notionRemoved)
            assertFalse(blankCatId in db.waitingIds())
            api.verify(db)
            assertTrue(db.get(blankCatId)!!.notionRemoved)
            assertNull(db.get(blankCatId)!!.notionPageId)
            // Deliberate edit re-enables sync and creates a single new row
            db.edit(db.get(blankCatId)!!.copy(note = "Snacks Fixed"))
            assertTrue(blankCatId in db.waitingIds())
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertTrue(db.get(blankCatId)!!.notionSynced)
            assertNotNull(db.get(blankCatId)!!.notionPageId)

            // 10. Row already deleted inside Notion by hand (404) -> marked Not on Notion, no crash/recreation
            val pizzaPage = db.get(pizzaId)!!.notionPageId!!
            api.rows.remove(pizzaPage)
            api.verify(db)
            val handDeleted = db.get(pizzaId)!!
            assertTrue(handDeleted.notionRemoved)
            assertNull(handDeleted.notionPageId)
            assertFalse(handDeleted.notionSynced)
            assertFalse(pizzaId in db.waitingIds())

            // 11. Delete from both -> remote row is trashed before the local row is removed
            val bothId = db.record(payee, 1500L, "Both places", "Food", "{}", "PhonePe", time = 1797075200000L, resultStatus = Status.SUCCESS)
            updateExpenses(context, listOf(bothId), api, scheduleRetry = {})
            val bothPage = db.get(bothId)!!.notionPageId!!
            deletePayment(db, api, bothId, fromNotion = true, fromApp = true)
            assertNull(db.get(bothId))
            assertTrue(bothPage in api.trashedIds)

            // 12. If Notion deletion fails, a requested local deletion must not happen.
            val keepId = db.record(payee, 1700L, "Keep on failure", "Food", "{}", "PhonePe", time = 1797075300000L, resultStatus = Status.SUCCESS)
            updateExpenses(context, listOf(keepId), api, scheduleRetry = {})
            val keepPage = db.get(keepId)!!.notionPageId!!
            api.offline = true
            try {
                deletePayment(db, api, keepId, fromNotion = true, fromApp = true)
            } catch (_: IOException) {
            }
            api.offline = false
            assertNotNull(db.get(keepId))
            assertFalse(keepPage in api.trashedIds)
        } finally {
            api.disconnect()
            db.close()
            context.deleteDatabase("quickupi.db")
        }
    }

    @Test
    fun backdatedManualExpenseUploadsOnceWithItsChosenDate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val api = FakeNotionServer(context)
        api.connectTestTable(context)
        val db = Payments(context)
        try {
            val day = java.time.LocalDate.of(2026, 10, 7)
            val time = day.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val id = db.record(Payee("", "Manual entry"), 12550, "Lunch paid elsewhere", "Food",
                upiApp = "Manual entry", time = time, manualSync = true)
            api.offline = true
            runCatching { updateExpenses(context, db.waitingIds(), api, scheduleRetry = {}) }
            assertTrue(db.get(id)!!.waitingSync)
            api.offline = false
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            val row = db.get(id)!!
            assertTrue(row.notionSynced)
            assertEquals(Status.UNKNOWN, row.status)
            val props = api.rows.getValue(row.notionPageId!!)
            assertEquals("2026-10-07", props.getJSONObject("Date").getJSONObject("date").getString("start"))
            assertEquals(125.50, props.getJSONObject("Amount").getDouble("number"), 0.001)
            assertEquals("Food", props.getJSONObject("Category").getJSONObject("select").getString("name"))
            assertEquals("Lunch paid elsewhere", props.getJSONObject("Used for..").getJSONArray("title")
                .getJSONObject(0).getJSONObject("text").getString("content"))
            updateExpenses(context, db.waitingIds(), api, scheduleRetry = {})
            assertEquals(1, api.createCount)
        } finally { api.disconnect(); db.close(); context.deleteDatabase("quickupi.db") }
    }

    @Test
    fun databaseMigrationV4ToV5PreservesExistingPayments() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val dbFile = context.getDatabasePath("quickupi.db")
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { raw ->
            raw.version = 4
            raw.execSQL(
                """CREATE TABLE payments (
                    id INTEGER PRIMARY KEY, payee_name TEXT NOT NULL, upi_id TEXT NOT NULL,
                    amount INTEGER NOT NULL CHECK(amount > 0), message TEXT NOT NULL,
                    timestamp INTEGER NOT NULL, status TEXT NOT NULL CHECK(status IN ('SUCCESS','INITIATED','FAILED')),
                    category TEXT NOT NULL DEFAULT '', notion_page_id TEXT, notion_synced INTEGER NOT NULL DEFAULT 0,
                    result TEXT NOT NULL DEFAULT 'UNKNOWN', extra TEXT NOT NULL DEFAULT '{}',
                    source TEXT NOT NULL DEFAULT '', marker TEXT NOT NULL DEFAULT '',
                    revision INTEGER NOT NULL DEFAULT 0, local_date TEXT NOT NULL DEFAULT '',
                    upi_app TEXT NOT NULL DEFAULT '')"""
            )
            raw.execSQL("CREATE TABLE payment_sequence(last_id INTEGER NOT NULL)")
            raw.execSQL("INSERT INTO payment_sequence VALUES (1)")
            raw.execSQL(
                """INSERT INTO payments VALUES (
                    1, 'REENA .', '9818198075@kotakbank', 10000, 'Legacy Pizza',
                    1797074700000, 'INITIATED', 'Food', 'page-legacy', 1,
                    'SUCCESS', '{}', 'ds-legacy', '', 1, '2026-12-12', 'PhonePe')"""
            )
        }
        val upgraded = Payments(context)
        try {
            val all = upgraded.all()
            assertEquals(1, all.size)
            assertEquals("Legacy Pizza", all[0].note)
            assertTrue(all[0].notionSynced)
            assertFalse(all[0].notionRemoved)
            assertEquals("", all[0].syncError)
            assertFalse(all[0].waitingSync)
        } finally {
            upgraded.close()
            context.deleteDatabase("quickupi.db")
        }
    }
}
