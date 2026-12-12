package dev.quickupi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class StatementColumnsTest {
    @Test
    fun statementColumnsIncludeCategoryAndAllPrimaryFields() {
        assertEquals(
            listOf("Date & Time", "Receiver", "Amount (₹)", "Category", "App", "Message / Note"),
            Statement.columns
        )
    }

    @Test
    fun dateTimeUsesTwelveHourAmPmFormat() {
        val morning = LocalDateTime.of(2026, 12, 12, 9, 5)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val evening = LocalDateTime.of(2026, 12, 12, 17, 4)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

        assertEquals("12 Dec 2026, 09:05 AM", dateTime(morning))
        assertEquals("12 Dec 2026, 05:04 PM", dateTime(evening))
        assertTrue(dateTime(evening).endsWith("PM"))
    }
}
