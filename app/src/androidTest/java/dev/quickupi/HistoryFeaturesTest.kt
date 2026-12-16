package dev.quickupi

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class HistoryFeaturesTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun schema() = JSONObject()
        .put("Used for..", obj("id" to "title", "name" to "Used for..", "type" to "title"))
        .put("Amount", obj("id" to "amount", "name" to "Amount", "type" to "number"))
        .put("Date", obj("id" to "date", "name" to "Date", "type" to "date"))
        .put("Category", obj("id" to "category", "name" to "Category", "type" to "select",
            "select" to obj("options" to JSONArray().put(obj("name" to "Food")))))

    private fun clean() {
        NotionSync(context).disconnect()
        context.deleteDatabase("quickupi.db")
    }
    private fun configureSchema() {
        context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit()
            .putString("source", "history-test").putString("schema", schema().toString()).commit()
    }
    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup)
        (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()

    private fun screenshot(name: String) {
        instrumentation.uiAutomation.waitForIdle(400, 4000)
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
            java.io.File(context.filesDir, name).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
    }

    @Test fun pullReloadsEmptyHistoryAndLeavesNormalScrollingAlone() {
        clean()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        fun pull() {
            scenario.onActivity { activity ->
                val swipe = activity.findViewById<SwipeRefreshLayout>(R.id.historyRefresh)
                val start = android.os.SystemClock.uptimeMillis()
                for (step in 0..20) {
                    val action = when (step) {
                        0 -> MotionEvent.ACTION_DOWN
                        20 -> MotionEvent.ACTION_UP
                        else -> MotionEvent.ACTION_MOVE
                    }
                    val event = MotionEvent.obtain(start, start + step * 20L, action,
                        swipe.width / 2f, swipe.height * (0.1f + step * 0.03f), 0)
                    swipe.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
            instrumentation.uiAutomation.waitForIdle(550, 4000)
        }
        try {
            scenario.onActivity { it.findViewById<Button>(R.id.openHistory).performClick() }
            instrumentation.waitForIdleSync()
            val shop = Payee("shop@bank", "Shop")
            Payments(context).use { db ->
                repeat(35) { db.record(shop, 200, "Item $it", "Food") }
            }
            pull()
            scenario.onActivity {
                val list = it.findViewById<ListView>(R.id.historyList)
                assertEquals(36, list.adapter.count)
                assertFalse(it.findViewById<SwipeRefreshLayout>(R.id.historyRefresh).isRefreshing)
                list.setSelection(25)
            }
            instrumentation.waitForIdleSync()
            Payments(context).use { it.record(shop, 100, "New item", "Food") }
            pull()
            scenario.onActivity {
                val list = it.findViewById<ListView>(R.id.historyList)
                assertTrue(list.firstVisiblePosition > 0)
                assertEquals(36, list.adapter.count)
                list.setSelection(0)
            }
            instrumentation.waitForIdleSync()
            pull()
            scenario.onActivity {
                assertEquals(37, it.findViewById<ListView>(R.id.historyList).adapter.count)
            }
        } finally { scenario.close(); clean() }
    }

    @Test fun searchMonthClearScrollAndRecreationWorkTogether() {
        clean()
        Payments(context).use { db ->
            repeat(35) { index ->
                val day = LocalDate.of(2026, if (index < 15) 12 else 11, (index % 14) + 1)
                db.record(Payee("shop@bank", "Shop"), 10000, "Expense $index", "Food",
                    time = day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
            }
        }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.openHistory).performClick()
                val search = activity.findViewById<EditText>(R.id.historySearch)
                search.requestFocus()
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.historyFilters).visibility)
                search.setText("Expense 34")
                assertEquals(2, activity.findViewById<ListView>(R.id.historyList).adapter.count)
                activity.findViewById<View>(R.id.historyMonth).performClick()
                val dialog = activity.lastHistoryMonthDialog!!
                dialog.listView.performItemClick(null, 1, 1) // December, while the query matches November
                assertEquals(0, activity.findViewById<ListView>(R.id.historyList).adapter.count)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.empty).visibility)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertEquals("Expense 34", activity.findViewById<EditText>(R.id.historySearch).text.toString())
                assertTrue(activity.findViewById<Button>(R.id.historyMonth).text.contains("December 2026"))
                activity.findViewById<View>(R.id.clearHistorySearch).performClick()
                assertEquals(16, activity.findViewById<ListView>(R.id.historyList).adapter.count)
            }
            screenshot("month-active.png")
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.clearHistoryFilters).performClick()
                assertFalse(activity.findViewById<Button>(R.id.historyMonth).isSelected)
                assertEquals(37, activity.findViewById<ListView>(R.id.historyList).adapter.count)
                activity.findViewById<ListView>(R.id.historyList).setSelection(20)
            }
            instrumentation.waitForIdleSync()
            screenshot("history-scrolled.png")
            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.historyTop).visibility)
                assertTrue(activity.findViewById<View>(R.id.historyTop).width > 0)
                activity.findViewById<View>(R.id.historyTop).performClick()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(0, activity.findViewById<ListView>(R.id.historyList).firstVisiblePosition)
                assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.historyTop).visibility)
            }
        } finally { scenario.close(); clean() }
    }

    @Test fun plusFormValidatesAndSavesWithoutLaunchingPayment() {
        clean()
        configureSchema()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var dialog: AlertDialog? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.openHistory).performClick()
                activity.findViewById<View>(R.id.addExpense).performClick()
                val ui = MainActivity::class.java.getDeclaredField("expenses").apply { isAccessible = true }.get(activity) as ExpenseUi
                dialog = ui.lastAddExpenseDialog!!
                dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertTrue(dialog!!.isShowing)
                Payments(context).use { assertTrue(it.all().isEmpty()) }
                val edits = views(dialog!!.window!!.decorView).filterIsInstance<EditText>()
                edits[0].setText("Lunch paid elsewhere")
                edits[1].setText("125.50")
                views(dialog!!.window!!.decorView).filterIsInstance<Button>().first { it.text == "Choose category" }.performClick()
            }
            instrumentation.waitForIdleSync()
            var food = instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByText("Food").first()
            while (!food.isClickable && food.parent != null) food = food.parent
            assertTrue(food.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            screenshot("manual-expense.png")
            scenario.onActivity {
                dialog!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                assertFalse(dialog!!.isShowing)
                Payments(context).use { db ->
                    val payment = db.all().single()
                    assertEquals("Lunch paid elsewhere", payment.note)
                    assertEquals(12550L, payment.amount)
                    assertEquals("Food", payment.category)
                    assertEquals(LocalDate.now().toString(), payment.localDate)
                    assertEquals("Manual entry", payment.upiApp)
                    assertEquals(Status.UNKNOWN, payment.status)
                    assertTrue(payment.manualSync)
                    assertTrue(payment.id in db.waitingIds())
                }
            }
        } finally { scenario.close(); clean() }
    }

    @Test fun historyFetchIsSingleQueryAndCacheIsScopedAndClearedOnDisconnect() {
        clean()
        configureSchema()
        NotionTokenStore(context).write("test-only-token")
        var queries = 0
        val api = object : NotionSync(context) {
            override fun call(method: String, path: String, key: String, payload: JSONObject?): JSONObject {
                queries++
                assertEquals("data_sources/history-test/query", path)
                return obj("results" to JSONArray().put(obj("id" to "remote-1", "properties" to obj(
                    "Used for.." to obj("title" to JSONArray().put(obj("plain_text" to "Cached lunch"))),
                    "Amount" to obj("number" to 125.50), "Date" to obj("date" to obj("start" to "2026-11-02")),
                    "Category" to obj("select" to obj("name" to "Food"))
                ))), "has_more" to false)
            }
        }
        try {
            Payments(context).use { db ->
                assertEquals(1, api.transactions(db).size)
                assertEquals(1, queries)
                assertTrue(db.all().isEmpty()) // a display cache is not a local payment or sync job
            }
            assertEquals("Cached lunch", NotionSync(context).cachedTransactions().single().note)
            assertTrue(api.cachedHistoryTime() > 0)
            context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit().putString("source", "different-table").commit()
            assertTrue(api.cachedTransactions().isEmpty())
            context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit().putString("source", "history-test").commit()
            NotionHistoryCache(context).remove("history-test", "remote-1")
            assertTrue(api.cachedTransactions().isEmpty())
            api.transactions()
            api.disconnect()
            assertNull(NotionHistoryCache(context).read("history-test"))
            assertTrue(api.cachedTransactions().isEmpty())
        } finally { clean() }
    }
}
