package com.lokesh.tally.util

import com.lokesh.tally.data.*
import kotlin.math.max

data class TimelineCategorySlice(
    val categoryId: Long?,
    val name: String,
    val emoji: String,
    val netMinor: Long,
    val grossMinor: Long,
    val refundMinor: Long,
)

data class TimelineSummary(
    val timeline: TimelineEvent,
    val isEffectivelyActive: Boolean,
    val grossExpenseMinor: Long,
    val refundMinor: Long,
    val netSpendMinor: Long,
    val recoverableSplitMinor: Long,
    val totalCashOutMinor: Long,
    val entryCount: Int,
    val refundCount: Int,
    val daySpan: Long,
    val avgPerDayMinor: Long,
    val effectiveEndEpochDay: Long,
    val dateRangeLabel: String,
    val categoryBreakdown: List<TimelineCategorySlice>,
    val peopleInvolvedIds: List<Long>,
)

object TimelineCalculator {

    private val nonWordRegex = Regex("""[^a-z0-9]+""")

    private val genericTokens = setOf(
        "refund", "refunded", "reversal", "reversed", "rev", "cashback", "credit", "credited",
        "debit", "debited", "payment", "paid", "order", "orders", "purchase", "purchased",
        "txn", "transaction", "upi", "imps", "neft", "rtgs", "card", "bank", "account", "ac",
        "waiver", "fee", "fees", "charges", "charge", "from", "to", "for", "via", "the", "and",
        "with", "into", "bill", "amount", "rs", "inr", "sent", "received", "online", "pos",
        "india", "pvt", "ltd", "limited", "private", "services", "service", "store", "shop",
        "pay", "at", "on", "of", "in", "by", "your", "ref", "utr", "rrn", "trip", "booking",
    )

    private val fuelWaiverRegex = Regex(
        """(?i)\b(?:fuel|petrol|diesel|surcharge|hpcl|bpcl|iocl|indian\s*oil|shell|nayara)\b"""
    )

    private val surchargeWaiverWordRegex = Regex(
        """(?i)\b(?:surcharge|waiver|fuel\s+rev)\b"""
    )

    /**
     * True while a trip is flagged active and has not passed its optional auto-end date.
     */
    fun isTimelineEffectivelyActive(
        timeline: TimelineEvent,
        todayEpochDay: Long = Dates.todayEpochDay(),
    ): Boolean {
        if (!timeline.isActive || timeline.archived) return false
        val end = timeline.endEpochDay
        return end == null || todayEpochDay <= end
    }

    /**
     * Only Expenses and non-income Refunds / Card Credits can belong to a Trip.
     * Earned Income, Transfers, Card Bill Payments, Investments, Loans, and IOUs are always excluded.
     */
    fun isEntryEligibleForTimeline(
        entry: LedgerEntry,
        accountsById: Map<Long, Account> = emptyMap(),
    ): Boolean {
        return when (entry.type) {
            EntryType.EXPENSE -> true
            EntryType.INCOME -> IndianSmsEngine.isNonIncomeRefundOrCardCredit(entry, accountsById)
            else -> false
        }
    }

    /**
     * True if [epochDay] falls inside the active trip window (open-ended end means any day >= start).
     */
    fun isEpochDayInActiveWindow(timeline: TimelineEvent, epochDay: Long): Boolean {
        if (epochDay < timeline.startEpochDay) return false
        val end = timeline.endEpochDay
        return end == null || epochDay <= end
    }

    /**
     * Strict trip-only refund matcher:
     * A refund is only auto-attached / suggested for a trip when it clearly matches an actual
     * EXPENSE payment already in that trip (by counterparty VPA/merchant key, clean brand/title
     * token overlap, or same-card fuel surcharge waiver) AND `refundAmountMinor <= matchedExpenseTotal`.
     */
    fun doesRefundMatchTripPayment(
        refundAmountMinor: Long,
        refundTitle: String,
        refundMerchant: String,
        refundRawSms: String,
        refundAccountId: Long?,
        tripExpenses: List<LedgerEntry>,
    ): Boolean {
        if (refundAmountMinor <= 0L || tripExpenses.isEmpty()) return false
        val expenseOnly = tripExpenses.filter { it.type == EntryType.EXPENSE && it.baseAmountMinor > 0L }
        if (expenseOnly.isEmpty()) return false

        val refundKey = extractNormalizedKey(refundRawSms, refundMerchant, isDebit = false)
        val refundTokens = extractBrandTokens(refundTitle, refundMerchant, refundRawSms)
        val isFuelWaiver = fuelWaiverRegex.containsMatchIn("$refundTitle $refundMerchant $refundRawSms") &&
            (surchargeWaiverWordRegex.containsMatchIn("$refundTitle $refundMerchant $refundRawSms") ||
                IndianSmsEngine.isRefundOrWaiverBody(refundRawSms))

        var matchedExpenseTotal = 0L
        var foundMatch = false

        for (exp in expenseOnly) {
            val expKey = extractNormalizedKey(exp.rawSms, exp.merchantOrPerson, isDebit = true)
            val keyMatch = refundKey.isNotEmpty() && expKey.isNotEmpty() && refundKey == expKey

            val expTokens = extractBrandTokens(exp.title, exp.merchantOrPerson, exp.rawSms)
            val tokenMatch = refundTokens.isNotEmpty() && expTokens.any { it in refundTokens }

            val expIsFuel = fuelWaiverRegex.containsMatchIn("${exp.title} ${exp.merchantOrPerson} ${exp.rawSms}")
            val fuelWaiverMatch = isFuelWaiver &&
                expIsFuel &&
                refundAccountId != null &&
                exp.accountId == refundAccountId

            if (keyMatch || tokenMatch || fuelWaiverMatch) {
                foundMatch = true
                matchedExpenseTotal += exp.baseAmountMinor
            }
        }

        return foundMatch && refundAmountMinor <= matchedExpenseTotal
    }

    /**
     * Aggregates a trip strictly by `entry.timelineId == timeline.id` across ALL calendar months/years.
     * Pre-trip bookings and post-trip refunds linked to this trip are included seamlessly.
     */
    fun computeSummary(
        timeline: TimelineEvent,
        allEntries: List<EntryWithItems>,
        categoriesById: Map<Long, Category>,
        accountsById: Map<Long, Account>,
        todayEpochDay: Long = Dates.todayEpochDay(),
    ): TimelineSummary {
        val linked = allEntries.filter { it.entry.timelineId == timeline.id }
        return computeSummaryFromLinkedEntries(
            timeline = timeline,
            linked = linked,
            categoriesById = categoriesById,
            accountsById = accountsById,
            todayEpochDay = todayEpochDay,
        )
    }

    /**
     * Batch O(N + T) summary builder: groups entries by `timelineId` once for all timelines.
     */
    fun computeSummariesBatch(
        timelines: List<TimelineEvent>,
        allEntries: List<EntryWithItems>,
        categoriesById: Map<Long, Category>,
        accountsById: Map<Long, Account>,
        todayEpochDay: Long = Dates.todayEpochDay(),
    ): List<TimelineSummary> {
        if (timelines.isEmpty()) return emptyList()
        val entriesByTimeline = HashMap<Long, MutableList<EntryWithItems>>()
        for (ew in allEntries) {
            val tid = ew.entry.timelineId ?: continue
            entriesByTimeline.getOrPut(tid) { ArrayList() }.add(ew)
        }
        return timelines.map { t ->
            computeSummaryFromLinkedEntries(
                timeline = t,
                linked = entriesByTimeline[t.id].orEmpty(),
                categoriesById = categoriesById,
                accountsById = accountsById,
                todayEpochDay = todayEpochDay,
            )
        }
    }

    private fun computeSummaryFromLinkedEntries(
        timeline: TimelineEvent,
        linked: List<EntryWithItems>,
        categoriesById: Map<Long, Category>,
        accountsById: Map<Long, Account>,
        todayEpochDay: Long,
    ): TimelineSummary {
        val active = isTimelineEffectivelyActive(timeline, todayEpochDay)

        var grossExpenseMinor = 0L
        var refundMinor = 0L
        var recoverableSplitMinor = 0L
        var totalCashOutMinor = 0L
        var expenseCount = 0
        var refundCount = 0
        val peopleSet = LinkedHashSet<Long>()

        val catGross = HashMap<Long?, Long>()
        val catRefund = HashMap<Long?, Long>()

        for (ew in linked) {
            val e = ew.entry
            if (e.type == EntryType.EXPENSE) {
                val personal = e.personalExpenseMinor
                grossExpenseMinor += personal
                recoverableSplitMinor += e.splitRecoverableMinor
                totalCashOutMinor += e.baseAmountMinor
                expenseCount++
                catGross[e.categoryId] = (catGross[e.categoryId] ?: 0L) + personal
                e.personId?.let { peopleSet.add(it) }
                ew.splits.forEach { peopleSet.add(it.personId) }
            } else if (e.type == EntryType.INCOME && IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)) {
                refundMinor += e.baseAmountMinor
                refundCount++
                catRefund[e.categoryId] = (catRefund[e.categoryId] ?: 0L) + e.baseAmountMinor
            }
        }

        val netSpendMinor = (grossExpenseMinor - refundMinor).coerceAtLeast(0L)

        // When active (even with a future optional auto-end date), daily avg uses elapsed days up to today
        // so day 1 of a 10-day trip doesn't artificially divide by 10. Once ended, use the full span.
        val rawEnd = timeline.endEpochDay
        val effectiveEndEpochDay = if (active) {
            if (rawEnd != null) minOf(todayEpochDay, rawEnd).coerceAtLeast(timeline.startEpochDay)
            else todayEpochDay.coerceAtLeast(timeline.startEpochDay)
        } else {
            (rawEnd ?: todayEpochDay).coerceAtLeast(timeline.startEpochDay)
        }

        val daySpan = max(1L, effectiveEndEpochDay - timeline.startEpochDay + 1L)
        val avgPerDayMinor = if (daySpan > 0L) netSpendMinor / daySpan else netSpendMinor

        val allCatIds = (catGross.keys + catRefund.keys).distinct()
        val breakdown = allCatIds.map { cid ->
            val cat = cid?.let { categoriesById[it] }
            val gross = catGross[cid] ?: 0L
            val ref = catRefund[cid] ?: 0L
            TimelineCategorySlice(
                categoryId = cid,
                name = cat?.name ?: "Uncategorized",
                emoji = cat?.emoji ?: "🧾",
                netMinor = (gross - ref).coerceAtLeast(0L),
                grossMinor = gross,
                refundMinor = ref,
            )
        }
            .filter { it.grossMinor > 0L || it.refundMinor > 0L }
            .sortedByDescending { it.netMinor }

        return TimelineSummary(
            timeline = timeline,
            isEffectivelyActive = active,
            grossExpenseMinor = grossExpenseMinor,
            refundMinor = refundMinor,
            netSpendMinor = netSpendMinor,
            recoverableSplitMinor = recoverableSplitMinor,
            totalCashOutMinor = totalCashOutMinor,
            entryCount = expenseCount + refundCount,
            refundCount = refundCount,
            daySpan = daySpan,
            avgPerDayMinor = avgPerDayMinor,
            effectiveEndEpochDay = effectiveEndEpochDay,
            dateRangeLabel = Dates.formatDateRange(timeline.startEpochDay, timeline.endEpochDay),
            categoryBreakdown = breakdown,
            peopleInvolvedIds = peopleSet.toList(),
        )
    }

    private fun extractNormalizedKey(rawSms: String, merchant: String, isDebit: Boolean): String {
        val fromSms = if (rawSms.isNotBlank()) {
            IndianSmsEngine.extractCounterpartyMemoryKey(rawSms, isDebit = isDebit)
        } else ""
        if (fromSms.length >= 3) return fromSms.lowercase().trim()
        val cleaned = IndianSmsEngine.cleanMerchantName(merchant)
        val norm = cleaned.lowercase().replace(nonWordRegex, "").trim()
        return if (norm.length >= 3) norm else ""
    }

    private fun extractBrandTokens(title: String, merchant: String, rawSms: String): Set<String> {
        val cleanTitle = title.split(" @", " w/").firstOrNull().orEmpty()
        val cleanedMerchant = IndianSmsEngine.cleanMerchantName(merchant)
        val smsParty = if (rawSms.isNotBlank()) {
            val (_, body) = IndianSmsEngine.splitStoredRawSms(rawSms)
            IndianSmsEngine.extractSearchTokensFromRawSms(body, isDebit = true)
        } else ""
        val combined = "$cleanTitle $cleanedMerchant $smsParty".lowercase()
        return combined.split(nonWordRegex)
            .filter { tok ->
                tok.length >= 4 &&
                    tok !in genericTokens &&
                    tok.any { it.isLetter() }
            }
            .toSet()
    }
}
