package dev.quickupi

import org.junit.Assert.*
import org.junit.Test

class DetectedPaymentParserTest {
    @Test fun incomingAndUnpaidMessagesAreNotExpenses() {
        for(text in listOf("Friend sent you ₹1", "₹1 paid to you", "₹1 transferred from Friend", "Payment request sent for ₹1", "Payment of ₹1 unsuccessful", "₹1 not paid", "Payment cancelled ₹1"))
            assertNull(text,DetectedPaymentParser.parse(text,123))
    }
    @Test fun rewardAlertsNeverConfirmPayments() {
        for(text in listOf("You earned a reward", "You've earned rewards!", "You earned ₹1 cashback", "You won a reward for your payment", "Payment successful. Collect your reward")) {
            assertNull(text,DetectedPaymentParser.parse(text,123))
        }
        assertTrue(DetectedPaymentParser.rewardOnly("You earned a reward"))
    }
    @Test fun bankDebitAndSuccessVariants() {
        val examples = listOf(
            "Sent Rs.1.00\nFrom HDFC Bank A/C *1234\nTo friend@okaxis\nOn 17/12/26\nRef 123456789012",
            "Dear Customer, Acct XX123 debited with INR 1.00 on 17-Dec-26. Info: UPI/123456789012/Friend",
            "Your A/c XX123 is debited by Rs.1.00 on 17-12-26 transfer to Friend Ref No. 123456789012",
            "Payment of ₹1.00 to Friend successful",
            "INR 1.00 transferred to Friend via UPI"
        )
        for(text in examples) assertEquals(text,100L,DetectedPaymentParser.parse(text,123)!!.amount)
        assertEquals("friend@okaxis",DetectedPaymentParser.parse(examples[0],123)!!.payee)
        assertEquals("123456789012",DetectedPaymentParser.parse(examples[0],123)!!.reference)
        assertEquals("",DetectedPaymentParser.parse(examples[1],123)!!.payee)
    }
    @Test fun outgoingSamples() {
        for(text in listOf(
            "PhonePe\n₹250 paid to Sharma Store",
            "Google Pay\nYou paid ₹250.00 to Sharma Store",
            "Paytm\nPaid Rs.250 to Sharma Store",
            "BHIM\nINR 250 sent to Sharma Store",
            "HDFC Bank: Rs.250.00 debited from A/c XX1234 to Sharma Store on 17-12-2026. UPI Ref 123456789012",
            "SBI: INR 250 debited from A/c X123 to Sharma Store on 17Dec26 Ref 123456789012",
            "ICICI Bank: ₹250.00 debited from XX123 to Sharma Store via UPI. UTR:123456789012"
        )) {
            val result = DetectedPaymentParser.parse(text,123)!!
            assertEquals(text,25000L,result.amount)
            assertEquals(text,"Sharma Store",result.payee)
            assertEquals(123L,result.time)
        }
        assertEquals(12345678L,DetectedPaymentParser.parse("Paid INR 1,23,456.78 to Shop",0)!!.amount)
    }
    @Test fun rejectNonExpenses() {
        for(text in listOf("₹250 received from Sharma", "₹250 credited to account", "Payment failed ₹250",
            "Payment pending ₹250", "OTP 123456 for ₹250 paid", "Offer: paid ₹250 get cashback",
            "Balance INR 250", "Login alert", "Reminder: payment ₹250", "Collect request ₹250", "Payment processing ₹250"))
            assertNull(text,DetectedPaymentParser.parse(text,0))
    }
    @Test fun incompleteOutgoingIsReviewable() {
        assertNull(DetectedPaymentParser.parse("Payment successful",0)!!.amount)
        assertEquals("",DetectedPaymentParser.parse("₹250 debited from your account",0)!!.payee)
    }
}
