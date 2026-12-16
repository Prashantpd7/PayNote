package dev.quickupi

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QrPaymentTest {
    @Test fun merchantMetadataAndEncodingSurviveHandoff() {
        val raw = "upi://pay?pa=shop.eazypay%40icici&pn=A%20%26%20B&mc=5912&tr=ORDER%2f123&tid=bank123&mode=01&orgid=123456&mid=M1&msid=S1&mtid=T1&url=https%3A%2F%2Fexample.com%2Fa%3Fb%3D1&x=opaque%2Bvalue"
        val payee = Payee.parse(raw)!!
        val uri = payee.paymentUri(30000, "Medicine & care")
        assertTrue(uri.toString().startsWith(raw + "&"))
        assertEquals("300.00", uri.getQueryParameter("am"))
        assertEquals("Medicine & care", uri.getQueryParameter("tn"))
        assertEquals("shop.eazypay@icici", uri.getQueryParameter("pa"))
        val intent = UpiApps.paymentIntents(UpiApp("com.phonepe.app", "PhonePe"), uri).first()
        assertEquals("com.phonepe.app", intent.`package`)
        assertEquals(uri, intent.data)
        val state = Bundle().apply { putString("originalQr", payee.originalQr) }
        assertEquals(uri, Payee.parse(state.getString("originalQr")!!)!!.paymentUri(30000, "Medicine & care"))
    }

    @Test fun signedQrIsPassedExactlyWithoutAlternateSchemes() {
        val raw = "upi://pay?pa=shop@bank&pn=A%20B&am=300.00&tn=Invoice&mode=02&sign=a+b%2Fc=="
        val payee = Payee.parse(raw)!!
        assertEquals(raw, payee.paymentUri(30000, "Local expense note").toString())
        assertEquals(30000L, payee.fixedAmount)
        val app = UpiApp("com.phonepe.app", "PhonePe", listOf(UpiRoute("phonepe", "pay")))
        assertEquals(listOf(payee.paymentUri(30000, "Local")), UpiApps.paymentUris(app, payee.paymentUri(30000, "Local")))
        assertThrows(IllegalArgumentException::class.java) { payee.paymentUri(100, "Wrong amount") }
        val open = "upi://pay?pa=person@bank&pn=Person&sign=abc%2Bdef"
        assertEquals(open, Payee.parse(open)!!.paymentUri(100, "Local").toString())
    }

    @Test fun respectsInvoiceAmountNoteAndMinimum() {
        val payee = Payee.parse("upi://pay?pa=shop@bank&am=12.50&tn=Invoice%201&tr=1")!!
        assertEquals("Invoice 1", payee.paymentUri(1250, "My expense").getQueryParameter("tn"))
        assertThrows(IllegalArgumentException::class.java) { payee.paymentUri(1251, "My expense") }
        val open = Payee.parse("upi://pay?pa=shop@bank&am=0&mam=10.00")!!
        assertThrows(IllegalArgumentException::class.java) { open.paymentUri(999, "Too low") }
        assertEquals(listOf("10.00"), open.paymentUri(1000, "Valid").getQueryParameters("am"))
    }

    @Test fun rejectsAmbiguousOrMalformedRequests() {
        for (query in listOf("pa=a@bank&pa=b@bank", "pa=a@bank&%70a=b@bank", "pa=a@bank&am=1&am=2", "pa=a@bank&cu=USD", "pa=a@bank&am=-1", "pa=a@bank&am=1.001", "pa=a@bank&am=999999999999999999999999", "pa=a@bank&pn=Bad%ZZ", "pa=a@bank&PA=b@bank")) {
            assertNull(query, Payee.parse("upi://pay?$query"))
        }
        assertNull(Payee.parse("https://example.com/?pa=a@bank"))
    }
}
