package dev.quickupi

import android.app.AlertDialog
import android.content.Context
import android.widget.CheckBox
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiVerificationTest {

    private fun collectText(view: View, out: MutableList<String>) {
        if (view.visibility != View.VISIBLE) return
        if (view is TextView) {
            val t = view.text?.toString().orEmpty()
            if (t.isNotBlank()) out.add(t)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectText(view.getChildAt(i), out)
        }
    }

    private fun collectCheckBoxes(view: View, out: MutableList<CheckBox>) {
        if (view is CheckBox) out.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectCheckBoxes(view.getChildAt(i), out)
        }
    }

    private fun collectButtons(view: View, out: MutableList<Button>) {
        if (view is Button) out.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectButtons(view.getChildAt(i), out)
        }
    }

    @Test
    fun paymentHistoryCardBottomRowAndEditDialogOrderAreExact() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase("quickupi.db")
        val schema = JSONObject()
            .put("Used for..", JSONObject().put("id", "p1").put("name", "Used for..").put("type", "title"))
            .put("Amount", JSONObject().put("id", "p2").put("name", "Amount").put("type", "number"))
            .put("Date", JSONObject().put("id", "p3").put("name", "Date").put("type", "date"))
            .put(
                "Category",
                JSONObject().put("id", "p4").put("name", "Category").put("type", "select").put(
                    "select",
                    JSONObject().put("options", JSONArray().put(JSONObject().put("id", "c1").put("name", "Food").put("color", "green")))
                )
            )
            .put("Comment", JSONObject().put("id", "m1").put("name", "Comment").put("type", "rich_text"))
            .put("Day", JSONObject().put("id", "m2").put("name", "Day").put("type", "formula"))
            .put("Statement order", JSONObject().put("id", "m3").put("name", "Statement order").put("type", "formula"))
            .put("Tags", JSONObject().put("id", "e1").put("name", "Tags").put("type", "rich_text"))

        context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit()
            .putString("database", "db-ui")
            .putString("source", "ds-ui")
            .putString("page", "page-ui")
            .putString("name", "UI Test Expenses")
            .putString("schema", schema.toString())
            .putBoolean("ready", true)
            .commit()

        val db = Payments(context)
        val payee = Payee("9818198075@kotakbank", "REENA .")
        val syncedId = db.record(payee, 10000L, "Pizza", "Food", "{\"e1\":\"Dinner\"}", "PhonePe", time = 1797074700000L, resultStatus = Status.SUCCESS)
        db.link(syncedId, "page-row-1", "ds-ui")
        db.markUpdated(db.get(syncedId)!!)
        db.record(payee, 5000L, "Bus", "Food", "{\"e1\":\"Commute\"}", "PhonePe", time = 1797074800000L, resultStatus = Status.PENDING)
        val removedId = db.record(payee, 3000L, "Tea", "Food", "{\"e1\":\"Snack\"}", "PhonePe", time = 1797074900000L, resultStatus = Status.SUCCESS)
        db.markRemovedFromNotion(removedId, byUser = true)
        db.close()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.findViewById<Button>(R.id.openHistory).performClick()
                val list = activity.findViewById<ListView>(R.id.historyList)
                list.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.AT_MOST)
                )
                list.layout(0, 0, 1080, 1600)

                val monthHeader = list.getChildAt(0) as ViewGroup
                val monthLine = monthHeader.getChildAt(0) as ViewGroup
                assertEquals(2, monthLine.childCount)
                assertEquals("December 2026", (monthLine.getChildAt(0) as TextView).text.toString())
                assertEquals("₹180.00", (monthLine.getChildAt(1) as TextView).text.toString())
                val headerTexts = mutableListOf<String>()
                collectText(monthHeader, headerTexts)
                assertFalse(headerTexts.any { it.contains("Update all", ignoreCase = true) })

                // Verify card row bottom layout: [deleteExpense] [updateExpense] [editExpense]
                // Ordering is newest first: index 0 = month header, index 1 = Tea (removed -> Update on Notion),
                // index 2 = Bus (Pending -> Waiting to update on Notion…), index 3 = Pizza (Synced)
                assertTrue(list.adapter.count >= 4)
                val removedCard = list.getChildAt(1) as ViewGroup
                val pendingCard = list.getChildAt(2) as ViewGroup
                val syncedCard = list.getChildAt(3) as ViewGroup
                val bottomRow = syncedCard.getChildAt(2) as ViewGroup
                assertEquals(R.id.deleteExpense, bottomRow.getChildAt(0).id)
                assertEquals(R.id.updateExpense, bottomRow.getChildAt(1).id)
                assertEquals(R.id.editExpense, bottomRow.getChildAt(2).id)
                assertEquals(View.VISIBLE, bottomRow.getChildAt(2).visibility)
                assertEquals("Updated on Notion ✓", (bottomRow.getChildAt(1) as Button).text.toString())
                assertEquals(android.graphics.Color.parseColor("#096343"), (bottomRow.getChildAt(1) as Button).currentTextColor)
                assertEquals(android.view.Gravity.CENTER, (bottomRow.getChildAt(1) as Button).gravity)

                val pendingBottom = pendingCard.getChildAt(2) as ViewGroup
                assertEquals("Payment pending · tap", (pendingBottom.getChildAt(1) as Button).text.toString())
                val removedBottom = removedCard.getChildAt(2) as ViewGroup
                assertEquals("Update on Notion", (removedBottom.getChildAt(1) as Button).text.toString())
                assertEquals(android.graphics.Color.parseColor("#A14F4F"), (removedBottom.getChildAt(1) as Button).currentTextColor)

                // The pending status opens the requested choices directly, including manual upload.
                (pendingBottom.getChildAt(1) as Button).performClick()
                val statusUi = MainActivity::class.java.getDeclaredField("expenses").apply { isAccessible = true }.get(activity) as ExpenseUi
                val statusDialog = statusUi.lastPaymentStatusDialog!!
                val statusList = statusDialog.listView
                assertEquals(listOf("Payment successful", "Payment pending", "Payment not done", "Payment failed", "Payment not verified", "Update on Notion"),
                    (0 until statusList.adapter.count).map { statusList.adapter.getItem(it).toString() })
                statusDialog.dismiss()

                // The pencil only edits; deletion is available from the main history card.
                val editBtn = bottomRow.getChildAt(2) as ImageButton
                editBtn.performClick()

                val uiField = MainActivity::class.java.getDeclaredField("expenses").apply { isAccessible = true }
                val expenseUi = uiField.get(activity) as ExpenseUi
                val activeDialogField = ExpenseUi::class.java.getDeclaredField("lastEditorDialog").apply { isAccessible = true }
                val dialog = activeDialogField.get(expenseUi) as AlertDialog
                val texts = mutableListOf<String>()
                collectText(dialog.window!!.decorView, texts)

                val expectedOrder = listOf(
                    "Used for..", "Amount (₹)", "Date", "Food", "Payment status", "Payment successful", "Tags"
                )
                var prevIdx = -1
                for (label in expectedOrder) {
                    val idx = texts.indexOf(label)
                    assertTrue("Missing or out of order: $label in $texts", idx > prevIdx)
                    prevIdx = idx
                }
                assertFalse(texts.contains("Category"))
                assertFalse(texts.contains("Comment"))
                assertFalse(texts.contains("Day"))
                assertFalse(texts.contains("Statement order"))
                assertFalse(texts.any { it.contains("Managed in Notion") })

                val editorButtons = mutableListOf<Button>()
                collectButtons(dialog.window!!.decorView, editorButtons)
                assertFalse(editorButtons.any { it.text.toString().startsWith("Delete") })
                dialog.dismiss()

                // Main-card delete offers independent destinations and a second confirmation.
                (bottomRow.getChildAt(0) as ImageButton).performClick()
                val optionsDialog = activity.lastDeleteOptionsDialog!!
                val checks = mutableListOf<CheckBox>()
                collectCheckBoxes(optionsDialog.window!!.decorView, checks)
                assertEquals(listOf("Delete from Notion", "Delete from PayNote"), checks.map { it.text.toString() })
                assertFalse(optionsDialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
                checks[0].isChecked = true
                assertTrue(optionsDialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
                optionsDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

                val confirmDialog = activity.lastDeleteConfirmationDialog!!
                assertEquals("No", confirmDialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString())
                assertEquals("Yes, delete", confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
                assertTrue(confirmDialog.findViewById<TextView>(android.R.id.message)!!.text.contains("kept in PayNote"))
                confirmDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
        } finally {
            scenario.close()
            context.getSharedPreferences("notion", Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteDatabase("quickupi.db")
        }
    }
}
