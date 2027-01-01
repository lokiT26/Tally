package com.lokesh.tally.data

import androidx.room.*

object AccountKind {
    const val BANK = "BANK"
    const val UPI_WALLET = "UPI_WALLET"
    const val CASH = "CASH"
    const val CREDIT_CARD = "CREDIT_CARD"

    fun isLiquid(kind: String): Boolean = kind != CREDIT_CARD
}

object FundType {
    const val EMERGENCY = "EMERGENCY"
    const val GOAL = "GOAL"
    const val SINKING = "SINKING"
}

object AssetClass {
    const val MUTUAL_FUND = "MUTUAL_FUND"
    const val STOCKS = "STOCKS"
    const val GOLD = "GOLD"
    const val FD_PPF = "FD_PPF"
    const val CRYPTO = "CRYPTO"
    const val REAL_ESTATE = "REAL_ESTATE"
    const val OTHER = "OTHER"

    val all = listOf(MUTUAL_FUND, STOCKS, GOLD, FD_PPF, CRYPTO, REAL_ESTATE, OTHER)

    fun label(c: String): String = when (c) {
        MUTUAL_FUND -> "Mutual Fund / SIP"
        STOCKS -> "Stocks / Equity"
        GOLD -> "Gold / SGB"
        FD_PPF -> "FD / PPF / Debt"
        CRYPTO -> "Crypto"
        REAL_ESTATE -> "Real Estate"
        else -> "Other Asset"
    }

    fun defaultEmoji(c: String): String = when (c) {
        MUTUAL_FUND -> "📈"
        STOCKS -> "📊"
        GOLD -> "🪙"
        FD_PPF -> "🏛️"
        CRYPTO -> "⚡"
        REAL_ESTATE -> "🏠"
        else -> "💎"
    }
}

object EntryType {
    const val EXPENSE = "EXPENSE"
    const val INCOME = "INCOME"
    const val ACCOUNT_TRANSFER = "ACCOUNT_TRANSFER"
    const val CARD_BILL_PAYMENT = "CARD_BILL_PAYMENT"
    const val FUND_ALLOCATION = "FUND_ALLOCATION"
    const val FUND_RELEASE = "FUND_RELEASE"
    const val INVEST_BUY = "INVEST_BUY"
    const val INVEST_SELL = "INVEST_SELL"
    const val IOU_LEND = "IOU_LEND"
    const val IOU_BORROW = "IOU_BORROW"
    const val IOU_SETTLE_IN = "IOU_SETTLE_IN"   // They pay you back
    const val IOU_SETTLE_OUT = "IOU_SETTLE_OUT" // You pay them back
    const val LOAN_EMI_PAYMENT = "LOAN_EMI_PAYMENT"

    fun humanLabel(type: String): String = when (type) {
        EXPENSE -> "Expense"
        INCOME -> "Income"
        ACCOUNT_TRANSFER -> "Account Transfer"
        CARD_BILL_PAYMENT -> "Card Bill Paid"
        FUND_ALLOCATION -> "Moved to Fund"
        FUND_RELEASE -> "Released from Fund"
        INVEST_BUY -> "Invested"
        INVEST_SELL -> "Investment Withdrawal"
        IOU_LEND -> "Lent to"
        IOU_BORROW -> "I Borrowed"
        IOU_SETTLE_IN -> "Got Paid Back"
        IOU_SETTLE_OUT -> "I Repaid"
        LOAN_EMI_PAYMENT -> "EMI Installment"
        else -> type
    }
}

object WorthItTag {
    const val NEUTRAL = 0
    const val WORTH_IT = 1
    const val IMPULSE = 2
}

@Entity(tableName = "currencies")
data class CurrencyProfile(
    @PrimaryKey val code: String,
    val name: String,
    val symbol: String,
    val minorDigits: Int = 2,
    val groupingStyle: String = "INDIAN",
    val symbolPrefix: Boolean = true,
    /** Exchange rate to base currency in micros (1_000_000L == 1.0). */
    val rateToBaseMicros: Long = 1_000_000L,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "accounts",
    indices = [
        Index(value = ["kind", "archived"]),
        Index(value = ["last4Digits"]),
    ]
)
data class Account(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** BANK, UPI_WALLET, CASH, CREDIT_CARD */
    val kind: String = AccountKind.BANK,
    val emoji: String = "🏦",
    val colorIndex: Int = 3,
    val last4Digits: String = "",
    val currencyCode: String = "INR",
    /**
     * For BANK / UPI_WALLET / CASH: starting cash balance before ledger entries.
     * For CREDIT_CARD: starting unpaid card balance owed before ledger entries
     * (`> 0L` = unpaid balance owed, `< 0L` = positive credit surplus in user's favor, e.g. `-1200_00L` = `+₹1,200` card credit).
     */
    val openingBalanceMinor: Long = 0L,
    /**
     * Deterministically maintained balance:
     * - Liquid accounts: cash currently available.
     * - Credit Cards: current unpaid balance owed (`> 0L`) or positive credit surplus (`< 0L`, excluding unbilled future EMI principal).
     */
    val cachedBalanceMinor: Long = 0L,
    /** Credit Card total limit in minor units (0 for non-cards). */
    val creditLimitMinor: Long = 0L,
    /** Credit Card monthly statement generation day (1..28). */
    val billingDayOfMonth: Int? = null,
    /** Credit Card monthly payment due day (1..28). */
    val dueDayOfMonth: Int? = null,
    val includeInLiquid: Boolean = true,
    val reminderEnabled: Boolean = true,
    val isSample: Boolean = false,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "virtual_funds",
    indices = [Index(value = ["fundType", "archived"])]
)
data class VirtualFund(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** EMERGENCY, GOAL, SINKING */
    val fundType: String = FundType.GOAL,
    val emoji: String = "🎯",
    val colorIndex: Int = 3,
    val currencyCode: String = "INR",
    val openingAllocatedMinor: Long = 0L,
    val allocatedMinor: Long = 0L,
    val targetMinor: Long? = null,
    val targetEpochDay: Long? = null,
    val targetRunwayMonths: Float = 6f,
    val notes: String = "",
    val isSample: Boolean = false,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "investments",
    indices = [Index(value = ["assetClass", "archived"])]
)
data class Investment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val assetClass: String = AssetClass.MUTUAL_FUND,
    val emoji: String = "📈",
    val colorIndex: Int = 3,
    val currencyCode: String = "INR",
    val openingInvestedMinor: Long = 0L,
    val investedPrincipalMinor: Long = 0L,
    val notes: String = "",
    val isSample: Boolean = false,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "income_streams")
data class IncomeStream(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val emoji: String = "💼",
    val colorIndex: Int = 3,
    /** JSON array of {"fundId": Long, "percent": Int} for 1-tap income fund allocation. */
    val splitBlueprintJson: String = "",
    val isSample: Boolean = false,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "categories")
data class Category(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val emoji: String = "🍜",
    val colorIndex: Int = 2,
    /** Powers automatic Emergency Fund Runway & Needs-vs-Wants insights. */
    val isEssential: Boolean = true,
    val monthlyBudgetMinor: Long? = null,
    val isSample: Boolean = false,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "people")
data class Person(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val emoji: String = "🤝",
    val colorIndex: Int = 4,
    /** > 0 means they owe you; < 0 means you owe them. */
    val openingNetMinor: Long = 0L,
    val netBalanceMinor: Long = 0L,
    val phoneOrHandle: String = "",
    val notes: String = "",
    val isSample: Boolean = false,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "emi_loans",
    foreignKeys = [
        ForeignKey(
            entity = Account::class,
            parentColumns = ["id"],
            childColumns = ["linkedCardAccountId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = Category::class,
            parentColumns = ["id"],
            childColumns = ["categoryId"],
            onDelete = ForeignKey.SET_NULL
        ),
    ],
    indices = [
        Index(value = ["linkedCardAccountId"]),
        Index(value = ["categoryId"]),
        Index(value = ["active", "nextDueEpochDay"]),
    ]
)
data class EmiLoan(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    /** CARD_EMI or STANDALONE_LOAN */
    val kind: String = "CARD_EMI",
    val linkedCardAccountId: Long? = null,
    val emoji: String = "📆",
    val colorIndex: Int = 1,
    val currencyCode: String = "INR",
    val principalMinor: Long,
    val interestOrFeeMinor: Long = 0L,
    val remainingPrincipalMinor: Long,
    val monthlyInstallmentMinor: Long,
    val totalMonths: Int,
    val initialPaidMonths: Int = 0,
    val paidMonths: Int = 0,
    val billingDayOfMonth: Int = 5,
    val nextDueEpochDay: Long,
    val categoryId: Long? = null,
    val notes: String = "",
    val isSample: Boolean = false,
    val active: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "import_batches")
data class ImportBatch(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val source: String = "BATCH_IMPORT",
    val summary: String = "",
    val entryCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "timeline_events",
    indices = [
        Index(value = ["isActive", "archived"]),
        Index(value = ["startEpochDay"]),
    ]
)
data class TimelineEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val emoji: String = "🧳",
    val colorIndex: Int = 3,
    val startEpochDay: Long,
    /** Null means open-ended ("Until I end it") when [isActive] is true. */
    val endEpochDay: Long? = null,
    val isActive: Boolean = false,
    val isSample: Boolean = false,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ledger_entries",
    foreignKeys = [
        ForeignKey(entity = Account::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Account::class, parentColumns = ["id"], childColumns = ["targetAccountId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Category::class, parentColumns = ["id"], childColumns = ["categoryId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = IncomeStream::class, parentColumns = ["id"], childColumns = ["incomeStreamId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = VirtualFund::class, parentColumns = ["id"], childColumns = ["virtualFundId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Investment::class, parentColumns = ["id"], childColumns = ["investmentId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Person::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = EmiLoan::class, parentColumns = ["id"], childColumns = ["emiLoanId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = TimelineEvent::class, parentColumns = ["id"], childColumns = ["timelineId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = ImportBatch::class, parentColumns = ["id"], childColumns = ["importBatchId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [
        Index(value = ["epochDay", "createdAt"]),
        Index(value = ["type", "epochDay"]),
        Index(value = ["accountId", "epochDay"]),
        Index(value = ["targetAccountId", "epochDay"]),
        Index(value = ["categoryId", "epochDay"]),
        Index(value = ["incomeStreamId", "epochDay"]),
        Index(value = ["virtualFundId"]),
        Index(value = ["investmentId"]),
        Index(value = ["personId"]),
        Index(value = ["emiLoanId"]),
        Index(value = ["amountMinor"]),
        Index(value = ["pinned", "epochDay"]),
        Index(value = ["importBatchId"]),
        Index(value = ["referenceId"]),
        Index(value = ["timelineId"]),
    ]
)
data class LedgerEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String = EntryType.EXPENSE,
    val amountMinor: Long,
    val currencyCode: String = "INR",
    /** 1_000_000L == 1.000000 exchange rate snapshot at entry time. */
    val fxRateMicros: Long = 1_000_000L,
    /** Pre-computed base-currency minor units for O(1) SQLite aggregations across currencies. */
    val baseAmountMinor: Long = amountMinor,
    val title: String,
    val merchantOrPerson: String = "",
    val note: String = "",
    val referenceId: String = "",
    /** Original bank/UPI/card SMS (Sender + raw body) for SMS-confirmed entries; empty for manual entries. */
    val rawSms: String = "",
    val epochDay: Long,
    val timeMinutes: Int? = null,
    val accountId: Long? = null,
    val targetAccountId: Long? = null,
    val categoryId: Long? = null,
    val incomeStreamId: Long? = null,
    val virtualFundId: Long? = null,
    val investmentId: Long? = null,
    val personId: Long? = null,
    val emiLoanId: Long? = null,
    val timelineId: Long? = null,
    /** Portion of an EXPENSE owed back by [personId]; personal expense = baseAmountMinor - splitRecoverableMinor. */
    val splitRecoverableMinor: Long = 0L,
    /** 0 = neutral, 1 = worth it, 2 = impulse */
    val worthItTag: Int = WorthItTag.NEUTRAL,
    /** Warranty / Important milestone pin. */
    val pinned: Boolean = false,
    /** Relative file name inside filesDir/receipts/ (compressed ~80 KB WebP). */
    val attachmentPath: String? = null,
    /** Pre-normalized lowercase searchable index combining title, merchant, note, ref, and line-items. */
    val searchableText: String = "",
    val importBatchId: Long? = null,
    val isSample: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** True personal expense after deducting any portion owed back by a friend/split. */
    val personalExpenseMinor: Long
        get() = (baseAmountMinor - splitRecoverableMinor).coerceAtLeast(0L)
}

@Entity(
    tableName = "entry_line_items",
    foreignKeys = [
        ForeignKey(
            entity = LedgerEntry::class,
            parentColumns = ["id"],
            childColumns = ["entryId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["entryId"])]
)
data class EntryLineItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val entryId: Long = 0,
    val title: String,
    val amountMinor: Long = 0L,
    val sortOrder: Int = 0,
)

@Entity(
    tableName = "entry_splits",
    foreignKeys = [
        ForeignKey(
            entity = LedgerEntry::class,
            parentColumns = ["id"],
            childColumns = ["entryId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = Person::class,
            parentColumns = ["id"],
            childColumns = ["personId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["entryId"]),
        Index(value = ["personId"]),
    ]
)
data class EntrySplit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val entryId: Long = 0,
    val personId: Long,
    val amountMinor: Long,
)

data class SplitDraftInput(
    val personId: Long?,
    val newPersonName: String = "",
    val amountMinor: Long,
)

@Entity(
    tableName = "recurring_rules",
    foreignKeys = [
        ForeignKey(entity = Account::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Account::class, parentColumns = ["id"], childColumns = ["targetAccountId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Category::class, parentColumns = ["id"], childColumns = ["categoryId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = IncomeStream::class, parentColumns = ["id"], childColumns = ["incomeStreamId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = Investment::class, parentColumns = ["id"], childColumns = ["investmentId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(entity = VirtualFund::class, parentColumns = ["id"], childColumns = ["virtualFundId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [
        Index(value = ["active", "nextEpochDay"]),
        Index(value = ["accountId"]),
        Index(value = ["targetAccountId"]),
        Index(value = ["categoryId"]),
        Index(value = ["incomeStreamId"]),
        Index(value = ["investmentId"]),
        Index(value = ["virtualFundId"]),
    ]
)
data class RecurringRule(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    /** EXPENSE, INCOME, INVEST_BUY, CARD_BILL_PAYMENT */
    val entryType: String = EntryType.EXPENSE,
    val amountMinor: Long,
    val currencyCode: String = "INR",
    /** DAILY, WEEKLY, MONTHLY, YEARLY */
    val frequency: String = "MONTHLY",
    val nextEpochDay: Long,
    /** Minutes from midnight for notification, e.g. 540 = 9:00 AM. */
    val reminderMinutes: Int? = 540,
    val accountId: Long? = null,
    val targetAccountId: Long? = null,
    val categoryId: Long? = null,
    val incomeStreamId: Long? = null,
    val investmentId: Long? = null,
    val virtualFundId: Long? = null,
    val notes: String = "",
    val isSample: Boolean = false,
    val active: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
)

object PendingSmsStatus {
    const val PENDING = "PENDING"
    const val CONFIRMED = "CONFIRMED"
    const val DISMISSED = "DISMISSED"
}

/**
 * Isolated staging table for detected future bank/card/UPI SMS alerts.
 * Real ledger entries & account balances are NEVER modified until the user explicitly confirms an item.
 */
@Entity(
    tableName = "pending_sms_items",
    indices = [
        Index(value = ["externalKey"], unique = true),
        Index(value = ["status", "smsTimestampMillis"]),
        Index(value = ["referenceId"]),
    ]
)
data class PendingSmsItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val externalKey: String,
    val sender: String,
    val rawBody: String,
    val smsTimestampMillis: Long,
    val epochDay: Long,
    /** EXPENSE, LOAN_EMI_PAYMENT, INCOME, ACCOUNT_TRANSFER, CARD_BILL_PAYMENT, IOU_LEND, IOU_BORROW, IOU_SETTLE_IN, IOU_SETTLE_OUT, INVEST_BUY, INVEST_SELL */
    val detectedType: String = EntryType.EXPENSE,
    val amountMinor: Long,
    val accountLast4: String = "",
    val targetAccountLast4: String = "",
    val isCreditCardHint: Boolean = false,
    val matchedAccountId: Long? = null,
    val matchedTargetAccountId: Long? = null,
    val suggestedTitle: String,
    val merchant: String = "",
    val referenceId: String = "",
    val suggestedCategoryId: Long? = null,
    val suggestedStreamId: Long? = null,
    val suggestedInvestmentId: Long? = null,
    val suggestedEmiLoanId: Long? = null,
    val suggestedPersonId: Long? = null,
    val suggestedTimelineId: Long? = null,
    /** Trailing `Avl Bal` reported by bank SMS on liquid accounts (never applied automatically). */
    val reportedAvlBalanceMinor: Long? = null,
    /** Trailing `Avl Limit` reported by credit card SMS (informational). */
    val reportedAvlLimitMinor: Long? = null,
    /** ISO currency code detected in SMS (e.g. "INR", "USD", "EUR"). When different from user's base currency and no base amount is present, Confirm is disabled until user edits amount. */
    val detectedCurrencyCode: String = "",
    /** Human-readable foreign currency token when applicable (e.g. "USD 20.00" or "USD 100.00"). */
    val foreignAmountDisplay: String = "",
    /** PENDING, CONFIRMED, or DISMISSED (kept as lightweight tombstones to prevent re-staging). */
    val status: String = PendingSmsStatus.PENDING,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun requiresManualCurrencyConversion(baseCurrencyCode: String): Boolean {
        return detectedCurrencyCode.isNotBlank() &&
            !detectedCurrencyCode.equals(baseCurrencyCode, ignoreCase = true)
    }
}

data class EntryWithItems(
    @Embedded val entry: LedgerEntry,
    @Relation(parentColumn = "id", entityColumn = "entryId")
    val items: List<EntryLineItem> = emptyList(),
    @Relation(parentColumn = "id", entityColumn = "entryId")
    val splits: List<EntrySplit> = emptyList(),
)

data class EntryBalanceProjection(
    val id: Long,
    val type: String,
    val baseAmountMinor: Long,
    val accountId: Long?,
    val targetAccountId: Long?,
    val virtualFundId: Long?,
    val investmentId: Long?,
    val personId: Long?,
    val splitRecoverableMinor: Long,
    val emiLoanId: Long?,
)

data class SplitAllocationStep(
    val fundId: Long,
    val percent: Int,
)

data class CreditCardCycleSummary(
    val account: Account,
    val statementDueMinor: Long,
    val unbilledMinor: Long,
    val activeEmiBlockedMinor: Long,
    val activeEmiCount: Int,
    val availableLimitMinor: Long,
    val utilizationPercent: Float,
    val lastStatementEpochDay: Long?,
    val nextDueEpochDay: Long?,
    val daysUntilDue: Long?,
    val creditSurplusMinor: Long = 0L,
)

data class DatabaseHealthReport(
    val verifiedOk: Boolean,
    val entryCount: Int,
    val lineItemCount: Int,
    val accountCount: Int,
    val fundCount: Int,
    val investmentCount: Int,
    val receiptPhotoCount: Int,
    val receiptBytes: Long,
    val dbSizeBytes: Long,
    val schemaVersion: Int = 1,
    val checkedAtMillis: Long = System.currentTimeMillis(),
    val isIntegrityChecked: Boolean = true,
)
