package dev.quickupi

import android.app.AlertDialog
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativePaymentTest {
    @Test fun openingAndCancellingHelpNeverRecordsOrConfirmsPayment() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val before = Payments(context).use { it.all().map { p -> p.id to p.status } }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                MainActivity::class.java.getDeclaredField("selected").apply { isAccessible = true }
                    .set(activity, Payee.parse("upi://pay?pa=example.wallet@phonepe&pn=Example"))
                activity.findViewById<Button>(R.id.nativePay).performClick()
                val dialog = requireNotNull(activity.lastNativePaymentDialog)
                assertTrue(dialog.isShowing)
                assertEquals("Save original QR", dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text.toString())
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { assertFalse(requireNotNull(it.lastNativePaymentDialog).isShowing) }
        }
        Payments(context).use { assertEquals(before, it.all().map { p -> p.id to p.status }) }
    }
}
