package com.lokesh.tally.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lokesh.tally.TallyApplication
import com.lokesh.tally.data.*
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.HourlyWorth
import com.lokesh.tally.util.ParsedPdfStatement
import com.lokesh.tally.util.PdfStatementParseOutcome
import com.lokesh.tally.util.PdfStatementParser
import com.lokesh.tally.util.PreparedStatementImport
import com.lokesh.tally.util.PreparedStatementRow
import com.lokesh.tally.util.TimelineCalculator
import com.lokesh.tally.util.TimelineSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class UpcomingDueItem(
    val key: String,
    val title: String,
    val subtitle: String,
    val amountMinor: Long,
    val dueEpochDay: Long,
    val isCreditCardBill: Boolean = false,
    val cardId: Long? = null,
    val ruleId: Long? = null,
    val emiLoanId: Long? = null,
)

data class DashboardMetrics(
    val totalLiquidMinor: Long = 0L,
    val totalReservedFundsMinor: Long = 0L,
    val totalCardDuesMinor: Long = 0L,
    val totalCardCreditSurplusMinor: Long = 0L,
    val freeUnallocatedCashMinor: Long = 0L,
    val useMonthlyBudget: Boolean = false,
    val monthlyBudgetMinor: Long = 0L,
    val safeToSpendRemainingMinor: Long = 0L,
    val safeToSpendTargetMinor: Long = 0L,
    val safeToSpendRemainingRatio: Float = 1f,
    val dailyPaceMinor: Long = 0L,
    val spentTodayMinor: Long = 0L,
    val routineSpentThisMonthMinor: Long = 0L,
    val totalSpentThisMonthMinor: Long = 0L,
    val incomeThisMonthMinor: Long = 0L,
    val investedThisMonthMinor: Long = 0L,
    val totalInvestmentsValueMinor: Long = 0L,
    val totalInvestmentsPrincipalMinor: Long = 0L,
    val totalReceivablesMinor: Long = 0L,
    val totalPayablesMinor: Long = 0L,
    val totalStandaloneLoanRemainingMinor: Long = 0L,
    val trueNetWorthMinor: Long = 0L,
    val emergencyFundMinor: Long = 0L,
    val emergencyTargetMonths: Float = 6f,
    val rollingMonthlyEssentialMinor: Long = 0L,
    val emergencyRunwayMonths: Float = 0f,
    val hourlyWorthMinor: Long = 0L,
    val savingsRatePercent: Int? = null,
    val zeroSpendDaysThisMonth: Int = 0,
    val creditCards: List<CreditCardCycleSummary> = emptyList(),
    val upcomingItems: List<UpcomingDueItem> = emptyList(),
)

data class PendingIncomeSplitPrompt(
    val incomeTitle: String,
    val incomeAmountMinor: Long,
    val stream: IncomeStream,
    val steps: List<SplitAllocationStep>,
    val epochDay: Long,
)

data class StatementImportUiState(
    val isLoading: Boolean = false,
    val fileName: String = "",
    val pendingPdfBytes: ByteArray? = null,
    val showPasswordDialog: Boolean = false,
    val passwordError: String? = null,
    val prepared: PreparedStatementImport? = null,
)

/**
 * In-memory session-only UI filter & scroll state across the 4 bottom tabs.
 * Survives switching tabs while Tally is open, and resets to defaults when closed & reopened.
 */
class SessionTabState {
    // Pulse (Tab 0)
    var pulseFilterIndex by mutableIntStateOf(0)
    var pulseShowAllUpcoming by mutableStateOf(false)
    var pulseScrollTopTrigger by mutableIntStateOf(0)

    // Ledger (Tab 1)
    var ledgerQuery by mutableStateOf("")
    var ledgerMonthExpanded by mutableStateOf(false)
    var ledgerSelectedEpochDay by mutableLongStateOf(Dates.todayEpochDay())
    var ledgerViewingMonth by mutableStateOf(YearMonth.now())
    var ledgerFilterDateMode by mutableIntStateOf(0) // 0=All Time, 1=Viewing Month, 2=Selected Day
    var ledgerOnlyStarred by mutableStateOf(false)
    var ledgerOnlyReceipts by mutableStateOf(false)
    var ledgerAccountFilter by mutableStateOf<Long?>(null)
    var ledgerPlaceFilter by mutableStateOf<String?>(null)
    var ledgerPersonFilter by mutableStateOf<String?>(null)
    var ledgerTimelineFilter by mutableStateOf<Long?>(null)
    var ledgerTypeFilterOrdinal by mutableIntStateOf(0)
    var ledgerScrollTopTrigger by mutableIntStateOf(0)

    // Vaults (Tab 2)
    var vaultsFilterTab by mutableIntStateOf(0)
    var vaultsShowOverviewDetails by mutableStateOf(false)
    var vaultsScrollTopTrigger by mutableIntStateOf(0)

    // Insights (Tab 3)
    var insightsSelectedMonth by mutableStateOf(YearMonth.now())
    var insightsScrollTopTrigger by mutableIntStateOf(0)

    fun jumpLedgerToToday() {
        val today = LocalDate.now()
        ledgerSelectedEpochDay = today.toEpochDay()
        ledgerViewingMonth = YearMonth.from(today)
        ledgerScrollTopTrigger++
    }

    fun resetAll() {
        pulseFilterIndex = 0
        pulseShowAllUpcoming = false
        ledgerQuery = ""
        ledgerMonthExpanded = false
        ledgerSelectedEpochDay = Dates.todayEpochDay()
        ledgerViewingMonth = YearMonth.now()
        ledgerFilterDateMode = 0
        ledgerOnlyStarred = false
        ledgerOnlyReceipts = false
        ledgerAccountFilter = null
        ledgerPlaceFilter = null
        ledgerPersonFilter = null
        ledgerTimelineFilter = null
        ledgerTypeFilterOrdinal = 0
        vaultsFilterTab = 0
        vaultsShowOverviewDetails = false
        insightsSelectedMonth = YearMonth.now()
    }
}

class TallyViewModel(app: Application) : AndroidViewModel(app) {
    val repo: TallyRepository = (app as TallyApplication).repository
    val sessionUi = SessionTabState()

    val settings: StateFlow<AppSettings?> = repo.settings.flow
        .map<AppSettings, AppSettings?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val accounts = repo.accounts.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val virtualFunds = repo.virtualFunds.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val investments = repo.investments.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val incomeStreams = repo.incomeStreams.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val categories = repo.categories.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val people = repo.people.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val emiLoans = repo.emiLoans.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val entriesWithItems = repo.entriesWithItems.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val recurringRules = repo.recurringRules.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val pendingSmsItems = repo.pendingSmsItems.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val timelines = repo.timelines.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val timelineSummaries: StateFlow<List<TimelineSummary>> = combine(
        timelines,
        entriesWithItems,
        categories,
        accounts,
    ) { trips, entries, cats, accs ->
        val catsMap = cats.associateBy { it.id }
        val accsMap = accs.associateBy { it.id }
        val today = Dates.todayEpochDay()
        trips.map { t ->
            TimelineCalculator.computeSummary(
                timeline = t,
                allEntries = entries,
                categoriesById = catsMap,
                accountsById = accsMap,
                todayEpochDay = today,
            )
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeTimelineSummary: StateFlow<TimelineSummary?> = timelineSummaries
        .map { list -> list.firstOrNull { it.isEffectivelyActive } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val pendingSplitPrompt = MutableStateFlow<PendingIncomeSplitPrompt?>(null)
    val statementImportState = MutableStateFlow(StatementImportUiState())

    val metrics: StateFlow<DashboardMetrics> = combine(
        listOf(
            settings,
            accounts,
            virtualFunds,
            investments,
            categories,
            people,
            emiLoans,
            entriesWithItems,
            recurringRules,
        )
    ) { arr ->
        @Suppress("UNCHECKED_CAST")
        computeDashboardMetrics(
            settings = arr[0] as? AppSettings ?: AppSettings(),
            accounts = arr[1] as List<Account>,
            funds = arr[2] as List<VirtualFund>,
            investments = arr[3] as List<Investment>,
            categories = arr[4] as List<Category>,
            people = arr[5] as List<Person>,
            emiLoans = arr[6] as List<EmiLoan>,
            entries = arr[7] as List<EntryWithItems>,
            rules = arr[8] as List<RecurringRule>,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, DashboardMetrics())

    private fun computeDashboardMetrics(
        settings: AppSettings,
        accounts: List<Account>,
        funds: List<VirtualFund>,
        investments: List<Investment>,
        categories: List<Category>,
        people: List<Person>,
        emiLoans: List<EmiLoan>,
        entries: List<EntryWithItems>,
        rules: List<RecurringRule>,
    ): DashboardMetrics {
        val today = Dates.todayEpochDay()
        val nowYm = YearMonth.now()
        val monthStart = nowYm.atDay(1).toEpochDay()
        val monthEnd = nowYm.atEndOfMonth().toEpochDay()

        val rawEntries = entries.map { it.entry }
        val accountsById = accounts.associateBy { it.id }

        val liquidTotal = accounts
            .filter { AccountKind.isLiquid(it.kind) && it.includeInLiquid }
            .sumOf { it.cachedBalanceMinor }

        val reservedFundsTotal = funds.sumOf { it.allocatedMinor.coerceAtLeast(0L) }

        val cardAccounts = accounts.filter { it.kind == AccountKind.CREDIT_CARD }
        val cardSummaries = cardAccounts.map { card ->
            TallyRepository.computeCreditCardSummary(card, rawEntries, emiLoans, today)
        }
        val totalCardDues = cardAccounts.sumOf { it.cachedBalanceMinor.coerceAtLeast(0L) }
        val totalCardSurplus = cardAccounts.sumOf { (-it.cachedBalanceMinor).coerceAtLeast(0L) }

        // Smart Credit Mode: unpaid card dues are deducted from free unallocated cash.
        // Card credit surplus is intentionally NOT added to bank Unallocated cash and never masks another card's due.
        val freeCash = liquidTotal - reservedFundsTotal - totalCardDues

        var rawSpentToday = 0L
        var rawRoutineSpentMonth = 0L
        var rawTotalSpentMonth = 0L
        var routineRefundsMonth = 0L
        var totalRefundsMonth = 0L
        var incomeMonth = 0L
        var incomeRolling30d = 0L
        var loanEmiMonth = 0L
        var investBuyMonth = 0L
        var investSellMonth = 0L
        val netSpendByDayThisMonth = HashMap<Long, Long>()

        for (e in rawEntries) {
            val isNonIncomeRefund = com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)
            if (e.epochDay == today) {
                when {
                    e.type == EntryType.EXPENSE -> rawSpentToday += e.personalExpenseMinor
                    isNonIncomeRefund -> rawSpentToday -= e.baseAmountMinor
                }
            }
            if (e.type == EntryType.INCOME && !isNonIncomeRefund && e.epochDay in (today - 29L)..today) {
                incomeRolling30d += e.baseAmountMinor
            }
            if (e.epochDay in monthStart..monthEnd) {
                when (e.type) {
                    EntryType.EXPENSE -> {
                        rawTotalSpentMonth += e.personalExpenseMinor
                        if (e.personalExpenseMinor > 0L && e.epochDay <= today) {
                            netSpendByDayThisMonth[e.epochDay] = (netSpendByDayThisMonth[e.epochDay] ?: 0L) + e.personalExpenseMinor
                        }
                        // Goal-funded expenses do not consume routine monthly spend cap!
                        if (e.virtualFundId == null) {
                            rawRoutineSpentMonth += e.personalExpenseMinor
                        }
                    }
                    EntryType.INCOME -> if (!isNonIncomeRefund) {
                        incomeMonth += e.baseAmountMinor
                    } else {
                        totalRefundsMonth += e.baseAmountMinor
                        if (e.virtualFundId == null) {
                            routineRefundsMonth += e.baseAmountMinor
                        }
                        if (e.baseAmountMinor > 0L && e.epochDay <= today) {
                            netSpendByDayThisMonth[e.epochDay] = (netSpendByDayThisMonth[e.epochDay] ?: 0L) - e.baseAmountMinor
                        }
                    }
                    EntryType.LOAN_EMI_PAYMENT -> loanEmiMonth += e.baseAmountMinor
                    EntryType.INVEST_BUY -> investBuyMonth += e.baseAmountMinor
                    EntryType.INVEST_SELL -> investSellMonth += e.baseAmountMinor
                }
            }
        }
        val spentToday = rawSpentToday.coerceAtLeast(0L)
        val routineSpentMonth = (rawRoutineSpentMonth - routineRefundsMonth).coerceAtLeast(0L)
        val totalSpentMonth = (rawTotalSpentMonth - totalRefundsMonth).coerceAtLeast(0L)
        val investedMonth = (investBuyMonth - investSellMonth).coerceAtLeast(0L)

        val daysLeft = Dates.daysRemainingInMonth()
        val (safeLeft, safeTarget, ratio) = if (settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L) {
            val tgt = settings.monthlySpendCapMinor
            val left = tgt - routineSpentMonth
            val r = (left.toFloat() / tgt.toFloat()).coerceIn(0f, 1f)
            Triple(left, tgt, r)
        } else {
            val basePool = (freeCash + routineSpentMonth).coerceAtLeast(1L)
            val r = (freeCash.toFloat() / basePool.toFloat()).coerceIn(0f, 1f)
            Triple(freeCash, basePool, r)
        }
        val dailyPace = (safeLeft.coerceAtLeast(0L) / daysLeft.toLong())

        // Emergency Fund Runway from rolling 90-day Essential spend (net of refunds; with safe fallbacks)
        val essentialCatIds = categories.filter { it.isEssential }.map { it.id }.toSet()
        val anyExpenseEntries90 = rawEntries.filter {
            it.type == EntryType.EXPENSE && it.epochDay >= (today - 89L)
        }
        val refundEntries90 = rawEntries.filter {
            com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(it, accountsById) &&
                it.epochDay >= (today - 89L)
        }
        val essentialEntries90 = anyExpenseEntries90.filter { it.categoryId in essentialCatIds }
        val essentialRefund90Minor = refundEntries90
            .filter { it.categoryId in essentialCatIds }
            .sumOf { it.baseAmountMinor }
        val totalRefund90Minor = refundEntries90.sumOf { it.baseAmountMinor }
        val earliestEntryDay = rawEntries.minOfOrNull { it.epochDay } ?: today
        val observedMonths = Dates.monthsBetweenInclusive(maxOf(earliestEntryDay, today - 89L), today)
        val rollingMonthlyEssential = when {
            essentialEntries90.isNotEmpty() -> {
                val netEss90 = (essentialEntries90.sumOf { it.personalExpenseMinor } - essentialRefund90Minor).coerceAtLeast(0L)
                (netEss90.toDouble() / observedMonths.toDouble()).roundToLong()
            }
            anyExpenseEntries90.isNotEmpty() -> {
                val netAll90 = (anyExpenseEntries90.sumOf { it.personalExpenseMinor } - totalRefund90Minor).coerceAtLeast(0L)
                ((netAll90 * 65.0) / (100.0 * observedMonths.toDouble())).roundToLong()
            }
            settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L ->
                (settings.monthlySpendCapMinor * 65L) / 100L
            else -> 0L
        }

        val emergencyFunds = funds.filter { it.fundType == FundType.EMERGENCY }
        val emergencyTotal = emergencyFunds.sumOf { it.allocatedMinor }
        val emergencyTargetMonths = emergencyFunds.firstOrNull()?.targetRunwayMonths ?: 6f
        val runwayMonths = if (rollingMonthlyEssential > 0L && emergencyTotal > 0L) {
            emergencyTotal.toFloat() / rollingMonthlyEssential.toFloat()
        } else 0f

        val recurringMonthlyIncome = rules
            .filter { it.active && it.entryType == EntryType.INCOME }
            .sumOf { HourlyWorth.normalizeRecurringIncomeToMonthly(it.amountMinor, it.frequency) }

        val hourlyWorthMinor = HourlyWorth.computeHourlyWorthMinor(
            autoFromIncome = settings.hourlyWorthAuto,
            workHoursPerMonth = settings.hourlyWorthWorkHoursPerMonth,
            customHourlyMinor = settings.hourlyWorthCustomMinor,
            incomeThisMonthMinor = incomeMonth,
            incomeRolling30dMinor = incomeRolling30d,
            recurringMonthlyIncomeMinor = recurringMonthlyIncome,
            scaleFactor = settings.currencySpec.scaleFactor,
        )

        val routineOutflowMonth = routineSpentMonth + loanEmiMonth
        val savingsRatePct: Int? = if (incomeMonth > 0L) {
            (((incomeMonth - routineOutflowMonth).coerceAtLeast(0L).toFloat() / incomeMonth.toFloat()) * 100f).roundToInt()
        } else null

        val activeMonthStart = if (rawEntries.isEmpty()) today + 1L else maxOf(monthStart, earliestEntryDay)
        val positiveSpendDaysCount = netSpendByDayThisMonth.count { (day, netAmt) -> day >= activeMonthStart && netAmt > 0L }
        val zeroSpendDays = if (activeMonthStart <= today) {
            ((today - activeMonthStart + 1L).toInt() - positiveSpendDaysCount).coerceAtLeast(0)
        } else 0

        val invPrinTotal = investments.sumOf { it.investedPrincipalMinor }
        val invValTotal = invPrinTotal

        val receivables = people.filter { it.netBalanceMinor > 0L }.sumOf { it.netBalanceMinor }
        val payables = people.filter { it.netBalanceMinor < 0L }.sumOf { -it.netBalanceMinor }
        val standaloneLoansRem = emiLoans
            .filter { it.active && it.kind == "STANDALONE_LOAN" }
            .sumOf { it.remainingPrincipalMinor }
        val cardEmiRem = emiLoans
            .filter { it.active && it.kind == "CARD_EMI" }
            .sumOf { it.remainingPrincipalMinor }

        val trueNetWorth = (liquidTotal + invPrinTotal + receivables + totalCardSurplus) -
            (totalCardDues + cardEmiRem + standaloneLoansRem + payables)

        // Build Upcoming items (Card bills with unpaid statement due, Recurring rules within 16 days, Standalone/Card EMIs within 16 days)
        val upcoming = buildList {
            for (cs in cardSummaries) {
                val due = cs.nextDueEpochDay ?: continue
                // When a card has a billing cycle, only unpaid statement balance is due (new unbilled swipes wait for next statement)
                val dueAmt = if (cs.account.billingDayOfMonth != null) cs.statementDueMinor else cs.account.cachedBalanceMinor
                if (dueAmt > 0L && (due - today) in -31L..20L) {
                    val last4 = cs.account.last4Digits.takeIf { it.isNotBlank() }?.let { " •• $it" }.orEmpty()
                    add(
                        UpcomingDueItem(
                            key = "card_${cs.account.id}",
                            title = "${cs.account.name} Bill",
                            subtitle = "💳$last4",
                            amountMinor = dueAmt,
                            dueEpochDay = due,
                            isCreditCardBill = true,
                            cardId = cs.account.id,
                        )
                    )
                }
            }
            for (r in rules) {
                if (r.active && (r.nextEpochDay - today) in -10L..16L) {
                    val ruleTag = when (r.entryType) {
                        EntryType.INVEST_BUY -> "📈 SIP"
                        EntryType.INCOME -> "💰 Income"
                        else -> "↻ Bill"
                    }
                    add(
                        UpcomingDueItem(
                            key = "rule_${r.id}",
                            title = r.title,
                            subtitle = "$ruleTag · ${r.frequency.lowercase().replaceFirstChar { it.uppercase() }}",
                            amountMinor = r.amountMinor,
                            dueEpochDay = r.nextEpochDay,
                            ruleId = r.id,
                        )
                    )
                }
            }
            for (loan in emiLoans) {
                if (loan.active && (loan.nextDueEpochDay - today) in -10L..16L) {
                    add(
                        UpcomingDueItem(
                            key = "emi_${loan.id}",
                            title = "${loan.title} (${loan.paidMonths + 1}/${loan.totalMonths})",
                            subtitle = if (loan.kind == "CARD_EMI") "💳 Card EMI" else "🏦 Loan EMI",
                            amountMinor = loan.monthlyInstallmentMinor,
                            dueEpochDay = loan.nextDueEpochDay,
                            emiLoanId = loan.id,
                        )
                    )
                }
            }
        }.sortedBy { it.dueEpochDay }

        return DashboardMetrics(
            totalLiquidMinor = liquidTotal,
            totalReservedFundsMinor = reservedFundsTotal,
            totalCardDuesMinor = totalCardDues,
            totalCardCreditSurplusMinor = totalCardSurplus,
            freeUnallocatedCashMinor = freeCash,
            useMonthlyBudget = settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L,
            monthlyBudgetMinor = settings.monthlySpendCapMinor,
            safeToSpendRemainingMinor = safeLeft,
            safeToSpendTargetMinor = safeTarget,
            safeToSpendRemainingRatio = ratio,
            dailyPaceMinor = dailyPace,
            spentTodayMinor = spentToday,
            routineSpentThisMonthMinor = routineSpentMonth,
            totalSpentThisMonthMinor = totalSpentMonth,
            incomeThisMonthMinor = incomeMonth,
            investedThisMonthMinor = investedMonth,
            totalInvestmentsValueMinor = invValTotal,
            totalInvestmentsPrincipalMinor = invPrinTotal,
            totalReceivablesMinor = receivables,
            totalPayablesMinor = payables,
            totalStandaloneLoanRemainingMinor = standaloneLoansRem,
            trueNetWorthMinor = trueNetWorth,
            emergencyFundMinor = emergencyTotal,
            emergencyTargetMonths = emergencyTargetMonths,
            rollingMonthlyEssentialMinor = rollingMonthlyEssential,
            emergencyRunwayMonths = runwayMonths,
            hourlyWorthMinor = hourlyWorthMinor,
            savingsRatePercent = savingsRatePct,
            zeroSpendDaysThisMonth = zeroSpendDays,
            creditCards = cardSummaries,
            upcomingItems = upcoming,
        )
    }

    // ---------- UI Intents ----------

    fun togglePrivacyBlur() = viewModelScope.launch {
        val cur = settings.value?.privacyBlur ?: false
        repo.settings.setPrivacyBlur(!cur)
    }

    fun saveEntryWithOptionalSplitPrompt(
        entry: LedgerEntry,
        items: List<EntryLineItem>,
        newSplitPersonName: String? = null,
        splitDrafts: List<SplitDraftInput> = emptyList(),
        onSavedWithId: ((Long) -> Unit)? = null,
    ) = viewModelScope.launch {
        val resolvedSplits = if (entry.type == EntryType.EXPENSE && splitDrafts.isNotEmpty()) {
            splitDrafts.mapNotNull { sd ->
                if (sd.amountMinor <= 0L) return@mapNotNull null
                val pid = sd.personId ?: sd.newPersonName.takeIf { it.isNotBlank() }?.let { repo.findOrCreatePersonByName(it) }
                if (pid != null) EntrySplit(personId = pid, amountMinor = sd.amountMinor) else null
            }
        } else emptyList()

        val resolvedEntry = if (!newSplitPersonName.isNullOrBlank() && entry.personId == null && resolvedSplits.isEmpty()) {
            val pid = repo.findOrCreatePersonByName(newSplitPersonName)
            entry.copy(personId = pid)
        } else entry

        val isNewEntry = resolvedEntry.id == 0L
        val savedId = repo.saveEntry(resolvedEntry, items, resolvedSplits)
        repo.settings.setLastAccountForFlow(resolvedEntry.type, resolvedEntry.accountId)
        onSavedWithId?.invoke(savedId)

        // If logging brand-new Earned INCOME on a stream that has a saved Split Blueprint, offer 1-tap split!
        // Never trigger Salary Split Blueprint prompts for Credit Card refunds/waivers or merchant refunds!
        val entryAcc = resolvedEntry.accountId?.let { id -> accounts.value.firstOrNull { it.id == id } }
        if (
            isNewEntry &&
            resolvedEntry.type == EntryType.INCOME &&
            resolvedEntry.incomeStreamId != null &&
            entryAcc?.kind != AccountKind.CREDIT_CARD &&
            !com.lokesh.tally.util.IndianSmsEngine.isRefundLikeTitle(resolvedEntry.title)
        ) {
            val stream = incomeStreams.value.firstOrNull { it.id == resolvedEntry.incomeStreamId }
            val steps = stream?.let { TallyRepository.parseSplitBlueprint(it.splitBlueprintJson) }.orEmpty()
            if (stream != null && steps.isNotEmpty()) {
                pendingSplitPrompt.value = PendingIncomeSplitPrompt(
                    incomeTitle = resolvedEntry.title,
                    incomeAmountMinor = resolvedEntry.baseAmountMinor,
                    stream = stream,
                    steps = steps,
                    epochDay = resolvedEntry.epochDay,
                )
            }
        }
    }

    fun confirmPendingIncomeSplit(onAppliedWithUndo: (Long) -> Unit) = viewModelScope.launch {
        val prompt = pendingSplitPrompt.value ?: return@launch
        pendingSplitPrompt.value = null
        val fundsMap = virtualFunds.value.associateBy { it.id }
        val batchId = repo.applyIncomeSplitBlueprint(
            incomeTitle = prompt.incomeTitle,
            incomeAmountMinor = prompt.incomeAmountMinor,
            steps = prompt.steps,
            fundsById = fundsMap,
            epochDay = prompt.epochDay,
        )
        if (batchId != null) onAppliedWithUndo(batchId)
    }

    fun dismissPendingIncomeSplit() {
        pendingSplitPrompt.value = null
    }

    fun deleteEntry(entry: LedgerEntry) = viewModelScope.launch {
        repo.deleteEntry(entry, deleteReceiptFile = false)
    }

    fun restoreEntry(item: EntryWithItems) = viewModelScope.launch {
        repo.restoreEntry(item)
    }

    fun saveAccount(account: Account) = viewModelScope.launch { repo.saveAccount(account) }
    fun archiveAccount(account: Account) = viewModelScope.launch { repo.archiveAccount(account) }

    fun payCardBill(fromLiquidId: Long, card: Account, amountMinor: Long) = viewModelScope.launch {
        repo.payCreditCardBill(fromLiquidId, card.id, amountMinor, card.name)
    }

    fun saveVirtualFund(fund: VirtualFund) = viewModelScope.launch { repo.saveVirtualFund(fund) }
    fun archiveVirtualFund(fund: VirtualFund) = viewModelScope.launch { repo.archiveVirtualFund(fund) }

    fun saveInvestment(inv: Investment) = viewModelScope.launch { repo.saveInvestment(inv) }
    fun archiveInvestment(inv: Investment) = viewModelScope.launch { repo.archiveInvestment(inv) }

    fun saveCategory(cat: Category) = viewModelScope.launch { repo.saveCategory(cat) }
    fun reorderCategories(orderedIds: List<Long>) = viewModelScope.launch { repo.reorderCategories(orderedIds) }
    fun archiveCategory(cat: Category) = viewModelScope.launch { repo.archiveCategory(cat) }

    fun saveIncomeStream(stream: IncomeStream) = viewModelScope.launch { repo.saveIncomeStream(stream) }
    fun reorderIncomeStreams(orderedIds: List<Long>) = viewModelScope.launch { repo.reorderIncomeStreams(orderedIds) }
    fun archiveIncomeStream(stream: IncomeStream) = viewModelScope.launch { repo.archiveIncomeStream(stream) }

    fun savePerson(person: Person) = viewModelScope.launch { repo.savePerson(person) }
    fun archivePerson(person: Person) = viewModelScope.launch { repo.archivePerson(person) }
    fun settlePerson(person: Person, accountId: Long, amountMinor: Long, theyPayYou: Boolean) = viewModelScope.launch {
        repo.recordPersonSettlement(person, accountId, amountMinor, theyPayYou)
    }

    fun saveEmiLoan(loan: EmiLoan) = viewModelScope.launch { repo.saveEmiLoan(loan) }
    fun deleteEmiLoan(loan: EmiLoan) = viewModelScope.launch { repo.deleteEmiLoan(loan) }
    fun logEmiInstallment(loan: EmiLoan, accountId: Long) = viewModelScope.launch {
        repo.recordEmiInstallment(loan, accountId)
    }

    fun saveRecurringRule(rule: RecurringRule) = viewModelScope.launch { repo.saveRecurringRule(rule) }
    fun deleteRecurringRule(rule: RecurringRule) = viewModelScope.launch { repo.deleteRecurringRule(rule) }
    fun executeRecurringRule(ruleId: Long) = viewModelScope.launch { repo.executeRecurringRuleNow(ruleId) }

    // ---------- Trips & Timelines ----------
    fun refreshAutoEndedTimelines() = viewModelScope.launch { repo.refreshAutoEndedTimelines() }

    fun saveTimeline(
        timeline: TimelineEvent,
        attachEntryIds: List<Long> = emptyList(),
        detachEntryIds: List<Long> = emptyList(),
        onDone: (Long) -> Unit = {},
    ) = viewModelScope.launch {
        val id = repo.saveTimelineWithEntries(timeline, attachEntryIds, detachEntryIds)
        onDone(id)
    }

    fun endTimelineNow(timelineId: Long) = viewModelScope.launch {
        repo.endTimelineNow(timelineId)
    }

    fun updateTimelineEntries(timelineId: Long, selectedEntryIds: Set<Long>) = viewModelScope.launch {
        repo.updateTimelineEntries(timelineId, selectedEntryIds)
    }

    fun deleteTimeline(timelineId: Long) = viewModelScope.launch {
        if (sessionUi.ledgerTimelineFilter == timelineId) {
            sessionUi.ledgerTimelineFilter = null
        }
        repo.deleteTimeline(timelineId)
    }

    fun undoImportBatch(
        batchId: Long,
        restorePendingSmsIds: List<Long> = emptyList(),
        onDone: (Boolean) -> Unit = {},
    ) = viewModelScope.launch {
        val ok = repo.undoImportBatchById(batchId, restorePendingSmsIds)
        onDone(ok)
    }

    fun undoConfirmedSmsEntry(
        entryId: Long,
        pendingSmsId: Long,
        onDone: (Boolean) -> Unit = {},
    ) = viewModelScope.launch {
        val ok = repo.undoConfirmedSmsEntry(entryId, pendingSmsId)
        onDone(ok)
    }

    fun resetToFreshSetup() = viewModelScope.launch {
        sessionUi.resetAll()
        repo.resetToFreshSetup()
    }

    fun setCurrencySpec(spec: CurrencySpec) = viewModelScope.launch { repo.settings.setCurrencySpec(spec) }

    // ---------- Opt-In Future-Only SMS Actions ----------
    fun enableSmsTrackingFromNow() = viewModelScope.launch {
        repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
    }

    fun disableSmsTracking() = viewModelScope.launch {
        repo.settings.disableSmsTracking()
    }

    fun syncFutureSmsFromSystemInbox() = viewModelScope.launch {
        repo.syncFutureSmsFromSystemInbox()
    }

    fun updatePendingSmsDraft(item: PendingSmsItem) = viewModelScope.launch {
        repo.updatePendingSmsDraft(item)
    }

    fun linkLast4ToAccountAndMatchPending(accountId: Long, last4: String, asTarget: Boolean = false) =
        viewModelScope.launch {
            repo.linkLast4ToAccountAndMatchPending(accountId, last4, asTarget)
        }

    fun createAccountFromSmsReviewAndLink(
        pendingItemId: Long,
        asTarget: Boolean,
        name: String,
        kind: String,
        last4Digits: String,
        openingOrLimitMinor: Long,
        currencyCode: String,
        onCreated: (String) -> Unit = {},
    ) = viewModelScope.launch {
        repo.createAccountFromSmsReviewAndLink(
            pendingItemId = pendingItemId,
            asTarget = asTarget,
            name = name,
            kind = kind,
            last4Digits = last4Digits,
            openingOrLimitMinor = openingOrLimitMinor,
            currencyCode = currencyCode,
        )
        onCreated(name)
    }

    fun createInvestmentFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
        assetClass: String,
        emoji: String,
        existingPrincipalMinor: Long,
        currencyCode: String,
        onCreated: (String) -> Unit = {},
    ) = viewModelScope.launch {
        repo.createInvestmentFromSmsReviewAndLink(
            pendingItemId = pendingItemId,
            name = name,
            assetClass = assetClass,
            emoji = emoji,
            existingPrincipalMinor = existingPrincipalMinor,
            currencyCode = currencyCode,
        )
        onCreated(name)
    }

    fun createPersonFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
        onCreated: (String) -> Unit = {},
    ) = viewModelScope.launch {
        val clean = name.trim()
        if (clean.isNotEmpty()) {
            repo.createPersonFromSmsReviewAndLink(pendingItemId, clean)
            onCreated(clean)
        }
    }

    fun confirmPendingSmsItem(item: PendingSmsItem, onConfirmed: (Long?) -> Unit = {}) = viewModelScope.launch {
        val id = repo.confirmPendingSmsItem(item)
        onConfirmed(id)
    }

    fun confirmBatchPendingSmsItems(
        items: List<PendingSmsItem>,
        onConfirmed: (SmsBatchConfirmResult?) -> Unit = {},
    ) = viewModelScope.launch {
        val result = repo.confirmBatchPendingSmsItems(items)
        onConfirmed(result)
    }

    fun markPendingSmsConfirmedAfterQuickLog(
        pendingId: Long,
        chosenAccountId: Long?,
        savedType: String = "",
        savedTitle: String = "",
        savedCategoryId: Long? = null,
        savedInvestmentId: Long? = null,
        savedEmiLoanId: Long? = null,
        savedStreamId: Long? = null,
    ) = viewModelScope.launch {
        repo.markPendingSmsConfirmedAfterQuickLog(
            pendingId = pendingId,
            chosenAccountId = chosenAccountId,
            savedType = savedType,
            savedTitle = savedTitle,
            savedCategoryId = savedCategoryId,
            savedInvestmentId = savedInvestmentId,
            savedEmiLoanId = savedEmiLoanId,
            savedStreamId = savedStreamId,
        )
    }

    fun dismissPendingSmsItem(id: Long) = viewModelScope.launch {
        repo.dismissPendingSmsItem(id)
    }

    fun restoreDismissedPendingSmsItem(id: Long) = viewModelScope.launch {
        repo.restoreDismissedPendingSmsItem(id)
    }

    fun muteSmsSenderAndDismissPending(rawSender: String) = viewModelScope.launch {
        repo.muteSmsSenderAndDismissPending(rawSender)
    }

    // ---------- Offline PDF Statement Import Flow ----------

    fun startPdfStatementImport(
        uri: android.net.Uri,
        displayName: String,
        onError: (String) -> Unit,
    ) = viewModelScope.launch {
        val cleanName = displayName.trim().ifBlank { "Statement.pdf" }
        statementImportState.value = StatementImportUiState(isLoading = true, fileName = cleanName)
        val app = getApplication<Application>()
        val spec = settings.value?.currencySpec ?: CurrencySpec.INR
        val bytes = withContext(Dispatchers.IO) {
            runCatching { app.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        }
        if (bytes == null || bytes.isEmpty()) {
            statementImportState.value = StatementImportUiState()
            onError("Could not read selected PDF file")
            return@launch
        }
        val outcome = withContext(Dispatchers.IO) {
            PdfStatementParser.ensureInitialized(app)
            PdfStatementParser.parsePdfBytes(bytes, "", spec)
        }
        when (outcome) {
            is PdfStatementParseOutcome.PasswordRequired -> {
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    pendingPdfBytes = bytes,
                    showPasswordDialog = true,
                )
            }
            is PdfStatementParseOutcome.WrongPassword -> {
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    pendingPdfBytes = bytes,
                    showPasswordDialog = true,
                    passwordError = "Incorrect password. Please try again.",
                )
            }
            is PdfStatementParseOutcome.Success -> {
                val prepared = repo.preparePdfStatementImport(outcome.statement)
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    prepared = prepared,
                )
            }
            is PdfStatementParseOutcome.ParseError -> {
                statementImportState.value = StatementImportUiState()
                onError(outcome.message)
            }
        }
    }

    fun unlockPdfStatement(
        password: String,
        onError: (String) -> Unit,
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val bytes = current.pendingPdfBytes ?: return@launch
        val app = getApplication<Application>()
        val spec = settings.value?.currencySpec ?: CurrencySpec.INR
        statementImportState.value = current.copy(isLoading = true, passwordError = null)
        val outcome = withContext(Dispatchers.IO) {
            PdfStatementParser.ensureInitialized(app)
            PdfStatementParser.parsePdfBytes(bytes, password, spec)
        }
        when (outcome) {
            is PdfStatementParseOutcome.WrongPassword,
            is PdfStatementParseOutcome.PasswordRequired -> {
                statementImportState.value = current.copy(
                    isLoading = false,
                    showPasswordDialog = true,
                    passwordError = "Incorrect password. Please try again.",
                )
            }
            is PdfStatementParseOutcome.Success -> {
                val prepared = repo.preparePdfStatementImport(outcome.statement)
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = current.fileName,
                    pendingPdfBytes = null,
                    showPasswordDialog = false,
                    prepared = prepared,
                )
            }
            is PdfStatementParseOutcome.ParseError -> {
                statementImportState.value = StatementImportUiState()
                onError(outcome.message)
            }
        }
    }

    fun reprepareStatement(
        overrideAccountId: Long?,
        fromEpochDay: Long?,
        toEpochDay: Long?,
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val stmt = current.prepared?.statement ?: return@launch
        statementImportState.value = current.copy(isLoading = true)
        val updated = repo.preparePdfStatementImport(
            statement = stmt,
            overrideAccountId = overrideAccountId,
            fromEpochDay = fromEpochDay,
            toEpochDay = toEpochDay,
        )
        statementImportState.value = current.copy(isLoading = false, prepared = updated)
    }

    fun createAccountForStatement(
        statement: ParsedPdfStatement,
        customName: String,
        openingOrLimitMinor: Long,
        onCreated: (String) -> Unit = {},
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val newId = repo.createAccountForStatementImport(
            statement = statement,
            customName = customName,
            openingOrLimitMinor = openingOrLimitMinor,
        )
        val updated = repo.preparePdfStatementImport(
            statement = statement,
            overrideAccountId = newId,
            fromEpochDay = current.prepared?.fromEpochDay,
            toEpochDay = current.prepared?.toEpochDay,
        )
        statementImportState.value = current.copy(isLoading = false, prepared = updated)
        onCreated(customName.trim().ifBlank { statement.institutionName })
    }

    fun createInvestmentForStatement(
        name: String,
        assetClass: String,
        emoji: String,
        existingPrincipalMinor: Long,
        onCreated: (Long) -> Unit,
    ) = viewModelScope.launch {
        val cleanPrincipal = existingPrincipalMinor.coerceAtLeast(0L)
        val code = settings.value?.currencyCode ?: "INR"
        val newId = repo.saveInvestment(
            Investment(
                name = name.trim().ifBlank { AssetClass.label(assetClass) },
                assetClass = assetClass,
                emoji = emoji.ifBlank { AssetClass.defaultEmoji(assetClass) },
                colorIndex = 3,
                currencyCode = code,
                openingInvestedMinor = cleanPrincipal,
                investedPrincipalMinor = cleanPrincipal,
            )
        )
        onCreated(newId)
    }

    fun createPersonForStatement(
        name: String,
        onCreated: (Long) -> Unit,
    ) = viewModelScope.launch {
        val clean = name.trim()
        if (clean.isNotEmpty()) {
            val pid = repo.findOrCreatePersonByName(clean)
            onCreated(pid)
        }
    }

    fun commitPreparedStatement(
        statementAccountId: Long,
        selectedRows: List<PreparedStatementRow>,
        statementLabel: String,
        onCommitted: (SmsBatchConfirmResult?, Int) -> Unit,
    ) = viewModelScope.launch {
        val result = repo.commitPreparedStatementImport(
            statementAccountId = statementAccountId,
            selectedRows = selectedRows,
            statementLabel = statementLabel,
        )
        statementImportState.value = StatementImportUiState()
        onCommitted(result, selectedRows.size)
    }

    fun dismissStatementImport() {
        statementImportState.value = StatementImportUiState()
    }
}
