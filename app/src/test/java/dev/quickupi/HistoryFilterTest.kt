package dev.quickupi

import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth

class HistoryFilterTest {
    private val rows = listOf(
        Payment(1, Payee("shop@bank", "Pharmacy"), 30000, "Medicine", 0, Status.SUCCESS,
            category = "Health", localDate = "2026-12-13", upiApp = "PhonePe"),
        Payment(2, Payee("", "Manual entry"), 12050, "Lunch", 0, Status.UNKNOWN,
            category = "Food", localDate = "2026-11-02", upiApp = "Manual entry", manualSync = true),
        Payment(3, Payee("shop@bank", "Pharmacy"), 5000, "Medicine", 0, Status.PENDING,
            category = "Health", localDate = "2025-12-10", upiApp = "Google Pay")
    )
    @Test fun searchesEveryVisibleFieldAndCombinesTerms() {
        for (query in listOf("medicine PHONEPE", "shop@bank 300", "HEALTH 2026-12", "pharmacy success"))
            assertEquals(query, listOf(1L), filterHistory(rows, query, null).map { it.id })
        assertEquals(listOf(2L), filterHistory(rows, "120.50 lunch", null).map { it.id })
        assertTrue(filterHistory(rows, "missing", null).isEmpty())
    }
    @Test fun monthIncludesYearAndClearingRestoresAll() {
        assertEquals(listOf(1L), filterHistory(rows, "medicine", YearMonth.of(2026,12)).map { it.id })
        assertEquals(listOf(3L), filterHistory(rows, "", YearMonth.of(2025,12)).map { it.id })
        assertTrue(filterHistory(rows, "lunch", YearMonth.of(2026,12)).isEmpty())
        assertEquals(rows, filterHistory(rows, "  ", null))
    }
}
