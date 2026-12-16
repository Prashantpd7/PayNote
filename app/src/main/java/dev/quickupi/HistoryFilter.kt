package dev.quickupi

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

internal fun paymentDate(payment: Payment): LocalDate = runCatching { LocalDate.parse(payment.localDate) }
    .getOrElse { Instant.ofEpochMilli(payment.time).atZone(ZoneId.systemDefault()).toLocalDate() }

internal fun filterHistory(rows: List<Payment>, query: String, month: YearMonth?): List<Payment> {
    val terms = query.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotEmpty() }
    return rows.filter { row ->
        (month == null || YearMonth.from(paymentDate(row)) == month) &&
            terms.all { term ->
                listOf(row.note, row.payee.name, row.payee.id, row.category, row.upiApp,
                    decimal(row.amount), paymentDate(row).toString(), paymentStatusLabel(row.status))
                    .any { it.lowercase(Locale.ROOT).contains(term) }
            }
    }
}
