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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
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

data class SmsBatchConfirmResult(
    val batchId: Long,
    val confirmedPendingIds: List<Long>,
    val openingBalanceAdjustments: Map<Long, Long> = emptyMap(),
    val committedEntries: List<LedgerEntry> = emptyList(),
)

data class IncomeSplitSelectionItem(
    val incomeEntryId: Long,
    val incomeTitle: String,
    val epochDay: Long,
    val fundId: Long,
    val percent: Int,
    val amountMinor: Long,
)

data class VaultRemovalResult(
    val keptHistory: Boolean,
    val deletedLinkedEmiEntryIds: List<Long> = emptyList(),
)

class TallyRepository private constructor(val appContext: Context) {
    val db: TallyDatabase = TallyDatabase.getInstance(appContext)
    val dao: TallyDao = db.dao()
    val settings: SettingsStore = SettingsStore(appContext)
    private val balanceReconciler = BalanceReconciler(appContext, db, dao)
    private val sampleDataSeeder = SampleDataSeeder(
        appContext = appContext,
        db = db,
        dao = dao,
        settings = settings,
        balanceReconciler = balanceReconciler,
        pruneUnreferencedReceiptFiles = { minAge -> pruneUnreferencedReceiptFilesInternal(minAge) },
        onRescheduleReminders = { TallyReminders.rescheduleAll(appContext, this@TallyRepository) },
    )
    private val backupRestoreManager = BackupRestoreManager(
        appContext = appContext,
        db = db,
        dao = dao,
        settings = settings,
        balanceReconciler = balanceReconciler,
        sampleDataSeeder = sampleDataSeeder,
        pruneUnreferencedReceiptFiles = { minAge -> pruneUnreferencedReceiptFilesInternal(minAge) },
        onRescheduleReminders = { TallyReminders.rescheduleAll(appContext, this@TallyRepository) },
    )
    private val smsStagingCoordinator = SmsStagingCoordinator(
        appContext = appContext,
        db = db,
        dao = dao,
        settings = settings,
        balanceReconciler = balanceReconciler,
        onRescheduleCardAlertsIfAffected = { affectedIds ->
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds.filterNotNull().toSet())
        },
    )
    private val statementCommitCoordinator = StatementCommitCoordinator(
        appContext = appContext,
        db = db,
        dao = dao,
        settings = settings,
        balanceReconciler = balanceReconciler,
        onUpdatePendingSmsStatusInChunks = { ids, status ->
            smsStagingCoordinator.updatePendingSmsStatusInChunks(ids, status)
        },
        onRescheduleCardAlertsIfAffected = { affectedIds ->
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds)
        },
    )
    private val startupMaintenanceMutex = Mutex()
    @Volatile private var startupMaintenanceDone = false

    val currencies = dao.observeCurrencies()
    val accounts = dao.observeAccounts()
    val virtualFunds = dao.observeVirtualFunds()
    val investments = dao.observeInvestments()
    val incomeStreams = dao.observeIncomeStreams()
    val categories = dao.observeCategories()
    val people = dao.observePeople()
    val emiLoans = dao.observeEmiLoans()
    val entriesWithItems: Flow<List<EntryWithItems>> = combine(
        dao.observeAllEntriesOrdered(),
        dao.observeAllLineItems(),
        dao.observeAllEntrySplits(),
    ) { entries, lineItems, splits ->
        combineEntriesWithChildren(entries, lineItems, splits)
    }.flowOn(Dispatchers.Default)
    val recurringRules = dao.observeRecurringRules()
    val pendingSmsItems = dao.observePendingSmsItems()
    val timelines = dao.observeTimelines()

    suspend fun runStartupMaintenanceOnce() = withContext(Dispatchers.IO) {
        if (startupMaintenanceDone) return@withContext
        startupMaintenanceMutex.withLock {
            if (startupMaintenanceDone) return@withLock
            ensureDefaultCurrenciesAndMasterData()
            cleanupOrphanStatementCreatedAccounts()
            TallyReminders.rescheduleAll(appContext, this@TallyRepository)
            startupMaintenanceDone = true
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: TallyRepository? = null

        fun getInstance(context: Context): TallyRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: TallyRepository(context.applicationContext).also { INSTANCE = it }
            }
        }

        fun splitSourceRef(incomeEntryId: Long): String = "split_src:$incomeEntryId"

        internal fun combineEntriesWithChildren(
            entries: List<LedgerEntry>,
            lineItems: List<EntryLineItem>,
            splits: List<EntrySplit>,
        ): List<EntryWithItems> {
            val itemsByEntry = if (lineItems.isEmpty()) emptyMap() else lineItems.groupBy { it.entryId }
            val splitsByEntry = if (splits.isEmpty()) emptyMap() else splits.groupBy { it.entryId }
            return entries.map { entry ->
                EntryWithItems(
                    entry = entry,
                    items = itemsByEntry[entry.id].orEmpty(),
                    splits = splitsByEntry[entry.id].orEmpty(),
                )
            }
        }

        internal fun computeNextReminderEpochDay(
            currentNextEpochDay: Long,
            frequency: String,
            todayEpochDay: Long = Dates.todayEpochDay(),
        ): Long {
            var next = Dates.nextRecurringDay(currentNextEpochDay, frequency)
            val minVisible = todayEpochDay - 2L
            while (next < minVisible) {
                next = Dates.nextRecurringDay(next, frequency)
            }
            return next
        }

        fun buildSearchableText(
            entry: LedgerEntry,
            items: List<EntryLineItem>,
        ): String {
            val sb = StringBuilder(128)
            sb.append(entry.title.lowercase(Locale.ROOT)).append(' ')
            if (entry.merchantOrPerson.isNotBlank()) sb.append(entry.merchantOrPerson.lowercase(Locale.ROOT)).append(' ')
            if (entry.note.isNotBlank()) sb.append(entry.note.lowercase(Locale.ROOT)).append(' ')
            if (entry.referenceId.isNotBlank()) sb.append(entry.referenceId.lowercase(Locale.ROOT)).append(' ')
            if (entry.rawSms.isNotBlank()) {
                val smsTokens = IndianSmsEngine.extractSearchTokensFromRawSms(
                    rawSmsOrBody = entry.rawSms,
                    isDebit = entry.type != EntryType.INCOME,
                )
                if (smsTokens.isNotBlank()) sb.append(smsTokens).append(' ')
            }
            items.forEach { li ->
                if (li.title.isNotBlank()) sb.append(li.title.lowercase(Locale.ROOT)).append(' ')
            }
            return sb.toString().trim()
        }

        private val blueprintItemRegex = Regex("""\{\s*"fundId"\s*:\s*(\d+)\s*,\s*"percent"\s*:\s*(\d+)\s*\}""")

        fun parseSplitBlueprint(json: String): List<SplitAllocationStep> {
            if (json.isBlank()) return emptyList()
            return blueprintItemRegex.findAll(json).mapNotNull { m ->
                val fid = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val pct = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                if (fid > 0L && pct in 1..100) SplitAllocationStep(fid, pct) else null
            }.toList()
        }

        fun encodeSplitBlueprint(steps: List<SplitAllocationStep>): String {
            val valid = steps.filter { it.fundId > 0L && it.percent in 1..100 }
            if (valid.isEmpty()) return ""
            return valid.joinToString(prefix = "[", postfix = "]", separator = ",") {
                """{"fundId":${it.fundId},"percent":${it.percent}}"""
            }
        }

        fun computeCreditCardSummary(
            card: Account,
            allEntries: List<LedgerEntry>,
            activeEmis: List<EmiLoan>,
            todayEpochDay: Long = Dates.todayEpochDay(),
        ): CreditCardCycleSummary {
            val cardEmis = activeEmis.filter { it.active && it.kind == "CARD_EMI" && it.linkedCardAccountId == card.id }
            val emiBlocked = cardEmis.sumOf { it.remainingPrincipalMinor.coerceAtLeast(0L) }
            val rawBal = card.cachedBalanceMinor
            val creditSurplus = (-rawBal).coerceAtLeast(0L)
            val totalOwed = rawBal.coerceAtLeast(0L)

            val billingDay = card.billingDayOfMonth
            val dueDay = card.dueDayOfMonth
            val refDate = java.time.LocalDate.ofEpochDay(todayEpochDay)

            val lastStmtDay = billingDay?.let { Dates.lastStatementEpochDay(it, refDate) }

            val (statementDue, unbilled) = if (creditSurplus > 0L) {
                0L to 0L
            } else if (lastStmtDay == null) {
                totalOwed to 0L
            } else {
                // Charges posted after lastStatementDay are unbilled; payments since lastStatementDay reduce statement due first.
                var unbilledCharges = 0L
                for (e in allEntries) {
                    if (e.epochDay > lastStmtDay) {
                        when (e.type) {
                            EntryType.EXPENSE, EntryType.LOAN_EMI_PAYMENT, EntryType.INVEST_BUY, EntryType.IOU_LEND, EntryType.IOU_SETTLE_OUT -> {
                                if (e.accountId == card.id) unbilledCharges += e.baseAmountMinor
                            }
                            EntryType.INCOME -> {
                                // Credit Card refunds, reversals, fuel surcharge waivers & card cashback reduce unbilled/owed balance!
                                if (e.accountId == card.id) unbilledCharges -= e.baseAmountMinor
                            }
                            EntryType.ACCOUNT_TRANSFER -> {
                                if (e.accountId == card.id) unbilledCharges += e.baseAmountMinor
                                if (e.targetAccountId == card.id) unbilledCharges -= e.baseAmountMinor
                            }
                        }
                    }
                }
                val cappedUnbilled = unbilledCharges.coerceIn(0L, totalOwed)
                val stmtDue = (totalOwed - cappedUnbilled).coerceAtLeast(0L)
                stmtDue to cappedUnbilled
            }

            val nextDueDay = when {
                dueDay == null -> null
                lastStmtDay != null -> {
                    val currentStmtDueDay = Dates.statementDueDateEpochDay(lastStmtDay, dueDay)
                    if (statementDue > 0L) {
                        // Keep anchored to this unpaid statement's due date even after dueDay passes (Overdue!)
                        currentStmtDueDay
                    } else {
                        // Current statement is settled (₹0 due); any unbilled swipes belong to next statement's due date
                        val safeBillDay = (billingDay ?: 1).coerceIn(1, 28)
                        val nextStmtDay = java.time.YearMonth.from(java.time.LocalDate.ofEpochDay(lastStmtDay))
                            .plusMonths(1)
                            .atDay(safeBillDay)
                            .toEpochDay()
                        Dates.statementDueDateEpochDay(nextStmtDay, dueDay)
                    }
                }
                else -> Dates.nextDueDateEpochDay(dueDay, refDate)
            }
            val daysUntilDue = nextDueDay?.let { Dates.daysUntil(it, todayEpochDay) }

            val limit = card.creditLimitMinor.coerceAtLeast(0L)
            val netUsedSigned = rawBal + emiBlocked
            val available = if (limit > 0L) (limit - netUsedSigned).coerceAtLeast(0L) else 0L
            val effectiveUsedForUtil = netUsedSigned.coerceAtLeast(0L)
            val utilPct = if (limit > 0L) (effectiveUsedForUtil.toFloat() / limit.toFloat()) * 100f else 0f

            return CreditCardCycleSummary(
                account = card,
                statementDueMinor = statementDue,
                unbilledMinor = unbilled,
                activeEmiBlockedMinor = emiBlocked,
                activeEmiCount = cardEmis.size,
                availableLimitMinor = available,
                utilizationPercent = utilPct,
                lastStatementEpochDay = lastStmtDay,
                nextDueEpochDay = nextDueDay,
                daysUntilDue = daysUntilDue,
                creditSurplusMinor = creditSurplus,
            )
        }

        private val cardBillChannelHintRegex = Regex(
            """(?i)\b(?:amazon\s+pay|cred\b|dreamplug|cheq\b|billdesk|bbps|bharat\s+bill|paytm|one97|phonepe|mobikwik|freecharge|razorpay|payu|ccavenue|cashfree|juspay|neft|imps|rtgs|ach|nach|credit\s+card|cc\s+bill|card\s+payment|sbicard|hdfc\s*card|icici\s*card|axis\s*card|kotak\s*card|bob\s*card|rbl\s*card|indusind\s*card|idfc\s*card|au\s*card|yes\s*card|onecard|amex)\b"""
        )

        private val numericUpiRrnRegex = Regex("""^\d{10,14}$""")
        private val refRailPrefixRegex = Regex("""^(?:UPI|IMPS|NEFT|RTGS)[-:/_]*""")
        private val selfWordRegex = Regex("""\bself\b""")
        private val whitespaceSplitRegex = Regex("""\s+""")

        internal fun normalizeReferenceForPairing(ref: String): String {
            if (ref.isBlank()) return ""
            return ref.trim()
                .uppercase(Locale.ENGLISH)
                .replace(refRailPrefixRegex, "")
                .trimStart('0')
        }

        internal fun entryDirectionLegs(type: String, accountId: Long?, targetAccountId: Long?): List<Pair<Boolean, Long?>> =
            when (type) {
                EntryType.ACCOUNT_TRANSFER, EntryType.CARD_BILL_PAYMENT -> listOf(
                    false to accountId,
                    true to targetAccountId,
                )
                EntryType.INCOME, EntryType.INVEST_SELL, EntryType.IOU_BORROW, EntryType.IOU_SETTLE_IN -> listOf(
                    true to accountId
                )
                else -> listOf(
                    false to accountId
                )
            }

        internal fun sharesCompatibleDirectionLeg(
            legsA: List<Pair<Boolean, Long?>>,
            legsB: List<Pair<Boolean, Long?>>,
        ): Boolean = legsA.any { (aCredit, aAcc) ->
            legsB.any { (bCredit, bAcc) ->
                aCredit == bCredit && (aAcc == null || bAcc == null || aAcc == bAcc)
            }
        }

        internal fun resolvePreReconcileLoanPaidMonths(loan: EmiLoan, existingInDb: EmiLoan?): Int =
            existingInDb?.paidMonths ?: loan.initialPaidMonths.coerceIn(0, loan.totalMonths.coerceAtLeast(1))

        /**
         * 1-to-1, RRN-aware, direction-aware, and account-aware duplicate warning matcher for SMS Review.
         *
         * Key guarantees:
         * - Distinct banking RRNs (e.g., 3x ₹1 UPI mandates on the same day) NEVER warn as duplicates.
         * - Opposite directions sharing the same RRN (e.g., ₹1 mandate debit + ₹1 auto-refund) NEVER warn as duplicates.
         * - Each confirmed LedgerEntry can match at most ONE pending SMS item (1-to-1 consumption).
         */
        fun computePendingSmsDuplicateWarnings(
            pendingItems: List<PendingSmsItem>,
            existingEntries: List<LedgerEntry>,
            baseCurrencyCode: String = "INR",
        ): Map<Long, String> {
            if (pendingItems.isEmpty() || existingEntries.isEmpty()) return emptyMap()
            val entriesByDayAmt = existingEntries.groupBy { it.epochDay to it.amountMinor }

            data class DupCandidate(
                val pendingIdx: Int,
                val pendingId: Long,
                val entryId: Long,
                val entryTitle: String,
                val priority: Int,
            )

            val candidates = ArrayList<DupCandidate>()
            for (idx in pendingItems.indices) {
                val item = pendingItems[idx]
                if (item.requiresManualCurrencyConversion(baseCurrencyCode)) continue
                val bucket = entriesByDayAmt[item.epochDay to item.amountMinor] ?: continue
                val itemNormRef = normalizeReferenceForPairing(item.referenceId)
                val itemLegs = entryDirectionLegs(item.detectedType, item.matchedAccountId, item.matchedTargetAccountId)

                for (e in bucket) {
                    val eNormRef = normalizeReferenceForPairing(e.referenceId)
                    if (itemNormRef.isNotBlank() && eNormRef.isNotBlank() && itemNormRef != eNormRef) {
                        continue
                    }
                    val eLegs = entryDirectionLegs(e.type, e.accountId, e.targetAccountId)
                    if (!sharesCompatibleDirectionLeg(itemLegs, eLegs)) continue
                    val exactRef = itemNormRef.isNotBlank() && itemNormRef == eNormRef
                    candidates.add(
                        DupCandidate(
                            pendingIdx = idx,
                            pendingId = item.id,
                            entryId = e.id,
                            entryTitle = e.title,
                            priority = if (exactRef) 1 else 2,
                        )
                    )
                }
            }

            if (candidates.isEmpty()) return emptyMap()
            candidates.sortWith(compareBy<DupCandidate> { it.priority }.thenBy { it.pendingIdx }.thenBy { it.entryId })

            val consumedPendingIds = HashSet<Long>()
            val consumedEntryIds = HashSet<Long>()
            val warnings = HashMap<Long, String>()
            for (c in candidates) {
                if (c.pendingId in consumedPendingIds || c.entryId in consumedEntryIds) continue
                warnings[c.pendingId] = c.entryTitle
                consumedPendingIds.add(c.pendingId)
                consumedEntryIds.add(c.entryId)
            }
            return warnings
        }

        fun validatePendingSmsIouError(
            item: PendingSmsItem,
            peopleById: Map<Long, Person>,
            spec: CurrencySpec,
        ): String? {
            if (!item.detectedType.startsWith("IOU_")) return null
            val person = item.suggestedPersonId?.let { peopleById[it] }
                ?: return "Select or add a person first"
            return when (item.detectedType) {
                EntryType.IOU_SETTLE_IN -> {
                    val owedToYou = person.netBalanceMinor
                    when {
                        owedToYou <= 0L -> "${person.name} doesn't owe you right now (use 'I Borrowed' or 'Lent to')"
                        item.amountMinor > owedToYou -> "Exceeds ${MoneyFormat.format(owedToYou, spec)} ${person.name} owes you"
                        else -> null
                    }
                }
                EntryType.IOU_SETTLE_OUT -> {
                    val youOwe = -person.netBalanceMinor
                    when {
                        youOwe <= 0L -> "You don't owe ${person.name} right now (use 'Lent to' if giving money)"
                        item.amountMinor > youOwe -> "Exceeds ${MoneyFormat.format(youOwe, spec)} you owe ${person.name}"
                        else -> null
                    }
                }
                else -> null
            }
        }

        internal fun hasSelfOrUserHint(
            existing: PendingSmsItem,
            incoming: com.lokesh.tally.util.ParsedIndianSms,
            userName: String,
        ): Boolean {
            val combined = "${existing.merchant} ${existing.rawBody} ${incoming.merchant} ${incoming.rawBody}".lowercase(Locale.ENGLISH)
            if (selfWordRegex.containsMatchIn(combined)) return true
            val firstToken = userName.trim().split(whitespaceSplitRegex).firstOrNull()?.lowercase(Locale.ENGLISH).orEmpty()
            return firstToken.length >= 3 && combined.contains(firstToken)
        }

        internal fun isPlausibleCardBillBankDebit(
            detectedType: String,
            merchant: String,
            rawBody: String,
        ): Boolean {
            if (detectedType == EntryType.CARD_BILL_PAYMENT) return true
            if (merchant.isBlank()) return true
            if (cardBillChannelHintRegex.containsMatchIn(merchant) || cardBillChannelHintRegex.containsMatchIn(rawBody)) {
                return true
            }
            // Reject known retail merchants (e.g. Zomato, DMart, MSRTC) so a same-amount meal never merges into a card payment!
            return !com.lokesh.tally.util.IndianSmsEngine.matchesKnownRetailMerchant(merchant)
        }

        internal fun tryMergeIntoSelfTransfer(
            existing: PendingSmsItem,
            incoming: com.lokesh.tally.util.ParsedIndianSms,
            incomingAcc: Account?,
            allAccounts: List<Account>,
            userName: String = "",
            hasMatchingReference: Boolean = false,
        ): PendingSmsItem? {
            val accById = allAccounts.associateBy { it.id }
            val existingAcc = existing.matchedAccountId?.let { accById[it] }
            // Require one debit (EXPENSE) and one credit (INCOME) on two different liquid accounts (never card refunds!)
            val oneDebitOneCredit =
                (existing.detectedType == EntryType.EXPENSE && incoming.detectedType == EntryType.INCOME) ||
                    (existing.detectedType == EntryType.INCOME && incoming.detectedType == EntryType.EXPENSE)
            if (!oneDebitOneCredit) return null
            if (existing.isCreditCardHint || incoming.isCreditCardHint) return null
            if (com.lokesh.tally.util.IndianSmsEngine.isRefundOrWaiverBody(existing.rawBody) ||
                com.lokesh.tally.util.IndianSmsEngine.isRefundOrWaiverBody(incoming.rawBody)
            ) {
                return null
            }

            val distinctAccounts = when {
                existingAcc != null && incomingAcc != null ->
                    existingAcc.id != incomingAcc.id &&
                        AccountKind.isLiquid(existingAcc.kind) &&
                        AccountKind.isLiquid(incomingAcc.kind)
                existing.accountLast4.isNotBlank() && incoming.accountLast4.isNotBlank() ->
                    existing.accountLast4 != incoming.accountLast4
                (existingAcc != null && incoming.accountLast4.isNotBlank()) ->
                    AccountKind.isLiquid(existingAcc.kind) && existingAcc.last4Digits != incoming.accountLast4
                (incomingAcc != null && existing.accountLast4.isNotBlank()) ->
                    AccountKind.isLiquid(incomingAcc.kind) && incomingAcc.last4Digits != existing.accountLast4
                else -> false
            }
            if (!distinctAccounts) return null

            val existingIsSource = existing.detectedType == EntryType.EXPENSE

            if (!hasMatchingReference) {
                // If both SMS carry distinct 10-14 digit UPI/IMPS RRNs, they are two separate transactions — never merge!
                val exRef = normalizeReferenceForPairing(existing.referenceId)
                val inRef = normalizeReferenceForPairing(incoming.referenceId)
                if (numericUpiRrnRegex.matches(exRef) && numericUpiRrnRegex.matches(inRef) && exRef != inRef) {
                    return null
                }
                // If the debit leg clearly names a retail merchant (e.g. Zomato, Swiggy, DMart) and doesn't match user's own name, don't merge!
                val debitMerchant = if (existingIsSource) existing.merchant else incoming.merchant
                if (debitMerchant.isNotBlank() &&
                    !hasSelfOrUserHint(existing, incoming, userName) &&
                    com.lokesh.tally.util.IndianSmsEngine.matchesKnownRetailMerchant(debitMerchant)
                ) {
                    return null
                }
            }

            val fromAccId = if (existingIsSource) existing.matchedAccountId else incomingAcc?.id
            val toAccId = if (existingIsSource) incomingAcc?.id else existing.matchedAccountId
            val fromLast4 = if (existingIsSource) existing.accountLast4 else incoming.accountLast4
            val toLast4 = if (existingIsSource) incoming.accountLast4 else existing.accountLast4
            val fromName = fromAccId?.let { accById[it]?.name } ?: fromLast4.takeIf { it.isNotBlank() }?.let { "A/c ••$it" } ?: "Bank"
            val toName = toAccId?.let { accById[it]?.name } ?: toLast4.takeIf { it.isNotBlank() }?.let { "A/c ••$it" } ?: "Bank"
            val sourceAvl = if (existingIsSource) existing.reportedAvlBalanceMinor else incoming.reportedAvlBalanceMinor

            return existing.copy(
                detectedType = EntryType.ACCOUNT_TRANSFER,
                accountLast4 = fromLast4,
                targetAccountLast4 = toLast4,
                isCreditCardHint = false,
                matchedAccountId = fromAccId,
                matchedTargetAccountId = toAccId,
                suggestedTitle = "$fromName → $toName",
                merchant = "",
                referenceId = existing.referenceId.ifBlank { incoming.referenceId },
                suggestedCategoryId = null,
                suggestedStreamId = null,
                reportedAvlBalanceMinor = sourceAvl,
                rawBody = "${existing.rawBody}\n---\n${incoming.rawBody}",
            )
        }

        internal fun tryMergeIntoCardBillPayment(
            existing: PendingSmsItem,
            incoming: com.lokesh.tally.util.ParsedIndianSms,
            incomingAcc: Account?,
            incomingTargetAcc: Account?,
            allAccounts: List<Account>,
        ): PendingSmsItem? {
            val accById = allAccounts.associateBy { it.id }

            // Card-side receipt: e.g. "PAYMENT OF Rs. 1002.00 RECEIVED TOWARDS YOUR CREDIT CARD ENDING WITH 4321"
            // Works whether the card's last4 is already linked to a Tally Card Account OR still awaiting user 1-tap linking!
            val existingIsCardSide = existing.detectedType == EntryType.CARD_BILL_PAYMENT &&
                existing.matchedAccountId == null &&
                existing.accountLast4.isBlank() &&
                (existing.matchedTargetAccountId != null || existing.targetAccountLast4.isNotBlank())

            val incomingIsCardSide = incoming.detectedType == EntryType.CARD_BILL_PAYMENT &&
                incomingAcc == null &&
                incoming.accountLast4.isBlank() &&
                (incomingTargetAcc != null || incoming.targetAccountLast4.isNotBlank())

            // Bank-side debit: e.g. "A/c X1122 debited by Rs. 1002.00 for UPI payment to Amazon Pay / Amazon Pay Cred / CRED / CheQ"
            val existingBankAccOk = existing.matchedAccountId?.let { accById[it]?.let { a -> AccountKind.isLiquid(a.kind) } }
                ?: existing.accountLast4.isNotBlank()
            val existingIsBankSide = (existing.detectedType == EntryType.CARD_BILL_PAYMENT || existing.detectedType == EntryType.EXPENSE) &&
                !existing.isCreditCardHint &&
                existingBankAccOk &&
                isPlausibleCardBillBankDebit(existing.detectedType, existing.merchant, existing.rawBody)

            val incomingBankAccOk = incomingAcc?.let { AccountKind.isLiquid(it.kind) }
                ?: incoming.accountLast4.isNotBlank()
            val incomingIsBankSide = (incoming.detectedType == EntryType.CARD_BILL_PAYMENT || incoming.detectedType == EntryType.EXPENSE) &&
                !incoming.isCreditCardHint &&
                incomingBankAccOk &&
                isPlausibleCardBillBankDebit(incoming.detectedType, incoming.merchant, incoming.rawBody)

            if (!((existingIsCardSide && incomingIsBankSide) || (existingIsBankSide && incomingIsCardSide))) {
                return null
            }

            val bankAccId = if (existingIsBankSide) existing.matchedAccountId else incomingAcc?.id
            val cardAccId = if (existingIsCardSide) existing.matchedTargetAccountId else incomingTargetAcc?.id
            val bankLast4 = if (existingIsBankSide) existing.accountLast4 else incoming.accountLast4
            val cardLast4 = if (existingIsCardSide) existing.targetAccountLast4 else incoming.targetAccountLast4
            if (cardAccId == null && cardLast4.isBlank()) return null

            val cardName = cardAccId?.let { accById[it]?.name }
                ?: cardLast4.takeIf { it.isNotBlank() }?.let { "Credit Card ••$it" }
                ?: "Credit Card"
            val bankAvl = if (existingIsBankSide) existing.reportedAvlBalanceMinor else incoming.reportedAvlBalanceMinor
            val cardLimit = if (existingIsCardSide) existing.reportedAvlLimitMinor else incoming.reportedAvlLimitMinor

            return existing.copy(
                detectedType = EntryType.CARD_BILL_PAYMENT,
                accountLast4 = bankLast4,
                targetAccountLast4 = cardLast4,
                isCreditCardHint = false,
                matchedAccountId = bankAccId,
                matchedTargetAccountId = cardAccId,
                suggestedTitle = "$cardName Bill Payment",
                merchant = "",
                referenceId = existing.referenceId.ifBlank { incoming.referenceId },
                suggestedCategoryId = null,
                suggestedStreamId = null,
                reportedAvlBalanceMinor = bankAvl,
                reportedAvlLimitMinor = cardLimit,
                rawBody = "${existing.rawBody}\n---\n${incoming.rawBody}",
            )
        }

        internal const val MAX_RESTORE_JSON_BYTES = 50 * 1024 * 1024
        internal const val MAX_RESTORE_RECEIPT_FILE_BYTES = 25 * 1024 * 1024
        internal const val MAX_RESTORE_TOTAL_RECEIPT_BYTES = 512L * 1024L * 1024L

        internal fun peekIsZipArchive(inputStream: InputStream): Pair<Boolean, PushbackInputStream> {
            val pb = PushbackInputStream(BufferedInputStream(inputStream), 4)
            val header = ByteArray(4)
            var total = 0
            while (total < 4) {
                val r = pb.read(header, total, 4 - total)
                if (r <= 0) break
                total += r
            }
            if (total > 0) pb.unread(header, 0, total)
            val isZip = total >= 4 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
            return isZip to pb
        }

        internal fun filterRestoredAccountBalanceAdjustedDays(
            raw: String?,
            validAccountIds: Set<Long>,
        ): Map<Long, Long> {
            if (raw.isNullOrBlank() || validAccountIds.isEmpty()) return emptyMap()
            return SettingsStore.parseAccountBalanceAdjustedDays(raw).filterKeys { it in validAccountIds }
        }

        internal fun sanitizeZipReceiptFileName(entryName: String): String? {
            val safe = File(entryName).name.trim()
            return if (
                safe.isNotEmpty() &&
                safe != "." &&
                safe != ".." &&
                !safe.contains('/') &&
                !safe.contains('\\')
            ) safe else null
        }

        internal fun readLimitedUtf8(stream: InputStream, maxBytes: Int): String {
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val r = stream.read(buf)
                if (r <= 0) break
                total += r
                if (total > maxBytes) {
                    throw IllegalArgumentException("Backup JSON exceeds safe size limit")
                }
                baos.write(buf, 0, r)
            }
            return baos.toString(Charsets.UTF_8.name())
        }
    }


    // ---------- Initialization & Seeding (delegated to SampleDataSeeder) ----------

    suspend fun ensureDefaultCurrenciesAndMasterData() =
        sampleDataSeeder.ensureDefaultCurrenciesAndMasterData()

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
    ) = sampleDataSeeder.completeQuickSetup(
        userName = userName,
        currencySpec = currencySpec,
        primaryBankName = primaryBankName,
        primaryBankBalanceMinor = primaryBankBalanceMinor,
        primaryBankLast4 = primaryBankLast4,
        createPrimaryBank = createPrimaryBank,
        addCreditCard = addCreditCard,
        cardName = cardName,
        cardLimitMinor = cardLimitMinor,
        cardBillingDay = cardBillingDay,
        cardDueDay = cardDueDay,
        cardLast4 = cardLast4,
        emergencyInitialMinor = emergencyInitialMinor,
        monthlySpendCapMinor = monthlySpendCapMinor,
        useMonthlyCap = useMonthlyCap,
    )

    suspend fun seedRealisticSampleData(userName: String = "") =
        sampleDataSeeder.seedRealisticSampleData(userName)

    suspend fun resetToFreshSetup() =
        sampleDataSeeder.resetToFreshSetup()

    // ---------- Deterministic Balance & Integrity Engine (delegated to BalanceReconciler) ----------

    private suspend fun reconcileAllBalancesInternal() =
        balanceReconciler.reconcileAllBalancesInternal()

    suspend fun auditAndReconcileDatabase(): DatabaseHealthReport =
        balanceReconciler.auditAndReconcileDatabase()

    suspend fun getDatabaseSummaryReadOnly(): DatabaseHealthReport =
        balanceReconciler.getDatabaseSummaryReadOnly()


    // ---------- Ledger Entry CRUD & Undo ----------

    suspend fun saveEntry(
        entry: LedgerEntry,
        items: List<EntryLineItem> = emptyList(),
        splits: List<EntrySplit> = emptyList(),
    ): Long = withContext(Dispatchers.IO) {
        val baseSpec = settings.current().currencySpec
        val entrySpec = CurrencySpec.byCode(entry.currencyCode).let {
            if (entry.currencyCode == baseSpec.code) baseSpec else it
        }
        val computedBase = MoneyFormat.convertToBaseMinor(
            amountMinor = entry.amountMinor,
            fxRateMicros = entry.fxRateMicros,
            sourceSpec = entrySpec,
            baseSpec = baseSpec,
        )
        val cleanItems = items.filter { it.title.isNotBlank() || it.amountMinor > 0L }
        val cleanSplits = if (entry.type == EntryType.EXPENSE) {
            splits.filter { it.personId > 0L && it.amountMinor > 0L }
        } else emptyList()
        val totalSplitRecoverable = if (cleanSplits.isNotEmpty()) {
            cleanSplits.sumOf { it.amountMinor }.coerceAtMost(computedBase)
        } else {
            entry.splitRecoverableMinor.coerceIn(0L, computedBase)
        }
        val primaryPersonId = if (entry.type == EntryType.EXPENSE) {
            cleanSplits.firstOrNull()?.personId ?: entry.personId
        } else entry.personId

        val resolvedTimelineId = if (entry.timelineId != null) {
            val accMap = dao.getAllAccounts().associateBy { it.id }
            val exists = dao.getTimeline(entry.timelineId)?.takeIf { !it.archived } != null
            if (exists && TimelineCalculator.isEntryEligibleForTimeline(entry, accMap)) {
                entry.timelineId
            } else null
        } else null

        val prepared = entry.copy(
            baseAmountMinor = computedBase,
            personId = primaryPersonId,
            splitRecoverableMinor = totalSplitRecoverable,
            timelineId = resolvedTimelineId,
            searchableText = buildSearchableText(entry, cleanItems),
            isSample = false,
        )
        if (!EntryDraftValidator.isCommittedEntryStructurallyValid(prepared)) {
            return@withContext -1L
        }
        var prevEntry: LedgerEntry? = null
        val savedEntryId = db.withTransaction {
            val id = if (prepared.id == 0L) {
                dao.insertEntry(prepared)
            } else {
                prevEntry = dao.getEntryById(prepared.id)
                dao.updateEntry(prepared)
                prepared.id
            }
            dao.deleteLineItemsForEntry(id)
            if (cleanItems.isNotEmpty()) {
                dao.insertLineItems(
                    cleanItems.mapIndexed { idx, li ->
                        li.copy(id = 0, entryId = id, sortOrder = idx)
                    }
                )
            }
            dao.deleteSplitsForEntry(id)
            if (cleanSplits.isNotEmpty()) {
                dao.insertEntrySplits(cleanSplits.map { it.copy(id = 0, entryId = id) })
            } else if (prepared.type == EntryType.EXPENSE && prepared.personId != null && prepared.splitRecoverableMinor > 0L) {
                dao.insertEntrySplits(
                    listOf(EntrySplit(entryId = id, personId = prepared.personId, amountMinor = prepared.splitRecoverableMinor))
                )
            }
            reconcileAllBalancesInternal()
            id
        }
        val newAccountIds = setOfNotNull(prepared.accountId, prepared.targetAccountId)
        settings.removeStatementCreatedAccountIds(newAccountIds)
        val affectedIds = newAccountIds + setOfNotNull(prevEntry?.accountId, prevEntry?.targetAccountId)
        TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds)
        savedEntryId
    }

    suspend fun deleteEntry(entry: LedgerEntry, deleteReceiptFile: Boolean = false): List<LedgerEntry> = withContext(Dispatchers.IO) {
        val deletedLinkedAllocations = db.withTransaction {
            val linked = if (entry.type == EntryType.INCOME && entry.id > 0L) {
                val ref = splitSourceRef(entry.id)
                dao.getLinkedFundAllocations(ref).also {
                    if (it.isNotEmpty()) dao.deleteLinkedFundAllocations(ref)
                }
            } else emptyList()
            dao.deleteEntryById(entry.id)
            reconcileAllBalancesInternal()
            linked
        }
        if (deleteReceiptFile && !entry.attachmentPath.isNullOrBlank()) {
            ReceiptStorage.deleteIfUnused(appContext, entry.attachmentPath)
        }
        TallyReminders.rescheduleCardAlertsIfAffected(
            appContext,
            this@TallyRepository,
            setOfNotNull(entry.accountId, entry.targetAccountId),
        )
        deletedLinkedAllocations
    }

    suspend fun deleteEntryById(entryId: Long): List<LedgerEntry> = withContext(Dispatchers.IO) {
        val entry = dao.getEntryWithItems(entryId)?.entry ?: return@withContext emptyList()
        deleteEntry(entry)
    }

    suspend fun restoreEntry(
        item: EntryWithItems,
        linkedAllocations: List<LedgerEntry> = emptyList(),
    ) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restoredId = dao.insertEntry(item.entry)
            dao.deleteLineItemsForEntry(restoredId)
            if (item.items.isNotEmpty()) {
                dao.insertLineItems(
                    item.items.mapIndexed { idx, li ->
                        li.copy(id = 0, entryId = restoredId, sortOrder = idx)
                    }
                )
            }
            dao.deleteSplitsForEntry(restoredId)
            if (item.splits.isNotEmpty()) {
                dao.insertEntrySplits(item.splits.map { it.copy(id = 0, entryId = restoredId) })
            }
            linkedAllocations.forEach { alloc ->
                dao.insertEntry(alloc)
            }
            reconcileAllBalancesInternal()
        }
        TallyReminders.rescheduleCardAlertsIfAffected(
            appContext,
            this@TallyRepository,
            setOfNotNull(item.entry.accountId, item.entry.targetAccountId),
        )
    }

    // ---------- Accounts, Credit Cards, Virtual Funds, Investments, People & EMIs ----------

    suspend fun saveAccount(account: Account): Long = withContext(Dispatchers.IO) {
        var balanceAdjusted = false
        val id = db.withTransaction {
            val clean = account.copy(
                last4Digits = account.last4Digits.filter { it.isDigit() }.takeLast(4),
                isSample = false,
            )
            val prev = if (clean.id != 0L) dao.getAllAccounts().firstOrNull { it.id == clean.id } else null
            balanceAdjusted = (clean.id == 0L && clean.openingBalanceMinor != 0L) ||
                (prev != null && prev.openingBalanceMinor != clean.openingBalanceMinor)
            val savedId = if (clean.id == 0L) dao.insertAccount(clean) else {
                dao.updateAccount(clean)
                clean.id
            }
            if (clean.last4Digits.length >= 3) {
                val isCard = clean.kind == AccountKind.CREDIT_CARD
                dao.assignAccountToUnmatchedPendingSms(clean.last4Digits, savedId, isCard)
                dao.assignTargetAccountToUnmatchedPendingSms(clean.last4Digits, savedId, isCard)
            }
            reconcileAllBalancesInternal()
            savedId
        }
        if (balanceAdjusted) {
            settings.markAccountBalanceAdjusted(id, Dates.todayEpochDay())
        }
        if (account.id != 0L) {
            // User explicitly edited/saved this account in Vaults — graduate from orphan auto-cleanup!
            settings.removeStatementCreatedAccountId(id)
        }
        if (account.kind == AccountKind.CREDIT_CARD) {
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, setOf(id))
        }
        id
    }

    suspend fun archiveAccount(account: Account) = withContext(Dispatchers.IO) {
        dao.updateAccount(account.copy(archived = true))
        if (account.kind == AccountKind.CREDIT_CARD) {
            TallyReminders.cancelCardAlert(appContext, account.id)
        }
    }

    suspend fun removeAccountSmart(account: Account): VaultRemovalResult = withContext(Dispatchers.IO) {
        val draftReferenced = statementCommitCoordinator.hasDraftReferencingAccountInternal(account.id)
        val curSettings = settings.current()
        var keptHistory = false
        var fallbackLiquidId: Long? = null
        db.withTransaction {
            val hasRefs = draftReferenced ||
                dao.hasEntriesForAccount(account.id) ||
                dao.hasRecurringRulesForAccount(account.id) ||
                dao.hasEmiLoansForAccount(account.id)
            if (hasRefs) {
                dao.updateAccount(account.copy(archived = true))
                keptHistory = true
            } else {
                dao.deleteAccount(account)
                keptHistory = false
            }
            if (curSettings.defaultAccountId == account.id) {
                fallbackLiquidId = dao.getAllAccounts()
                    .firstOrNull { !it.archived && AccountKind.isLiquid(it.kind) && it.id != account.id }
                    ?.id
            }
        }
        if (!keptHistory) {
            settings.removeStatementCreatedAccountId(account.id)
        }
        if (curSettings.defaultAccountId == account.id) {
            settings.setDefaultAccountId(fallbackLiquidId)
        }
        if (account.kind == AccountKind.CREDIT_CARD) {
            TallyReminders.cancelCardAlert(appContext, account.id)
        }
        VaultRemovalResult(keptHistory = keptHistory)
    }

    suspend fun restoreRemovedAccount(account: Account, wasArchived: Boolean) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restored = account.copy(archived = false)
            if (wasArchived) dao.updateAccount(restored) else dao.insertAccount(restored)
            reconcileAllBalancesInternal()
        }
        if (account.kind == AccountKind.CREDIT_CARD) {
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, setOf(account.id))
        }
    }

    suspend fun payCreditCardBill(
        fromLiquidAccountId: Long,
        creditCardId: Long,
        amountMinor: Long,
        cardName: String,
        epochDay: Long = Dates.todayEpochDay(),
    ): Long {
        val code = settings.current().currencyCode
        return saveEntry(
            LedgerEntry(
                type = EntryType.CARD_BILL_PAYMENT,
                amountMinor = amountMinor,
                currencyCode = code,
                title = "$cardName Bill Payment",
                epochDay = epochDay,
                timeMinutes = Dates.nowMinutes(),
                accountId = fromLiquidAccountId,
                targetAccountId = creditCardId,
            )
        )
    }

    suspend fun saveVirtualFund(fund: VirtualFund): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val clean = fund.copy(isSample = false)
            val id = if (clean.id == 0L) dao.insertVirtualFund(clean) else {
                dao.updateVirtualFund(clean)
                clean.id
            }
            reconcileAllBalancesInternal()
            id
        }
    }

    suspend fun archiveVirtualFund(fund: VirtualFund) = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.updateVirtualFund(fund.copy(archived = true))
        }
    }

    suspend fun removeVirtualFundSmart(fund: VirtualFund): VaultRemovalResult = withContext(Dispatchers.IO) {
        val keptHistory = db.withTransaction {
            val hasRefs = dao.hasEntriesForVirtualFund(fund.id) ||
                dao.hasRecurringRulesForVirtualFund(fund.id)
            if (hasRefs) dao.updateVirtualFund(fund.copy(archived = true)) else dao.deleteVirtualFund(fund)
            hasRefs
        }
        VaultRemovalResult(keptHistory = keptHistory)
    }

    suspend fun restoreRemovedVirtualFund(fund: VirtualFund, wasArchived: Boolean) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restored = fund.copy(archived = false)
            if (wasArchived) dao.updateVirtualFund(restored) else dao.insertVirtualFund(restored)
            reconcileAllBalancesInternal()
        }
    }

    suspend fun applyIncomeSplitSelections(
        selections: List<IncomeSplitSelectionItem>,
        fundsById: Map<Long, VirtualFund>,
    ): Long? = withContext(Dispatchers.IO) {
        val valid = selections.filter { it.amountMinor > 0L && fundsById.containsKey(it.fundId) }
        if (valid.isEmpty()) return@withContext null
        val code = settings.current().currencyCode

        db.withTransaction {
            val summaryTitle = if (valid.size == 1) {
                "Income split for ${valid.first().incomeTitle}"
            } else {
                "Income splits (${valid.size} allocations)"
            }
            val batchId = dao.insertImportBatch(
                ImportBatch(
                    source = "INCOME_SPLIT",
                    summary = summaryTitle,
                    entryCount = valid.size,
                )
            )
            for (sel in valid) {
                val fund = fundsById[sel.fundId] ?: continue
                val entry = LedgerEntry(
                    type = EntryType.FUND_ALLOCATION,
                    amountMinor = sel.amountMinor,
                    currencyCode = code,
                    baseAmountMinor = sel.amountMinor,
                    title = "${sel.percent}% Split → ${fund.name}",
                    note = "From ${sel.incomeTitle}",
                    referenceId = if (sel.incomeEntryId > 0L) splitSourceRef(sel.incomeEntryId) else "",
                    epochDay = sel.epochDay,
                    timeMinutes = Dates.nowMinutes(),
                    virtualFundId = fund.id,
                    importBatchId = batchId,
                )
                dao.insertEntry(entry.copy(searchableText = buildSearchableText(entry, emptyList())))
            }
            reconcileAllBalancesInternal()
            batchId
        }
    }

    suspend fun applyIncomeSplitBlueprint(
        incomeTitle: String,
        incomeAmountMinor: Long,
        steps: List<SplitAllocationStep>,
        fundsById: Map<Long, VirtualFund>,
        epochDay: Long = Dates.todayEpochDay(),
        sourceIncomeEntryId: Long = 0L,
    ): Long? {
        val selections = steps.mapNotNull { step ->
            if (step.percent <= 0 || !fundsById.containsKey(step.fundId)) return@mapNotNull null
            val allocMinor = ((incomeAmountMinor.toDouble() * step.percent.toDouble()) / 100.0).roundToLong()
            if (allocMinor <= 0L) return@mapNotNull null
            IncomeSplitSelectionItem(
                incomeEntryId = sourceIncomeEntryId,
                incomeTitle = incomeTitle,
                epochDay = epochDay,
                fundId = step.fundId,
                percent = step.percent,
                amountMinor = allocMinor,
            )
        }
        return applyIncomeSplitSelections(selections, fundsById)
    }

    suspend fun saveInvestment(investment: Investment): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val clean = investment.copy(isSample = false)
            val isNew = clean.id == 0L
            val id = if (isNew) dao.insertInvestment(clean) else {
                dao.updateInvestment(clean)
                clean.id
            }
            reconcileAllBalancesInternal()
            id
        }
    }

    suspend fun archiveInvestment(inv: Investment) = withContext(Dispatchers.IO) {
        dao.updateInvestment(inv.copy(archived = true))
    }

    suspend fun removeInvestmentSmart(inv: Investment): VaultRemovalResult = withContext(Dispatchers.IO) {
        val keptHistory = db.withTransaction {
            val hasRefs = dao.hasEntriesForInvestment(inv.id) ||
                dao.hasRecurringRulesForInvestment(inv.id)
            if (hasRefs) dao.updateInvestment(inv.copy(archived = true)) else dao.deleteInvestment(inv)
            hasRefs
        }
        VaultRemovalResult(keptHistory = keptHistory)
    }

    suspend fun restoreRemovedInvestment(inv: Investment, wasArchived: Boolean) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restored = inv.copy(archived = false)
            if (wasArchived) dao.updateInvestment(restored) else dao.insertInvestment(restored)
            reconcileAllBalancesInternal()
        }
    }

    suspend fun saveCategory(category: Category): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val clean = category.copy(isSample = false)
            if (clean.id == 0L) {
                val nextOrder = (dao.getAllCategories().maxOfOrNull { it.sortOrder } ?: -1) + 1
                dao.insertCategory(clean.copy(sortOrder = nextOrder))
            } else {
                dao.updateCategory(clean)
                clean.id
            }
        }
    }

    suspend fun reorderCategories(orderedIds: List<Long>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            orderedIds.forEachIndexed { index, id ->
                dao.updateCategorySortOrder(id, index)
            }
        }
    }

    suspend fun archiveCategory(category: Category) = withContext(Dispatchers.IO) {
        dao.updateCategory(category.copy(archived = true))
    }

    suspend fun saveIncomeStream(stream: IncomeStream): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val clean = stream.copy(isSample = false)
            if (clean.id == 0L) {
                val nextOrder = (dao.getAllIncomeStreams().maxOfOrNull { it.sortOrder } ?: -1) + 1
                dao.insertIncomeStream(clean.copy(sortOrder = nextOrder))
            } else {
                dao.updateIncomeStream(clean)
                clean.id
            }
        }
    }

    suspend fun reorderIncomeStreams(orderedIds: List<Long>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            orderedIds.forEachIndexed { index, id ->
                dao.updateIncomeStreamSortOrder(id, index)
            }
        }
    }

    suspend fun archiveIncomeStream(stream: IncomeStream) = withContext(Dispatchers.IO) {
        dao.updateIncomeStream(stream.copy(archived = true))
    }

    suspend fun savePerson(person: Person): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val clean = person.copy(isSample = false)
            val id = if (clean.id == 0L) dao.insertPerson(clean) else {
                dao.updatePerson(clean)
                clean.id
            }
            reconcileAllBalancesInternal()
            id
        }
    }

    suspend fun archivePerson(person: Person) = withContext(Dispatchers.IO) {
        dao.updatePerson(person.copy(archived = true))
    }

    suspend fun removePersonSmart(person: Person): VaultRemovalResult = withContext(Dispatchers.IO) {
        val keptHistory = db.withTransaction {
            val hasRefs = dao.hasEntriesForPerson(person.id) ||
                dao.hasSplitsForPerson(person.id)
            if (hasRefs) dao.updatePerson(person.copy(archived = true)) else dao.deletePerson(person)
            hasRefs
        }
        VaultRemovalResult(keptHistory = keptHistory)
    }

    suspend fun restoreRemovedPerson(person: Person, wasArchived: Boolean) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restored = person.copy(archived = false)
            if (wasArchived) dao.updatePerson(restored) else dao.insertPerson(restored)
            reconcileAllBalancesInternal()
        }
    }

    suspend fun findOrCreatePersonByName(name: String): Long = withContext(Dispatchers.IO) {
        val trimmed = name.trim()
        db.withTransaction {
            val existing = dao.getAllPeople().firstOrNull { !it.archived && it.name.equals(trimmed, ignoreCase = true) }
            existing?.id ?: dao.insertPerson(Person(name = trimmed, emoji = "🤝", colorIndex = 3))
        }
    }

    suspend fun recordPersonSettlement(
        person: Person,
        accountId: Long,
        amountMinor: Long,
        theyPayYou: Boolean,
        epochDay: Long = Dates.todayEpochDay(),
    ): Long {
        val type = if (theyPayYou) EntryType.IOU_SETTLE_IN else EntryType.IOU_SETTLE_OUT
        val title = if (theyPayYou) "Settled by ${person.name}" else "Repaid ${person.name}"
        val code = settings.current().currencyCode
        return saveEntry(
            LedgerEntry(
                type = type,
                amountMinor = amountMinor,
                currencyCode = code,
                title = title,
                merchantOrPerson = "",
                epochDay = epochDay,
                timeMinutes = Dates.nowMinutes(),
                accountId = accountId,
                personId = person.id,
            )
        )
    }

    suspend fun saveEmiLoan(loan: EmiLoan): Long = withContext(Dispatchers.IO) {
        db.withTransaction {
            val prev = if (loan.id == 0L) null else dao.getEmiLoan(loan.id)
            val preReconcilePaid = resolvePreReconcileLoanPaidMonths(loan, prev)
            val clean = loan.copy(
                linkedCardAccountId = loan.linkedCardAccountId?.takeIf { it > 0L },
                categoryId = loan.categoryId?.takeIf { it > 0L },
                paidMonths = preReconcilePaid,
                isSample = false,
            )
            val id = if (clean.id == 0L) dao.insertEmiLoan(clean) else {
                dao.updateEmiLoan(clean)
                clean.id
            }
            reconcileAllBalancesInternal()
            id
        }
    }

    suspend fun deleteEmiLoan(loan: EmiLoan) = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.deleteEmiLoan(loan)
            reconcileAllBalancesInternal()
        }
    }

    suspend fun removeEmiLoanWithUndoInfo(loan: EmiLoan): VaultRemovalResult = withContext(Dispatchers.IO) {
        val linkedIds = db.withTransaction {
            val ids = dao.getEntryIdsForEmiLoan(loan.id)
            dao.deleteEmiLoan(loan)
            reconcileAllBalancesInternal()
            ids
        }
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
        VaultRemovalResult(keptHistory = linkedIds.isNotEmpty(), deletedLinkedEmiEntryIds = linkedIds)
    }

    suspend fun restoreRemovedEmiLoan(loan: EmiLoan, linkedEntryIds: List<Long>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val restoredId = dao.insertEmiLoan(loan)
            if (linkedEntryIds.isNotEmpty()) {
                linkedEntryIds.distinct().chunked(400).forEach { chunk ->
                    dao.assignEmiLoanToEntries(restoredId, chunk)
                }
            }
            reconcileAllBalancesInternal()
        }
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
    }

    suspend fun recordEmiInstallment(
        loan: EmiLoan,
        payingAccountId: Long,
        epochDay: Long = Dates.todayEpochDay(),
    ): Long = withContext(Dispatchers.IO) {
        val nextInstallmentNum = (loan.paidMonths + 1).coerceAtMost(loan.totalMonths)
        val code = settings.current().currencyCode
        val entryId = saveEntry(
            LedgerEntry(
                type = EntryType.LOAN_EMI_PAYMENT,
                amountMinor = loan.monthlyInstallmentMinor,
                currencyCode = code,
                title = "${loan.title} (EMI $nextInstallmentNum/${loan.totalMonths})",
                epochDay = epochDay,
                timeMinutes = Dates.nowMinutes(),
                accountId = if (loan.kind == "CARD_EMI") (loan.linkedCardAccountId ?: payingAccountId) else payingAccountId,
                categoryId = loan.categoryId,
                emiLoanId = loan.id,
            )
        )
        entryId
    }

    // ---------- Recurring Rules ----------

    suspend fun saveRecurringRule(rule: RecurringRule): Long = withContext(Dispatchers.IO) {
        val clean = rule.copy(
            accountId = rule.accountId?.takeIf { it > 0L },
            targetAccountId = rule.targetAccountId?.takeIf { it > 0L },
            categoryId = rule.categoryId?.takeIf { it > 0L },
            incomeStreamId = rule.incomeStreamId?.takeIf { it > 0L },
            investmentId = rule.investmentId?.takeIf { it > 0L },
            virtualFundId = rule.virtualFundId?.takeIf { it > 0L },
            isSample = false,
        )
        val id = if (clean.id == 0L) dao.insertRecurringRule(clean) else {
            dao.updateRecurringRule(clean)
            clean.id
        }
        if (clean.active) {
            TallyReminders.scheduleRule(appContext, id, clean.nextEpochDay, clean.reminderMinutes ?: 540)
        } else {
            TallyReminders.cancelRule(appContext, id)
        }
        id
    }

    suspend fun deleteRecurringRule(rule: RecurringRule) = withContext(Dispatchers.IO) {
        TallyReminders.cancelRule(appContext, rule.id)
        dao.deleteRecurringRule(rule)
    }

    suspend fun dismissRecurringRuleCycle(ruleId: Long) = withContext(Dispatchers.IO) {
        val updated = db.withTransaction {
            val rule = dao.getRecurringRule(ruleId) ?: return@withTransaction null
            val nextDay = computeNextReminderEpochDay(rule.nextEpochDay, rule.frequency, Dates.todayEpochDay())
            rule.copy(nextEpochDay = nextDay).also { dao.updateRecurringRule(it) }
        } ?: return@withContext
        TallyReminders.cancelRuleNotification(appContext, ruleId)
        if (updated.active) {
            TallyReminders.scheduleRule(appContext, updated.id, updated.nextEpochDay, updated.reminderMinutes ?: 540)
        }
    }

    suspend fun advanceOverdueRecurringRules(todayEpochDay: Long = Dates.todayEpochDay()) = withContext(Dispatchers.IO) {
        val minVisible = todayEpochDay - 2L
        val updatedRules = db.withTransaction {
            val changed = mutableListOf<RecurringRule>()
            for (rule in dao.getActiveRecurringRules()) {
                if (rule.nextEpochDay < minVisible) {
                    var next = rule.nextEpochDay
                    while (next < minVisible) {
                        next = Dates.nextRecurringDay(next, rule.frequency)
                    }
                    val updated = rule.copy(nextEpochDay = next)
                    dao.updateRecurringRule(updated)
                    changed.add(updated)
                }
            }
            changed
        }
        for (updated in updatedRules) {
            TallyReminders.scheduleRule(appContext, updated.id, updated.nextEpochDay, updated.reminderMinutes ?: 540)
        }
    }

    // ---------- Offline "Bring Your Own AI" Advisor ----------

    private data class AiAdvisorSnapshot(
        val settings: AppSettings,
        val accounts: List<Account>,
        val categories: List<Category>,
        val streams: List<IncomeStream>,
        val funds: List<VirtualFund>,
        val investments: List<Investment>,
        val emiLoans: List<EmiLoan>,
        val people: List<Person>,
        val entries: List<LedgerEntry>,
    )

    suspend fun buildAiAdvisorPromptSuite(
        window: AiPromptWindow = AiPromptWindow.LAST_30_DAYS,
        maskNames: Boolean = false,
    ): AiPromptSuite {
        val snap = withContext(Dispatchers.IO) {
            val curSettings = settings.current()
            db.withTransaction {
                AiAdvisorSnapshot(
                    settings = curSettings,
                    accounts = dao.getAllAccounts(),
                    categories = dao.getAllCategories(),
                    streams = dao.getAllIncomeStreams(),
                    funds = dao.getAllVirtualFunds(),
                    investments = dao.getAllInvestments(),
                    emiLoans = dao.getAllEmiLoans(),
                    people = dao.getAllPeople(),
                    entries = dao.getAllEntriesChronological(),
                )
            }
        }
        return withContext(Dispatchers.Default) {
            AiAdvisorPrompts.buildSuite(
                window = window,
                maskNames = maskNames,
                todayEpochDay = Dates.todayEpochDay(),
                settings = snap.settings,
                accounts = snap.accounts,
                categories = snap.categories,
                streams = snap.streams,
                funds = snap.funds,
                investments = snap.investments,
                emiLoans = snap.emiLoans,
                people = snap.people,
                entries = snap.entries,
            )
        }
    }

    suspend fun undoImportBatchById(
        batchId: Long,
        restorePendingSmsIds: List<Long> = emptyList(),
        revertOpeningAdjustments: Map<Long, Long> = emptyMap(),
    ): Boolean = withContext(Dispatchers.IO) {
        val batch = dao.getImportBatchById(batchId) ?: return@withContext false
        db.withTransaction {
            // INVARIANT: Must deleteEntriesByImportBatch BEFORE deleteImportBatch because
            // LedgerEntry.importBatchId has ForeignKey(..., onDelete = ForeignKey.SET_NULL).
            val batchIncomeIds = dao.getIncomeEntryIdsForImportBatch(batch.id)
            batchIncomeIds.forEach { incomeId ->
                dao.deleteLinkedFundAllocations(splitSourceRef(incomeId))
            }
            dao.deleteEntriesByImportBatch(batch.id)
            dao.deleteImportBatch(batch)
            if (restorePendingSmsIds.isNotEmpty()) {
                smsStagingCoordinator.updatePendingSmsStatusInChunks(restorePendingSmsIds, PendingSmsStatus.PENDING)
            }
            if (revertOpeningAdjustments.isNotEmpty()) {
                val accountsById = dao.getAllAccounts().associateBy { it.id }
                for ((accId, appliedShift) in revertOpeningAdjustments) {
                    if (appliedShift == 0L) continue
                    val acc = accountsById[accId] ?: continue
                    dao.updateAccount(acc.copy(openingBalanceMinor = acc.openingBalanceMinor - appliedShift))
                }
            }
            reconcileAllBalancesInternal()
        }
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
        true
    }

    suspend fun undoConfirmedSmsEntry(entryId: Long, pendingSmsId: Long): Boolean = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.deleteLinkedFundAllocations(splitSourceRef(entryId))
            dao.deleteEntryById(entryId)
            dao.updatePendingSmsStatus(pendingSmsId, PendingSmsStatus.PENDING)
            reconcileAllBalancesInternal()
        }
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
        true
    }

    // ---------- Backups: Lossless JSON, Receipt-Bundled ZIP, & Spreadsheet CSV ----------

    // ---------- Trips & Timelines CRUD ----------

    suspend fun refreshAutoEndedTimelines() = withContext(Dispatchers.IO) {
        dao.closeExpiredActiveTimelines(Dates.todayEpochDay())
    }

    suspend fun saveTimelineWithEntries(
        timeline: TimelineEvent,
        attachEntryIds: List<Long> = emptyList(),
        detachEntryIds: List<Long> = emptyList(),
    ): Long = withContext(Dispatchers.IO) {
        val today = Dates.todayEpochDay()
        val sanitizedEnd = timeline.endEpochDay?.coerceAtLeast(timeline.startEpochDay)
        val effectiveActive = timeline.isActive && !timeline.archived && (sanitizedEnd == null || today <= sanitizedEnd)
        val prepared = timeline.copy(
            name = timeline.name.trim().ifBlank { "Trip" },
            endEpochDay = sanitizedEnd,
            isActive = effectiveActive,
        )
        db.withTransaction {
            val id = if (prepared.id == 0L) {
                dao.insertTimeline(prepared)
            } else {
                dao.updateTimeline(prepared)
                prepared.id
            }
            if (effectiveActive) {
                dao.deactivateOtherTimelines(id)
            }
            if (attachEntryIds.isNotEmpty()) {
                attachEntryIds.distinct().chunked(400).forEach { chunk ->
                    dao.assignTimelineToEntries(id, chunk)
                }
            }
            if (detachEntryIds.isNotEmpty()) {
                val detachSet = detachEntryIds.toSet()
                val keepSet = dao.getEntryIdsForTimeline(id).filter { it !in detachSet }
                dao.clearTimelineFromEntries(id)
                keepSet.chunked(400).forEach { chunk ->
                    dao.assignTimelineToEntries(id, chunk)
                }
            }
            id
        }
    }

    suspend fun endTimelineNow(timelineId: Long, endEpochDay: Long = Dates.todayEpochDay()) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val existing = dao.getTimeline(timelineId) ?: return@withTransaction
            val finalEnd = maxOf(existing.startEpochDay, endEpochDay)
            dao.updateTimeline(existing.copy(isActive = false, endEpochDay = finalEnd))
        }
    }

    suspend fun updateTimelineEntries(timelineId: Long, selectedEntryIds: Set<Long>) = withContext(Dispatchers.IO) {
        db.withTransaction {
            val accMap = dao.getAllAccounts().associateBy { it.id }
            val eligibleIds = dao.getAllEntriesChronological()
                .filter { it.id in selectedEntryIds && TimelineCalculator.isEntryEligibleForTimeline(it, accMap) }
                .map { it.id }
            dao.clearTimelineFromEntries(timelineId)
            eligibleIds.chunked(400).forEach { chunk ->
                dao.assignTimelineToEntries(timelineId, chunk)
            }
        }
    }

    suspend fun deleteTimeline(timelineId: Long) = withContext(Dispatchers.IO) {
        db.withTransaction {
            dao.clearTimelineFromEntries(timelineId)
            dao.clearTimelineFromPendingSms(timelineId)
            dao.deleteTimeline(timelineId)
        }
    }

    private suspend fun pruneUnreferencedReceiptFilesInternal(minAgeMillis: Long = 0L) {
        val receiptFiles = ReceiptStorage.receiptsDir(appContext).listFiles()?.filter { it.isFile }
        if (receiptFiles.isNullOrEmpty()) return
        val referenced = dao.getDistinctAttachmentPaths()
            .map { p -> File(p).name }
            .toSet()
        val now = System.currentTimeMillis()
        receiptFiles.forEach { f ->
            if (f.name !in referenced && (minAgeMillis <= 0L || now - f.lastModified() >= minAgeMillis)) {
                runCatching { f.delete() }
            }
        }
    }


    // ---------- Backups & Exports (delegated to BackupRestoreManager) ----------

    suspend fun exportBackupJsonString(): String =
        backupRestoreManager.exportBackupJsonString()

    suspend fun exportBackupJsonToStream(outputStream: OutputStream) =
        backupRestoreManager.exportBackupJsonToStream(outputStream)

    suspend fun importBackupJsonString(
        json: String,
        pruneOrphanReceipts: Boolean = true,
    ) = backupRestoreManager.importBackupJsonString(json, pruneOrphanReceipts)

    suspend fun exportZipBundle(outputStream: OutputStream) =
        backupRestoreManager.exportZipBundle(outputStream)

    suspend fun importZipBundleOrJson(inputStream: InputStream) =
        backupRestoreManager.importZipBundleOrJson(inputStream)

    suspend fun exportLedgerCsvString(): String =
        backupRestoreManager.exportLedgerCsvString()

    suspend fun exportLedgerCsvToStream(outputStream: OutputStream) =
        backupRestoreManager.exportLedgerCsvToStream(outputStream)

    // ---------- Opt-In Future-Only SMS Staging (delegated to SmsStagingCoordinator) ----------

    suspend fun ingestIncomingSms(
        sender: String,
        body: String,
        smsTimestampMillis: Long,
    ): Boolean = smsStagingCoordinator.ingestIncomingSms(sender, body, smsTimestampMillis)

    suspend fun syncFutureSmsFromSystemInbox(): Int =
        smsStagingCoordinator.syncFutureSmsFromSystemInbox()

    suspend fun updatePendingSmsDraft(item: PendingSmsItem) =
        smsStagingCoordinator.updatePendingSmsDraft(item)

    suspend fun createAccountFromSmsReviewAndLink(
        pendingItemId: Long,
        asTarget: Boolean,
        name: String,
        kind: String,
        last4Digits: String,
        openingOrLimitMinor: Long,
        currencyCode: String,
    ): Long = smsStagingCoordinator.createAccountFromSmsReviewAndLink(
        pendingItemId = pendingItemId,
        asTarget = asTarget,
        name = name,
        kind = kind,
        last4Digits = last4Digits,
        openingOrLimitMinor = openingOrLimitMinor,
        currencyCode = currencyCode,
    )

    suspend fun createInvestmentFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
        assetClass: String,
        emoji: String,
        existingPrincipalMinor: Long,
        currencyCode: String,
    ): Long = smsStagingCoordinator.createInvestmentFromSmsReviewAndLink(
        pendingItemId = pendingItemId,
        name = name,
        assetClass = assetClass,
        emoji = emoji,
        existingPrincipalMinor = existingPrincipalMinor,
        currencyCode = currencyCode,
    )

    suspend fun createPersonFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
    ): Long = smsStagingCoordinator.createPersonFromSmsReviewAndLink(pendingItemId, name)

    suspend fun linkLast4ToAccountAndMatchPending(accountId: Long, last4: String, asTarget: Boolean = false) =
        smsStagingCoordinator.linkLast4ToAccountAndMatchPending(accountId, last4, asTarget)

    suspend fun dismissPendingSmsItem(id: Long) =
        smsStagingCoordinator.dismissPendingSmsItem(id)

    suspend fun restoreDismissedPendingSmsItem(id: Long) =
        smsStagingCoordinator.restoreDismissedPendingSmsItem(id)

    suspend fun muteSmsSenderAndDismissPending(rawSender: String) =
        smsStagingCoordinator.muteSmsSenderAndDismissPending(rawSender)

    suspend fun confirmPendingSmsItemReturningEntry(item: PendingSmsItem): LedgerEntry? =
        smsStagingCoordinator.confirmPendingSmsItemReturningEntry(item)

    suspend fun confirmPendingSmsItem(item: PendingSmsItem): Long? =
        smsStagingCoordinator.confirmPendingSmsItem(item)

    suspend fun confirmBatchPendingSmsItems(items: List<PendingSmsItem>): SmsBatchConfirmResult? =
        smsStagingCoordinator.confirmBatchPendingSmsItems(items)

    suspend fun markPendingSmsConfirmedAfterQuickLog(
        pendingId: Long,
        chosenAccountId: Long?,
        savedType: String = "",
        savedTitle: String = "",
        savedCategoryId: Long? = null,
        savedInvestmentId: Long? = null,
        savedEmiLoanId: Long? = null,
        savedStreamId: Long? = null,
    ) = smsStagingCoordinator.markPendingSmsConfirmedAfterQuickLog(
        pendingId = pendingId,
        chosenAccountId = chosenAccountId,
        savedType = savedType,
        savedTitle = savedTitle,
        savedCategoryId = savedCategoryId,
        savedInvestmentId = savedInvestmentId,
        savedEmiLoanId = savedEmiLoanId,
        savedStreamId = savedStreamId,
    )

    // ---------- Offline PDF Statement Import (delegated to StatementCommitCoordinator) ----------

    suspend fun preparePdfStatementImport(
        statement: com.lokesh.tally.util.ParsedPdfStatement,
        overrideAccountId: Long? = null,
        fromEpochDay: Long? = null,
        toEpochDay: Long? = null,
    ): com.lokesh.tally.util.PreparedStatementImport =
        statementCommitCoordinator.preparePdfStatementImport(statement, overrideAccountId, fromEpochDay, toEpochDay)

    suspend fun createAccountForStatementImport(
        statement: com.lokesh.tally.util.ParsedPdfStatement,
        customName: String = "",
        openingOrLimitMinor: Long = 0L,
    ): Long = statementCommitCoordinator.createAccountForStatementImport(
        statement = statement,
        customName = customName,
        openingOrLimitMinor = openingOrLimitMinor,
    )

    suspend fun createInlineAccountForStatement(
        name: String,
        kind: String,
        last4Digits: String = "",
        openingOrLimitMinor: Long = 0L,
    ): Long = statementCommitCoordinator.createInlineAccountForStatement(
        name = name,
        kind = kind,
        last4Digits = last4Digits,
        openingOrLimitMinor = openingOrLimitMinor,
    )

    suspend fun cleanupOrphanStatementCreatedAccounts(candidateIds: Set<Long>? = null): Int =
        statementCommitCoordinator.cleanupOrphanStatementCreatedAccounts(candidateIds)

    suspend fun cleanupOrphanStatementCreatedAccountsReturningDeleted(
        candidateIds: Set<Long>? = null,
    ): List<Account> = statementCommitCoordinator.cleanupOrphanStatementCreatedAccountsReturningDeleted(candidateIds)

    suspend fun restoreDeletedStatementCreatedAccounts(accounts: List<Account>) =
        statementCommitCoordinator.restoreDeletedStatementCreatedAccounts(accounts)

    suspend fun commitPreparedStatementImport(
        statementAccountId: Long,
        selectedRows: List<com.lokesh.tally.util.PreparedStatementRow>,
        statementLabel: String = "",
        keepCurrentBalances: Boolean = false,
    ): SmsBatchConfirmResult? = statementCommitCoordinator.commitPreparedStatementImport(
        statementAccountId = statementAccountId,
        selectedRows = selectedRows,
        statementLabel = statementLabel,
        keepCurrentBalances = keepCurrentBalances,
    )
}

fun validateStatementRowIouError(
    row: com.lokesh.tally.util.PreparedStatementRow,
    peopleById: Map<Long, Person>,
    spec: CurrencySpec,
): String? {
    if (!row.detectedType.startsWith("IOU_")) return null
    val person = row.suggestedPersonId?.let { peopleById[it] }
        ?: return "Select or add a person first"
    return when (row.detectedType) {
        EntryType.IOU_SETTLE_IN -> {
            val owedToYou = person.netBalanceMinor
            when {
                owedToYou <= 0L -> "${person.name} doesn't owe you right now (use 'I Borrowed' or 'Lent to')"
                row.rawRow.amountMinor > owedToYou -> "Exceeds ${MoneyFormat.format(owedToYou, spec)} ${person.name} owes you"
                else -> null
            }
        }
        EntryType.IOU_SETTLE_OUT -> {
            val youOwe = -person.netBalanceMinor
            when {
                youOwe <= 0L -> "You don't owe ${person.name} right now (use 'Lent to' if giving money)"
                row.rawRow.amountMinor > youOwe -> "Exceeds ${MoneyFormat.format(youOwe, spec)} you owe ${person.name}"
                else -> null
            }
        }
        else -> null
    }
}

fun isStatementRowReadyToConfirm(
    row: com.lokesh.tally.util.PreparedStatementRow,
    statementAccountId: Long?,
): Boolean {
    if (!row.selected || row.rawRow.amountMinor <= 0L) return false
    val effAccId = row.accountId ?: statementAccountId ?: return false
    val needsTarget = row.detectedType == EntryType.CARD_BILL_PAYMENT || row.detectedType == EntryType.ACCOUNT_TRANSFER
    if (needsTarget && (row.targetAccountId == null || row.targetAccountId == effAccId)) {
        return false
    }
    if ((row.detectedType == EntryType.INVEST_BUY || row.detectedType == EntryType.INVEST_SELL) && row.suggestedInvestmentId == null) {
        return false
    }
    if (row.detectedType == EntryType.LOAN_EMI_PAYMENT && row.suggestedEmiLoanId == null) {
        return false
    }
    if (row.detectedType.startsWith("IOU_") && row.suggestedPersonId == null) {
        return false
    }
    if (row.detectedType == EntryType.EXPENSE && row.splits.isNotEmpty()) {
        if (row.splits.any { it.personId <= 0L || it.amountMinor <= 0L }) return false
        if (row.splits.sumOf { it.amountMinor } > row.rawRow.amountMinor) return false
    }
    return true
}

fun isPendingSmsReadyToConfirm(item: PendingSmsItem, baseCurrencyCode: String = "INR"): Boolean {
    if (item.requiresManualCurrencyConversion(baseCurrencyCode)) return false
    if (item.matchedAccountId == null || item.amountMinor <= 0L) return false
    val needsTarget = item.detectedType == EntryType.CARD_BILL_PAYMENT || item.detectedType == EntryType.ACCOUNT_TRANSFER
    if (needsTarget && (item.matchedTargetAccountId == null || item.matchedTargetAccountId == item.matchedAccountId)) {
        return false
    }
    if ((item.detectedType == EntryType.INVEST_BUY || item.detectedType == EntryType.INVEST_SELL) && item.suggestedInvestmentId == null) {
        return false
    }
    if (item.detectedType == EntryType.LOAN_EMI_PAYMENT && item.suggestedEmiLoanId == null) {
        return false
    }
    if (item.detectedType.startsWith("IOU_") && item.suggestedPersonId == null) {
        return false
    }
    return true
}
