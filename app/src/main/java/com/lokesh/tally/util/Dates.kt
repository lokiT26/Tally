package com.lokesh.tally.util

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

object Dates {
    private val headerFmt = DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.ENGLISH)
    private val shortFmt = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
    private val fullFmt = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    private val monthYearFmt = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)
    private val shortMonthFmt = DateTimeFormatter.ofPattern("MMM", Locale.ENGLISH)
    private val timeFmt = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)

    fun todayEpochDay(): Long = LocalDate.now().toEpochDay()

    fun nowMinutes(): Int {
        val now = LocalTime.now()
        return now.hour * 60 + now.minute
    }

    fun greeting(): String = when (LocalTime.now().hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        in 17..21 -> "Good evening"
        else -> "Good night"
    }

    fun todayHeader(): String = LocalDate.now().format(headerFmt)

    fun formatDayLabel(epochDay: Long): String {
        val nowDate = LocalDate.now()
        val today = nowDate.toEpochDay()
        return when (epochDay) {
            today -> "Today"
            today - 1 -> "Yesterday"
            today + 1 -> "Tomorrow"
            else -> {
                val d = LocalDate.ofEpochDay(epochDay)
                if (d.year == nowDate.year) d.format(shortFmt) else d.format(fullFmt)
            }
        }
    }

    fun formatFullDate(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).format(fullFmt)

    fun formatDateRange(
        startEpochDay: Long,
        endEpochDay: Long?,
        currentYear: Int = LocalDate.now().year,
    ): String {
        val start = LocalDate.ofEpochDay(startEpochDay)
        if (endEpochDay == null) {
            val s = if (start.year == currentYear) start.format(shortFmt) else start.format(fullFmt)
            return "From $s"
        }
        val loDay = minOf(startEpochDay, endEpochDay)
        val hiDay = maxOf(startEpochDay, endEpochDay)
        val lo = LocalDate.ofEpochDay(loDay)
        val hi = LocalDate.ofEpochDay(hiDay)
        if (loDay == hiDay) {
            return if (lo.year == currentYear) lo.format(shortFmt) else lo.format(fullFmt)
        }
        return when {
            lo.year != hi.year -> "${lo.format(fullFmt)} – ${hi.format(fullFmt)}"
            lo.monthValue == hi.monthValue -> {
                val base = "${lo.dayOfMonth}–${hi.dayOfMonth} ${hi.format(shortMonthFmt)}"
                if (hi.year == currentYear) base else "$base ${hi.year}"
            }
            else -> {
                val base = "${lo.format(shortFmt)} – ${hi.format(shortFmt)}"
                if (hi.year == currentYear) base else "$base ${hi.year}"
            }
        }
    }

    fun formatMonthYear(ym: YearMonth): String = ym.format(monthYearFmt)

    fun formatShortMonth(ym: YearMonth): String = ym.format(shortMonthFmt)

    fun formatTime(minutesFromMidnight: Int): String {
        val m = minutesFromMidnight.coerceIn(0, 23 * 60 + 59)
        return LocalTime.of(m / 60, m % 60).format(timeFmt)
    }

    fun daysRemainingInMonth(today: LocalDate = LocalDate.now()): Int {
        val ym = YearMonth.from(today)
        return (ym.lengthOfMonth() - today.dayOfMonth + 1).coerceAtLeast(1)
    }

    /**
     * Given a Credit Card's [billingDay] (1..28), returns the most recent statement cutoff epochDay
     * on or before [refDate].
     */
    fun lastStatementEpochDay(billingDay: Int, refDate: LocalDate = LocalDate.now()): Long {
        val safeDay = billingDay.coerceIn(1, 28)
        val thisMonthCutoff = YearMonth.from(refDate).atDay(safeDay)
        val cutoff = if (!refDate.isBefore(thisMonthCutoff)) {
            thisMonthCutoff
        } else {
            YearMonth.from(refDate).minusMonths(1).atDay(safeDay)
        }
        return cutoff.toEpochDay()
    }

    /**
     * Given a statement cutoff [lastStatementEpochDay] and a Credit Card's [dueDay] (1..28),
     * returns the payment due date strictly after that statement cutoff date.
     */
    fun statementDueDateEpochDay(lastStatementEpochDay: Long, dueDay: Int): Long {
        val stmtDate = LocalDate.ofEpochDay(lastStatementEpochDay)
        val safeDay = dueDay.coerceIn(1, 28)
        val sameMonthCandidate = YearMonth.from(stmtDate).atDay(safeDay)
        return if (sameMonthCandidate.isAfter(stmtDate)) {
            sameMonthCandidate.toEpochDay()
        } else {
            YearMonth.from(stmtDate).plusMonths(1).atDay(safeDay).toEpochDay()
        }
    }

    /**
     * Given a Credit Card's [dueDay] (1..28), returns the upcoming payment due epochDay on or after [refDate].
     */
    fun nextDueDateEpochDay(dueDay: Int, refDate: LocalDate = LocalDate.now()): Long {
        val safeDay = dueDay.coerceIn(1, 28)
        val candidate = YearMonth.from(refDate).atDay(safeDay)
        return if (!candidate.isBefore(refDate)) {
            candidate.toEpochDay()
        } else {
            YearMonth.from(refDate).plusMonths(1).atDay(safeDay).toEpochDay()
        }
    }

    fun daysUntil(targetEpochDay: Long, fromEpochDay: Long = todayEpochDay()): Long =
        targetEpochDay - fromEpochDay

    fun nextRecurringDay(currentEpochDay: Long, frequency: String): Long {
        val d = LocalDate.ofEpochDay(currentEpochDay)
        val next = when (frequency) {
            "DAILY" -> d.plusDays(1)
            "WEEKDAYS" -> {
                var n = d.plusDays(1)
                while (n.dayOfWeek == DayOfWeek.SATURDAY || n.dayOfWeek == DayOfWeek.SUNDAY) n = n.plusDays(1)
                n
            }
            "WEEKLY" -> d.plusWeeks(1)
            "YEARLY" -> d.plusYears(1)
            else -> d.plusMonths(1) // MONTHLY default
        }
        return next.toEpochDay()
    }

    fun monthsBetweenInclusive(startEpochDay: Long, endEpochDay: Long): Long {
        val a = YearMonth.from(LocalDate.ofEpochDay(startEpochDay))
        val b = YearMonth.from(LocalDate.ofEpochDay(endEpochDay))
        return (ChronoUnit.MONTHS.between(a, b) + 1L).coerceAtLeast(1L)
    }
}
