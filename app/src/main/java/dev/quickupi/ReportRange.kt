package dev.quickupi

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

data class ReportRange(val from: LocalDate? = null, val through: LocalDate? = null) {
    val label: String get() {
        val fmt = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH)
        return if (from == null || through == null) "All dates" else "${from.format(fmt)} – ${through.format(fmt)}"
    }

    fun includes(time: Long): Boolean {
        val date = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate()
        return (from == null || date >= from) && (through == null || date <= through)
    }

    companion object {
        fun presets(today: LocalDate) = linkedMapOf(
            "All dates" to ReportRange(),
            "This week" to ReportRange(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), today),
            "This month" to ReportRange(today.withDayOfMonth(1), today),
            "Past month" to ReportRange(today.minusMonths(1).plusDays(1), today),
            "Past two months" to ReportRange(today.minusMonths(2).plusDays(1), today)
        )
    }
}
