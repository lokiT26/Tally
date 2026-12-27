package com.lokesh.tally.util

import java.util.Locale
import kotlin.math.roundToLong

object HourlyWorth {

    const val DEFAULT_WORK_HOURS_PER_MONTH = 160

    /**
     * Resolves user's effective hourly worth in minor units.
     * - When [autoFromIncome] is false: returns [customHourlyMinor] (>= 0).
     * - When [autoFromIncome] is true: derives monthly income baseline from
     *   max([incomeThisMonthMinor], [incomeRolling30dMinor]), falling back to
     *   [recurringMonthlyIncomeMinor] if no income was logged in the last 30 days,
     *   then divides by [workHoursPerMonth] (clamped to 1..744).
     *   When >= 20 major units (e.g. >= ₹20), rounds to the nearest whole major unit
     *   so the vibe line reads cleanly ("~₹520" rather than "~₹520.83").
     */
    fun computeHourlyWorthMinor(
        autoFromIncome: Boolean,
        workHoursPerMonth: Int,
        customHourlyMinor: Long,
        incomeThisMonthMinor: Long,
        incomeRolling30dMinor: Long,
        recurringMonthlyIncomeMinor: Long,
        scaleFactor: Long = 100L,
    ): Long {
        if (!autoFromIncome) {
            return customHourlyMinor.coerceAtLeast(0L)
        }
        val loggedBaseline = maxOf(incomeThisMonthMinor, incomeRolling30dMinor).coerceAtLeast(0L)
        val monthlyBaseline = if (loggedBaseline > 0L) {
            loggedBaseline
        } else {
            recurringMonthlyIncomeMinor.coerceAtLeast(0L)
        }
        if (monthlyBaseline <= 0L) return 0L

        val safeHours = workHoursPerMonth.coerceIn(1, 744)
        val rawHourly = (monthlyBaseline.toDouble() / safeHours.toDouble()).roundToLong()
        val scale = scaleFactor.coerceAtLeast(1L)
        return if (scale > 1L && rawHourly >= 20L * scale) {
            ((rawHourly + scale / 2L) / scale) * scale
        } else {
            rawHourly
        }
    }

    /**
     * Formats an expense amount in hours of the user's hourly worth (e.g. "0 hrs", "<0.1 hrs", "1.4 hrs", "2 hrs").
     * Returns null if [hourlyWorthMinor] <= 0.
     */
    fun formatSpendInHours(
        spendMinor: Long,
        hourlyWorthMinor: Long,
        masked: Boolean = false,
    ): String? {
        if (hourlyWorthMinor <= 0L) return null
        if (masked) return "•• hrs"
        val cleanSpend = spendMinor.coerceAtLeast(0L)
        if (cleanSpend == 0L) return "0 hrs"

        val hours = cleanSpend.toDouble() / hourlyWorthMinor.toDouble()
        if (hours < 0.05) return "<0.1 hrs"

        val roundedTenths = (hours * 10.0).roundToLong()
        return if (roundedTenths % 10L == 0L) {
            val whole = roundedTenths / 10L
            if (whole == 1L) "1 hr" else "$whole hrs"
        } else {
            val formatted = String.format(Locale.US, "%.1f", roundedTenths / 10.0)
            if (roundedTenths == 10L) "1 hr" else "$formatted hrs"
        }
    }

    /** Normalizes an active recurring income rule to an approximate monthly minor amount. */
    fun normalizeRecurringIncomeToMonthly(amountMinor: Long, frequency: String): Long {
        if (amountMinor <= 0L) return 0L
        return when (frequency.uppercase(Locale.ROOT)) {
            "DAILY" -> amountMinor * 30L
            "WEEKLY" -> (amountMinor * 52.0 / 12.0).roundToLong()
            "QUARTERLY" -> (amountMinor / 3.0).roundToLong()
            "YEARLY" -> (amountMinor / 12.0).roundToLong()
            else -> amountMinor // MONTHLY
        }
    }
}
