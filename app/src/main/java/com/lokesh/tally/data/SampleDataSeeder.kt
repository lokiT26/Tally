package com.lokesh.tally.data

import android.content.Context
import androidx.room.withTransaction
import com.lokesh.tally.reminder.TallyReminders
import com.lokesh.tally.util.AiAdvisorPrompts
import com.lokesh.tally.util.AiPromptSuite
import com.lokesh.tally.util.AiPromptWindow
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.EntryDraftValidator
import com.lokesh.tally.util.IndianSmsEngine
import com.lokesh.tally.util.MoneyFormat
import com.lokesh.tally.util.ReceiptStorage
import com.lokesh.tally.util.TimelineCalculator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

internal class SampleDataSeeder(
    private val appContext: Context,
    private val db: TallyDatabase,
    private val dao: TallyDao,
    private val settings: SettingsStore,
    private val balanceReconciler: BalanceReconciler,
    private val pruneUnreferencedReceiptFiles: suspend (Long) -> Unit,
    private val onRescheduleReminders: suspend () -> Unit,
) {
    // ---------- Initialization & Seeding ----------

    internal suspend fun seedDefaultCurrenciesAndCategoriesIfEmptyInternal() {
        if (dao.getAllCurrencies().isEmpty()) {
            dao.upsertCurrencies(
                CurrencySpec.presets.map {
                    CurrencyProfile(
                        code = it.code,
                        name = it.name,
                        symbol = it.symbol,
                        minorDigits = it.minorDigits,
                        groupingStyle = it.grouping.name,
                        symbolPrefix = it.symbolPrefix,
                        rateToBaseMicros = 1_000_000L,
                    )
                }
            )
        }
        if (dao.getAllCategories().isEmpty()) {
            seedDefaultCategoriesAndStreamsInternal()
        }
    }

    suspend fun ensureDefaultCurrenciesAndMasterData() = withContext(Dispatchers.IO) {
        val lastScanned = settings.current().smsLastScannedMillis
        db.withTransaction {
            seedDefaultCurrenciesAndCategoriesIfEmptyInternal()
            dao.closeExpiredActiveTimelines(Dates.todayEpochDay())
            dao.pruneOldImportBatches(System.currentTimeMillis() - 7L * 24L * 3600_000L)
            if (lastScanned > 0L) {
                // INVARIANT: Only prune CONFIRMED/DISMISSED tombstones older than 90 days behind smsLastScannedMillis;
                // never delete PENDING items or tombstones inside the recent SMS scan window.
                dao.pruneOldPendingSmsTombstones(lastScanned - 90L * 24L * 3600_000L)
            }
        }
        pruneUnreferencedReceiptFiles(5L * 60_000L)
    }

    private suspend fun seedDefaultCategoriesAndStreamsInternal() {
        val defaultCats = listOf(
            Category(name = "Food & Dining", emoji = "🍜", colorIndex = 2, isEssential = false, sortOrder = 0),
            Category(name = "Groceries", emoji = "🛒", colorIndex = 3, isEssential = true, sortOrder = 1),
            Category(name = "Bills & Rent", emoji = "🏠", colorIndex = 4, isEssential = true, sortOrder = 2),
            Category(name = "Transport", emoji = "🚕", colorIndex = 5, isEssential = true, sortOrder = 3),
            Category(name = "Shopping", emoji = "🛍️", colorIndex = 1, isEssential = false, sortOrder = 4),
            Category(name = "Health", emoji = "❤️", colorIndex = 6, isEssential = true, sortOrder = 5),
        )
        defaultCats.forEach { dao.insertCategory(it) }

        val defaultStreams = listOf(
            IncomeStream(name = "Primary Salary", emoji = "💼", colorIndex = 3, sortOrder = 0),
            IncomeStream(name = "Freelance & Side", emoji = "🎨", colorIndex = 4, sortOrder = 1),
            IncomeStream(name = "Dividends & Interest", emoji = "📊", colorIndex = 5, sortOrder = 2),
            IncomeStream(name = "Gifts", emoji = "🎁", colorIndex = 1, sortOrder = 3),
        )
        defaultStreams.forEach { dao.insertIncomeStream(it) }
    }

    suspend fun completeQuickSetup(
        userName: String,
        currencySpec: CurrencySpec,
        primaryBankName: String,
        primaryBankBalanceMinor: Long,
        primaryBankLast4: String,
        createPrimaryBank: Boolean = true,
        addCreditCard: Boolean,
        cardName: String,
        cardLimitMinor: Long,
        cardBillingDay: Int,
        cardDueDay: Int,
        cardLast4: String,
        emergencyInitialMinor: Long,
        monthlySpendCapMinor: Long,
        useMonthlyCap: Boolean,
    ) = withContext(Dispatchers.IO) {
        var createdBankId: Long? = null
        var createdCashId: Long? = null
        var didSeed = false
        db.withTransaction {
            seedDefaultCurrenciesAndCategoriesIfEmptyInternal()
            if (dao.getAllAccounts().isNotEmpty()) return@withTransaction
            didSeed = true
            dao.upsertCurrency(
                CurrencyProfile(
                    code = currencySpec.code,
                    name = currencySpec.name,
                    symbol = currencySpec.symbol,
                    minorDigits = currencySpec.minorDigits,
                    groupingStyle = currencySpec.grouping.name,
                    symbolPrefix = currencySpec.symbolPrefix,
                )
            )
            if (createPrimaryBank) {
                val bankId = dao.insertAccount(
                    Account(
                        name = primaryBankName.ifBlank { "Primary Bank" },
                        kind = AccountKind.BANK,
                        emoji = "🏦",
                        colorIndex = 3,
                        last4Digits = primaryBankLast4.filter { it.isDigit() }.takeLast(4),
                        currencyCode = currencySpec.code,
                        openingBalanceMinor = primaryBankBalanceMinor,
                        cachedBalanceMinor = primaryBankBalanceMinor,
                        sortOrder = 0,
                    )
                )
                createdBankId = bankId
            }
            createdCashId = dao.insertAccount(
                Account(
                    name = "Cash Wallet",
                    kind = AccountKind.CASH,
                    emoji = "💵",
                    colorIndex = 5,
                    currencyCode = currencySpec.code,
                    openingBalanceMinor = 0L,
                    cachedBalanceMinor = 0L,
                    sortOrder = if (createPrimaryBank) 1 else 0,
                )
            )
            if (addCreditCard && cardLimitMinor > 0L) {
                dao.insertAccount(
                    Account(
                        name = cardName.ifBlank { "Credit Card" },
                        kind = AccountKind.CREDIT_CARD,
                        emoji = "💳",
                        colorIndex = 1,
                        last4Digits = cardLast4.filter { it.isDigit() }.takeLast(4),
                        currencyCode = currencySpec.code,
                        openingBalanceMinor = 0L,
                        cachedBalanceMinor = 0L,
                        creditLimitMinor = cardLimitMinor,
                        billingDayOfMonth = cardBillingDay.coerceIn(1, 28),
                        dueDayOfMonth = cardDueDay.coerceIn(1, 28),
                        includeInLiquid = false,
                        sortOrder = if (createPrimaryBank) 2 else 1,
                    )
                )
            }
            if (emergencyInitialMinor > 0L) {
                dao.insertVirtualFund(
                    VirtualFund(
                        name = "Emergency Fund",
                        fundType = FundType.EMERGENCY,
                        emoji = "🛡️",
                        colorIndex = 3,
                        currencyCode = currencySpec.code,
                        openingAllocatedMinor = emergencyInitialMinor,
                        allocatedMinor = emergencyInitialMinor,
                        targetRunwayMonths = 6f,
                        sortOrder = 0,
                    )
                )
            }
            balanceReconciler.reconcileAllBalancesInternal()
        }
        settings.setCurrencySpec(currencySpec)
        if (didSeed) {
            settings.setDefaultAccountId(createdBankId ?: createdCashId)
            if (createdBankId != null) {
                settings.markAccountBalanceAdjusted(createdBankId, Dates.todayEpochDay())
            }
        }
        settings.completeOnboarding(userName, hasSample = false, capMinor = monthlySpendCapMinor, useCap = useMonthlyCap)
        onRescheduleReminders()
    }

    suspend fun seedRealisticSampleData(userName: String = "") = withContext(Dispatchers.IO) {
        var primaryBankId = 1L
        var didSeed = false
        db.withTransaction {
            seedDefaultCurrenciesAndCategoriesIfEmptyInternal()
            if (dao.getAllAccounts().isNotEmpty()) return@withTransaction
            didSeed = true
            val today = Dates.todayEpochDay()
            val cats = dao.getAllCategories()
            val streams = dao.getAllIncomeStreams()

            val groceriesCat = cats.firstOrNull { it.name.contains("Grocer", true) }?.id ?: cats.first().id
            val diningCat = cats.firstOrNull { it.name.contains("Food", true) }?.id ?: cats.first().id
            val billsCat = cats.firstOrNull { it.name.contains("Housing", true) }?.id ?: cats.first().id
            val shoppingCat = cats.firstOrNull { it.name.contains("Shopping", true) }?.id ?: cats.first().id
            val subCat = cats.firstOrNull { it.name.contains("Sub", true) }?.id ?: cats.first().id

            val salaryStream = streams.firstOrNull { it.name.contains("Salary", true) }?.id ?: streams.first().id
            val freelanceStream = streams.firstOrNull { it.name.contains("Freelance", true) }?.id ?: streams.first().id
            val divStream = streams.firstOrNull { it.name.contains("Dividend", true) }?.id ?: streams.first().id

            primaryBankId = dao.insertAccount(
                Account(
                    name = "SBI Savings",
                    kind = AccountKind.BANK,
                    emoji = "🏦",
                    colorIndex = 3,
                    last4Digits = "4821",
                    openingBalanceMinor = 2_18_000_00L,
                    isSample = true,
                    sortOrder = 0,
                )
            )
            val upiId = dao.insertAccount(
                Account(
                    name = "UPI Lite",
                    kind = AccountKind.UPI_WALLET,
                    emoji = "⚡",
                    colorIndex = 4,
                    openingBalanceMinor = 3_500_00L,
                    isSample = true,
                    sortOrder = 1,
                )
            )
            val hdfcCardId = dao.insertAccount(
                Account(
                    name = "HDFC Millennia",
                    kind = AccountKind.CREDIT_CARD,
                    emoji = "💳",
                    colorIndex = 1,
                    last4Digits = "9012",
                    openingBalanceMinor = 12_400_00L,
                    creditLimitMinor = 1_50_000_00L,
                    billingDayOfMonth = 18,
                    dueDayOfMonth = 7,
                    includeInLiquid = false,
                    isSample = true,
                    sortOrder = 2,
                )
            )

            val emergFundId = dao.insertVirtualFund(
                VirtualFund(
                    name = "Emergency Fund",
                    fundType = FundType.EMERGENCY,
                    emoji = "🛡️",
                    colorIndex = 3,
                    openingAllocatedMinor = 1_65_000_00L,
                    targetRunwayMonths = 6f,
                    isSample = true,
                    sortOrder = 0,
                )
            )
            val goaFundId = dao.insertVirtualFund(
                VirtualFund(
                    name = "Goa Trip",
                    fundType = FundType.GOAL,
                    emoji = "🏖️",
                    colorIndex = 4,
                    openingAllocatedMinor = 20_000_00L,
                    targetMinor = 30_000_00L,
                    targetEpochDay = today + 60L,
                    isSample = true,
                    sortOrder = 1,
                )
            )
            val laptopFundId = dao.insertVirtualFund(
                VirtualFund(
                    name = "Laptop Upgrade",
                    fundType = FundType.GOAL,
                    emoji = "💻",
                    colorIndex = 1,
                    openingAllocatedMinor = 40_000_00L,
                    targetMinor = 80_000_00L,
                    targetEpochDay = today + 150L,
                    isSample = true,
                    sortOrder = 2,
                )
            )

            // Attach a smart split blueprint to Primary Salary
            val salaryObj = streams.firstOrNull { it.id == salaryStream }
            if (salaryObj != null) {
                dao.updateIncomeStream(
                    salaryObj.copy(
                        splitBlueprintJson = TallyRepository.encodeSplitBlueprint(
                            listOf(
                                SplitAllocationStep(emergFundId, 15),
                                SplitAllocationStep(goaFundId, 5),
                                SplitAllocationStep(laptopFundId, 10),
                            )
                        )
                    )
                )
            }

            val niftyId = dao.insertInvestment(
                Investment(
                    name = "Nifty 50 Index SIP",
                    assetClass = AssetClass.MUTUAL_FUND,
                    emoji = "📈",
                    colorIndex = 3,
                    openingInvestedMinor = 2_10_000_00L,
                    investedPrincipalMinor = 2_20_000_00L,
                    isSample = true,
                    sortOrder = 0,
                )
            )
            val goldId = dao.insertInvestment(
                Investment(
                    name = "Sovereign Gold",
                    assetClass = AssetClass.GOLD,
                    emoji = "🪙",
                    colorIndex = 5,
                    openingInvestedMinor = 72_000_00L,
                    investedPrincipalMinor = 72_000_00L,
                    isSample = true,
                    sortOrder = 1,
                )
            )

            val amanId = dao.insertPerson(
                Person(
                    name = "Aman",
                    emoji = "🤝",
                    colorIndex = 3,
                    openingNetMinor = 0L,
                    isSample = true,
                )
            )

            dao.insertEmiLoan(
                EmiLoan(
                    title = "Monitor No-Cost EMI",
                    kind = "CARD_EMI",
                    linkedCardAccountId = hdfcCardId,
                    emoji = "🖥️",
                    colorIndex = 1,
                    principalMinor = 18_000_00L,
                    remainingPrincipalMinor = 9_000_00L,
                    monthlyInstallmentMinor = 3_000_00L,
                    totalMonths = 6,
                    initialPaidMonths = 3,
                    paidMonths = 3,
                    billingDayOfMonth = 18,
                    nextDueEpochDay = today + 14L,
                    categoryId = shoppingCat,
                    isSample = true,
                )
            )

            // Sample historical & recent entries
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.INCOME,
                    amountMinor = 65_000_00L,
                    baseAmountMinor = 65_000_00L,
                    title = "Monthly Salary Credit",
                    merchantOrPerson = "Employer Payroll",
                    epochDay = today - 3L,
                    timeMinutes = 615,
                    accountId = primaryBankId,
                    incomeStreamId = salaryStream,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.INCOME,
                    amountMinor = 18_500_00L,
                    baseAmountMinor = 18_500_00L,
                    title = "UI Design Sprint Payout",
                    merchantOrPerson = "Client Studio",
                    epochDay = today - 9L,
                    timeMinutes = 920,
                    accountId = primaryBankId,
                    incomeStreamId = freelanceStream,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.INCOME,
                    amountMinor = 5_000_00L,
                    baseAmountMinor = 5_000_00L,
                    title = "Quarterly Stock Dividends",
                    merchantOrPerson = "NSE Direct",
                    epochDay = today - 15L,
                    accountId = primaryBankId,
                    incomeStreamId = divStream,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.EXPENSE,
                    amountMinor = 15_500_00L,
                    baseAmountMinor = 15_500_00L,
                    title = "Apartment Rent & Wi-Fi",
                    merchantOrPerson = "Landlord",
                    epochDay = today - 2L,
                    accountId = primaryBankId,
                    categoryId = billsCat,
                    worthItTag = WorthItTag.WORTH_IT,
                    isSample = true,
                ),
                items = listOf(
                    EntryLineItem(title = "Monthly Rent", amountMinor = 14_500_00L, sortOrder = 0),
                    EntryLineItem(title = "Fiber Broadband", amountMinor = 1_000_00L, sortOrder = 1),
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.INVEST_BUY,
                    amountMinor = 10_000_00L,
                    baseAmountMinor = 10_000_00L,
                    title = "Monthly Nifty 50 SIP",
                    merchantOrPerson = "Zerodha Coin",
                    epochDay = today - 2L,
                    accountId = primaryBankId,
                    investmentId = niftyId,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.FUND_ALLOCATION,
                    amountMinor = 15_000_00L,
                    baseAmountMinor = 15_000_00L,
                    title = "Monthly Safety Buffer Top-up",
                    epochDay = today - 2L,
                    virtualFundId = emergFundId,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.EXPENSE,
                    amountMinor = 2_350_00L,
                    baseAmountMinor = 2_350_00L,
                    title = "Supermarket Run",
                    merchantOrPerson = "D-Mart",
                    epochDay = today - 1L,
                    timeMinutes = 1140,
                    accountId = upiId,
                    categoryId = groceriesCat,
                    worthItTag = WorthItTag.WORTH_IT,
                    isSample = true,
                ),
                items = listOf(
                    EntryLineItem(title = "Coffee beans", amountMinor = 650_00L, sortOrder = 0),
                    EntryLineItem(title = "Rolled oats", amountMinor = 290_00L, sortOrder = 1),
                    EntryLineItem(title = "Household supplies", amountMinor = 1_410_00L, sortOrder = 2),
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.EXPENSE,
                    amountMinor = 1_200_00L,
                    baseAmountMinor = 1_200_00L,
                    title = "Dinner w/ Aman",
                    merchantOrPerson = "Truffles",
                    epochDay = today,
                    timeMinutes = 1230,
                    accountId = hdfcCardId,
                    categoryId = diningCat,
                    personId = amanId,
                    splitRecoverableMinor = 600_00L,
                    worthItTag = WorthItTag.WORTH_IT,
                    isSample = true,
                )
            )
            insertSampleEntryInternal(
                LedgerEntry(
                    type = EntryType.EXPENSE,
                    amountMinor = 1_499_00L,
                    baseAmountMinor = 1_499_00L,
                    title = "Sony Headphone Earpads",
                    merchantOrPerson = "Amazon",
                    note = "1-year replacement warranty included",
                    referenceId = "408-9918201",
                    epochDay = today,
                    timeMinutes = 980,
                    accountId = hdfcCardId,
                    categoryId = shoppingCat,
                    pinned = true,
                    worthItTag = WorthItTag.WORTH_IT,
                    isSample = true,
                )
            )

            dao.insertRecurringRule(
                RecurringRule(
                    title = "Nifty 50 Index SIP",
                    entryType = EntryType.INVEST_BUY,
                    amountMinor = 10_000_00L,
                    frequency = "MONTHLY",
                    nextEpochDay = today + 5L,
                    accountId = primaryBankId,
                    investmentId = niftyId,
                    isSample = true,
                )
            )
            dao.insertRecurringRule(
                RecurringRule(
                    title = "YouTube Premium Family",
                    entryType = EntryType.EXPENSE,
                    amountMinor = 299_00L,
                    frequency = "MONTHLY",
                    nextEpochDay = today + 8L,
                    accountId = hdfcCardId,
                    categoryId = subCat,
                    isSample = true,
                )
            )

            balanceReconciler.reconcileAllBalancesInternal()
        }
        if (didSeed) {
            settings.setDefaultAccountId(primaryBankId)
        }
        settings.completeOnboarding(userName, hasSample = true, capMinor = 30_000_00L, useCap = true)
        onRescheduleReminders()
    }

    private suspend fun insertSampleEntryInternal(entry: LedgerEntry, items: List<EntryLineItem> = emptyList()) {
        val withSearch = entry.copy(searchableText = TallyRepository.buildSearchableText(entry, items))
        val id = dao.insertEntry(withSearch)
        if (items.isNotEmpty()) {
            dao.insertLineItems(items.mapIndexed { idx, li -> li.copy(id = 0, entryId = id, sortOrder = idx) })
        }
    }

    /**
     * Wipes ALL records (including any user edits made while exploring Sample Mode),
     * deletes any attached receipt images, re-seeds default categories & income streams,
     * and returns the app to the brand-new First-Launch Setup screen.
     */
    suspend fun resetToFreshSetup() = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.clearAllPendingSmsItems()
            dao.clearAllEntries()
            dao.clearAllImportBatches()
            dao.clearAllRecurringRules()
            dao.clearAllEmiLoans()
            dao.clearAllPeople()
            dao.clearAllInvestments()
            dao.clearAllVirtualFunds()
            dao.clearAllAccounts()
            dao.clearAllIncomeStreams()
            dao.clearAllCategories()
            dao.clearAllTimelines()
            seedDefaultCategoriesAndStreamsInternal()
        }
        ReceiptStorage.receiptsDir(appContext).listFiles()?.forEach { runCatching { it.delete() } }
        com.lokesh.tally.util.StatementDraftStorage.clearAllDrafts(appContext)
        onRescheduleReminders()
        settings.resetOnboardingForFreshStart()
    }
}
