package dev.quickupi

import java.math.BigDecimal
import java.util.Locale

internal data class DetectedPayment(val amount: Long?, val payee: String, val reference: String, val time: Long)

internal object DetectedPaymentParser {
    private val excluded = Regex("(?i)\\b(otp|one.time.password|password|verification code|credited|received|failed|failure|declined|cancelled|canceled|unsuccessful|pending|processing|requests?|requested|requesting|reminder|offers?|cashback|rewards?|login|log.in|(?:sent|paid) (?:to )?you|not (?:paid|sent|successful))\\b")
    private val outgoing = Regex("(?i)\\b(paid|sent|debited|spent|transferred(?=\\s+to\\b)|payment (?:was )?successful|payment completed)\\b|\\bpayment\\b[^\\n]{0,180}\\b(successful|completed)\\b")
    private val money = Regex("(?i)(?:₹|rs\\.?|inr)\\s*([0-9]+(?:,[0-9]{2,3})*(?:\\.[0-9]{1,2})?)(?![0-9.])")
    fun parse(text: String, time: Long): DetectedPayment? {
        if (text.length > 12000 || excluded.containsMatchIn(text) || !outgoing.containsMatchIn(text)) return null
        val amount = money.find(text)?.groupValues?.get(1)?.let {
            runCatching { BigDecimal(it.replace(",", "")).movePointRight(2).longValueExact() }.getOrNull()
        }?.takeIf { it > 0 }
        val payee = Regex("(?i)\\b(?:to|at|towards)\\s+(.+?)(?=\\s+(?:on|via|using|from|ref|utr|txn|transaction|a/c|avl|available|balance|successfully|successful|completed)\\b|[;\\n]|$)")
            .find(text)?.groupValues?.get(1)?.trim(' ', '.', ':').orEmpty().take(180)
        val ref = Regex("(?i)\\b(?:utr|upi ref(?:erence)?(?: no)?|ref(?:erence)?(?: no)?|txn(?: id)?|transaction id)\\s*[:#.-]?\\s*([a-z0-9]{8,40})\\b")
            .find(text)?.groupValues?.get(1)?.uppercase(Locale.ROOT).orEmpty()
        return DetectedPayment(amount, payee, ref, time)
    }
    fun rewardOnly(text: String) = Regex("(?i)\\b(rewards?|cashback)\\b").containsMatchIn(text) && !outgoing.containsMatchIn(text)
    fun normalized(value: String) = value.lowercase(Locale.ROOT).substringBefore('@')
        .replace(Regex("\\b(store|shop|stores)\\b"), "").replace(Regex("[^a-z0-9]"), "")
}
