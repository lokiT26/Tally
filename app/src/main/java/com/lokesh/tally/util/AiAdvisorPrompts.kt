package com.lokesh.tally.util

import com.lokesh.tally.data.Account
import com.lokesh.tally.data.AccountKind
import com.lokesh.tally.data.AppSettings
import com.lokesh.tally.data.AssetClass
import com.lokesh.tally.data.Category
import com.lokesh.tally.data.EmiLoan
import com.lokesh.tally.data.EntryType
import com.lokesh.tally.data.FundType
import com.lokesh.tally.data.IncomeStream
import com.lokesh.tally.data.Investment
import com.lokesh.tally.data.LedgerEntry
import com.lokesh.tally.data.Person
import com.lokesh.tally.data.TallyRepository
import com.lokesh.tally.data.VirtualFund
import com.lokesh.tally.data.WorthItTag
import java.time.LocalDate
import java.time.YearMonth
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class AiPromptWindow(val label: String) {
    THIS_MONTH("This Month"),
    LAST_30_DAYS("Last 30 Days"),
    LAST_90_DAYS("Last 90 Days"),
}

data class AiPromptCardModel(
    val id: String,
    val emoji: String,
    val title: String,
    val description: String,
    val prompt: String,
)

data class AiPromptSuite(
    val hasAnyLedgerData: Boolean,
    val windowEntryCount: Int,
    val hasSampleData: Boolean,
    val statusBanner: String?,
    val cards: List<AiPromptCardModel>,
)

object AiAdvisorPrompts {

    fun buildSuite(
        window: AiPromptWindow,
        maskNames: Boolean,
        todayEpochDay: Long,
        settings: AppSettings,
        accounts: List<Account>,
        categories: List<Category>,
        streams: List<IncomeStream>,
        funds: List<VirtualFund>,
        investments: List<Investment>,
        emiLoans: List<EmiLoan>,
        people: List<Person>,
        entries: List<LedgerEntry>,
    ): AiPromptSuite {
        val spec = settings.currencySpec
        val fmt: (Long) -> String = { MoneyFormat.format(it, spec) }

        val activeAccounts = accounts.filter { !it.archived }
        val accountsById = accounts.associateBy { it.id }
        val activeCategories = categories.filter { !it.archived }
        val activeStreams = streams.filter { !it.archived }
        val activeFunds = funds.filter { !it.archived }
        val activeInvestments = investments.filter { !it.archived }
        val activeLoans = emiLoans.filter { it.active }
        val activePeople = people.filter { !it.archived }

        // Deterministic privacy mask maps (used only when maskNames = true)
        var bankIdx = 0
        var cardIdx = 0
        var cashIdx = 0
        val accountLabels = activeAccounts.associate { a ->
            val label = if (!maskNames) {
                a.name
            } else {
                when (a.kind) {
                    AccountKind.CREDIT_CARD -> "Credit Card ${++cardIdx}"
                    AccountKind.CASH -> "Cash Wallet ${++cashIdx}"
                    else -> "Bank ${++bankIdx}"
                }
            }
            a.id to label
        }
        val streamLabels = activeStreams.mapIndexed { idx, s ->
            s.id to if (!maskNames) s.name else "Income Stream ${idx + 1}"
        }.toMap()
        var emgIdx = 0
        var goalIdx = 0
        val fundLabels = activeFunds.associate { f ->
            val label = if (!maskNames) {
                f.name
            } else if (f.fundType == FundType.EMERGENCY) {
                "Emergency Fund ${++emgIdx}"
            } else {
                "Goal Fund ${++goalIdx}"
            }
            f.id to label
        }
        val invLabels = activeInvestments.mapIndexed { idx, inv ->
            inv.id to if (!maskNames) inv.name else "Investment ${idx + 1} (${AssetClass.label(inv.assetClass)})"
        }.toMap()
        var cardEmiIdx = 0
        var loanIdx = 0
        val loanLabels = activeLoans.associate { l ->
            val label = if (!maskNames) {
                l.title
            } else if (l.kind == "CARD_EMI") {
                "Card EMI ${++cardEmiIdx}"
            } else {
                "Loan ${++loanIdx}"
            }
            l.id to label
        }
        val personLabels = activePeople.mapIndexed { idx, p ->
            p.id to if (!maskNames) p.name else "Person ${idx + 1}"
        }.toMap()

        // Resolve window & prior comparison window
        val todayDate = LocalDate.ofEpochDay(todayEpochDay)
        val (curStart, curEnd, prevStart, prevEnd, windowDays) = when (window) {
            AiPromptWindow.THIS_MONTH -> {
                val ym = YearMonth.from(todayDate)
                val start = ym.atDay(1).toEpochDay()
                val elapsed = (todayEpochDay - start + 1L).coerceAtLeast(1L)
                val prevYm = ym.minusMonths(1)
                val pStart = prevYm.atDay(1).toEpochDay()
                val pEnd = minOf(pStart + elapsed - 1L, prevYm.atEndOfMonth().toEpochDay())
                WindowRange(start, todayEpochDay, pStart, pEnd, elapsed)
            }
            AiPromptWindow.LAST_30_DAYS -> {
                val start = todayEpochDay - 29L
                WindowRange(start, todayEpochDay, start - 30L, start - 1L, 30L)
            }
            AiPromptWindow.LAST_90_DAYS -> {
                val start = todayEpochDay - 89L
                WindowRange(start, todayEpochDay, start - 90L, start - 1L, 90L)
            }
        }

        val hasAnyData = entries.isNotEmpty()
        val essentialCatIds = activeCategories.filter { it.isEssential }.map { it.id }.toSet()
        val cardIds = activeAccounts.filter { it.kind == AccountKind.CREDIT_CARD }.map { it.id }.toSet()

        // Single O(N) partition pass over all entries
        val windowEntries = ArrayList<LedgerEntry>()
        val prevEntries = ArrayList<LedgerEntry>()
        val cardEntriesById = HashMap<Long, MutableList<LedgerEntry>>(cardIds.size)
        val dayNetSpendMap = HashMap<Long, Long>()
        var rolling30Income = 0L
        var rolling90Income = 0L
        var earliestEntryDay = Long.MAX_VALUE
        var essExp90Sum = 0L
        var essExp90Count = 0
        var anyExp90Sum = 0L
        var anyExp90Count = 0
        var essRef90 = 0L
        var totRef90 = 0L
        val start30 = todayEpochDay - 29L
        val start90 = todayEpochDay - 89L

        for (e in entries) {
            val day = e.epochDay
            if (day < earliestEntryDay) earliestEntryDay = day
            val isRefundOrCredit = e.type == EntryType.INCOME &&
                IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)

            if (day in curStart..curEnd) {
                windowEntries.add(e)
                when {
                    e.type == EntryType.EXPENSE ->
                        dayNetSpendMap[day] = (dayNetSpendMap[day] ?: 0L) + e.personalExpenseMinor
                    isRefundOrCredit ->
                        dayNetSpendMap[day] = (dayNetSpendMap[day] ?: 0L) - e.baseAmountMinor
                }
            }
            if (day in prevStart..prevEnd) {
                prevEntries.add(e)
            }
            if (e.type == EntryType.INCOME && !isRefundOrCredit) {
                if (day in start90..todayEpochDay) {
                    rolling90Income += e.baseAmountMinor
                    if (day >= start30) rolling30Income += e.baseAmountMinor
                }
            }
            if (day >= start90) {
                if (e.type == EntryType.EXPENSE) {
                    anyExp90Count++
                    anyExp90Sum += e.personalExpenseMinor
                    if (e.categoryId in essentialCatIds) {
                        essExp90Count++
                        essExp90Sum += e.personalExpenseMinor
                    }
                } else if (isRefundOrCredit) {
                    totRef90 += e.baseAmountMinor
                    if (e.categoryId in essentialCatIds) {
                        essRef90 += e.baseAmountMinor
                    }
                }
            }
            if (cardIds.isNotEmpty()) {
                val aId = e.accountId
                if (aId != null && aId in cardIds) {
                    cardEntriesById.getOrPut(aId) { ArrayList() }.add(e)
                }
                val tId = e.targetAccountId
                if (tId != null && tId != aId && tId in cardIds) {
                    cardEntriesById.getOrPut(tId) { ArrayList() }.add(e)
                }
            }
        }
        if (earliestEntryDay == Long.MAX_VALUE) earliestEntryDay = todayEpochDay

        val curStats = computeWindowStats(windowEntries, accountsById, activeCategories)
        val prevStats = computeWindowStats(prevEntries, accountsById, activeCategories)

        val observedDaysInWindow = windowEntries.mapTo(HashSet()) { it.epochDay }.size
        val elapsedForZeroDays = if (window == AiPromptWindow.THIS_MONTH) {
            windowDays.toInt()
        } else {
            val effStart = maxOf(curStart, earliestEntryDay)
            if (effStart <= curEnd) (curEnd - effStart + 1L).toInt() else 0
        }
        val positiveSpendDays = dayNetSpendMap.values.count { it > 0L }
        val zeroSpendDays = (elapsedForZeroDays - positiveSpendDays).coerceAtLeast(0)

        // Liquidity & Balance Snapshot
        val liquidTotal = activeAccounts
            .filter { AccountKind.isLiquid(it.kind) && it.includeInLiquid }
            .sumOf { it.cachedBalanceMinor }
        val reservedFundsTotal = activeFunds.sumOf { it.allocatedMinor }
        val cardSummaries = activeAccounts
            .filter { it.kind == AccountKind.CREDIT_CARD }
            .map { card ->
                TallyRepository.computeCreditCardSummary(
                    card = card,
                    allEntries = cardEntriesById[card.id].orEmpty(),
                    activeEmis = activeLoans,
                    todayEpochDay = todayEpochDay,
                )
            }
        val totalCardDues = cardSummaries.sumOf { it.account.cachedBalanceMinor.coerceAtLeast(0L) }
        val totalCardSurplus = cardSummaries.sumOf { it.creditSurplusMinor }
        val freeUnallocatedCash = liquidTotal - reservedFundsTotal - totalCardDues

        // Emergency Fund Runway (exact match to TallyViewModel 90-day Essential spend logic)
        val observedMonths90 = Dates.monthsBetweenInclusive(maxOf(earliestEntryDay, start90), todayEpochDay)
        val rollingMonthlyEssential = when {
            essExp90Count > 0 -> {
                val netEss90 = (essExp90Sum - essRef90).coerceAtLeast(0L)
                (netEss90.toDouble() / observedMonths90.toDouble()).roundToLong()
            }
            anyExp90Count > 0 -> {
                val netAll90 = (anyExp90Sum - totRef90).coerceAtLeast(0L)
                ((netAll90 * 65.0) / (100.0 * observedMonths90.toDouble())).roundToLong()
            }
            settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L ->
                (settings.monthlySpendCapMinor * 65L) / 100L
            else -> 0L
        }
        val emergencyTotal = activeFunds.filter { it.fundType == FundType.EMERGENCY }.sumOf { it.allocatedMinor }
        val runwayMonths = if (rollingMonthlyEssential > 0L && emergencyTotal > 0L) {
            emergencyTotal.toFloat() / rollingMonthlyEssential.toFloat()
        } else 0f
        val targetRunwayMonths = activeFunds.firstOrNull { it.fundType == FundType.EMERGENCY }?.targetRunwayMonths ?: 6f

        // Status banner for UI
        val statusBanner = when {
            !hasAnyData ->
                "No transactions logged yet. Log or import a few entries first so Tally can build personalized prompts from your real numbers."
            windowEntries.isEmpty() ->
                "No transactions in ${window.label} yet — try switching to Last 30 Days or Last 90 Days above."
            settings.hasSampleData ->
                "Sample Data is active — these prompts currently reflect demo numbers."
            else -> null
        }

        // Guardrails block injected into prompts when history is sparse or income is ₹0 in window
        val guardrails = buildList {
            if (windowEntries.size < 5 || observedDaysInWindow < 7) {
                add(
                    "- Sparse data: Only ${windowEntries.size} transaction(s) across $observedDaysInWindow active day(s) exist in ${window.label}. " +
                        "Do not extrapolate this short slice into a full-month forecast."
                )
            }
            if (curStats.earnedIncome == 0L) {
                val extraIncomeNote = when {
                    rolling30Income > 0L -> " (Note: rolling 30-day earned income is ${fmt(rolling30Income)}.)"
                    rolling90Income > 0L -> " (Note: rolling 90-day earned income is ${fmt(rolling90Income)}.)"
                    else -> ""
                }
                add(
                    "- Zero income in window: Earned income is ${fmt(0L)} inside ${window.label} (for example, salary may arrive at month-end). " +
                        "Do not assume I have no income.$extraIncomeNote"
                )
            }
            if (settings.hasSampleData) {
                add("- Note: These figures come from sample/demo data for exploration.")
            }
        }
        val guardrailSection = if (guardrails.isNotEmpty()) {
            "\n\n[CONTEXT NOTES FOR AI]\n" + guardrails.joinToString("\n")
        } else ""

        // Shared helpers for trends & breakdowns
        val savingsRateText = if (curStats.earnedIncome > 0L) {
            val kept = (curStats.earnedIncome - curStats.routineOutflow).coerceAtLeast(0L)
            val pct = ((kept.toFloat() / curStats.earnedIncome.toFloat()) * 100f).roundToInt()
            "$pct% (${fmt(kept)} kept)"
        } else "N/A (no earned income in window)"

        val prevDeltaLine = if (prevEntries.isNotEmpty()) {
            val spendDelta = formatPercentDelta(curStats.routineOutflow, prevStats.routineOutflow)
            val incDelta = formatPercentDelta(curStats.earnedIncome, prevStats.earnedIncome)
            "Vs Previous Period: Income $incDelta | Routine Spend & EMIs $spendDelta"
        } else {
            "Vs Previous Period: Not enough earlier history to compare yet"
        }

        val categoryNetLines = activeCategories.mapNotNull { c ->
            val net = curStats.categoryNet[c.id] ?: 0L
            val prevNet = prevStats.categoryNet[c.id] ?: 0L
            if (net == 0L && (c.monthlyBudgetMinor ?: 0L) <= 0L) return@mapNotNull null
            val kind = if (c.isEssential) "Essential" else "Lifestyle"
            val budgetPart = c.monthlyBudgetMinor?.takeIf { it > 0L }?.let { b ->
                val status = if (window == AiPromptWindow.LAST_90_DAYS) "" else if (net > b) " (OVER budget ${fmt(b)})" else " (budget ${fmt(b)})"
                status
            }.orEmpty()
            val trendPart = if (prevNet > 0L && net > 0L) " [${formatPercentDelta(net, prevNet)}]" else ""
            Triple(net, c.name, "- ${c.name} ($kind): ${fmt(net)}$budgetPart$trendPart")
        }.sortedByDescending { it.first }

        val checkupPrompt = buildString {
            appendLine("Act as a calm, practical personal finance advisor. Review my offline Tally summary (${window.label}, ${spec.code}) and give me:")
            appendLine("1. Three clear observations on my cashflow, Essentials vs Lifestyle split, and savings/investing habit.")
            appendLine("2. Whether my free unallocated cash and emergency cushion look healthy or tight.")
            appendLine("3. Two practical, easy-to-follow tweaks for next month.")
            appendLine()
            appendLine("--- CASHFLOW (${window.label}) ---")
            appendLine("Earned Income (excl. refunds): ${fmt(curStats.earnedIncome)}")
            appendLine("Routine Spending (net of refunds): ${fmt(curStats.routineSpend)}")
            if (curStats.loanEmi > 0L) appendLine("Loan EMIs Paid: ${fmt(curStats.loanEmi)}")
            if (curStats.goalFundedSpend > 0L) appendLine("Goal-Funded Spend (from saved funds): ${fmt(curStats.goalFundedSpend)}")
            appendLine("Net Invested (SIPs/buys minus withdrawals): ${fmt(curStats.netInvested)}")
            appendLine("Income Saved & Invested Rate: $savingsRateText")
            appendLine("Essential Spend: ${fmt(curStats.essentialSpend)} | Lifestyle Spend: ${fmt(curStats.lifestyleSpend)}")
            appendLine(prevDeltaLine)
            if (settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L) {
                val monthSpent = if (window == AiPromptWindow.THIS_MONTH) curStats.routineSpend else {
                    entries.filter { it.epochDay in YearMonth.from(todayDate).atDay(1).toEpochDay()..todayEpochDay }
                        .let { computeWindowStats(it, accountsById, activeCategories).routineSpend }
                }
                appendLine("Monthly Budget Target: ${fmt(settings.monthlySpendCapMinor)} (this month spent: ${fmt(monthSpent)})")
            }
            appendLine()
            appendLine("--- CURRENT LIQUIDITY & BALANCES ---")
            appendLine("Total Liquid Cash (banks/cash): ${fmt(liquidTotal)}")
            appendLine("Reserved in Purpose Funds: ${fmt(reservedFundsTotal)}")
            appendLine("Credit Card Balances Owed: ${fmt(totalCardDues)}" + if (totalCardSurplus > 0L) " (Credit surplus: +${fmt(totalCardSurplus)})" else "")
            appendLine("Free Unallocated Cash: ${fmt(freeUnallocatedCash)}")
            if (rollingMonthlyEssential > 0L) {
                appendLine(
                    "Emergency Runway: ${String.format(Locale.US, "%.1f", runwayMonths)} months " +
                        "(Emergency funds ${fmt(emergencyTotal)} ÷ ~${fmt(rollingMonthlyEssential)}/mo essential spend)"
                )
            }
            appendLine()
            appendLine("--- CATEGORIES ---")
            append(if (categoryNetLines.isNotEmpty()) categoryNetLines.joinToString("\n") { it.third } else "- None logged in this window")
            append(guardrailSection)
        }.trim()

        // Repeat spending patterns (masked by category when privacy toggle is ON)
        val repeatSpendSection = if (maskNames) {
            val groupedByCat = windowEntries
                .filter { it.type == EntryType.EXPENSE && it.personalExpenseMinor > 0L }
                .groupBy { e -> activeCategories.firstOrNull { it.id == e.categoryId }?.name ?: "Uncategorized" }
                .map { (catName, list) -> Triple(catName, list.size, list.sumOf { it.personalExpenseMinor }) }
                .sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second >= 2 }.thenByDescending { it.third })
                .take(8)
            if (groupedByCat.isEmpty()) "- None logged in this window"
            else groupedByCat.joinToString("\n") { (name, count, sum) -> "- $name: $count txns, total ${fmt(sum)}" }
        } else {
            val groupedByTitle = windowEntries
                .filter { it.type == EntryType.EXPENSE && it.personalExpenseMinor > 0L && it.title.isNotBlank() }
                .groupBy { it.title.trim().lowercase(Locale.ROOT) }
                .map { (_, list) ->
                    Triple(list.first().title.trim(), list.size, list.sumOf { it.personalExpenseMinor })
                }
                .sortedWith(compareByDescending<Triple<String, Int, Long>> { it.second >= 2 }.thenByDescending { it.third })
                .take(8)
            if (groupedByTitle.isEmpty()) "- None logged in this window"
            else groupedByTitle.joinToString("\n") { (title, count, sum) ->
                if (count > 1) "- $title ($count×): ${fmt(sum)}" else "- $title: ${fmt(sum)}"
            }
        }

        val worthItMinor = windowEntries.filter { it.type == EntryType.EXPENSE && it.worthItTag == WorthItTag.WORTH_IT }.sumOf { it.personalExpenseMinor }
        val impulseMinor = windowEntries.filter { it.type == EntryType.EXPENSE && it.worthItTag == WorthItTag.IMPULSE }.sumOf { it.personalExpenseMinor }

        val leaksPrompt = buildString {
            appendLine("Act as a sharp, supportive spending coach. Analyze my expenses below (${window.label}, ${spec.code}) and give me:")
            appendLine("1. The top 3 non-essential spending leaks or overspent areas.")
            appendLine("2. Which repeat purchases add up faster than they feel.")
            appendLine("3. Realistic monthly savings I can unlock without cutting true essentials.")
            appendLine()
            appendLine("--- SPENDING SUMMARY (${window.label}) ---")
            appendLine("Routine Spending (net of refunds): ${fmt(curStats.routineSpend)}")
            appendLine("Essential: ${fmt(curStats.essentialSpend)} | Lifestyle: ${fmt(curStats.lifestyleSpend)}")
            appendLine("Zero-Spend Days: $zeroSpendDays out of $elapsedForZeroDays day(s)")
            if (worthItMinor > 0L || impulseMinor > 0L) {
                appendLine("Mindful Tags: Worth-it ${fmt(worthItMinor)} | Impulse ${fmt(impulseMinor)}")
            }
            appendLine(prevDeltaLine)
            appendLine()
            appendLine("--- CATEGORIES VS BUDGET & PRIOR PERIOD ---")
            appendLine(if (categoryNetLines.isNotEmpty()) categoryNetLines.joinToString("\n") { it.third } else "- None logged in this window")
            appendLine()
            appendLine(if (maskNames) "--- TRANSACTION FREQUENCY BY CATEGORY (NAMES MASKED) ---" else "--- TOP REPEATED / HIGHEST EXPENSES ---")
            append(repeatSpendSection)
            append(guardrailSection)
        }.trim()

        // Credit Cards, EMIs & Emergency Safety Net
        val cardLines = if (cardSummaries.isEmpty()) {
            "- No credit cards configured"
        } else {
            cardSummaries.joinToString("\n") { cs ->
                val label = accountLabels[cs.account.id] ?: "Credit Card"
                val dueDate = cs.nextDueEpochDay?.let { Dates.formatFullDate(it) } ?: "N/A"
                val limitPart = if (cs.account.creditLimitMinor > 0L) {
                    "Limit ${fmt(cs.account.creditLimitMinor)}, Avl ${fmt(cs.availableLimitMinor)}, Util ${cs.utilizationPercent.roundToInt()}%"
                } else "No limit set"
                val surplusPart = if (cs.creditSurplusMinor > 0L) " | Credit surplus +${fmt(cs.creditSurplusMinor)}" else ""
                "- $label: Statement Due ${fmt(cs.statementDueMinor)} (Due $dueDate) | Unbilled ${fmt(cs.unbilledMinor)} | $limitPart$surplusPart"
            }
        }
        val emiLines = if (activeLoans.isEmpty()) {
            "- No active EMIs or loans"
        } else {
            activeLoans.joinToString("\n") { l ->
                val label = loanLabels[l.id] ?: "Loan"
                val kind = if (l.kind == "CARD_EMI") "Card EMI" else "Loan EMI"
                val left = (l.totalMonths - l.paidMonths).coerceAtLeast(0)
                "- $label ($kind): ${fmt(l.monthlyInstallmentMinor)}/mo | ${l.paidMonths}/${l.totalMonths} paid ($left left) | Remaining principal ${fmt(l.remainingPrincipalMinor)}"
            }
        }
        val receivables = activePeople.filter { it.netBalanceMinor > 0L }.sumOf { it.netBalanceMinor }
        val payables = activePeople.filter { it.netBalanceMinor < 0L }.sumOf { -it.netBalanceMinor }
        val targetEmergencyAmt = (rollingMonthlyEssential.toDouble() * targetRunwayMonths.toDouble()).roundToLong()
        val emergencyGap = (targetEmergencyAmt - emergencyTotal).coerceAtLeast(0L)

        val safetyPrompt = buildString {
            appendLine("Act as a risk-focused personal finance advisor. Review my credit cards, EMIs, IOUs, and emergency fund below (${spec.code}) and give me:")
            appendLine("1. A clear priority order for upcoming card bills, EMIs, and payables.")
            appendLine("2. Credit utilization feedback (aiming under 30%) and any card/debt stress signals.")
            appendLine("3. A realistic step-by-step monthly plan to reach my ${String.format(Locale.US, "%.0f", targetRunwayMonths)}-month emergency fund.")
            appendLine()
            appendLine("--- CREDIT CARDS ---")
            appendLine(cardLines)
            appendLine()
            appendLine("--- ACTIVE EMIs & LOANS ---")
            appendLine(emiLines)
            appendLine()
            appendLine("--- IOUs (PEOPLE) ---")
            if (receivables == 0L && payables == 0L) {
                appendLine("- All settled / none pending")
            } else {
                appendLine("Money others owe me: ${fmt(receivables)} | Money I owe others: ${fmt(payables)}")
                if (!maskNames) {
                    activePeople.filter { it.netBalanceMinor != 0L }.take(6).forEach { p ->
                        val lbl = personLabels[p.id] ?: "Person"
                        val dir = if (p.netBalanceMinor > 0L) "owes me" else "I owe"
                        appendLine("- $lbl ($dir): ${fmt(kotlin.math.abs(p.netBalanceMinor))}")
                    }
                }
            }
            appendLine()
            appendLine("--- EMERGENCY SAFETY NET ---")
            appendLine("Emergency Funds Saved: ${fmt(emergencyTotal)}")
            appendLine("Estimated Monthly Essential Spend (90d avg): ${if (rollingMonthlyEssential > 0L) fmt(rollingMonthlyEssential) else "Not enough data yet"}")
            if (rollingMonthlyEssential > 0L) {
                appendLine("Current Runway: ${String.format(Locale.US, "%.1f", runwayMonths)} months / Target ${String.format(Locale.US, "%.0f", targetRunwayMonths)} months")
                appendLine("Gap to Target: ${if (emergencyGap > 0L) fmt(emergencyGap) else "Fully funded"}")
            }
            appendLine("Free Unallocated Cash Available Now: ${fmt(freeUnallocatedCash)}")
            append(guardrailSection)
        }.trim()

        // Next Salary Split Planner
        val avgMonthlyFactor = when (window) {
            AiPromptWindow.LAST_90_DAYS -> 3.0
            else -> 1.0
        }
        val estMonthlyIncome = ((if (curStats.earnedIncome > 0L) curStats.earnedIncome else rolling30Income).toDouble() / (if (curStats.earnedIncome > 0L) avgMonthlyFactor else 1.0)).roundToLong()
        val estMonthlyEssential = (curStats.essentialSpend.toDouble() / avgMonthlyFactor).roundToLong()
        val estMonthlyLifestyle = (curStats.lifestyleSpend.toDouble() / avgMonthlyFactor).roundToLong()
        val estMonthlyEmi = (curStats.loanEmi.toDouble() / avgMonthlyFactor).roundToLong()
        val estMonthlyInvest = (curStats.netInvested.toDouble() / avgMonthlyFactor).roundToLong()

        val streamLines = if (activeStreams.isEmpty()) {
            "- None configured"
        } else {
            activeStreams.joinToString("\n") { st ->
                val lbl = streamLabels[st.id] ?: "Stream"
                val bp = TallyRepository.parseSplitBlueprint(st.splitBlueprintJson)
                val bpText = if (bp.isEmpty()) "No auto-split set" else {
                    bp.joinToString(", ") { step -> "${fundLabels[step.fundId] ?: "Fund"} ${step.percent}%" }
                }
                "- $lbl ($bpText)"
            }
        }
        val fundLines = if (activeFunds.isEmpty()) {
            "- None configured yet"
        } else {
            activeFunds.joinToString("\n") { f ->
                val lbl = fundLabels[f.id] ?: "Fund"
                val tgt = f.targetMinor?.takeIf { it > 0L }?.let { " / target ${fmt(it)}" }.orEmpty()
                "- $lbl (${f.fundType}): ${fmt(f.allocatedMinor)}$tgt"
            }
        }
        val invLines = if (activeInvestments.isEmpty()) {
            "- None configured yet"
        } else {
            activeInvestments.joinToString("\n") { inv ->
                val lbl = invLabels[inv.id] ?: "Investment"
                "- $lbl: Principal invested ${fmt(inv.investedPrincipalMinor)}"
            }
        }

        val splitPrompt = buildString {
            appendLine("Act as a practical budgeting planner. Design a simple payday split plan based on my Tally setup (${window.label}, ${spec.code}).")
            appendLine("Give me:")
            appendLine("1. A realistic monthly allocation in both ${spec.code} amounts and % (essentials/EMIs, lifestyle, investing, and purpose funds).")
            appendLine("2. Exact % values I can enter directly into Tally's Income Stream Auto-Split Blueprint for my Purpose Funds (total must be <= 100%, with the remainder left as Unallocated spending cash).")
            appendLine()
            appendLine("--- INCOME BASELINE ---")
            appendLine("Reference Monthly Earned Income: ${if (estMonthlyIncome > 0L) fmt(estMonthlyIncome) else "Not logged yet (ask me my monthly take-home pay first)"}")
            appendLine("Income Streams:")
            appendLine(streamLines)
            appendLine()
            appendLine("--- AVERAGE MONTHLY OUTFLOWS (${window.label}) ---")
            appendLine("Essential Spend: ${fmt(estMonthlyEssential)}")
            appendLine("Lifestyle Spend: ${fmt(estMonthlyLifestyle)}")
            appendLine("Loan EMIs: ${fmt(estMonthlyEmi)}")
            appendLine("Net Invested / SIPs: ${fmt(estMonthlyInvest)}")
            appendLine()
            appendLine("--- PURPOSE FUNDS (FOR AUTO-SPLIT) ---")
            appendLine(fundLines)
            appendLine()
            appendLine("--- INVESTMENTS (PRINCIPAL ONLY) ---")
            append(invLines)
            append(guardrailSection)
        }.trim()

        val cards = listOf(
            AiPromptCardModel(
                id = "checkup",
                emoji = "🩺",
                title = "Monthly Money Checkup",
                description = "See how healthy your money looks — reviews income, spending, free cash left, and whether you are staying on budget.",
                prompt = checkupPrompt,
            ),
            AiPromptCardModel(
                id = "leaks",
                emoji = "✂️",
                title = "Where Can I Cut Spending?",
                description = "Spot hidden money leaks — checks overspent categories, frequent repeat purchases, zero-spend days, and impulse buys.",
                prompt = leaksPrompt,
            ),
            AiPromptCardModel(
                id = "safety",
                emoji = "🛡️",
                title = "Credit Cards, EMIs & Safety Net",
                description = "Stay safe from debt — reviews credit card bills, active loan EMIs, and how many months your emergency savings can cover.",
                prompt = safetyPrompt,
            ),
            AiPromptCardModel(
                id = "split",
                emoji = "🎯",
                title = "Next Salary Split Planner",
                description = "Plan your next paycheck — gives exact % splits across daily expenses, SIP investments, and savings goals for Tally Auto-Split.",
                prompt = splitPrompt,
            ),
        )

        return AiPromptSuite(
            hasAnyLedgerData = hasAnyData,
            windowEntryCount = windowEntries.size,
            hasSampleData = settings.hasSampleData,
            statusBanner = statusBanner,
            cards = cards,
        )
    }

    private data class WindowRange(
        val curStart: Long,
        val curEnd: Long,
        val prevStart: Long,
        val prevEnd: Long,
        val windowDays: Long,
    )

    private data class WindowStats(
        val earnedIncome: Long,
        val routineSpend: Long,
        val goalFundedSpend: Long,
        val loanEmi: Long,
        val netInvested: Long,
        val essentialSpend: Long,
        val lifestyleSpend: Long,
        val categoryNet: Map<Long, Long>,
    ) {
        val routineOutflow: Long get() = routineSpend + loanEmi
    }

    private fun computeWindowStats(
        entries: List<LedgerEntry>,
        accountsById: Map<Long, Account>,
        categories: List<Category>,
    ): WindowStats {
        val essentialIds = categories.filter { it.isEssential }.map { it.id }.toSet()
        var earnedIncome = 0L
        var grossRoutine = 0L
        var refundRoutine = 0L
        var grossGoal = 0L
        var refundGoal = 0L
        var loanEmi = 0L
        var invBuy = 0L
        var invSell = 0L
        val catNet = HashMap<Long, Long>()

        for (e in entries) {
            when (e.type) {
                EntryType.INCOME -> {
                    if (!IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)) {
                        earnedIncome += e.baseAmountMinor
                    } else {
                        if (e.virtualFundId == null) refundRoutine += e.baseAmountMinor else refundGoal += e.baseAmountMinor
                        e.categoryId?.let { cid -> catNet[cid] = (catNet[cid] ?: 0L) - e.baseAmountMinor }
                    }
                }
                EntryType.EXPENSE -> {
                    if (e.virtualFundId == null) grossRoutine += e.personalExpenseMinor else grossGoal += e.personalExpenseMinor
                    e.categoryId?.let { cid -> catNet[cid] = (catNet[cid] ?: 0L) + e.personalExpenseMinor }
                }
                EntryType.LOAN_EMI_PAYMENT -> loanEmi += e.baseAmountMinor
                EntryType.INVEST_BUY -> invBuy += e.baseAmountMinor
                EntryType.INVEST_SELL -> invSell += e.baseAmountMinor
            }
        }

        val clampedCatNet = catNet.mapValues { (_, v) -> v.coerceAtLeast(0L) }
        val essentialSpend = clampedCatNet.entries.filter { it.key in essentialIds }.sumOf { it.value } + loanEmi
        val lifestyleSpend = clampedCatNet.entries.filter { it.key !in essentialIds }.sumOf { it.value }

        return WindowStats(
            earnedIncome = earnedIncome,
            routineSpend = (grossRoutine - refundRoutine).coerceAtLeast(0L),
            goalFundedSpend = (grossGoal - refundGoal).coerceAtLeast(0L),
            loanEmi = loanEmi,
            netInvested = (invBuy - invSell).coerceAtLeast(0L),
            essentialSpend = essentialSpend,
            lifestyleSpend = lifestyleSpend,
            categoryNet = clampedCatNet,
        )
    }

    private fun formatPercentDelta(current: Long, previous: Long): String {
        if (previous <= 0L) {
            return if (current > 0L) "new" else "0%"
        }
        val pct = (((current - previous).toDouble() / previous.toDouble()) * 100.0).roundToInt()
        return if (pct > 0) "+$pct%" else "$pct%"
    }
}
