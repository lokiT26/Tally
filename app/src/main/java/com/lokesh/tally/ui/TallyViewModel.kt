package com.lokesh.tally.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lokesh.tally.TallyApplication
import com.lokesh.tally.data.*
import com.lokesh.tally.util.AiPromptSuite
import com.lokesh.tally.util.AiPromptWindow
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.HourlyWorth
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ParsedPdfStatement
import com.lokesh.tally.util.PdfStatementParseOutcome
import com.lokesh.tally.util.PdfStatementParser
import com.lokesh.tally.util.PreparedStatementImport
import com.lokesh.tally.util.PreparedStatementRow
import com.lokesh.tally.util.SaveDraftResult
import com.lokesh.tally.util.SavedStatementDraft
import com.lokesh.tally.util.SavedStatementDraftSummary
import com.lokesh.tally.util.StatementDraftStorage
import com.lokesh.tally.util.StatementImportEngine
import com.lokesh.tally.util.TimelineCalculator
import com.lokesh.tally.util.TimelineSummary
import com.lokesh.tally.util.TitleTagParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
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

data class PendingIncomeSplitOption(
    val key: String,
    val incomeEntryId: Long,
    val incomeTitle: String,
    val incomeAmountMinor: Long,
    val epochDay: Long,
    val stream: IncomeStream,
    val fundId: Long,
    val percent: Int,
    val amountMinor: Long,
)

data class PendingIncomeSplitGroup(
    val incomeEntryId: Long,
    val incomeTitle: String,
    val incomeAmountMinor: Long,
    val epochDay: Long,
    val stream: IncomeStream,
    val options: List<PendingIncomeSplitOption>,
)

data class PendingIncomeSplitPrompt(
    val groups: List<PendingIncomeSplitGroup>,
)

data class DeletedStatementDraftUndo(
    val draft: SavedStatementDraft,
    val removedAccounts: List<Account>,
)

data class StatementImportUiState(
    val isLoading: Boolean = false,
    val fileName: String = "",
    val showPasswordDialog: Boolean = false,
    val passwordError: String? = null,
    val prepared: PreparedStatementImport? = null,
    val editedRowIndices: Set<Int> = emptySet(),
    val activeDraftId: String? = null,
    val restoredKeepCurrentBalance: Boolean? = null,
    val createdAccountIdsInSession: Set<Long> = emptySet(),
    val hasSessionChanges: Boolean = false,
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
    private val repo: TallyRepository = (app as TallyApplication).repository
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

    val knownPeopleLower: StateFlow<Set<String>> = combine(
        entriesWithItems,
        people,
    ) { entries, peopleList ->
        TitleTagParser.collectKnownPeopleLower(entries, peopleList)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    @OptIn(FlowPreview::class)
    val timelineSummaries: StateFlow<List<TimelineSummary>> = combine(
        timelines,
        entriesWithItems,
        categories,
        accounts,
    ) { trips, entries, cats, accs ->
        val catsMap = cats.associateBy { it.id }
        val accsMap = accs.associateBy { it.id }
        TimelineCalculator.computeSummariesBatch(
            timelines = trips,
            allEntries = entries,
            categoriesById = catsMap,
            accountsById = accsMap,
            todayEpochDay = Dates.todayEpochDay(),
        )
    }
        .debounce(16L)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeTimelineSummary: StateFlow<TimelineSummary?> = timelineSummaries
        .map { list -> list.firstOrNull { it.isEffectivelyActive } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val pendingSplitPrompt = MutableStateFlow<PendingIncomeSplitPrompt?>(null)
    val statementImportState = MutableStateFlow(StatementImportUiState())
    val savedStatementDrafts = MutableStateFlow<List<SavedStatementDraftSummary>>(emptyList())
    val backupBusyMessage = MutableStateFlow<String?>(null)
    private val backupRestoreMutex = Mutex()
    private var pendingPdfBytes: ByteArray? = null

    val isOnboardingSubmitting = MutableStateFlow(false)
    private val onboardingMutex = Mutex()

    // Retained QuickLog sheet state (survives rotation / external Camera Activity recreation)
    val quickLogOpen = MutableStateFlow(false)
    val quickLogEditingEntry = MutableStateFlow<EntryWithItems?>(null)
    val quickLogPendingSms = MutableStateFlow<PendingSmsItem?>(null)
    val quickLogPrefillType = MutableStateFlow<String?>(null)
    internal var activeQuickLogState: com.lokesh.tally.ui.screens.QuickLogSessionState? = null

    fun openQuickLog(
        editing: EntryWithItems? = null,
        pendingSms: PendingSmsItem? = null,
        prefill: String? = null,
    ) {
        activeQuickLogState = null
        quickLogEditingEntry.value = editing
        quickLogPendingSms.value = pendingSms
        quickLogPrefillType.value = prefill
        quickLogOpen.value = true
    }

    fun closeQuickLog() {
        quickLogOpen.value = false
        quickLogEditingEntry.value = null
        quickLogPendingSms.value = null
        quickLogPrefillType.value = null
        activeQuickLogState = null
    }

    fun setUserName(name: String) = viewModelScope.launch {
        repo.settings.setUserName(name)
    }

    fun setThemeMode(mode: Int) = viewModelScope.launch {
        repo.settings.setThemeMode(mode)
    }

    fun setAccentIndex(idx: Int) = viewModelScope.launch {
        repo.settings.setAccentIndex(idx)
    }

    fun setAmoled(enabled: Boolean) = viewModelScope.launch {
        repo.settings.setAmoled(enabled)
    }

    fun setHaptics(enabled: Boolean) = viewModelScope.launch {
        repo.settings.setHaptics(enabled)
    }

    fun setBlurOnStartup(enabled: Boolean) = viewModelScope.launch {
        repo.settings.setBlurOnStartup(enabled)
    }

    fun setAppLock(mode: Int, rawPin: String? = null, onDone: (() -> Unit)? = null) = viewModelScope.launch {
        repo.settings.setAppLock(mode, rawPin)
        onDone?.invoke()
    }

    fun setMonthlyCap(useCap: Boolean, capMinor: Long) = viewModelScope.launch {
        repo.settings.setMonthlyCap(useCap, capMinor)
    }

    fun unmuteSmsSenderCore(senderCore: String) = viewModelScope.launch {
        repo.settings.unmuteSmsSenderCore(senderCore)
    }

    suspend fun buildAiAdvisorPromptSuite(window: AiPromptWindow, maskNames: Boolean): AiPromptSuite =
        repo.buildAiAdvisorPromptSuite(window, maskNames)

    suspend fun getDatabaseSummaryReadOnly(): DatabaseHealthReport =
        repo.getDatabaseSummaryReadOnly()

    suspend fun auditAndReconcileDatabase(): DatabaseHealthReport =
        repo.auditAndReconcileDatabase()

    suspend fun createCategoryReturningId(category: Category): Long =
        repo.saveCategory(category)

    suspend fun createIncomeStreamReturningId(stream: IncomeStream): Long =
        repo.saveIncomeStream(stream)

    suspend fun createAccountReturningId(account: Account): Long =
        repo.saveAccount(account)

    suspend fun createVirtualFundReturningId(fund: VirtualFund): Long =
        repo.saveVirtualFund(fund)

    suspend fun createInvestmentReturningId(investment: Investment): Long =
        repo.saveInvestment(investment)

    fun deleteEntryById(entryId: Long) = viewModelScope.launch {
        repo.deleteEntryById(entryId)
    }

    fun setPulseCardPreferences(
        hourlyAuto: Boolean,
        workHoursPerMonth: Int,
        customHourlyMinor: Long,
        showTodaySpend: Boolean,
        showBudgetBar: Boolean,
        showHourlyWorth: Boolean,
        showTodayHours: Boolean,
        showUnallocated: Boolean,
        showSavingsRate: Boolean,
        showZeroSpendDays: Boolean,
    ) = viewModelScope.launch {
        repo.settings.setPulseCardPreferences(
            hourlyAuto = hourlyAuto,
            workHoursPerMonth = workHoursPerMonth,
            customHourlyMinor = customHourlyMinor,
            showTodaySpend = showTodaySpend,
            showBudgetBar = showBudgetBar,
            showHourlyWorth = showHourlyWorth,
            showTodayHours = showTodayHours,
            showUnallocated = showUnallocated,
            showSavingsRate = showSavingsRate,
            showZeroSpendDays = showZeroSpendDays,
        )
    }

    fun migrateLegacyPin(rawPin: String) = viewModelScope.launch {
        withContext(NonCancellable) {
            repo.settings.migratePinToSaltedV2(rawPin)
        }
    }

    fun completeOnboardingExploreSample(userName: String, enableSms: Boolean) = viewModelScope.launch {
        if (!onboardingMutex.tryLock()) return@launch
        isOnboardingSubmitting.value = true
        try {
            withContext(NonCancellable) {
                repo.seedRealisticSampleData(userName)
                if (enableSms) {
                    repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                }
            }
        } finally {
            isOnboardingSubmitting.value = false
            onboardingMutex.unlock()
        }
    }

    fun completeOnboardingSkip(userName: String, spec: CurrencySpec, enableSms: Boolean) = viewModelScope.launch {
        if (!onboardingMutex.tryLock()) return@launch
        isOnboardingSubmitting.value = true
        try {
            withContext(NonCancellable) {
                repo.completeQuickSetup(
                    userName = userName,
                    currencySpec = spec,
                    primaryBankName = "Primary Bank",
                    primaryBankBalanceMinor = 0L,
                    primaryBankLast4 = "",
                    createPrimaryBank = !enableSms,
                    addCreditCard = false,
                    cardName = "",
                    cardLimitMinor = 0L,
                    cardBillingDay = 18,
                    cardDueDay = 7,
                    cardLast4 = "",
                    emergencyInitialMinor = 0L,
                    monthlySpendCapMinor = 30_000_00L,
                    useMonthlyCap = false,
                )
                if (enableSms) {
                    repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                }
            }
        } finally {
            isOnboardingSubmitting.value = false
            onboardingMutex.unlock()
        }
    }

    fun completeOnboardingQuickSetup(
        userName: String,
        spec: CurrencySpec,
        bankName: String,
        bankBalMinor: Long,
        bankLast4: String,
        hasManualBank: Boolean,
        monthlyCapMinor: Long,
        useCap: Boolean,
        enableSms: Boolean,
    ) = viewModelScope.launch {
        if (!onboardingMutex.tryLock()) return@launch
        isOnboardingSubmitting.value = true
        try {
            withContext(NonCancellable) {
                repo.completeQuickSetup(
                    userName = userName,
                    currencySpec = spec,
                    primaryBankName = bankName,
                    primaryBankBalanceMinor = bankBalMinor,
                    primaryBankLast4 = bankLast4,
                    createPrimaryBank = hasManualBank || !enableSms,
                    addCreditCard = false,
                    cardName = "",
                    cardLimitMinor = 0L,
                    cardBillingDay = 18,
                    cardDueDay = 7,
                    cardLast4 = "",
                    emergencyInitialMinor = 0L,
                    monthlySpendCapMinor = monthlyCapMinor,
                    useMonthlyCap = useCap,
                )
                if (enableSms) {
                    repo.settings.enableSmsTrackingFromNow(System.currentTimeMillis())
                }
            }
        } finally {
            isOnboardingSubmitting.value = false
            onboardingMutex.unlock()
        }
    }

    init {
        refreshSavedStatementDrafts()
        viewModelScope.launch {
            repo.runStartupMaintenanceOnce()
        }
    }

    fun refreshSavedStatementDrafts() = viewModelScope.launch {
        savedStatementDrafts.value = StatementDraftStorage.listSummaries(getApplication())
    }

    fun exportZipBackup(uri: Uri, onComplete: (Boolean, String) -> Unit) = viewModelScope.launch {
        if (!backupRestoreMutex.tryLock()) return@launch
        backupBusyMessage.value = "Exporting ZIP backup…"
        val result = try {
            withContext(Dispatchers.IO) {
                runCatching {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    out.use { repo.exportZipBundle(it) }
                }
            }
        } finally {
            backupBusyMessage.value = null
            backupRestoreMutex.unlock()
        }
        onComplete(result.isSuccess, if (result.isSuccess) "ZIP backup saved ✓" else "Export failed")
    }

    fun exportJsonBackup(uri: Uri, onComplete: (Boolean, String) -> Unit) = viewModelScope.launch {
        if (!backupRestoreMutex.tryLock()) return@launch
        backupBusyMessage.value = "Exporting JSON backup…"
        val result = try {
            withContext(Dispatchers.IO) {
                runCatching {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    out.use { repo.exportBackupJsonToStream(it) }
                }
            }
        } finally {
            backupBusyMessage.value = null
            backupRestoreMutex.unlock()
        }
        onComplete(result.isSuccess, if (result.isSuccess) "JSON backup saved ✓" else "Export failed")
    }

    fun exportLedgerCsv(uri: Uri, onComplete: (Boolean, String) -> Unit) = viewModelScope.launch {
        if (!backupRestoreMutex.tryLock()) return@launch
        backupBusyMessage.value = "Exporting CSV ledger…"
        val result = try {
            withContext(Dispatchers.IO) {
                runCatching {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                        ?: error("Could not open destination file")
                    out.use { repo.exportLedgerCsvToStream(it) }
                }
            }
        } finally {
            backupBusyMessage.value = null
            backupRestoreMutex.unlock()
        }
        onComplete(result.isSuccess, if (result.isSuccess) "CSV exported ✓" else "CSV export failed")
    }

    fun restoreBackup(uri: Uri, onComplete: (Boolean, DatabaseHealthReport?, String) -> Unit) = viewModelScope.launch {
        if (!backupRestoreMutex.tryLock()) return@launch
        backupBusyMessage.value = "Restoring backup…"
        val result = try {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching {
                    val inp = getApplication<Application>().contentResolver.openInputStream(uri)
                        ?: error("Could not open backup file")
                    inp.use { repo.importZipBundleOrJson(it) }
                    val report = repo.auditAndReconcileDatabase()
                    savedStatementDrafts.value = StatementDraftStorage.listSummaries(getApplication())
                    report
                }
            }
        } finally {
            backupBusyMessage.value = null
            backupRestoreMutex.unlock()
        }
        result
            .onSuccess { report -> onComplete(true, report, "Backup restored ✓") }
            .onFailure { onComplete(false, null, "Restore failed") }
    }

    private data class MetricsFinancialSettings(
        val useMonthlySpendCap: Boolean,
        val monthlySpendCapMinor: Long,
        val hourlyWorthAuto: Boolean,
        val hourlyWorthWorkHoursPerMonth: Int,
        val hourlyWorthCustomMinor: Long,
        val currencyCode: String,
        val currencySymbol: String,
        val minorDigits: Int,
        val groupingStyle: String,
        val symbolPrefix: Boolean,
        val privacyBlur: Boolean,
    ) {
        fun toAppSettings(): AppSettings = AppSettings(
            useMonthlySpendCap = useMonthlySpendCap,
            monthlySpendCapMinor = monthlySpendCapMinor,
            hourlyWorthAuto = hourlyWorthAuto,
            hourlyWorthWorkHoursPerMonth = hourlyWorthWorkHoursPerMonth,
            hourlyWorthCustomMinor = hourlyWorthCustomMinor,
            currencyCode = currencyCode,
            currencySymbol = currencySymbol,
            minorDigits = minorDigits,
            groupingStyle = groupingStyle,
            symbolPrefix = symbolPrefix,
            privacyBlur = privacyBlur,
        )
    }

    private val metricsFinancialSettings: Flow<MetricsFinancialSettings> = settings
        .map { s ->
            val src = s ?: AppSettings()
            MetricsFinancialSettings(
                useMonthlySpendCap = src.useMonthlySpendCap,
                monthlySpendCapMinor = src.monthlySpendCapMinor,
                hourlyWorthAuto = src.hourlyWorthAuto,
                hourlyWorthWorkHoursPerMonth = src.hourlyWorthWorkHoursPerMonth,
                hourlyWorthCustomMinor = src.hourlyWorthCustomMinor,
                currencyCode = src.currencyCode,
                currencySymbol = src.currencySymbol,
                minorDigits = src.minorDigits,
                groupingStyle = src.groupingStyle,
                symbolPrefix = src.symbolPrefix,
                privacyBlur = src.privacyBlur,
            )
        }
        .distinctUntilChanged()

    @OptIn(FlowPreview::class)
    val metrics: StateFlow<DashboardMetrics> = combine(
        listOf(
            metricsFinancialSettings,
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
            settings = (arr[0] as MetricsFinancialSettings).toAppSettings(),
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
        .debounce(16L)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, DashboardMetrics())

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
        if (savedId <= 0L) return@launch
        repo.settings.setLastAccountForFlow(resolvedEntry.type, resolvedEntry.accountId)
        onSavedWithId?.invoke(savedId)

        // If logging brand-new Earned INCOME on a stream that has a saved Split Blueprint, offer unified split pop-up!
        if (isNewEntry) {
            offerIncomeSplitPromptForEntries(listOf(resolvedEntry.copy(id = savedId)))
        }
    }

    private fun offerIncomeSplitPromptForEntries(entries: List<LedgerEntry>) {
        if (entries.isEmpty()) return
        val accsById = accounts.value.associateBy { it.id }
        val streamsById = incomeStreams.value.filter { !it.archived }.associateBy { it.id }
        val activeFundIds = virtualFunds.value.filter { !it.archived }.map { it.id }.toSet()

        val groups = entries.mapNotNull { entry ->
            if (entry.type != EntryType.INCOME) return@mapNotNull null
            val streamId = entry.incomeStreamId ?: return@mapNotNull null
            val entryAcc = entry.accountId?.let { accsById[it] }
            if (entryAcc?.kind == AccountKind.CREDIT_CARD) return@mapNotNull null
            if (com.lokesh.tally.util.IndianSmsEngine.isRefundLikeTitle(entry.title)) return@mapNotNull null
            val stream = streamsById[streamId] ?: return@mapNotNull null
            val steps = TallyRepository.parseSplitBlueprint(stream.splitBlueprintJson)
            val options = steps.mapNotNull { step ->
                if (step.percent <= 0 || step.fundId !in activeFundIds) return@mapNotNull null
                val amt = ((entry.baseAmountMinor.toDouble() * step.percent.toDouble()) / 100.0).roundToLong()
                if (amt <= 0L) return@mapNotNull null
                PendingIncomeSplitOption(
                    key = "${entry.id}_${step.fundId}_${step.percent}",
                    incomeEntryId = entry.id,
                    incomeTitle = entry.title.ifBlank { stream.name },
                    incomeAmountMinor = entry.baseAmountMinor,
                    epochDay = entry.epochDay,
                    stream = stream,
                    fundId = step.fundId,
                    percent = step.percent,
                    amountMinor = amt,
                )
            }
            if (options.isEmpty()) null else PendingIncomeSplitGroup(
                incomeEntryId = entry.id,
                incomeTitle = entry.title.ifBlank { stream.name },
                incomeAmountMinor = entry.baseAmountMinor,
                epochDay = entry.epochDay,
                stream = stream,
                options = options,
            )
        }
        if (groups.isNotEmpty()) {
            pendingSplitPrompt.value = PendingIncomeSplitPrompt(groups)
        }
    }

    fun confirmSelectedIncomeSplits(
        selectedKeys: Set<String>,
        onAppliedWithUndo: (batchId: Long, totalMinor: Long) -> Unit,
    ) = viewModelScope.launch {
        val prompt = pendingSplitPrompt.value ?: return@launch
        pendingSplitPrompt.value = null
        val chosen = prompt.groups
            .flatMap { it.options }
            .filter { it.key in selectedKeys }
        if (chosen.isEmpty()) return@launch
        val fundsMap = virtualFunds.value.associateBy { it.id }
        val selections = chosen.map { opt ->
            IncomeSplitSelectionItem(
                incomeEntryId = opt.incomeEntryId,
                incomeTitle = opt.incomeTitle,
                epochDay = opt.epochDay,
                fundId = opt.fundId,
                percent = opt.percent,
                amountMinor = opt.amountMinor,
            )
        }
        val batchId = repo.applyIncomeSplitSelections(selections, fundsMap)
        if (batchId != null) {
            onAppliedWithUndo(batchId, chosen.sumOf { it.amountMinor })
        }
    }

    fun dismissPendingIncomeSplit() {
        pendingSplitPrompt.value = null
    }

    fun deleteEntry(
        entry: LedgerEntry,
        onDeleted: (List<LedgerEntry>) -> Unit = {},
    ) = viewModelScope.launch {
        val linkedAllocations = repo.deleteEntry(entry, deleteReceiptFile = false)
        onDeleted(linkedAllocations)
    }

    fun restoreEntry(
        item: EntryWithItems,
        linkedAllocations: List<LedgerEntry> = emptyList(),
    ) = viewModelScope.launch {
        repo.restoreEntry(item, linkedAllocations)
    }

    fun saveAccount(account: Account) = viewModelScope.launch { repo.saveAccount(account) }
    fun archiveAccount(account: Account) = viewModelScope.launch { repo.archiveAccount(account) }
    fun removeAccount(account: Account, onRemoved: (VaultRemovalResult) -> Unit) = viewModelScope.launch {
        onRemoved(repo.removeAccountSmart(account))
    }
    fun restoreAccount(account: Account, wasArchived: Boolean) = viewModelScope.launch {
        repo.restoreRemovedAccount(account, wasArchived)
    }

    fun payCardBill(fromLiquidId: Long, card: Account, amountMinor: Long) = viewModelScope.launch {
        repo.payCreditCardBill(fromLiquidId, card.id, amountMinor, card.name)
    }

    fun saveVirtualFund(fund: VirtualFund) = viewModelScope.launch { repo.saveVirtualFund(fund) }
    fun archiveVirtualFund(fund: VirtualFund) = viewModelScope.launch { repo.archiveVirtualFund(fund) }
    fun removeVirtualFund(fund: VirtualFund, onRemoved: (VaultRemovalResult) -> Unit) = viewModelScope.launch {
        onRemoved(repo.removeVirtualFundSmart(fund))
    }
    fun restoreVirtualFund(fund: VirtualFund, wasArchived: Boolean) = viewModelScope.launch {
        repo.restoreRemovedVirtualFund(fund, wasArchived)
    }

    fun saveInvestment(inv: Investment) = viewModelScope.launch { repo.saveInvestment(inv) }
    fun archiveInvestment(inv: Investment) = viewModelScope.launch { repo.archiveInvestment(inv) }
    fun removeInvestment(inv: Investment, onRemoved: (VaultRemovalResult) -> Unit) = viewModelScope.launch {
        onRemoved(repo.removeInvestmentSmart(inv))
    }
    fun restoreInvestment(inv: Investment, wasArchived: Boolean) = viewModelScope.launch {
        repo.restoreRemovedInvestment(inv, wasArchived)
    }

    fun saveCategory(cat: Category) = viewModelScope.launch { repo.saveCategory(cat) }
    fun reorderCategories(orderedIds: List<Long>) = viewModelScope.launch { repo.reorderCategories(orderedIds) }
    fun archiveCategory(cat: Category) = viewModelScope.launch { repo.archiveCategory(cat) }

    fun saveIncomeStream(stream: IncomeStream) = viewModelScope.launch { repo.saveIncomeStream(stream) }
    fun reorderIncomeStreams(orderedIds: List<Long>) = viewModelScope.launch { repo.reorderIncomeStreams(orderedIds) }
    fun archiveIncomeStream(stream: IncomeStream) = viewModelScope.launch { repo.archiveIncomeStream(stream) }

    fun savePerson(person: Person) = viewModelScope.launch { repo.savePerson(person) }
    fun archivePerson(person: Person) = viewModelScope.launch { repo.archivePerson(person) }
    fun removePerson(person: Person, onRemoved: (VaultRemovalResult) -> Unit) = viewModelScope.launch {
        onRemoved(repo.removePersonSmart(person))
    }
    fun restorePerson(person: Person, wasArchived: Boolean) = viewModelScope.launch {
        repo.restoreRemovedPerson(person, wasArchived)
    }
    fun settlePerson(person: Person, accountId: Long, amountMinor: Long, theyPayYou: Boolean) = viewModelScope.launch {
        repo.recordPersonSettlement(person, accountId, amountMinor, theyPayYou)
    }

    fun saveEmiLoan(loan: EmiLoan) = viewModelScope.launch { repo.saveEmiLoan(loan) }
    fun deleteEmiLoan(loan: EmiLoan) = viewModelScope.launch { repo.deleteEmiLoan(loan) }
    fun removeEmiLoan(loan: EmiLoan, onRemoved: (VaultRemovalResult) -> Unit) = viewModelScope.launch {
        onRemoved(repo.removeEmiLoanWithUndoInfo(loan))
    }
    fun restoreEmiLoan(loan: EmiLoan, linkedEntryIds: List<Long>) = viewModelScope.launch {
        repo.restoreRemovedEmiLoan(loan, linkedEntryIds)
    }
    fun logEmiInstallment(loan: EmiLoan, accountId: Long) = viewModelScope.launch {
        repo.recordEmiInstallment(loan, accountId)
    }

    fun saveRecurringRule(rule: RecurringRule) = viewModelScope.launch { repo.saveRecurringRule(rule) }
    fun deleteRecurringRule(rule: RecurringRule) = viewModelScope.launch { repo.deleteRecurringRule(rule) }
    fun dismissRecurringReminder(ruleId: Long) = viewModelScope.launch { repo.dismissRecurringRuleCycle(ruleId) }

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
        revertOpeningAdjustments: Map<Long, Long> = emptyMap(),
        onDone: (Boolean) -> Unit = {},
    ) = viewModelScope.launch {
        val ok = repo.undoImportBatchById(batchId, restorePendingSmsIds, revertOpeningAdjustments)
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
        savedStatementDrafts.value = emptyList()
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
        val savedEntry = repo.confirmPendingSmsItemReturningEntry(item)
        onConfirmed(savedEntry?.id)
        if (savedEntry != null) {
            offerIncomeSplitPromptForEntries(listOf(savedEntry))
        }
    }

    fun confirmBatchPendingSmsItems(
        items: List<PendingSmsItem>,
        onConfirmed: (SmsBatchConfirmResult?) -> Unit = {},
    ) = viewModelScope.launch {
        val result = repo.confirmBatchPendingSmsItems(items)
        onConfirmed(result)
        if (result != null && result.committedEntries.isNotEmpty()) {
            offerIncomeSplitPromptForEntries(result.committedEntries)
        }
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
        val maxPdfBytes = 25 * 1024 * 1024
        var exceededLimit = false
        val bytes = withContext(Dispatchers.IO) {
            runCatching {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > maxPdfBytes) {
                            exceededLimit = true
                            return@use null
                        }
                        out.write(buf, 0, read)
                    }
                    out.toByteArray()
                }
            }.getOrNull()
        }
        if (exceededLimit) {
            statementImportState.value = StatementImportUiState()
            onError("Selected PDF exceeds 25 MB limit")
            return@launch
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
                pendingPdfBytes = bytes
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    showPasswordDialog = true,
                )
            }
            is PdfStatementParseOutcome.WrongPassword -> {
                pendingPdfBytes = bytes
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    showPasswordDialog = true,
                    passwordError = "Incorrect password. Please try again.",
                )
            }
            is PdfStatementParseOutcome.Success -> {
                pendingPdfBytes = null
                val prepared = repo.preparePdfStatementImport(outcome.statement)
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = cleanName,
                    prepared = prepared,
                )
            }
            is PdfStatementParseOutcome.ParseError -> {
                pendingPdfBytes = null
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
        val bytes = pendingPdfBytes ?: return@launch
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
                pendingPdfBytes = null
                val prepared = repo.preparePdfStatementImport(outcome.statement)
                statementImportState.value = StatementImportUiState(
                    isLoading = false,
                    fileName = current.fileName,
                    showPasswordDialog = false,
                    prepared = prepared,
                )
            }
            is PdfStatementParseOutcome.ParseError -> {
                pendingPdfBytes = null
                statementImportState.value = StatementImportUiState()
                onError(outcome.message)
            }
        }
    }

    fun updateStatementRow(rowIdx: Int, transform: (PreparedStatementRow) -> PreparedStatementRow) {
        val cur = statementImportState.value
        val prep = cur.prepared ?: return
        val newRows = prep.rows.map { if (it.rowIndex == rowIdx) transform(it) else it }
        statementImportState.value = cur.copy(
            prepared = prep.copy(
                rows = newRows,
                selectedCount = newRows.count { it.selected },
            ),
            editedRowIndices = cur.editedRowIndices + rowIdx,
            hasSessionChanges = true,
        )
    }

    fun setStatementRowsSelected(rowIndices: Set<Int>, selected: Boolean) {
        if (rowIndices.isEmpty()) return
        val cur = statementImportState.value
        val prep = cur.prepared ?: return
        val newRows = prep.rows.map { r -> if (r.rowIndex in rowIndices) r.copy(selected = selected) else r }
        statementImportState.value = cur.copy(
            prepared = prep.copy(
                rows = newRows,
                selectedCount = newRows.count { it.selected },
            ),
            editedRowIndices = cur.editedRowIndices + rowIndices,
            hasSessionChanges = true,
        )
    }

    fun markStatementSessionEdited() {
        val cur = statementImportState.value
        if (!cur.hasSessionChanges) {
            statementImportState.value = cur.copy(hasSessionChanges = true)
        }
    }

    fun reprepareStatement(
        overrideAccountId: Long?,
        fromEpochDay: Long?,
        toEpochDay: Long?,
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val prevPrepared = current.prepared ?: return@launch
        val stmt = prevPrepared.statement
        statementImportState.value = current.copy(isLoading = true)
        val updated = repo.preparePdfStatementImport(
            statement = stmt,
            overrideAccountId = overrideAccountId,
            fromEpochDay = fromEpochDay,
            toEpochDay = toEpochDay,
        )
        val latest = statementImportState.value
        val mergedRows = mergeEditedStatementRows(
            previousRows = latest.prepared?.rows ?: prevPrepared.rows,
            editedRowIndices = latest.editedRowIndices,
            previousStatementAccountId = prevPrepared.matchedAccountId,
            newlyPreparedRows = updated.rows,
            newStatementAccountId = updated.matchedAccountId,
        )
        statementImportState.value = latest.copy(
            isLoading = false,
            prepared = updated.copy(
                rows = mergedRows,
                newCount = mergedRows.count { it.duplicateStatus == com.lokesh.tally.util.StatementDuplicateStatus.NONE },
                duplicateCount = mergedRows.count { it.duplicateStatus != com.lokesh.tally.util.StatementDuplicateStatus.NONE },
                selectedCount = mergedRows.count { it.selected },
            ),
            hasSessionChanges = true,
        )
    }

    fun createAccountForStatement(
        statement: ParsedPdfStatement,
        customName: String,
        openingOrLimitMinor: Long,
        onCreated: (String) -> Unit = {},
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val prevPrepared = current.prepared
        val newId = repo.createAccountForStatementImport(
            statement = statement,
            customName = customName,
            openingOrLimitMinor = openingOrLimitMinor,
        )
        val updated = repo.preparePdfStatementImport(
            statement = statement,
            overrideAccountId = newId,
            fromEpochDay = prevPrepared?.fromEpochDay,
            toEpochDay = prevPrepared?.toEpochDay,
        )
        val latest = statementImportState.value
        val mergedRows = if (prevPrepared != null) {
            mergeEditedStatementRows(
                previousRows = latest.prepared?.rows ?: prevPrepared.rows,
                editedRowIndices = latest.editedRowIndices,
                previousStatementAccountId = prevPrepared.matchedAccountId,
                newlyPreparedRows = updated.rows,
                newStatementAccountId = updated.matchedAccountId,
            )
        } else updated.rows
        statementImportState.value = latest.copy(
            isLoading = false,
            prepared = updated.copy(
                rows = mergedRows,
                newCount = mergedRows.count { it.duplicateStatus == com.lokesh.tally.util.StatementDuplicateStatus.NONE },
                duplicateCount = mergedRows.count { it.duplicateStatus != com.lokesh.tally.util.StatementDuplicateStatus.NONE },
                selectedCount = mergedRows.count { it.selected },
            ),
            restoredKeepCurrentBalance = null,
            createdAccountIdsInSession = latest.createdAccountIdsInSession + newId,
            hasSessionChanges = true,
        )
        onCreated(customName.trim().ifBlank { statement.institutionName })
    }

    fun createInlineAccountForStatement(
        name: String,
        kind: String,
        last4Digits: String = "",
        openingOrLimitMinor: Long = 0L,
        onCreated: (Long, String) -> Unit,
    ) = viewModelScope.launch {
        val cleanName = name.trim().ifBlank { if (kind == AccountKind.CREDIT_CARD) "Credit Card" else "Bank Account" }
        val newId = repo.createInlineAccountForStatement(
            name = cleanName,
            kind = kind,
            last4Digits = last4Digits,
            openingOrLimitMinor = openingOrLimitMinor,
        )
        val current = statementImportState.value
        statementImportState.value = current.copy(
            createdAccountIdsInSession = current.createdAccountIdsInSession + newId,
            hasSessionChanges = true,
        )
        onCreated(newId, cleanName)
    }

    fun createCategoryForStatement(
        name: String,
        emoji: String,
        onCreated: (Long) -> Unit,
    ) = viewModelScope.launch {
        val clean = name.trim()
        if (clean.isEmpty()) return@launch
        val newId = repo.saveCategory(
            Category(
                name = clean,
                emoji = emoji.ifBlank { "🏷️" },
                colorIndex = 2,
                isEssential = false,
            )
        )
        onCreated(newId)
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
        keepCurrentBalances: Boolean = false,
        onCommitted: (SmsBatchConfirmResult?, Int) -> Unit,
    ) = viewModelScope.launch {
        val activeDraftId = statementImportState.value.activeDraftId
        val result = repo.commitPreparedStatementImport(
            statementAccountId = statementAccountId,
            selectedRows = selectedRows,
            statementLabel = statementLabel,
            keepCurrentBalances = keepCurrentBalances,
        )
        if (result != null && activeDraftId != null) {
            StatementDraftStorage.deleteDraft(getApplication(), activeDraftId)
            refreshSavedStatementDrafts()
        }
        pendingPdfBytes = null
        statementImportState.value = StatementImportUiState()
        onCommitted(result, selectedRows.size)
    }

    fun saveStatementDraft(
        rows: List<PreparedStatementRow>,
        keepCurrentBalance: Boolean,
        overwriteDraftId: String? = null,
        onResult: (SaveDraftResult) -> Unit,
    ) = viewModelScope.launch {
        val current = statementImportState.value
        val basePrepared = current.prepared ?: return@launch
        val updatedPrepared = basePrepared.copy(
            rows = rows,
            newCount = rows.count { it.duplicateStatus == com.lokesh.tally.util.StatementDuplicateStatus.NONE },
            duplicateCount = rows.count { it.duplicateStatus != com.lokesh.tally.util.StatementDuplicateStatus.NONE },
            selectedCount = rows.count { it.selected },
        )
        val draftId = current.activeDraftId ?: java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val draft = SavedStatementDraft(
            id = draftId,
            savedAtMillis = System.currentTimeMillis(),
            fileName = current.fileName.ifBlank { "Statement.pdf" },
            prepared = updatedPrepared,
            keepCurrentBalance = keepCurrentBalance,
        )
        val result = StatementDraftStorage.saveDraft(getApplication(), draft, overwriteDraftId = overwriteDraftId)
        if (result is SaveDraftResult.Saved) {
            statementImportState.value = current.copy(
                prepared = updatedPrepared,
                activeDraftId = result.summary.id,
                restoredKeepCurrentBalance = keepCurrentBalance,
                hasSessionChanges = false,
            )
            refreshSavedStatementDrafts()
        }
        onResult(result)
    }

    fun resumeStatementDraft(
        draftId: String,
        onError: (String) -> Unit = {},
    ) = viewModelScope.launch {
        statementImportState.value = StatementImportUiState(isLoading = true)
        val draft = StatementDraftStorage.loadDraft(getApplication(), draftId)
        if (draft == null) {
            statementImportState.value = StatementImportUiState()
            refreshSavedStatementDrafts()
            onError("Saved draft could not be loaded")
            return@launch
        }
        val activeAccs = accounts.value.filter { !it.archived }
        val activeAccIds = activeAccs.map { it.id }.toSet()
        val activeCatIds = categories.value.filter { !it.archived }.map { it.id }.toSet()
        val activeStreamIds = incomeStreams.value.filter { !it.archived }.map { it.id }.toSet()
        val activeInvIds = investments.value.filter { !it.archived }.map { it.id }.toSet()
        val activeLoanIds = emiLoans.value.filter { it.active }.map { it.id }.toSet()
        val activePersonIds = people.value.filter { !it.archived }.map { it.id }.toSet()
        val activeTimelineIds = timelines.value.filter { !it.archived }.map { it.id }.toSet()
        val activeCards = activeAccs.filter { it.kind == AccountKind.CREDIT_CARD }
        val matchedAccId = draft.prepared.matchedAccountId?.takeIf { it in activeAccIds }
        val matchedAcc = matchedAccId?.let { id -> activeAccs.firstOrNull { it.id == id } }
        val isCard = (matchedAcc?.kind ?: draft.prepared.statement.detectedAccountKind) == AccountKind.CREDIT_CARD
        val rawExisting = entriesWithItems.value.map { it.entry }

        // Sanitize any stale/archived IDs created after the draft was saved so rows never get stuck un-importable
        val sanitizedRows = draft.prepared.rows.map { r ->
            r.copy(
                accountId = r.accountId?.takeIf { it in activeAccIds } ?: matchedAccId,
                targetAccountId = r.targetAccountId?.takeIf { it in activeAccIds },
                suggestedCategoryId = r.suggestedCategoryId?.takeIf { it in activeCatIds },
                suggestedStreamId = r.suggestedStreamId?.takeIf { it in activeStreamIds },
                suggestedInvestmentId = r.suggestedInvestmentId?.takeIf { it in activeInvIds },
                suggestedEmiLoanId = r.suggestedEmiLoanId?.takeIf { it in activeLoanIds },
                suggestedPersonId = r.suggestedPersonId?.takeIf { it in activePersonIds },
                suggestedTimelineId = r.suggestedTimelineId?.takeIf { it in activeTimelineIds },
                splits = r.splits.filter { it.personId in activePersonIds && it.amountMinor > 0L },
            )
        }

        val (refreshedRows, balanceCheck) = withContext(Dispatchers.Default) {
            val rows = StatementImportEngine.refreshDraftDuplicates(
                draftRows = sanitizedRows,
                statementAccountId = matchedAccId,
                isCardStatement = isCard,
                activeCards = activeCards,
                existingEntries = rawExisting,
            )
            val check = matchedAcc?.let {
                StatementImportEngine.computeBalanceCheck(
                    statement = draft.prepared.statement,
                    targetAccount = it,
                    rows = rows,
                    existingEntries = rawExisting,
                )
            }
            rows to check
        }
        val refreshedPrepared = draft.prepared.copy(
            matchedAccountId = matchedAccId,
            rows = refreshedRows,
            newCount = refreshedRows.count { it.duplicateStatus == com.lokesh.tally.util.StatementDuplicateStatus.NONE },
            duplicateCount = refreshedRows.count { it.duplicateStatus != com.lokesh.tally.util.StatementDuplicateStatus.NONE },
            selectedCount = refreshedRows.count { it.selected },
            balanceCheck = balanceCheck,
        )
        statementImportState.value = StatementImportUiState(
            isLoading = false,
            fileName = draft.fileName,
            prepared = refreshedPrepared,
            activeDraftId = draft.id,
            restoredKeepCurrentBalance = draft.keepCurrentBalance,
            createdAccountIdsInSession = emptySet(),
            hasSessionChanges = false,
        )
    }

    fun deleteStatementDraft(
        draftId: String,
        onDeleted: (DeletedStatementDraftUndo?) -> Unit = {},
    ) = viewModelScope.launch {
        val snapshot = StatementDraftStorage.deleteAndReturnDraft(getApplication(), draftId)
        if (statementImportState.value.activeDraftId == draftId) {
            statementImportState.value = statementImportState.value.copy(activeDraftId = null)
        }
        val removedAccounts = repo.cleanupOrphanStatementCreatedAccountsReturningDeleted()
        refreshSavedStatementDrafts()
        onDeleted(snapshot?.let { DeletedStatementDraftUndo(it, removedAccounts) })
    }

    fun restoreDeletedStatementDraft(undo: DeletedStatementDraftUndo) = viewModelScope.launch {
        if (undo.removedAccounts.isNotEmpty()) {
            repo.restoreDeletedStatementCreatedAccounts(undo.removedAccounts)
        }
        StatementDraftStorage.saveDraft(getApplication(), undo.draft)
        refreshSavedStatementDrafts()
    }

    fun dismissStatementImport(discarded: Boolean = true) {
        val current = statementImportState.value
        val candidates = current.createdAccountIdsInSession + listOfNotNull(current.prepared?.matchedAccountId)
        pendingPdfBytes = null
        statementImportState.value = StatementImportUiState()
        if (discarded && candidates.isNotEmpty()) {
            viewModelScope.launch {
                repo.cleanupOrphanStatementCreatedAccounts(candidates)
            }
        }
    }

    companion object {
        internal fun computeDashboardMetrics(
            settings: AppSettings,
            accounts: List<Account>,
            funds: List<VirtualFund>,
            investments: List<Investment>,
            categories: List<Category>,
            people: List<Person>,
            emiLoans: List<EmiLoan>,
            entries: List<EntryWithItems>,
            rules: List<RecurringRule>,
            todayEpochDay: Long = Dates.todayEpochDay(),
            nowYm: YearMonth = YearMonth.now(),
        ): DashboardMetrics {
            val today = todayEpochDay
            val monthStart = nowYm.atDay(1).toEpochDay()
            val monthEnd = nowYm.atEndOfMonth().toEpochDay()
            val start30 = today - 29L
            val start90 = today - 89L

            val accountsById = accounts.associateBy { it.id }
            val essentialCatIds = categories.filter { it.isEssential }.map { it.id }.toSet()

            var liquidTotal = 0L
            var totalCardDues = 0L
            var totalCardSurplus = 0L
            val cardAccounts = ArrayList<Account>()
            val cardIds = HashSet<Long>()
            for (acc in accounts) {
                if (acc.kind == AccountKind.CREDIT_CARD) {
                    cardAccounts.add(acc)
                    cardIds.add(acc.id)
                    if (acc.cachedBalanceMinor > 0L) totalCardDues += acc.cachedBalanceMinor
                    else if (acc.cachedBalanceMinor < 0L) totalCardSurplus += -acc.cachedBalanceMinor
                } else if (AccountKind.isLiquid(acc.kind) && acc.includeInLiquid) {
                    liquidTotal += acc.cachedBalanceMinor
                }
            }

            var reservedFundsTotal = 0L
            var emergencyTotal = 0L
            var emergencyTargetMonths: Float? = null
            for (f in funds) {
                reservedFundsTotal += f.allocatedMinor.coerceAtLeast(0L)
                if (f.fundType == FundType.EMERGENCY) {
                    emergencyTotal += f.allocatedMinor
                    if (emergencyTargetMonths == null) emergencyTargetMonths = f.targetRunwayMonths
                }
            }
            val freeCash = liquidTotal - reservedFundsTotal - totalCardDues

            // Single O(N) pass over entries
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
            var essExp90Sum = 0L
            var essExp90Count = 0
            var anyExp90Sum = 0L
            var anyExp90Count = 0
            var essRef90Sum = 0L
            var totRef90Sum = 0L
            var earliestEntryDay = Long.MAX_VALUE
            val netSpendByDayThisMonth = HashMap<Long, Long>()
            val cardEntriesById = HashMap<Long, MutableList<LedgerEntry>>(cardIds.size)

            for (ew in entries) {
                val e = ew.entry
                val day = e.epochDay
                if (day < earliestEntryDay) earliestEntryDay = day

                val isNonIncomeRefund = e.type == EntryType.INCOME &&
                    com.lokesh.tally.util.IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accountsById)

                if (day == today) {
                    when {
                        e.type == EntryType.EXPENSE -> rawSpentToday += e.personalExpenseMinor
                        isNonIncomeRefund -> rawSpentToday -= e.baseAmountMinor
                    }
                }
                if (e.type == EntryType.INCOME && !isNonIncomeRefund && day in start30..today) {
                    incomeRolling30d += e.baseAmountMinor
                }
                if (day >= start90) {
                    if (e.type == EntryType.EXPENSE) {
                        anyExp90Count++
                        anyExp90Sum += e.personalExpenseMinor
                        if (e.categoryId in essentialCatIds) {
                            essExp90Count++
                            essExp90Sum += e.personalExpenseMinor
                        }
                    } else if (isNonIncomeRefund) {
                        totRef90Sum += e.baseAmountMinor
                        if (e.categoryId in essentialCatIds) {
                            essRef90Sum += e.baseAmountMinor
                        }
                    }
                }
                if (day in monthStart..monthEnd) {
                    when (e.type) {
                        EntryType.EXPENSE -> {
                            rawTotalSpentMonth += e.personalExpenseMinor
                            if (e.personalExpenseMinor > 0L && day <= today) {
                                netSpendByDayThisMonth[day] = (netSpendByDayThisMonth[day] ?: 0L) + e.personalExpenseMinor
                            }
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
                            if (e.baseAmountMinor > 0L && day <= today) {
                                netSpendByDayThisMonth[day] = (netSpendByDayThisMonth[day] ?: 0L) - e.baseAmountMinor
                            }
                        }
                        EntryType.LOAN_EMI_PAYMENT -> loanEmiMonth += e.baseAmountMinor
                        EntryType.INVEST_BUY -> investBuyMonth += e.baseAmountMinor
                        EntryType.INVEST_SELL -> investSellMonth += e.baseAmountMinor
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
            val resolvedEarliestDay = if (earliestEntryDay == Long.MAX_VALUE) today else earliestEntryDay

            val cardSummaries = cardAccounts.map { card ->
                TallyRepository.computeCreditCardSummary(
                    card = card,
                    allEntries = cardEntriesById[card.id].orEmpty(),
                    activeEmis = emiLoans,
                    todayEpochDay = today,
                )
            }

            val spentToday = rawSpentToday.coerceAtLeast(0L)
            val routineSpentMonth = (rawRoutineSpentMonth - routineRefundsMonth).coerceAtLeast(0L)
            val totalSpentMonth = (rawTotalSpentMonth - totalRefundsMonth).coerceAtLeast(0L)
            val investedMonth = (investBuyMonth - investSellMonth).coerceAtLeast(0L)

            val daysLeft = (nowYm.atEndOfMonth().toEpochDay() - today + 1L).coerceAtLeast(1L)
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
            val dailyPace = (safeLeft.coerceAtLeast(0L) / daysLeft)

            val observedMonths = Dates.monthsBetweenInclusive(maxOf(resolvedEarliestDay, start90), today)
            val rollingMonthlyEssential = when {
                essExp90Count > 0 -> {
                    val netEss90 = (essExp90Sum - essRef90Sum).coerceAtLeast(0L)
                    (netEss90.toDouble() / observedMonths.toDouble()).roundToLong()
                }
                anyExp90Count > 0 -> {
                    val netAll90 = (anyExp90Sum - totRef90Sum).coerceAtLeast(0L)
                    ((netAll90 * 65.0) / (100.0 * observedMonths.toDouble())).roundToLong()
                }
                settings.useMonthlySpendCap && settings.monthlySpendCapMinor > 0L ->
                    (settings.monthlySpendCapMinor * 65L) / 100L
                else -> 0L
            }

            val runwayMonths = if (rollingMonthlyEssential > 0L && emergencyTotal > 0L) {
                emergencyTotal.toFloat() / rollingMonthlyEssential.toFloat()
            } else 0f

            val hourlyWorthMinor = HourlyWorth.computeHourlyWorthMinor(
                autoFromIncome = settings.hourlyWorthAuto,
                workHoursPerMonth = settings.hourlyWorthWorkHoursPerMonth,
                customHourlyMinor = settings.hourlyWorthCustomMinor,
                incomeThisMonthMinor = incomeMonth,
                incomeRolling30dMinor = incomeRolling30d,
                recurringMonthlyIncomeMinor = 0L,
                scaleFactor = settings.currencySpec.scaleFactor,
            )

            val routineOutflowMonth = routineSpentMonth + loanEmiMonth
            val savingsRatePct: Int? = if (incomeMonth > 0L) {
                (((incomeMonth - routineOutflowMonth).coerceAtLeast(0L).toFloat() / incomeMonth.toFloat()) * 100f).roundToInt()
            } else null

            val activeMonthStart = if (entries.isEmpty()) today + 1L else maxOf(monthStart, resolvedEarliestDay)
            val positiveSpendDaysCount = netSpendByDayThisMonth.count { (day, netAmt) -> day >= activeMonthStart && netAmt > 0L }
            val zeroSpendDays = if (activeMonthStart <= today) {
                ((today - activeMonthStart + 1L).toInt() - positiveSpendDaysCount).coerceAtLeast(0)
            } else 0

            val invPrinTotal = investments.sumOf { it.investedPrincipalMinor }
            val invValTotal = invPrinTotal

            var receivables = 0L
            var payables = 0L
            for (p in people) {
                if (p.netBalanceMinor > 0L) receivables += p.netBalanceMinor
                else if (p.netBalanceMinor < 0L) payables += -p.netBalanceMinor
            }
            var standaloneLoansRem = 0L
            var cardEmiRem = 0L
            for (loan in emiLoans) {
                if (!loan.active) continue
                if (loan.kind == "STANDALONE_LOAN") standaloneLoansRem += loan.remainingPrincipalMinor
                else if (loan.kind == "CARD_EMI") cardEmiRem += loan.remainingPrincipalMinor
            }

            val trueNetWorth = (liquidTotal + invPrinTotal + receivables + totalCardSurplus) -
                (totalCardDues + cardEmiRem + standaloneLoansRem + payables)

            val upcoming = buildList {
                for (cs in cardSummaries) {
                    val due = cs.nextDueEpochDay ?: continue
                    val dueAmt = if (cs.account.billingDayOfMonth != null) cs.statementDueMinor else cs.account.cachedBalanceMinor
                    if (dueAmt > 0L && (due - today) in -31L..5L) {
                        val last4 = cs.account.last4Digits.takeIf { it.isNotBlank() }?.let { " ••$it" }.orEmpty()
                        val unbilledHint = if (cs.unbilledMinor > 0L) {
                            " · Unbilled ${MoneyFormat.formatCompact(cs.unbilledMinor, settings.currencySpec, masked = settings.privacyBlur)}"
                        } else ""
                        add(
                            UpcomingDueItem(
                                key = "card_${cs.account.id}",
                                title = "${cs.account.name} Bill",
                                subtitle = "💳$last4$unbilledHint",
                                amountMinor = dueAmt,
                                dueEpochDay = due,
                                isCreditCardBill = true,
                                cardId = cs.account.id,
                            )
                        )
                    }
                }
                for (r in rules) {
                    if (r.active && (r.nextEpochDay - today) in -2L..3L) {
                        val ruleTag = when (r.entryType) {
                            EntryType.INVEST_BUY -> "📈 SIP reminder"
                            EntryType.INCOME -> "💰 Income reminder"
                            else -> "🔔 Bill reminder"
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
                    if (loan.active && (loan.nextDueEpochDay - today) in -2L..3L) {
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
                emergencyTargetMonths = emergencyTargetMonths ?: 6f,
                rollingMonthlyEssentialMinor = rollingMonthlyEssential,
                emergencyRunwayMonths = runwayMonths,
                hourlyWorthMinor = hourlyWorthMinor,
                savingsRatePercent = savingsRatePct,
                zeroSpendDaysThisMonth = zeroSpendDays,
                creditCards = cardSummaries,
                upcomingItems = upcoming,
            )
        }

        internal fun mergeEditedStatementRows(
            previousRows: List<PreparedStatementRow>,
            editedRowIndices: Set<Int>,
            previousStatementAccountId: Long?,
            newlyPreparedRows: List<PreparedStatementRow>,
            newStatementAccountId: Long?,
        ): List<PreparedStatementRow> {
            if (editedRowIndices.isEmpty() || previousRows.isEmpty()) return newlyPreparedRows
            val prevByIdx = previousRows.associateBy { it.rowIndex }
            return newlyPreparedRows.map { fresh ->
                if (fresh.rowIndex !in editedRowIndices) {
                    fresh
                } else {
                    val prev = prevByIdx[fresh.rowIndex] ?: return@map fresh
                    val mergedAccountId = if (prev.accountId == null || prev.accountId == previousStatementAccountId) {
                        fresh.accountId
                    } else {
                        prev.accountId
                    }
                    fresh.copy(
                        selected = prev.selected,
                        suggestedTitle = prev.suggestedTitle,
                        detectedType = prev.detectedType,
                        suggestedCategoryId = prev.suggestedCategoryId,
                        suggestedStreamId = prev.suggestedStreamId,
                        suggestedInvestmentId = prev.suggestedInvestmentId,
                        suggestedEmiLoanId = prev.suggestedEmiLoanId,
                        suggestedPersonId = prev.suggestedPersonId,
                        suggestedTimelineId = prev.suggestedTimelineId,
                        splits = prev.splits,
                        targetAccountId = prev.targetAccountId?.takeIf { it != newStatementAccountId },
                        accountId = mergedAccountId,
                    )
                }
            }
        }
    }
}
