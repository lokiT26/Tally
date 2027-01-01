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
    private val smsInboxSyncMutex = Mutex()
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

    // ---------- Initialization & Seeding ----------

    private suspend fun seedDefaultCurrenciesAndCategoriesIfEmptyInternal() {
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
        pruneUnreferencedReceiptFilesInternal(minAgeMillis = 5L * 60_000L)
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
            reconcileAllBalancesInternal()
        }
        settings.setCurrencySpec(currencySpec)
        if (didSeed) {
            settings.setDefaultAccountId(createdBankId ?: createdCashId)
            if (createdBankId != null) {
                settings.markAccountBalanceAdjusted(createdBankId, Dates.todayEpochDay())
            }
        }
        settings.completeOnboarding(userName, hasSample = false, capMinor = monthlySpendCapMinor, useCap = useMonthlyCap)
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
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
                        splitBlueprintJson = encodeSplitBlueprint(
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

            reconcileAllBalancesInternal()
        }
        if (didSeed) {
            settings.setDefaultAccountId(primaryBankId)
        }
        settings.completeOnboarding(userName, hasSample = true, capMinor = 30_000_00L, useCap = true)
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
    }

    private suspend fun insertSampleEntryInternal(entry: LedgerEntry, items: List<EntryLineItem> = emptyList()) {
        val withSearch = entry.copy(searchableText = buildSearchableText(entry, items))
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
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
        settings.resetOnboardingForFreshStart()
    }

    // ---------- Deterministic Balance & Integrity Engine ----------

    /**
     * Replays all ledger entries deterministically from each entity's `opening...Minor` baseline.
     * Guarantees 100% mathematical consistency across edits, type switches, deletes, imports, and undos.
     */
    private suspend fun reconcileAllBalancesInternal() {
        val accounts = dao.getAllAccounts()
        val funds = dao.getAllVirtualFunds()
        val investments = dao.getAllInvestments()
        val people = dao.getAllPeople()
        val emiLoans = dao.getAllEmiLoans()
        val entries = dao.getAllEntryBalanceProjections()
        val splitsByEntry = dao.getAllEntrySplits().groupBy { it.entryId }

        val accMap = accounts.associateBy { it.id }
        val accBal = accounts.associate { it.id to it.openingBalanceMinor }.toMutableMap()
        val fundAlloc = funds.associate { it.id to it.openingAllocatedMinor }.toMutableMap()
        val invPrincipal = investments.associate { it.id to it.openingInvestedMinor }.toMutableMap()
        val personNet = people.associate { it.id to it.openingNetMinor }.toMutableMap()
        val emiLedgerCount = mutableMapOf<Long, Int>()

        fun debitAccount(accId: Long?, amt: Long) {
            if (accId == null) return
            val acc = accMap[accId] ?: return
            val cur = accBal[accId] ?: 0L
            accBal[accId] = if (AccountKind.isLiquid(acc.kind)) cur - amt else cur + amt
        }

        fun creditAccount(accId: Long?, amt: Long) {
            if (accId == null) return
            val acc = accMap[accId] ?: return
            val cur = accBal[accId] ?: 0L
            accBal[accId] = if (AccountKind.isLiquid(acc.kind)) cur + amt else cur - amt
        }

        for (e in entries) {
            val amt = e.baseAmountMinor
            when (e.type) {
                EntryType.EXPENSE -> {
                    debitAccount(e.accountId, amt)
                    e.virtualFundId?.let { fid ->
                        if (fundAlloc.containsKey(fid)) {
                            fundAlloc[fid] = ((fundAlloc[fid] ?: 0L) - amt).coerceAtLeast(0L)
                        }
                    }
                    val entrySplits = splitsByEntry[e.id]
                    if (!entrySplits.isNullOrEmpty()) {
                        for (sp in entrySplits) {
                            if (sp.amountMinor > 0L && personNet.containsKey(sp.personId)) {
                                personNet[sp.personId] = (personNet[sp.personId] ?: 0L) + sp.amountMinor
                            }
                        }
                    } else if (e.personId != null && e.splitRecoverableMinor > 0L && personNet.containsKey(e.personId)) {
                        personNet[e.personId] = (personNet[e.personId] ?: 0L) + e.splitRecoverableMinor
                    }
                }
                EntryType.INCOME -> {
                    creditAccount(e.accountId, amt)
                }
                EntryType.ACCOUNT_TRANSFER -> {
                    debitAccount(e.accountId, amt)
                    creditAccount(e.targetAccountId, amt)
                }
                EntryType.CARD_BILL_PAYMENT -> {
                    // Deduct cash from paying liquid account; reduce owed balance on target Credit Card
                    debitAccount(e.accountId, amt)
                    val cardId = e.targetAccountId
                    if (cardId != null && accBal.containsKey(cardId)) {
                        accBal[cardId] = (accBal[cardId] ?: 0L) - amt
                    }
                }
                EntryType.FUND_ALLOCATION -> {
                    e.virtualFundId?.let { fid ->
                        if (fundAlloc.containsKey(fid)) {
                            fundAlloc[fid] = (fundAlloc[fid] ?: 0L) + amt
                        }
                    }
                }
                EntryType.FUND_RELEASE -> {
                    e.virtualFundId?.let { fid ->
                        if (fundAlloc.containsKey(fid)) {
                            fundAlloc[fid] = ((fundAlloc[fid] ?: 0L) - amt).coerceAtLeast(0L)
                        }
                    }
                }
                EntryType.INVEST_BUY -> {
                    debitAccount(e.accountId, amt)
                    e.investmentId?.let { invId ->
                        if (invPrincipal.containsKey(invId)) {
                            invPrincipal[invId] = (invPrincipal[invId] ?: 0L) + amt
                        }
                    }
                }
                EntryType.INVEST_SELL -> {
                    creditAccount(e.accountId, amt)
                    e.investmentId?.let { invId ->
                        if (invPrincipal.containsKey(invId)) {
                            invPrincipal[invId] = ((invPrincipal[invId] ?: 0L) - amt).coerceAtLeast(0L)
                        }
                    }
                }
                EntryType.IOU_LEND -> {
                    debitAccount(e.accountId, amt)
                    e.personId?.let { pid ->
                        if (personNet.containsKey(pid)) personNet[pid] = (personNet[pid] ?: 0L) + amt
                    }
                }
                EntryType.IOU_BORROW -> {
                    creditAccount(e.accountId, amt)
                    e.personId?.let { pid ->
                        if (personNet.containsKey(pid)) personNet[pid] = (personNet[pid] ?: 0L) - amt
                    }
                }
                EntryType.IOU_SETTLE_IN -> {
                    creditAccount(e.accountId, amt)
                    e.personId?.let { pid ->
                        if (personNet.containsKey(pid)) personNet[pid] = (personNet[pid] ?: 0L) - amt
                    }
                }
                EntryType.IOU_SETTLE_OUT -> {
                    debitAccount(e.accountId, amt)
                    e.personId?.let { pid ->
                        if (personNet.containsKey(pid)) personNet[pid] = (personNet[pid] ?: 0L) + amt
                    }
                }
                EntryType.LOAN_EMI_PAYMENT -> {
                    debitAccount(e.accountId, amt)
                    e.emiLoanId?.let { lid ->
                        emiLedgerCount[lid] = (emiLedgerCount[lid] ?: 0) + 1
                    }
                }
            }
        }

        val changedAccounts = accounts.mapNotNull { a ->
            val updated = a.copy(cachedBalanceMinor = accBal[a.id] ?: a.openingBalanceMinor)
            if (updated != a) updated else null
        }
        if (changedAccounts.isNotEmpty()) dao.updateAccounts(changedAccounts)

        val changedFunds = funds.mapNotNull { f ->
            val updated = f.copy(allocatedMinor = (fundAlloc[f.id] ?: f.openingAllocatedMinor).coerceAtLeast(0L))
            if (updated != f) updated else null
        }
        if (changedFunds.isNotEmpty()) dao.updateVirtualFunds(changedFunds)

        val changedInvestments = investments.mapNotNull { inv ->
            val principal = (invPrincipal[inv.id] ?: inv.openingInvestedMinor).coerceAtLeast(0L)
            val updated = inv.copy(investedPrincipalMinor = principal)
            if (updated != inv) updated else null
        }
        if (changedInvestments.isNotEmpty()) dao.updateInvestments(changedInvestments)

        val changedPeople = people.mapNotNull { p ->
            val updated = p.copy(netBalanceMinor = personNet[p.id] ?: p.openingNetMinor)
            if (updated != p) updated else null
        }
        if (changedPeople.isNotEmpty()) dao.updatePeople(changedPeople)

        val changedLoans = emiLoans.mapNotNull { loan ->
            val totalPaid = (loan.initialPaidMonths + (emiLedgerCount[loan.id] ?: 0)).coerceIn(0, loan.totalMonths.coerceAtLeast(1))
            val deltaMonths = totalPaid - loan.paidMonths
            val syncedNextDue = if (deltaMonths != 0) {
                java.time.LocalDate.ofEpochDay(loan.nextDueEpochDay).plusMonths(deltaMonths.toLong()).toEpochDay()
            } else {
                loan.nextDueEpochDay
            }
            val remPrincipal = if (totalPaid >= loan.totalMonths) {
                0L
            } else {
                ((loan.principalMinor.toDouble() * (loan.totalMonths - totalPaid).toDouble()) / loan.totalMonths.toDouble()).roundToLong()
            }
            val updated = loan.copy(
                paidMonths = totalPaid,
                remainingPrincipalMinor = remPrincipal,
                nextDueEpochDay = syncedNextDue,
                active = totalPaid < loan.totalMonths,
            )
            if (updated != loan) updated else null
        }
        if (changedLoans.isNotEmpty()) dao.updateEmiLoans(changedLoans)
    }

    suspend fun auditAndReconcileDatabase(): DatabaseHealthReport = withContext(Dispatchers.IO) {
        db.withTransaction {
            reconcileAllBalancesInternal()
        }
        val entryCount = dao.countEntries()
        val lineItemCount = dao.countLineItems()
        val accCount = dao.getAllAccounts().count { !it.archived }
        val fundCount = dao.getAllVirtualFunds().count { !it.archived }
        val invCount = dao.getAllInvestments().count { !it.archived }
        val (photoCount, photoBytes) = ReceiptStorage.totalReceiptsBytes(appContext)
        val dbFile = appContext.getDatabasePath(TallyDatabase.DB_NAME)
        val walFile = File(dbFile.path + "-wal")
        val dbBytes = (if (dbFile.exists()) dbFile.length() else 0L) + (if (walFile.exists()) walFile.length() else 0L)
        val sqliteDb = db.openHelper.readableDatabase
        val quickCheckOk = sqliteDb.query("PRAGMA quick_check(1)").use { c ->
            c.moveToFirst() && c.getString(0).equals("ok", ignoreCase = true)
        }
        val fkCheckOk = sqliteDb.query("PRAGMA foreign_key_check").use { c ->
            !c.moveToFirst()
        }
        val schemaVersion = sqliteDb.version

        DatabaseHealthReport(
            verifiedOk = quickCheckOk && fkCheckOk,
            entryCount = entryCount,
            lineItemCount = lineItemCount,
            accountCount = accCount,
            fundCount = fundCount,
            investmentCount = invCount,
            receiptPhotoCount = photoCount,
            receiptBytes = photoBytes,
            dbSizeBytes = dbBytes,
            schemaVersion = schemaVersion,
            isIntegrityChecked = true,
        )
    }

    suspend fun getDatabaseSummaryReadOnly(): DatabaseHealthReport = withContext(Dispatchers.IO) {
        val (entryCount, lineItemCount, accCount, fundCount, invCount) = db.withTransaction {
            listOf(
                dao.countEntries(),
                dao.countLineItems(),
                dao.getAllAccounts().count { !it.archived },
                dao.getAllVirtualFunds().count { !it.archived },
                dao.getAllInvestments().count { !it.archived },
            )
        }
        val (photoCount, photoBytes) = ReceiptStorage.totalReceiptsBytes(appContext)
        val dbFile = appContext.getDatabasePath(TallyDatabase.DB_NAME)
        val walFile = File(dbFile.path + "-wal")
        val dbBytes = (if (dbFile.exists()) dbFile.length() else 0L) + (if (walFile.exists()) walFile.length() else 0L)
        val schemaVersion = db.openHelper.readableDatabase.version
        DatabaseHealthReport(
            verifiedOk = false,
            entryCount = entryCount,
            lineItemCount = lineItemCount,
            accountCount = accCount,
            fundCount = fundCount,
            investmentCount = invCount,
            receiptPhotoCount = photoCount,
            receiptBytes = photoBytes,
            dbSizeBytes = dbBytes,
            schemaVersion = schemaVersion,
            isIntegrityChecked = false,
        )
    }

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
        val draftReferenced = hasDraftReferencingAccountInternal(account.id)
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
                updatePendingSmsStatusInChunks(restorePendingSmsIds, PendingSmsStatus.PENDING)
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

    private data class BackupSnapshot(
        val currencies: List<CurrencyProfile>,
        val accounts: List<Account>,
        val virtualFunds: List<VirtualFund>,
        val investments: List<Investment>,
        val incomeStreams: List<IncomeStream>,
        val categories: List<Category>,
        val people: List<Person>,
        val emiLoans: List<EmiLoan>,
        val entries: List<LedgerEntry>,
        val lineItems: List<EntryLineItem>,
        val entrySplits: List<EntrySplit>,
        val timelines: List<TimelineEvent>,
        val recurringRules: List<RecurringRule>,
        val pendingSmsItems: List<PendingSmsItem>,
    )

    private suspend fun captureBackupSnapshot(): BackupSnapshot = db.withTransaction {
        BackupSnapshot(
            currencies = dao.getAllCurrencies(),
            accounts = dao.getAllAccounts(),
            virtualFunds = dao.getAllVirtualFunds(),
            investments = dao.getAllInvestments(),
            incomeStreams = dao.getAllIncomeStreams(),
            categories = dao.getAllCategories(),
            people = dao.getAllPeople(),
            emiLoans = dao.getAllEmiLoans(),
            entries = dao.getAllEntriesChronological(),
            lineItems = dao.getAllLineItems(),
            entrySplits = dao.getAllEntrySplits(),
            timelines = dao.getAllTimelines(),
            recurringRules = dao.getAllRecurringRules(),
            pendingSmsItems = dao.getAllPendingSmsItems(),
        )
    }

    private fun buildBackupJsonString(s: AppSettings, snap: BackupSnapshot): String {
        val root = JSONObject()
        root.put("schemaVersion", 2)
        root.put("app", "Tally")
        root.put("exportedAtMillis", System.currentTimeMillis())

        root.put(
            "settings",
            JSONObject()
                .put("userName", s.userName)
                .put("themeMode", s.themeMode)
                .put("amoled", s.amoled)
                .put("accentIndex", s.accentIndex)
                .put("haptics", s.haptics)
                .put("blurOnStartup", s.blurOnStartup)
                .put("currencyCode", s.currencyCode)
                .put("currencySymbol", s.currencySymbol)
                .put("minorDigits", s.minorDigits)
                .put("groupingStyle", s.groupingStyle)
                .put("symbolPrefix", s.symbolPrefix)
                .put("monthlySpendCapMinor", s.monthlySpendCapMinor)
                .put("useMonthlySpendCap", s.useMonthlySpendCap)
                .putOpt("defaultAccountId", s.defaultAccountId)
                .putOpt("lastExpenseAccountId", s.lastExpenseAccountId)
                .putOpt("lastIncomeAccountId", s.lastIncomeAccountId)
                .put("hourlyWorthAuto", s.hourlyWorthAuto)
                .put("hourlyWorthWorkHoursPerMonth", s.hourlyWorthWorkHoursPerMonth)
                .put("hourlyWorthCustomMinor", s.hourlyWorthCustomMinor)
                .put("pulseShowTodaySpend", s.pulseShowTodaySpend)
                .put("pulseShowBudgetBar", s.pulseShowBudgetBar)
                .put("pulseShowHourlyWorth", s.pulseShowHourlyWorth)
                .put("pulseShowTodayHours", s.pulseShowTodayHours)
                .put("pulseShowUnallocated", s.pulseShowUnallocated)
                .put("pulseShowSavingsRate", s.pulseShowSavingsRate)
                .put("pulseShowZeroSpendDays", s.pulseShowZeroSpendDays)
                .put("smsTrackingEnabled", s.smsTrackingEnabled)
                .put("smsEnabledAnchorMillis", s.smsEnabledAnchorMillis)
                .put("smsLastScannedMillis", s.smsLastScannedMillis)
                .put("smsMutedSenders", JSONArray(s.smsMutedSenders.sorted()))
                .put("accountBalanceAdjustedDays", SettingsStore.formatAccountBalanceAdjustedDays(s.accountBalanceAdjustedDays))
        )

        root.put("currencies", JSONArray().apply {
            snap.currencies.forEach { c ->
                put(
                    JSONObject()
                        .put("code", c.code).put("name", c.name).put("symbol", c.symbol)
                        .put("minorDigits", c.minorDigits).put("groupingStyle", c.groupingStyle)
                        .put("symbolPrefix", c.symbolPrefix).put("rateToBaseMicros", c.rateToBaseMicros)
                )
            }
        })

        root.put("accounts", JSONArray().apply {
            snap.accounts.forEach { a ->
                put(
                    JSONObject()
                        .put("id", a.id).put("name", a.name).put("kind", a.kind)
                        .put("emoji", a.emoji).put("colorIndex", a.colorIndex)
                        .put("last4Digits", a.last4Digits).put("currencyCode", a.currencyCode)
                        .put("openingBalanceMinor", a.openingBalanceMinor)
                        .put("cachedBalanceMinor", a.cachedBalanceMinor)
                        .put("creditLimitMinor", a.creditLimitMinor)
                        .putOpt("billingDayOfMonth", a.billingDayOfMonth)
                        .putOpt("dueDayOfMonth", a.dueDayOfMonth)
                        .put("includeInLiquid", a.includeInLiquid)
                        .put("reminderEnabled", a.reminderEnabled)
                        .put("sortOrder", a.sortOrder).put("archived", a.archived)
                        .put("createdAt", a.createdAt)
                )
            }
        })

        root.put("virtualFunds", JSONArray().apply {
            snap.virtualFunds.forEach { f ->
                put(
                    JSONObject()
                        .put("id", f.id).put("name", f.name).put("fundType", f.fundType)
                        .put("emoji", f.emoji).put("colorIndex", f.colorIndex)
                        .put("currencyCode", f.currencyCode)
                        .put("openingAllocatedMinor", f.openingAllocatedMinor)
                        .put("allocatedMinor", f.allocatedMinor)
                        .putOpt("targetMinor", f.targetMinor)
                        .putOpt("targetEpochDay", f.targetEpochDay)
                        .put("targetRunwayMonths", f.targetRunwayMonths.toDouble())
                        .put("notes", f.notes).put("sortOrder", f.sortOrder).put("archived", f.archived)
                        .put("createdAt", f.createdAt)
                )
            }
        })

        root.put("investments", JSONArray().apply {
            snap.investments.forEach { i ->
                put(
                    JSONObject()
                        .put("id", i.id).put("name", i.name).put("assetClass", i.assetClass)
                        .put("emoji", i.emoji).put("colorIndex", i.colorIndex)
                        .put("currencyCode", i.currencyCode)
                        .put("openingInvestedMinor", i.openingInvestedMinor)
                        .put("investedPrincipalMinor", i.investedPrincipalMinor)
                        .put("notes", i.notes).put("sortOrder", i.sortOrder).put("archived", i.archived)
                        .put("createdAt", i.createdAt)
                )
            }
        })

        root.put("incomeStreams", JSONArray().apply {
            snap.incomeStreams.forEach { st ->
                put(
                    JSONObject()
                        .put("id", st.id).put("name", st.name).put("emoji", st.emoji)
                        .put("colorIndex", st.colorIndex)
                        .put("splitBlueprintJson", st.splitBlueprintJson)
                        .put("sortOrder", st.sortOrder).put("archived", st.archived)
                        .put("createdAt", st.createdAt)
                )
            }
        })

        root.put("categories", JSONArray().apply {
            snap.categories.forEach { c ->
                put(
                    JSONObject()
                        .put("id", c.id).put("name", c.name).put("emoji", c.emoji)
                        .put("colorIndex", c.colorIndex).put("isEssential", c.isEssential)
                        .putOpt("monthlyBudgetMinor", c.monthlyBudgetMinor)
                        .put("sortOrder", c.sortOrder).put("archived", c.archived)
                        .put("createdAt", c.createdAt)
                )
            }
        })

        root.put("people", JSONArray().apply {
            snap.people.forEach { p ->
                put(
                    JSONObject()
                        .put("id", p.id).put("name", p.name).put("emoji", p.emoji)
                        .put("colorIndex", p.colorIndex)
                        .put("openingNetMinor", p.openingNetMinor)
                        .put("netBalanceMinor", p.netBalanceMinor)
                        .put("phoneOrHandle", p.phoneOrHandle)
                        .put("notes", p.notes).put("archived", p.archived)
                        .put("createdAt", p.createdAt)
                )
            }
        })

        root.put("emiLoans", JSONArray().apply {
            snap.emiLoans.forEach { l ->
                put(
                    JSONObject()
                        .put("id", l.id).put("title", l.title).put("kind", l.kind)
                        .putOpt("linkedCardAccountId", l.linkedCardAccountId)
                        .put("emoji", l.emoji).put("colorIndex", l.colorIndex)
                        .put("currencyCode", l.currencyCode)
                        .put("principalMinor", l.principalMinor)
                        .put("interestOrFeeMinor", l.interestOrFeeMinor)
                        .put("remainingPrincipalMinor", l.remainingPrincipalMinor)
                        .put("monthlyInstallmentMinor", l.monthlyInstallmentMinor)
                        .put("totalMonths", l.totalMonths)
                        .put("initialPaidMonths", l.initialPaidMonths)
                        .put("paidMonths", l.paidMonths)
                        .put("billingDayOfMonth", l.billingDayOfMonth)
                        .put("nextDueEpochDay", l.nextDueEpochDay)
                        .putOpt("categoryId", l.categoryId)
                        .put("notes", l.notes).put("active", l.active)
                        .put("createdAt", l.createdAt)
                )
            }
        })

        root.put("entries", JSONArray().apply {
            snap.entries.forEach { e ->
                put(
                    JSONObject()
                        .put("id", e.id).put("type", e.type)
                        .put("amountMinor", e.amountMinor).put("currencyCode", e.currencyCode)
                        .put("fxRateMicros", e.fxRateMicros).put("baseAmountMinor", e.baseAmountMinor)
                        .put("title", e.title).put("merchantOrPerson", e.merchantOrPerson)
                        .put("note", e.note).put("referenceId", e.referenceId)
                        .put("rawSms", e.rawSms)
                        .put("epochDay", e.epochDay).putOpt("timeMinutes", e.timeMinutes)
                        .putOpt("accountId", e.accountId).putOpt("targetAccountId", e.targetAccountId)
                        .putOpt("categoryId", e.categoryId).putOpt("incomeStreamId", e.incomeStreamId)
                        .putOpt("virtualFundId", e.virtualFundId).putOpt("investmentId", e.investmentId)
                        .putOpt("personId", e.personId).putOpt("emiLoanId", e.emiLoanId)
                        .putOpt("timelineId", e.timelineId)
                        .put("splitRecoverableMinor", e.splitRecoverableMinor)
                        .put("worthItTag", e.worthItTag).put("pinned", e.pinned)
                        .putOpt("attachmentPath", e.attachmentPath)
                        .put("createdAt", e.createdAt)
                )
            }
        })

        root.put("lineItems", JSONArray().apply {
            snap.lineItems.forEach { li ->
                put(
                    JSONObject()
                        .put("id", li.id).put("entryId", li.entryId)
                        .put("title", li.title).put("amountMinor", li.amountMinor)
                        .put("sortOrder", li.sortOrder)
                )
            }
        })

        root.put("entrySplits", JSONArray().apply {
            snap.entrySplits.forEach { sp ->
                put(
                    JSONObject()
                        .put("id", sp.id).put("entryId", sp.entryId)
                        .put("personId", sp.personId).put("amountMinor", sp.amountMinor)
                )
            }
        })

        root.put("timelineEvents", JSONArray().apply {
            snap.timelines.forEach { t ->
                put(
                    JSONObject()
                        .put("id", t.id).put("name", t.name)
                        .put("emoji", t.emoji).put("colorIndex", t.colorIndex)
                        .put("startEpochDay", t.startEpochDay)
                        .putOpt("endEpochDay", t.endEpochDay)
                        .put("isActive", t.isActive)
                        .put("archived", t.archived)
                        .put("createdAt", t.createdAt)
                )
            }
        })

        root.put("recurringRules", JSONArray().apply {
            snap.recurringRules.forEach { r ->
                put(
                    JSONObject()
                        .put("id", r.id).put("title", r.title).put("entryType", r.entryType)
                        .put("amountMinor", r.amountMinor).put("currencyCode", r.currencyCode)
                        .put("frequency", r.frequency).put("nextEpochDay", r.nextEpochDay)
                        .putOpt("reminderMinutes", r.reminderMinutes)
                        .putOpt("accountId", r.accountId).putOpt("targetAccountId", r.targetAccountId)
                        .putOpt("categoryId", r.categoryId).putOpt("incomeStreamId", r.incomeStreamId)
                        .putOpt("investmentId", r.investmentId).putOpt("virtualFundId", r.virtualFundId)
                        .put("notes", r.notes).put("active", r.active)
                        .put("createdAt", r.createdAt)
                )
            }
        })

        root.put("pendingSmsItems", JSONArray().apply {
            snap.pendingSmsItems.forEach { p ->
                put(
                    JSONObject()
                        .put("id", p.id)
                        .put("externalKey", p.externalKey)
                        .put("sender", p.sender)
                        .put("rawBody", p.rawBody)
                        .put("smsTimestampMillis", p.smsTimestampMillis)
                        .put("epochDay", p.epochDay)
                        .put("detectedType", p.detectedType)
                        .put("amountMinor", p.amountMinor)
                        .put("accountLast4", p.accountLast4)
                        .put("targetAccountLast4", p.targetAccountLast4)
                        .put("isCreditCardHint", p.isCreditCardHint)
                        .putOpt("matchedAccountId", p.matchedAccountId)
                        .putOpt("matchedTargetAccountId", p.matchedTargetAccountId)
                        .put("suggestedTitle", p.suggestedTitle)
                        .put("merchant", p.merchant)
                        .put("referenceId", p.referenceId)
                        .putOpt("suggestedCategoryId", p.suggestedCategoryId)
                        .putOpt("suggestedStreamId", p.suggestedStreamId)
                        .putOpt("suggestedInvestmentId", p.suggestedInvestmentId)
                        .putOpt("suggestedEmiLoanId", p.suggestedEmiLoanId)
                        .putOpt("suggestedPersonId", p.suggestedPersonId)
                        .putOpt("suggestedTimelineId", p.suggestedTimelineId)
                        .putOpt("reportedAvlBalanceMinor", p.reportedAvlBalanceMinor)
                        .putOpt("reportedAvlLimitMinor", p.reportedAvlLimitMinor)
                        .put("detectedCurrencyCode", p.detectedCurrencyCode)
                        .put("foreignAmountDisplay", p.foreignAmountDisplay)
                        .put("status", p.status)
                        .put("createdAt", p.createdAt)
                )
            }
        })

        return root.toString(2)
    }

    suspend fun exportBackupJsonString(): String = withContext(Dispatchers.IO) {
        val s = settings.current()
        val snap = captureBackupSnapshot()
        buildBackupJsonString(s, snap)
    }

    suspend fun exportBackupJsonToStream(outputStream: OutputStream) = withContext(Dispatchers.IO) {
        val bytes = exportBackupJsonString().toByteArray(Charsets.UTF_8)
        BufferedOutputStream(outputStream).use { bos ->
            bos.write(bytes)
            bos.flush()
        }
    }

    suspend fun importBackupJsonString(
        json: String,
        pruneOrphanReceipts: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val root = JSONObject(json)
        val validTimelineIds = mutableSetOf<Long>()
        val validAccountIds = mutableSetOf<Long>()
        val validFundIds = mutableSetOf<Long>()
        val validInvestmentIds = mutableSetOf<Long>()
        val validStreamIds = mutableSetOf<Long>()
        val validCategoryIds = mutableSetOf<Long>()
        val validPersonIds = mutableSetOf<Long>()
        val validEmiLoanIds = mutableSetOf<Long>()
        val validEntryIds = mutableSetOf<Long>()

        fun JSONObject.optValidId(key: String, validIds: Set<Long>): Long? =
            if (isNull(key)) null else optLong(key).takeIf { it in validIds }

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

            root.optJSONArray("timelineEvents")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertTimeline(
                        TimelineEvent(
                            id = id,
                            name = o.getString("name"),
                            emoji = o.optString("emoji", "🧳"),
                            colorIndex = o.optInt("colorIndex", 3),
                            startEpochDay = o.getLong("startEpochDay"),
                            endEpochDay = if (o.isNull("endEpochDay")) null else o.optLong("endEpochDay"),
                            isActive = o.optBoolean("isActive", false),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validTimelineIds.add(id)
                }
            }

            root.optJSONArray("currencies")?.let { arr ->
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(
                            CurrencyProfile(
                                code = o.getString("code"),
                                name = o.optString("name", o.getString("code")),
                                symbol = o.optString("symbol", "₹"),
                                minorDigits = o.optInt("minorDigits", 2),
                                groupingStyle = o.optString("groupingStyle", "INDIAN"),
                                symbolPrefix = o.optBoolean("symbolPrefix", true),
                                rateToBaseMicros = o.optLong("rateToBaseMicros", 1_000_000L),
                            )
                        )
                    }
                }
                if (list.isNotEmpty()) dao.upsertCurrencies(list)
            }

            root.optJSONArray("accounts")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertAccount(
                        Account(
                            id = id,
                            name = o.getString("name"),
                            kind = o.optString("kind", AccountKind.BANK),
                            emoji = o.optString("emoji", "🏦"),
                            colorIndex = o.optInt("colorIndex", 3),
                            last4Digits = o.optString("last4Digits", ""),
                            currencyCode = o.optString("currencyCode", "INR"),
                            openingBalanceMinor = o.optLong("openingBalanceMinor", 0L),
                            cachedBalanceMinor = o.optLong("cachedBalanceMinor", 0L),
                            creditLimitMinor = o.optLong("creditLimitMinor", 0L),
                            billingDayOfMonth = if (o.isNull("billingDayOfMonth")) null else o.optInt("billingDayOfMonth"),
                            dueDayOfMonth = if (o.isNull("dueDayOfMonth")) null else o.optInt("dueDayOfMonth"),
                            includeInLiquid = o.optBoolean("includeInLiquid", true),
                            reminderEnabled = o.optBoolean("reminderEnabled", true),
                            sortOrder = o.optInt("sortOrder", i),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validAccountIds.add(id)
                }
            }

            root.optJSONArray("virtualFunds")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertVirtualFund(
                        VirtualFund(
                            id = id,
                            name = o.getString("name"),
                            fundType = o.optString("fundType", FundType.GOAL),
                            emoji = o.optString("emoji", "🎯"),
                            colorIndex = o.optInt("colorIndex", 3),
                            currencyCode = o.optString("currencyCode", "INR"),
                            openingAllocatedMinor = o.optLong("openingAllocatedMinor", 0L),
                            allocatedMinor = o.optLong("allocatedMinor", 0L),
                            targetMinor = if (o.isNull("targetMinor")) null else o.optLong("targetMinor"),
                            targetEpochDay = if (o.isNull("targetEpochDay")) null else o.optLong("targetEpochDay"),
                            targetRunwayMonths = o.optDouble("targetRunwayMonths", 6.0).toFloat(),
                            notes = o.optString("notes", ""),
                            sortOrder = o.optInt("sortOrder", i),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validFundIds.add(id)
                }
            }

            root.optJSONArray("investments")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertInvestment(
                        Investment(
                            id = id,
                            name = o.getString("name"),
                            assetClass = o.optString("assetClass", AssetClass.MUTUAL_FUND),
                            emoji = o.optString("emoji", "📈"),
                            colorIndex = o.optInt("colorIndex", 3),
                            currencyCode = o.optString("currencyCode", "INR"),
                            openingInvestedMinor = o.optLong("openingInvestedMinor", 0L),
                            investedPrincipalMinor = o.optLong("investedPrincipalMinor", 0L),
                            notes = o.optString("notes", ""),
                            sortOrder = o.optInt("sortOrder", i),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validInvestmentIds.add(id)
                }
            }

            root.optJSONArray("incomeStreams")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertIncomeStream(
                        IncomeStream(
                            id = id,
                            name = o.getString("name"),
                            emoji = o.optString("emoji", "💼"),
                            colorIndex = o.optInt("colorIndex", 3),
                            splitBlueprintJson = o.optString("splitBlueprintJson", ""),
                            sortOrder = o.optInt("sortOrder", i),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validStreamIds.add(id)
                }
            }

            root.optJSONArray("categories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertCategory(
                        Category(
                            id = id,
                            name = o.getString("name"),
                            emoji = o.optString("emoji", "🍜"),
                            colorIndex = o.optInt("colorIndex", 2),
                            isEssential = o.optBoolean("isEssential", true),
                            monthlyBudgetMinor = if (o.isNull("monthlyBudgetMinor")) null else o.optLong("monthlyBudgetMinor"),
                            sortOrder = o.optInt("sortOrder", i),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validCategoryIds.add(id)
                }
            }

            root.optJSONArray("people")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertPerson(
                        Person(
                            id = id,
                            name = o.getString("name"),
                            emoji = o.optString("emoji", "🤝"),
                            colorIndex = o.optInt("colorIndex", 4),
                            openingNetMinor = o.optLong("openingNetMinor", 0L),
                            netBalanceMinor = o.optLong("netBalanceMinor", 0L),
                            phoneOrHandle = o.optString("phoneOrHandle", ""),
                            notes = o.optString("notes", ""),
                            archived = o.optBoolean("archived", false),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validPersonIds.add(id)
                }
            }

            root.optJSONArray("emiLoans")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.getLong("id")
                    dao.insertEmiLoan(
                        EmiLoan(
                            id = id,
                            title = o.getString("title"),
                            kind = o.optString("kind", "CARD_EMI"),
                            linkedCardAccountId = o.optValidId("linkedCardAccountId", validAccountIds),
                            emoji = o.optString("emoji", "📆"),
                            colorIndex = o.optInt("colorIndex", 1),
                            currencyCode = o.optString("currencyCode", "INR"),
                            principalMinor = o.getLong("principalMinor"),
                            interestOrFeeMinor = o.optLong("interestOrFeeMinor", 0L),
                            remainingPrincipalMinor = o.optLong("remainingPrincipalMinor", 0L),
                            monthlyInstallmentMinor = o.getLong("monthlyInstallmentMinor"),
                            totalMonths = o.optInt("totalMonths", 6),
                            initialPaidMonths = o.optInt("initialPaidMonths", 0),
                            paidMonths = o.optInt("paidMonths", 0),
                            billingDayOfMonth = o.optInt("billingDayOfMonth", 5),
                            nextDueEpochDay = o.optLong("nextDueEpochDay", Dates.todayEpochDay()),
                            categoryId = o.optValidId("categoryId", validCategoryIds),
                            notes = o.optString("notes", ""),
                            active = o.optBoolean("active", true),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                    validEmiLoanIds.add(id)
                }
            }

            val lineItemsByEntry = mutableMapOf<Long, MutableList<EntryLineItem>>()
            root.optJSONArray("lineItems")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val eid = o.getLong("entryId")
                    lineItemsByEntry.getOrPut(eid) { mutableListOf() }.add(
                        EntryLineItem(
                            id = o.optLong("id", 0L),
                            entryId = eid,
                            title = o.getString("title"),
                            amountMinor = o.optLong("amountMinor", 0L),
                            sortOrder = o.optInt("sortOrder", i),
                        )
                    )
                }
            }

            val entriesToInsert = mutableListOf<LedgerEntry>()
            val lineItemsToInsert = mutableListOf<EntryLineItem>()
            root.optJSONArray("entries")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val eid = o.getLong("id")
                    val items = lineItemsByEntry[eid] ?: emptyList()
                    val e = LedgerEntry(
                        id = eid,
                        type = o.getString("type"),
                        amountMinor = o.getLong("amountMinor"),
                        currencyCode = o.optString("currencyCode", "INR"),
                        fxRateMicros = o.optLong("fxRateMicros", 1_000_000L),
                        baseAmountMinor = o.optLong("baseAmountMinor", o.getLong("amountMinor")),
                        title = o.getString("title"),
                        merchantOrPerson = o.optString("merchantOrPerson", ""),
                        note = o.optString("note", ""),
                        referenceId = o.optString("referenceId", ""),
                        rawSms = o.optString("rawSms", ""),
                        epochDay = o.getLong("epochDay"),
                        timeMinutes = if (o.isNull("timeMinutes")) null else o.optInt("timeMinutes"),
                        accountId = o.optValidId("accountId", validAccountIds),
                        targetAccountId = o.optValidId("targetAccountId", validAccountIds),
                        categoryId = o.optValidId("categoryId", validCategoryIds),
                        incomeStreamId = o.optValidId("incomeStreamId", validStreamIds),
                        virtualFundId = o.optValidId("virtualFundId", validFundIds),
                        investmentId = o.optValidId("investmentId", validInvestmentIds),
                        personId = o.optValidId("personId", validPersonIds),
                        emiLoanId = o.optValidId("emiLoanId", validEmiLoanIds),
                        timelineId = o.optValidId("timelineId", validTimelineIds),
                        splitRecoverableMinor = o.optLong("splitRecoverableMinor", 0L),
                        worthItTag = o.optInt("worthItTag", 0),
                        pinned = o.optBoolean("pinned", false),
                        attachmentPath = if (o.isNull("attachmentPath")) null else o.optString("attachmentPath").takeIf { it.isNotBlank() },
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    )
                    entriesToInsert.add(e.copy(searchableText = buildSearchableText(e, items)))
                    if (items.isNotEmpty()) lineItemsToInsert.addAll(items)
                    validEntryIds.add(eid)
                }
            }
            if (entriesToInsert.isNotEmpty()) {
                entriesToInsert.chunked(500).forEach { dao.insertEntries(it) }
            }
            if (lineItemsToInsert.isNotEmpty()) {
                lineItemsToInsert.chunked(500).forEach { dao.insertLineItems(it) }
            }

            val splitRows = root.optJSONArray("entrySplits")
            if (splitRows != null) {
                val list = buildList {
                    for (i in 0 until splitRows.length()) {
                        val o = splitRows.getJSONObject(i)
                        val eid = o.getLong("entryId")
                        val pid = o.getLong("personId")
                        if (eid !in validEntryIds || pid !in validPersonIds) continue
                        add(
                            EntrySplit(
                                id = o.optLong("id", 0L),
                                entryId = eid,
                                personId = pid,
                                amountMinor = o.getLong("amountMinor"),
                            )
                        )
                    }
                }
                if (list.isNotEmpty()) {
                    list.chunked(500).forEach { dao.insertEntrySplits(it) }
                }
            }

            root.optJSONArray("recurringRules")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.insertRecurringRule(
                        RecurringRule(
                            id = o.getLong("id"),
                            title = o.getString("title"),
                            entryType = o.optString("entryType", EntryType.EXPENSE),
                            amountMinor = o.getLong("amountMinor"),
                            currencyCode = o.optString("currencyCode", "INR"),
                            frequency = o.optString("frequency", "MONTHLY"),
                            nextEpochDay = o.getLong("nextEpochDay"),
                            reminderMinutes = if (o.isNull("reminderMinutes")) null else o.optInt("reminderMinutes"),
                            accountId = o.optValidId("accountId", validAccountIds),
                            targetAccountId = o.optValidId("targetAccountId", validAccountIds),
                            categoryId = o.optValidId("categoryId", validCategoryIds),
                            incomeStreamId = o.optValidId("incomeStreamId", validStreamIds),
                            investmentId = o.optValidId("investmentId", validInvestmentIds),
                            virtualFundId = o.optValidId("virtualFundId", validFundIds),
                            notes = o.optString("notes", ""),
                            active = o.optBoolean("active", true),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                }
            }

            val pendingToInsert = mutableListOf<PendingSmsItem>()
            root.optJSONArray("pendingSmsItems")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    pendingToInsert.add(
                        PendingSmsItem(
                            id = o.optLong("id", 0L),
                            externalKey = o.getString("externalKey"),
                            sender = o.optString("sender", ""),
                            rawBody = o.optString("rawBody", ""),
                            smsTimestampMillis = o.optLong("smsTimestampMillis", 0L),
                            epochDay = o.optLong("epochDay", Dates.todayEpochDay()),
                            detectedType = o.optString("detectedType", EntryType.EXPENSE),
                            amountMinor = o.optLong("amountMinor", 0L),
                            accountLast4 = o.optString("accountLast4", ""),
                            targetAccountLast4 = o.optString("targetAccountLast4", ""),
                            isCreditCardHint = o.optBoolean("isCreditCardHint", false),
                            matchedAccountId = o.optValidId("matchedAccountId", validAccountIds),
                            matchedTargetAccountId = o.optValidId("matchedTargetAccountId", validAccountIds),
                            suggestedTitle = o.optString("suggestedTitle", ""),
                            merchant = o.optString("merchant", ""),
                            referenceId = o.optString("referenceId", ""),
                            suggestedCategoryId = o.optValidId("suggestedCategoryId", validCategoryIds),
                            suggestedStreamId = o.optValidId("suggestedStreamId", validStreamIds),
                            suggestedInvestmentId = o.optValidId("suggestedInvestmentId", validInvestmentIds),
                            suggestedEmiLoanId = o.optValidId("suggestedEmiLoanId", validEmiLoanIds),
                            suggestedPersonId = o.optValidId("suggestedPersonId", validPersonIds),
                            suggestedTimelineId = o.optValidId("suggestedTimelineId", validTimelineIds),
                            reportedAvlBalanceMinor = if (o.isNull("reportedAvlBalanceMinor")) null else o.optLong("reportedAvlBalanceMinor"),
                            reportedAvlLimitMinor = if (o.isNull("reportedAvlLimitMinor")) null else o.optLong("reportedAvlLimitMinor"),
                            detectedCurrencyCode = o.optString("detectedCurrencyCode", ""),
                            foreignAmountDisplay = o.optString("foreignAmountDisplay", ""),
                            status = o.optString("status", PendingSmsStatus.PENDING),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        )
                    )
                }
            }
            if (pendingToInsert.isNotEmpty()) {
                pendingToInsert.chunked(500).forEach { dao.insertPendingSmsAll(it) }
            }

            seedDefaultCurrenciesAndCategoriesIfEmptyInternal()
            reconcileAllBalancesInternal()
        }

        if (pruneOrphanReceipts) {
            pruneUnreferencedReceiptFilesInternal(minAgeMillis = 0L)
        }
        com.lokesh.tally.util.StatementDraftStorage.clearAllDrafts(appContext)

        val settingsObj = root.optJSONObject("settings")
        if (settingsObj != null) {
            val defaults = AppSettings()
            val grouping = if (settingsObj.optString("groupingStyle") == "INTERNATIONAL") {
                com.lokesh.tally.util.GroupingStyle.INTERNATIONAL
            } else {
                com.lokesh.tally.util.GroupingStyle.INDIAN
            }
            val mutedSenders = buildSet {
                settingsObj.optJSONArray("smsMutedSenders")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i).trim().uppercase()
                        if (v.isNotEmpty()) add(v)
                    }
                }
            }
            val hasSmsPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.READ_SMS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val anchorMillis = settingsObj.optLong("smsEnabledAnchorMillis", defaults.smsEnabledAnchorMillis)
            val restoreSmsEnabled = settingsObj.optBoolean("smsTrackingEnabled", false) && hasSmsPerm && anchorMillis > 0L
            val restoredAdjustedDays = filterRestoredAccountBalanceAdjustedDays(
                settingsObj.optString("accountBalanceAdjustedDays", ""),
                validAccountIds,
            )

            settings.restoreFromBackup(
                userName = settingsObj.optString("userName", defaults.userName),
                themeMode = settingsObj.optInt("themeMode", defaults.themeMode),
                amoled = settingsObj.optBoolean("amoled", defaults.amoled),
                accentIndex = settingsObj.optInt("accentIndex", defaults.accentIndex),
                haptics = settingsObj.optBoolean("haptics", defaults.haptics),
                blurOnStartup = settingsObj.optBoolean("blurOnStartup", defaults.blurOnStartup),
                currencySpec = CurrencySpec(
                    code = settingsObj.optString("currencyCode", defaults.currencyCode),
                    name = settingsObj.optString("currencyCode", defaults.currencyCode),
                    symbol = settingsObj.optString("currencySymbol", defaults.currencySymbol),
                    minorDigits = settingsObj.optInt("minorDigits", defaults.minorDigits),
                    grouping = grouping,
                    symbolPrefix = settingsObj.optBoolean("symbolPrefix", defaults.symbolPrefix),
                ),
                monthlySpendCapMinor = settingsObj.optLong("monthlySpendCapMinor", defaults.monthlySpendCapMinor),
                useMonthlySpendCap = settingsObj.optBoolean("useMonthlySpendCap", defaults.useMonthlySpendCap),
                defaultAccountId = settingsObj.optValidId("defaultAccountId", validAccountIds),
                lastExpenseAccountId = settingsObj.optValidId("lastExpenseAccountId", validAccountIds),
                lastIncomeAccountId = settingsObj.optValidId("lastIncomeAccountId", validAccountIds),
                hourlyWorthAuto = settingsObj.optBoolean("hourlyWorthAuto", defaults.hourlyWorthAuto),
                hourlyWorthWorkHoursPerMonth = settingsObj.optInt("hourlyWorthWorkHoursPerMonth", defaults.hourlyWorthWorkHoursPerMonth),
                hourlyWorthCustomMinor = settingsObj.optLong("hourlyWorthCustomMinor", defaults.hourlyWorthCustomMinor),
                pulseShowTodaySpend = settingsObj.optBoolean("pulseShowTodaySpend", defaults.pulseShowTodaySpend),
                pulseShowBudgetBar = settingsObj.optBoolean("pulseShowBudgetBar", defaults.pulseShowBudgetBar),
                pulseShowHourlyWorth = settingsObj.optBoolean("pulseShowHourlyWorth", defaults.pulseShowHourlyWorth),
                pulseShowTodayHours = settingsObj.optBoolean("pulseShowTodayHours", defaults.pulseShowTodayHours),
                pulseShowUnallocated = settingsObj.optBoolean("pulseShowUnallocated", defaults.pulseShowUnallocated),
                pulseShowSavingsRate = settingsObj.optBoolean("pulseShowSavingsRate", defaults.pulseShowSavingsRate),
                pulseShowZeroSpendDays = settingsObj.optBoolean("pulseShowZeroSpendDays", defaults.pulseShowZeroSpendDays),
                smsTrackingEnabled = restoreSmsEnabled,
                smsEnabledAnchorMillis = anchorMillis,
                smsLastScannedMillis = settingsObj.optLong("smsLastScannedMillis", defaults.smsLastScannedMillis),
                smsMutedSenders = mutedSenders,
                accountBalanceAdjustedDays = restoredAdjustedDays,
            )
        } else {
            settings.clearAccountBalanceAdjustedDays()
        }
        val restoredLastScanned = settings.current().smsLastScannedMillis
        if (restoredLastScanned > 0L) {
            dao.pruneOldPendingSmsTombstones(restoredLastScanned - 90L * 24L * 3600_000L)
        }
        TallyReminders.rescheduleAll(appContext, this@TallyRepository)
    }

    suspend fun exportZipBundle(outputStream: OutputStream) = withContext(Dispatchers.IO) {
        val s = settings.current()
        val snap = captureBackupSnapshot()
        val jsonBytes = buildBackupJsonString(s, snap).toByteArray(Charsets.UTF_8)
        val referencedNames = snap.entries
            .mapNotNull { it.attachmentPath?.takeIf { p -> p.isNotBlank() }?.let { p -> File(p).name } }
            .toSet()
        ZipOutputStream(BufferedOutputStream(outputStream)).use { zos ->
            zos.putNextEntry(ZipEntry("tally_backup.json"))
            zos.write(jsonBytes)
            zos.closeEntry()

            val receiptFiles = ReceiptStorage.receiptsDir(appContext).listFiles()
                ?.filter { it.isFile && it.name in referencedNames }
                ?: emptyList()
            val buf = ByteArray(8192)
            for (rf in receiptFiles) {
                zos.putNextEntry(ZipEntry("receipts/${rf.name}"))
                FileInputStream(rf).use { fis ->
                    var read: Int
                    while (fis.read(buf).also { read = it } > 0) {
                        zos.write(buf, 0, read)
                    }
                }
                zos.closeEntry()
            }
        }
    }

    suspend fun importZipBundleOrJson(inputStream: InputStream) = withContext(Dispatchers.IO) {
        val (isZip, pbStream) = peekIsZipArchive(inputStream)
        if (isZip) {
            var jsonPayload: String? = null
            var totalReceiptBytes = 0L
            val tmpDir = File(appContext.cacheDir, "restore_receipts_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                ZipInputStream(pbStream).use { zis ->
                    var entry = zis.nextEntry
                    val buf = ByteArray(8192)
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            if (entry.name.endsWith("tally_backup.json") || entry.name.endsWith(".json")) {
                                jsonPayload = readLimitedUtf8(zis, MAX_RESTORE_JSON_BYTES)
                            } else if (entry.name.startsWith("receipts/")) {
                                val safeName = sanitizeZipReceiptFileName(entry.name)
                                if (safeName != null) {
                                    var entryBytes = 0L
                                    FileOutputStream(File(tmpDir, safeName)).use { fos ->
                                        while (true) {
                                            val r = zis.read(buf)
                                            if (r <= 0) break
                                            entryBytes += r
                                            totalReceiptBytes += r
                                            if (entryBytes > MAX_RESTORE_RECEIPT_FILE_BYTES || totalReceiptBytes > MAX_RESTORE_TOTAL_RECEIPT_BYTES) {
                                                throw IllegalArgumentException("Backup receipts exceed safe size limit")
                                            }
                                            fos.write(buf, 0, r)
                                        }
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                val validJson = jsonPayload ?: error("No tally_backup.json found in ZIP archive")
                importBackupJsonString(validJson, pruneOrphanReceipts = false)
                val receiptsDir = ReceiptStorage.receiptsDir(appContext)
                tmpDir.listFiles()?.forEach { src ->
                    if (src.isFile) {
                        src.copyTo(File(receiptsDir, src.name), overwrite = true)
                    }
                }
                pruneUnreferencedReceiptFilesInternal(minAgeMillis = 0L)
            } finally {
                tmpDir.deleteRecursively()
            }
        } else {
            val jsonText = readLimitedUtf8(pbStream, MAX_RESTORE_JSON_BYTES)
            importBackupJsonString(jsonText, pruneOrphanReceipts = true)
        }
    }

    suspend fun exportLedgerCsvString(): String = withContext(Dispatchers.IO) {
        val spec = settings.current().currencySpec
        val (accMap, catMap, streamMap, fundMap, invMap, personMap, timelineMap, itemsByEntry, splitsByEntry, entriesNewestFirst) =
            db.withTransaction {
                val accs = dao.getAllAccounts().associateBy { it.id }
                val cats = dao.getAllCategories().associateBy { it.id }
                val streams = dao.getAllIncomeStreams().associateBy { it.id }
                val funds = dao.getAllVirtualFunds().associateBy { it.id }
                val invs = dao.getAllInvestments().associateBy { it.id }
                val people = dao.getAllPeople().associateBy { it.id }
                val timelines = dao.getAllTimelines().associateBy { it.id }
                val items = dao.getAllLineItems().groupBy { it.entryId }
                val splits = dao.getAllEntrySplits().groupBy { it.entryId }
                val entries = dao.getAllEntriesChronological().asReversed()
                CsvExportSnapshot(accs, cats, streams, funds, invs, people, timelines, items, splits, entries)
            }

        fun csvEscape(v: String): String {
            val needsQuotes = v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
            return if (!needsQuotes) v else "\"${v.replace("\"", "\"\"")}\""
        }

        val sb = StringBuilder(4096)
        sb.append("Date,Time,Type,Title,Where_Or_Person,Amount,Currency,Account,Target_Account,Category,Income_Stream,Fund,Investment,Person_Split,Recoverable_Split,Pinned_Warranty,Worth_It,Reference_ID,Line_Items,Notes,Trip_Timeline\n")

        for (e in entriesNewestFirst) {
            val rowSpec = if (e.currencyCode == spec.code) spec else CurrencySpec.byCode(e.currencyCode)
            val dateIso = java.time.LocalDate.ofEpochDay(e.epochDay).toString()
            val timeStr = e.timeMinutes?.let { Dates.formatTime(it) }.orEmpty()
            val majorStr = String.format(Locale.US, "%.${rowSpec.minorDigits}f", e.amountMinor.toDouble() / rowSpec.scaleFactor.toDouble())
            val splitStr = if (e.splitRecoverableMinor > 0L) {
                String.format(Locale.US, "%.${rowSpec.minorDigits}f", e.splitRecoverableMinor.toDouble() / rowSpec.scaleFactor.toDouble())
            } else ""
            val worthLabel = when (e.worthItTag) {
                WorthItTag.WORTH_IT -> "Worth it"
                WorthItTag.IMPULSE -> "Impulse"
                else -> ""
            }
            val itemsJoined = itemsByEntry[e.id]?.joinToString(" | ") {
                "${it.title} (${MoneyFormat.format(it.amountMinor, rowSpec)})"
            }.orEmpty()
            val entrySplits = splitsByEntry[e.id].orEmpty()
            val personSplitCol = when {
                entrySplits.size >= 2 -> entrySplits.joinToString(" | ") { sp ->
                    "${personMap[sp.personId]?.name ?: "Friend"} (${MoneyFormat.format(sp.amountMinor, rowSpec)})"
                }
                entrySplits.size == 1 -> personMap[entrySplits[0].personId]?.name.orEmpty()
                else -> personMap[e.personId]?.name.orEmpty()
            }

            val isRefundRow = IndianSmsEngine.isNonIncomeRefundOrCardCredit(e, accMap)
            val cols = listOf(
                dateIso,
                timeStr,
                if (isRefundRow) "REFUND" else e.type,
                e.title,
                e.merchantOrPerson,
                majorStr,
                e.currencyCode,
                accMap[e.accountId]?.name.orEmpty(),
                accMap[e.targetAccountId]?.name.orEmpty(),
                catMap[e.categoryId]?.name.orEmpty(),
                streamMap[e.incomeStreamId]?.name.orEmpty(),
                fundMap[e.virtualFundId]?.name.orEmpty(),
                invMap[e.investmentId]?.name.orEmpty(),
                personSplitCol,
                splitStr,
                if (e.pinned) "Yes" else "",
                worthLabel,
                e.referenceId,
                itemsJoined,
                e.note,
                timelineMap[e.timelineId]?.name.orEmpty(),
            )
            sb.append(cols.joinToString(",") { csvEscape(it) }).append('\n')
        }
        sb.toString()
    }

    suspend fun exportLedgerCsvToStream(outputStream: OutputStream) = withContext(Dispatchers.IO) {
        val bytes = exportLedgerCsvString().toByteArray(Charsets.UTF_8)
        BufferedOutputStream(outputStream).use { bos ->
            bos.write(bytes)
            bos.flush()
        }
    }

    private data class CsvExportSnapshot(
        val accMap: Map<Long, Account>,
        val catMap: Map<Long, Category>,
        val streamMap: Map<Long, IncomeStream>,
        val fundMap: Map<Long, VirtualFund>,
        val invMap: Map<Long, Investment>,
        val personMap: Map<Long, Person>,
        val timelineMap: Map<Long, TimelineEvent>,
        val itemsByEntry: Map<Long, List<EntryLineItem>>,
        val splitsByEntry: Map<Long, List<EntrySplit>>,
        val entriesNewestFirst: List<LedgerEntry>,
    )

    // ---------- Opt-In Future-Only SMS Staging & User-Confirmed Sync (Zero Silent DB Mutations) ----------

    /**
     * Parses and stages a single future SMS into `pending_sms_items` ONLY.
     * Strictly ignores any SMS older than `settings.smsEnabledAnchorMillis`.
     * Never modifies `ledger_entries` or `accounts`.
     */
    suspend fun ingestIncomingSms(
        sender: String,
        body: String,
        smsTimestampMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        val s = settings.current()
        if (!s.smsTrackingEnabled || s.smsEnabledAnchorMillis <= 0L) return@withContext false
        if (smsTimestampMillis < s.smsEnabledAnchorMillis) return@withContext false

        val parsed = com.lokesh.tally.util.IndianSmsEngine.parse(
            sender = sender,
            body = body,
            smsTimestampMillis = smsTimestampMillis,
            spec = s.currencySpec,
            mutedSenderCores = s.smsMutedSenders,
        ) ?: return@withContext false

        smsInboxSyncMutex.withLock {
            stageParsedSmsBatchInternal(listOf(parsed), s) > 0
        }
    }

    /**
     * Reads `content://sms/inbox` strictly for messages that arrived AT OR AFTER
     * `smsEnabledAnchorMillis` (catches any SMS that arrived while the phone was rebooted
     * or Tally was not in memory, while NEVER reading pre-permission historical SMS).
     */
    suspend fun syncFutureSmsFromSystemInbox(): Int = withContext(Dispatchers.IO) {
        smsInboxSyncMutex.withLock {
            val s = settings.current()
            if (!s.smsTrackingEnabled || s.smsEnabledAnchorMillis <= 0L) return@withLock 0
            val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.READ_SMS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasPerm) return@withLock 0

            // Allow 2-minute overlap for out-of-order inbox writes, strictly floored at smsEnabledAnchorMillis!
            val minTimestamp = maxOf(s.smsEnabledAnchorMillis, s.smsLastScannedMillis - 120_000L)
            var maxSeenTimestamp = s.smsLastScannedMillis
            val parsedCandidates = ArrayList<com.lokesh.tally.util.ParsedIndianSms>()

            try {
                appContext.contentResolver.query(
                    android.provider.Telephony.Sms.Inbox.CONTENT_URI,
                    arrayOf(
                        android.provider.Telephony.Sms.ADDRESS,
                        android.provider.Telephony.Sms.BODY,
                        android.provider.Telephony.Sms.DATE,
                    ),
                    "${android.provider.Telephony.Sms.DATE} >= ?",
                    arrayOf(minTimestamp.toString()),
                    "${android.provider.Telephony.Sms.DATE} ASC"
                )?.use { cursor ->
                    val addrIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.ADDRESS)
                    val bodyIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.BODY)
                    val dateIdx = cursor.getColumnIndex(android.provider.Telephony.Sms.DATE)
                    if (addrIdx < 0 || bodyIdx < 0 || dateIdx < 0) return@use

                    while (cursor.moveToNext()) {
                        val addr = cursor.getString(addrIdx).orEmpty()
                        val body = cursor.getString(bodyIdx).orEmpty()
                        val dateMillis = cursor.getLong(dateIdx)
                        if (dateMillis > maxSeenTimestamp) maxSeenTimestamp = dateMillis
                        if (dateMillis >= s.smsEnabledAnchorMillis && addr.isNotBlank() && body.isNotBlank()) {
                            val parsed = com.lokesh.tally.util.IndianSmsEngine.parse(
                                sender = addr,
                                body = body,
                                smsTimestampMillis = dateMillis,
                                spec = s.currencySpec,
                                mutedSenderCores = s.smsMutedSenders,
                            )
                            if (parsed != null) {
                                parsedCandidates.add(parsed)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return@withLock 0
            }

            val stagedCount = if (parsedCandidates.isNotEmpty()) {
                stageParsedSmsBatchInternal(parsedCandidates, s)
            } else 0

            // Advance watermark strictly AFTER staging commits cleanly (never past failed/cancelled rows)
            if (maxSeenTimestamp > s.smsLastScannedMillis) {
                settings.updateSmsLastScannedMillis(maxSeenTimestamp)
            }
            stagedCount
        }
    }

    private suspend fun stageParsedSmsBatchInternal(
        parsedList: List<com.lokesh.tally.util.ParsedIndianSms>,
        s: AppSettings,
    ): Int = db.withTransaction {
        if (parsedList.isEmpty()) return@withTransaction 0

        // 1. Exact externalKey dedup FIRST (covers PENDING, CONFIRMED, and DISMISSED tombstones)
        val unseen = parsedList
            .distinctBy { it.externalKey }
            .filter { dao.findPendingSmsByExternalKey(it.externalKey) == null }
        if (unseen.isEmpty()) return@withTransaction 0

        val allAccounts = dao.getAllAccounts().filter { !it.archived }
        val allCategories = dao.getAllCategories().filter { !it.archived }
        val allStreams = dao.getAllIncomeStreams().filter { !it.archived }
        val allInvestments = dao.getAllInvestments().filter { !it.archived }
        val allLoans = dao.getAllEmiLoans().filter { it.active }
        val recentEntries = dao.getAllEntriesChronological().asReversed()
        val memoryIndex = IndianSmsEngine.buildCounterpartyMemoryIndex(recentEntries)
        val activeInvIds = allInvestments.map { it.id }.toSet()
        val activeLoanIds = allLoans.map { it.id }.toSet()
        val activeTimeline = dao.getEffectiveActiveTimeline(Dates.todayEpochDay())
        val activeTripExpenses = if (activeTimeline != null) {
            recentEntries.filter { it.timelineId == activeTimeline.id && it.type == EntryType.EXPENSE }
        } else emptyList()

        var stagedCount = 0
        for (parsed in unseen) {
            val matchedAcc = com.lokesh.tally.util.IndianSmsEngine.matchAccountForSms(
                last4 = parsed.accountLast4,
                isCreditCardHint = parsed.isCreditCardHint,
                accounts = allAccounts,
                defaultLiquidAccountId = s.defaultAccountId,
                senderCore = parsed.senderCore,
                rawBody = parsed.rawBody,
                isDebitCardSpend = parsed.isDebitCardSpend,
            )

            val matchedTargetAcc = if (parsed.detectedType == EntryType.CARD_BILL_PAYMENT) {
                com.lokesh.tally.util.IndianSmsEngine.matchAccountForSms(
                    last4 = parsed.targetAccountLast4,
                    isCreditCardHint = true,
                    accounts = allAccounts,
                    defaultLiquidAccountId = null,
                    senderCore = parsed.senderCore,
                    rawBody = parsed.rawBody,
                ) ?: allAccounts.filter { it.kind == AccountKind.CREDIT_CARD }.takeIf { it.size == 1 }?.first()
            } else null

            // 2. Reference ID (UTR / RRN) check: skip only same-direction duplicates, OR pair opposite legs sharing the same UTR!
            var skipCurrent = false
            if (parsed.referenceId.isNotBlank()) {
                val incomingLegs = entryDirectionLegs(parsed.detectedType, matchedAcc?.id, matchedTargetAcc?.id)
                val sameRefLedger = dao.findEntriesByReferenceId(parsed.referenceId)
                if (sameRefLedger.any { e ->
                        sharesCompatibleDirectionLeg(incomingLegs, entryDirectionLegs(e.type, e.accountId, e.targetAccountId))
                    }
                ) {
                    continue
                }

                val sameRefPending = dao.findPendingSmsByReferenceId(parsed.referenceId)
                for (existing in sameRefPending) {
                    if (existing.amountMinor == parsed.amountMinor && existing.status == PendingSmsStatus.PENDING) {
                        val mergedCardPay = tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                        if (mergedCardPay != null) {
                            dao.updatePendingSms(mergedCardPay)
                            skipCurrent = true
                            break
                        }
                        val mergedTransfer = tryMergeIntoSelfTransfer(
                            existing = existing,
                            incoming = parsed,
                            incomingAcc = matchedAcc,
                            allAccounts = allAccounts,
                            userName = s.userName,
                            hasMatchingReference = true,
                        )
                        if (mergedTransfer != null) {
                            dao.updatePendingSms(mergedTransfer)
                            skipCurrent = true
                            break
                        }
                    }
                    val existingLegs = entryDirectionLegs(
                        existing.detectedType,
                        existing.matchedAccountId,
                        existing.matchedTargetAccountId,
                    )
                    // Only drop when the same direction leg already exists; allow opposite-direction reversals/mandate refunds!
                    if (sharesCompatibleDirectionLeg(incomingLegs, existingLegs)) {
                        skipCurrent = true
                        break
                    }
                }
            }
            if (skipCurrent) continue

            // 3. Cross-SMS Pairing within ±24h:
            //    3a. Normalized UTR/RRN match (e.g. "UPI635117358392" vs "635117358392") for Card Bill Pay or Self-Transfer
            //    3b. Credit Card Bill Payment (Bank debit via Amazon Pay / CRED / CheQ / BBPS / NEFT / IMPS + Card payment receipt)
            //    3c. No-UTR Self-Transfer between 2 distinct owned liquid accounts (±30m, or ±2h when user's own name / SELF appears)
            val canPairInBaseCurrency = parsed.detectedCurrencyCode.isBlank() ||
                parsed.detectedCurrencyCode.equals(s.currencyCode, ignoreCase = true)
            val window24h = if (canPairInBaseCurrency) {
                dao.findPendingSmsInWindow(
                    minMillis = parsed.smsTimestampMillis - 86_400_000L,
                    maxMillis = parsed.smsTimestampMillis + 86_400_000L,
                ).filter {
                    it.status == PendingSmsStatus.PENDING &&
                        it.amountMinor == parsed.amountMinor &&
                        !it.requiresManualCurrencyConversion(s.currencyCode)
                }
            } else emptyList()

            val incomingNormRef = normalizeReferenceForPairing(parsed.referenceId)
            if (incomingNormRef.length >= 7) {
                for (existing in window24h) {
                    val existingNormRef = normalizeReferenceForPairing(existing.referenceId)
                    if (existingNormRef == incomingNormRef) {
                        val mergedCardPay = tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                        if (mergedCardPay != null) {
                            dao.updatePendingSms(mergedCardPay)
                            skipCurrent = true
                            break
                        }
                        val mergedTransfer = tryMergeIntoSelfTransfer(
                            existing = existing,
                            incoming = parsed,
                            incomingAcc = matchedAcc,
                            allAccounts = allAccounts,
                            userName = s.userName,
                            hasMatchingReference = true,
                        )
                        if (mergedTransfer != null) {
                            dao.updatePendingSms(mergedTransfer)
                            skipCurrent = true
                            break
                        }
                    }
                }
            }
            if (skipCurrent) continue

            for (existing in window24h) {
                val mergedCardPay = tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                if (mergedCardPay != null) {
                    dao.updatePendingSms(mergedCardPay)
                    skipCurrent = true
                    break
                }
            }
            if (skipCurrent) continue

            for (existing in window24h) {
                val deltaMillis = kotlin.math.abs(existing.smsTimestampMillis - parsed.smsTimestampMillis)
                val maxAllowedMillis = if (hasSelfOrUserHint(existing, parsed, s.userName)) 7_200_000L else 1_800_000L
                if (deltaMillis <= maxAllowedMillis) {
                    val mergedTransfer = tryMergeIntoSelfTransfer(
                        existing = existing,
                        incoming = parsed,
                        incomingAcc = matchedAcc,
                        allAccounts = allAccounts,
                        userName = s.userName,
                        hasMatchingReference = false,
                    )
                    if (mergedTransfer != null) {
                        dao.updatePendingSms(mergedTransfer)
                        skipCurrent = true
                        break
                    }
                }
            }
            if (skipCurrent) continue

            val debitRecall = if (
                parsed.detectedType == EntryType.EXPENSE ||
                parsed.detectedType == EntryType.INVEST_BUY ||
                parsed.detectedType == EntryType.LOAN_EMI_PAYMENT
            ) {
                IndianSmsEngine.recallHistoricalDebit(
                    parsed = parsed,
                    pastEntries = recentEntries,
                    categories = allCategories,
                    activeInvestmentIds = activeInvIds,
                    activeLoanIds = activeLoanIds,
                    memoryIndex = memoryIndex,
                )
            } else null

            val recalledType = debitRecall?.detectedType ?: parsed.detectedType
            val suggestedTitleResolved = when {
                debitRecall != null -> debitRecall.suggestedTitle
                parsed.detectedType == EntryType.INCOME ->
                    IndianSmsEngine.suggestHistoricalIncomeTitle(parsed, recentEntries, memoryIndex = memoryIndex)
                else -> parsed.suggestedTitle
            }

            val suggestedStreamId = if (recalledType == EntryType.INCOME) {
                com.lokesh.tally.util.IndianSmsEngine.suggestIncomeStreamId(
                    title = parsed.suggestedTitle,
                    rawBody = parsed.rawBody,
                    streams = allStreams,
                    isCreditCardHint = parsed.isCreditCardHint || matchedAcc?.kind == AccountKind.CREDIT_CARD,
                    pastEntries = recentEntries,
                    memoryIndex = memoryIndex,
                )
            } else null

            val isIncomeRefund = recalledType == EntryType.INCOME && suggestedStreamId == null
            val suggestedCatId = when {
                recalledType == EntryType.EXPENSE -> {
                    debitRecall?.suggestedCategoryId ?: IndianSmsEngine.suggestCategoryId(
                        merchant = parsed.merchant,
                        title = suggestedTitleResolved,
                        rawBody = parsed.rawBody,
                        categories = allCategories,
                        pastEntries = recentEntries,
                        memoryIndex = memoryIndex,
                    )
                }
                isIncomeRefund -> {
                    IndianSmsEngine.suggestRefundCategoryId(
                        merchant = parsed.merchant,
                        title = suggestedTitleResolved,
                        rawBody = parsed.rawBody,
                        categories = allCategories,
                        pastEntries = recentEntries,
                        memoryIndex = memoryIndex,
                    )
                }
                else -> null
            }

            val suggestedInvId = when {
                recalledType != EntryType.INVEST_BUY -> null
                debitRecall?.suggestedInvestmentId != null -> debitRecall.suggestedInvestmentId
                allInvestments.isNotEmpty() -> {
                    allInvestments.firstOrNull { inv ->
                        parsed.rawBody.contains(inv.name, ignoreCase = true) ||
                            (parsed.merchant.isNotBlank() && inv.name.contains(parsed.merchant, ignoreCase = true))
                    }?.id ?: allInvestments.first().id
                }
                else -> null
            }

            val suggestedLoanId = when {
                recalledType != EntryType.LOAN_EMI_PAYMENT -> null
                debitRecall?.suggestedEmiLoanId != null -> debitRecall.suggestedEmiLoanId
                allLoans.isNotEmpty() -> {
                    allLoans.firstOrNull { it.monthlyInstallmentMinor == parsed.amountMinor }?.id
                        ?: allLoans.first().id
                }
                else -> null
            }

            // Keep INVEST_BUY intact even with zero buckets so SmsReviewSheet shows "+ Add Investment Bucket" directly!
            // Only downgrade LOAN_EMI_PAYMENT when no active loan exists yet.
            val effectiveType = when {
                recalledType == EntryType.LOAN_EMI_PAYMENT && suggestedLoanId == null -> EntryType.EXPENSE
                else -> recalledType
            }
            val finalCatId = if (effectiveType == EntryType.EXPENSE && suggestedCatId == null) {
                IndianSmsEngine.suggestCategoryId(
                    merchant = parsed.merchant,
                    title = suggestedTitleResolved,
                    rawBody = parsed.rawBody,
                    categories = allCategories,
                    pastEntries = recentEntries,
                    memoryIndex = memoryIndex,
                )
            } else suggestedCatId

            val suggestedTimelineId = if (activeTimeline != null) {
                when {
                    effectiveType == EntryType.EXPENSE &&
                        TimelineCalculator.isEpochDayInActiveWindow(activeTimeline, parsed.epochDay) -> activeTimeline.id
                    effectiveType == EntryType.INCOME && isIncomeRefund -> {
                        if (TimelineCalculator.doesRefundMatchTripPayment(
                                refundAmountMinor = parsed.amountMinor,
                                refundTitle = suggestedTitleResolved,
                                refundMerchant = parsed.merchant,
                                refundRawSms = IndianSmsEngine.formatStoredRawSms(parsed.sender, parsed.rawBody),
                                refundAccountId = matchedAcc?.id,
                                tripExpenses = activeTripExpenses,
                            )
                        ) activeTimeline.id else null
                    }
                    else -> null
                }
            } else null

            val rowId = dao.insertPendingSmsIgnore(
                PendingSmsItem(
                    externalKey = parsed.externalKey,
                    sender = parsed.sender,
                    rawBody = parsed.rawBody,
                    smsTimestampMillis = parsed.smsTimestampMillis,
                    epochDay = parsed.epochDay,
                    detectedType = effectiveType,
                    amountMinor = parsed.amountMinor,
                    accountLast4 = parsed.accountLast4,
                    targetAccountLast4 = parsed.targetAccountLast4,
                    isCreditCardHint = parsed.isCreditCardHint,
                    matchedAccountId = matchedAcc?.id,
                    matchedTargetAccountId = matchedTargetAcc?.id,
                    suggestedTitle = suggestedTitleResolved,
                    merchant = parsed.merchant,
                    referenceId = parsed.referenceId,
                    suggestedCategoryId = finalCatId,
                    suggestedStreamId = suggestedStreamId,
                    suggestedInvestmentId = suggestedInvId,
                    suggestedEmiLoanId = suggestedLoanId,
                    suggestedTimelineId = suggestedTimelineId,
                    reportedAvlBalanceMinor = parsed.reportedAvlBalanceMinor,
                    reportedAvlLimitMinor = parsed.reportedAvlLimitMinor,
                    detectedCurrencyCode = parsed.detectedCurrencyCode,
                    foreignAmountDisplay = parsed.foreignAmountDisplay,
                    status = PendingSmsStatus.PENDING,
                )
            )
            if (rowId > 0L) stagedCount++
        }
        stagedCount
    }

    suspend fun updatePendingSmsDraft(item: PendingSmsItem) = withContext(Dispatchers.IO) {
        dao.updatePendingSms(item)
    }

    suspend fun createAccountFromSmsReviewAndLink(
        pendingItemId: Long,
        asTarget: Boolean,
        name: String,
        kind: String,
        last4Digits: String,
        openingOrLimitMinor: Long,
        currencyCode: String,
    ): Long = withContext(Dispatchers.IO) {
        val cleanLast4 = last4Digits.filter { it.isDigit() }.takeLast(4)
        val emoji = when (kind) {
            AccountKind.CREDIT_CARD -> "💳"
            AccountKind.UPI_WALLET -> "📱"
            AccountKind.CASH -> "💵"
            else -> "🏦"
        }
        val colorIdx = when (kind) {
            AccountKind.CREDIT_CARD -> 1
            AccountKind.UPI_WALLET -> 4
            else -> 3
        }
        var promoteToDefaultBank = false
        val createdId = db.withTransaction {
            val allAccounts = dao.getAllAccounts()
            val hadNoActiveBank = allAccounts.none { it.kind == AccountKind.BANK && !it.archived }
            val isCard = kind == AccountKind.CREDIT_CARD
            val placeFirst = !isCard && kind == AccountKind.BANK && hadNoActiveBank
            if (placeFirst) {
                promoteToDefaultBank = true
                allAccounts.forEach { existing ->
                    dao.updateAccount(existing.copy(sortOrder = existing.sortOrder + 1))
                }
            }
            val nextOrder = if (placeFirst) 0 else ((allAccounts.maxOfOrNull { it.sortOrder } ?: -1) + 1)
            val newAccId = dao.insertAccount(
                Account(
                    name = name.trim().ifBlank { if (isCard) "Credit Card" else "Bank Account" },
                    kind = kind,
                    emoji = emoji,
                    colorIndex = colorIdx,
                    last4Digits = cleanLast4,
                    currencyCode = currencyCode,
                    openingBalanceMinor = if (isCard) 0L else openingOrLimitMinor,
                    cachedBalanceMinor = if (isCard) 0L else openingOrLimitMinor,
                    creditLimitMinor = if (isCard) openingOrLimitMinor.coerceAtLeast(0L) else 0L,
                    billingDayOfMonth = if (isCard) 18 else null,
                    dueDayOfMonth = if (isCard) 7 else null,
                    includeInLiquid = !isCard,
                    sortOrder = nextOrder,
                )
            )

            // Link the specific pending SMS item immediately
            val item = dao.getPendingSmsById(pendingItemId)
            if (item != null) {
                val updated = if (asTarget) {
                    item.copy(matchedTargetAccountId = newAccId)
                } else {
                    val nextStream = if (isCard) null else item.suggestedStreamId
                    val nextCat = if (isCard && item.detectedType == EntryType.INCOME && item.suggestedCategoryId == null) {
                        val activeCats = dao.getAllCategories().filter { !it.archived }
                        val recent = dao.getAllEntriesChronological().asReversed()
                        IndianSmsEngine.suggestRefundCategoryId(
                            merchant = item.merchant,
                            title = item.suggestedTitle,
                            rawBody = item.rawBody,
                            categories = activeCats,
                            pastEntries = recent,
                        )
                    } else item.suggestedCategoryId
                    item.copy(
                        matchedAccountId = newAccId,
                        isCreditCardHint = isCard,
                        suggestedStreamId = nextStream,
                        suggestedCategoryId = nextCat,
                    )
                }
                dao.updatePendingSms(updated)
            }

            // Also auto-match any other pending SMS items sharing those same tail digits (strictly same kind: bank vs card)!
            if (cleanLast4.length >= 2) {
                dao.assignAccountToUnmatchedPendingSms(cleanLast4, newAccId, isCard)
                dao.assignTargetAccountToUnmatchedPendingSms(cleanLast4, newAccId, isCard)
            }
            newAccId
        }
        if (promoteToDefaultBank) {
            settings.setDefaultAccountId(createdId)
        }
        createdId
    }

    suspend fun createInvestmentFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
        assetClass: String,
        emoji: String,
        existingPrincipalMinor: Long,
        currencyCode: String,
    ): Long = withContext(Dispatchers.IO) {
        val cleanPrincipal = existingPrincipalMinor.coerceAtLeast(0L)
        db.withTransaction {
            val allInvestments = dao.getAllInvestments()
            val nextOrder = (allInvestments.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val newInvId = dao.insertInvestment(
                Investment(
                    name = name.trim().ifBlank { AssetClass.label(assetClass) },
                    assetClass = assetClass,
                    emoji = emoji.ifBlank { AssetClass.defaultEmoji(assetClass) },
                    colorIndex = 3,
                    currencyCode = currencyCode,
                    openingInvestedMinor = cleanPrincipal,
                    investedPrincipalMinor = cleanPrincipal,
                    sortOrder = nextOrder,
                )
            )
            reconcileAllBalancesInternal()

            val item = dao.getPendingSmsById(pendingItemId)
            if (item != null) {
                val nextType = if (item.detectedType == EntryType.INVEST_SELL) EntryType.INVEST_SELL else EntryType.INVEST_BUY
                dao.updatePendingSms(
                    item.copy(
                        detectedType = nextType,
                        suggestedInvestmentId = newInvId,
                        suggestedCategoryId = null,
                        suggestedStreamId = null,
                        suggestedEmiLoanId = null,
                        suggestedPersonId = null,
                    )
                )
            }
            for (other in dao.getActivePendingSmsItems()) {
                if (other.id != pendingItemId &&
                    other.detectedType == EntryType.INVEST_BUY &&
                    other.suggestedInvestmentId == null
                ) {
                    dao.updatePendingSms(other.copy(suggestedInvestmentId = newInvId))
                }
            }
            newInvId
        }
    }

    suspend fun createPersonFromSmsReviewAndLink(
        pendingItemId: Long,
        name: String,
    ): Long = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifBlank { "Friend" }
        db.withTransaction {
            val existing = dao.getAllPeople().firstOrNull { !it.archived && it.name.equals(cleanName, ignoreCase = true) }
            val personId = existing?.id ?: dao.insertPerson(Person(name = cleanName))
            val item = dao.getPendingSmsById(pendingItemId)
            if (item != null) {
                dao.updatePendingSms(item.copy(suggestedPersonId = personId))
            }
            personId
        }
    }

    suspend fun linkLast4ToAccountAndMatchPending(accountId: Long, last4: String, asTarget: Boolean = false) =
        withContext(Dispatchers.IO) {
            val cleanLast4 = last4.filter { it.isDigit() }.takeLast(4)
            if (cleanLast4.length < 2) return@withContext
            db.withTransaction {
                val acc = dao.getAccount(accountId) ?: return@withTransaction
                if (acc.last4Digits.isBlank()) {
                    dao.updateAccount(acc.copy(last4Digits = cleanLast4))
                }
                val isCard = acc.kind == AccountKind.CREDIT_CARD
                if (asTarget) {
                    dao.assignTargetAccountToUnmatchedPendingSms(cleanLast4, accountId, isCard)
                } else {
                    dao.assignAccountToUnmatchedPendingSms(cleanLast4, accountId, isCard)
                    dao.assignTargetAccountToUnmatchedPendingSms(cleanLast4, accountId, isCard)
                }
            }
        }

    suspend fun dismissPendingSmsItem(id: Long) = withContext(Dispatchers.IO) {
        dao.updatePendingSmsStatus(id, PendingSmsStatus.DISMISSED)
    }

    suspend fun restoreDismissedPendingSmsItem(id: Long) = withContext(Dispatchers.IO) {
        dao.updatePendingSmsStatus(id, PendingSmsStatus.PENDING)
    }

    private suspend fun updatePendingSmsStatusInChunks(ids: List<Long>, status: String) {
        if (ids.isEmpty()) return
        ids.distinct().chunked(400).forEach { chunk ->
            dao.updatePendingSmsStatusByIds(chunk, status)
        }
    }

    suspend fun muteSmsSenderAndDismissPending(rawSender: String) = withContext(Dispatchers.IO) {
        val core = com.lokesh.tally.util.IndianSmsEngine.extractSenderCore(rawSender)
        if (core.isBlank()) return@withContext
        withContext(NonCancellable) {
            settings.muteSmsSenderCore(core)
            db.withTransaction {
                val matchingIds = dao.getActivePendingSmsItems()
                    .filter { com.lokesh.tally.util.IndianSmsEngine.extractSenderCore(it.sender) == core }
                    .map { it.id }
                updatePendingSmsStatusInChunks(matchingIds, PendingSmsStatus.DISMISSED)
            }
        }
    }

    /**
     * Commits a single user-approved [PendingSmsItem] into `ledger_entries` and updates account balances.
     */
    suspend fun confirmPendingSmsItemReturningEntry(item: PendingSmsItem): LedgerEntry? = withContext(Dispatchers.IO) {
        val spec = settings.current().currencySpec
        if (!isPendingSmsReadyToConfirm(item, spec.code)) return@withContext null
        if (item.matchedAccountId == null) return@withContext null

        val savedEntry = db.withTransaction {
            if (item.detectedType.startsWith("IOU_")) {
                val peopleById = dao.getAllPeople().filter { !it.archived }.associateBy { it.id }
                if (validatePendingSmsIouError(item, peopleById, spec) != null) return@withTransaction null
            }
            val fallbackCatId = dao.getAllCategories().firstOrNull { !it.archived }?.id
            val validTimelineIds = dao.getAllTimelines().filter { !it.archived }.map { it.id }.toSet()
            val entry = buildLedgerEntryFromPendingSms(
                item, spec.code, batchId = null,
                fallbackCategoryId = fallbackCatId,
                validTimelineIds = validTimelineIds,
            )
            val searchable = buildSearchableText(entry, emptyList())
            val id = dao.insertEntry(entry.copy(searchableText = searchable))
            dao.updatePendingSmsStatus(item.id, PendingSmsStatus.CONFIRMED)
            propagateConfirmedCounterpartyToOtherPendingInternal(
                confirmedRawBody = item.rawBody,
                confirmedType = item.detectedType,
                confirmedMerchant = item.merchant,
                confirmedTitle = entry.title,
                confirmedCategoryId = entry.categoryId,
                confirmedInvestmentId = entry.investmentId,
                confirmedEmiLoanId = entry.emiLoanId,
                confirmedStreamId = entry.incomeStreamId,
            )
            reconcileAllBalancesInternal()
            entry.copy(id = id, searchableText = searchable)
        }
        if (savedEntry != null) {
            val affectedIds = setOfNotNull(savedEntry.accountId, savedEntry.targetAccountId)
            settings.removeStatementCreatedAccountIds(affectedIds)
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds)
        }
        savedEntry
    }

    suspend fun confirmPendingSmsItem(item: PendingSmsItem): Long? =
        confirmPendingSmsItemReturningEntry(item)?.id

    /**
     * Commits all user-approved ready [items] in one atomic batch (with 1-tap Undo support via `ImportBatch`).
     */
    suspend fun confirmBatchPendingSmsItems(items: List<PendingSmsItem>): SmsBatchConfirmResult? = withContext(Dispatchers.IO) {
        val spec = settings.current().currencySpec
        val preReady = items.filter { isPendingSmsReadyToConfirm(it, spec.code) }
        if (preReady.isEmpty()) return@withContext null

        val result = db.withTransaction {
            val peopleById = dao.getAllPeople().filter { !it.archived }.associateBy { it.id }
            val ready = EntryDraftValidator.filterValidPendingSmsBatch(preReady, peopleById, spec)
            if (ready.isEmpty()) return@withTransaction null
            val fallbackCatId = dao.getAllCategories().firstOrNull { !it.archived }?.id
            val validTimelineIds = dao.getAllTimelines().filter { !it.archived }.map { it.id }.toSet()
            val batchId = dao.insertImportBatch(
                ImportBatch(
                    source = "SMS_CONFIRM",
                    summary = "Confirmed ${ready.size} SMS transactions",
                    entryCount = ready.size,
                )
            )
            val insertedEntries = mutableListOf<LedgerEntry>()
            for (item in ready) {
                val entry = buildLedgerEntryFromPendingSms(
                    item, spec.code, batchId = batchId,
                    fallbackCategoryId = fallbackCatId,
                    validTimelineIds = validTimelineIds,
                )
                val searchable = buildSearchableText(entry, emptyList())
                val id = dao.insertEntry(entry.copy(searchableText = searchable))
                insertedEntries.add(entry.copy(id = id, searchableText = searchable))
            }
            updatePendingSmsStatusInChunks(ready.map { it.id }, PendingSmsStatus.CONFIRMED)
            reconcileAllBalancesInternal()
            SmsBatchConfirmResult(
                batchId = batchId,
                confirmedPendingIds = ready.map { it.id },
                committedEntries = insertedEntries,
            )
        }
        if (result != null) {
            val affectedIds = buildSet {
                result.committedEntries.forEach { e ->
                    e.accountId?.let(::add)
                    e.targetAccountId?.let(::add)
                }
            }
            settings.removeStatementCreatedAccountIds(affectedIds)
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds)
        }
        result
    }

    suspend fun markPendingSmsConfirmedAfterQuickLog(
        pendingId: Long,
        chosenAccountId: Long?,
        savedType: String = "",
        savedTitle: String = "",
        savedCategoryId: Long? = null,
        savedInvestmentId: Long? = null,
        savedEmiLoanId: Long? = null,
        savedStreamId: Long? = null,
    ) =
        withContext(Dispatchers.IO) {
            val item = dao.getPendingSmsById(pendingId) ?: return@withContext
            val effType = savedType.ifBlank { item.detectedType }
            val isSavedRefund = effType == EntryType.INCOME && savedStreamId == null && savedCategoryId != null
            db.withTransaction {
                dao.updatePendingSmsStatus(pendingId, PendingSmsStatus.CONFIRMED)
                if (savedTitle.isNotBlank() || savedCategoryId != null || savedInvestmentId != null || savedEmiLoanId != null || savedStreamId != null) {
                    propagateConfirmedCounterpartyToOtherPendingInternal(
                        confirmedRawBody = item.rawBody,
                        confirmedType = effType,
                        confirmedMerchant = item.merchant,
                        confirmedTitle = savedTitle.ifBlank { item.suggestedTitle },
                        confirmedCategoryId = savedCategoryId ?: item.suggestedCategoryId,
                        confirmedInvestmentId = savedInvestmentId ?: item.suggestedInvestmentId,
                        confirmedEmiLoanId = savedEmiLoanId ?: item.suggestedEmiLoanId,
                        confirmedStreamId = if (isSavedRefund) null else (savedStreamId ?: item.suggestedStreamId),
                    )
                }
            }
        }

    private suspend fun propagateConfirmedCounterpartyToOtherPendingInternal(
        confirmedRawBody: String,
        confirmedType: String,
        confirmedMerchant: String,
        confirmedTitle: String,
        confirmedCategoryId: Long?,
        confirmedInvestmentId: Long? = null,
        confirmedEmiLoanId: Long? = null,
        confirmedStreamId: Long? = null,
    ) {
        val isDebitConfirmed = confirmedType == EntryType.EXPENSE ||
            confirmedType == EntryType.INVEST_BUY ||
            confirmedType == EntryType.LOAN_EMI_PAYMENT
        val isKnownRetail = confirmedMerchant.isNotBlank() && IndianSmsEngine.matchesKnownRetailMerchant(confirmedMerchant)

        if (isDebitConfirmed) {
            val key = IndianSmsEngine.extractCounterpartyMemoryKey(confirmedRawBody, isDebit = true)
            if (key.isEmpty()) return
            val allowTitleLearn = !isKnownRetail
            val cleanLearnedTitle = if (allowTitleLearn && !IndianSmsEngine.isGenericExpensePlaceholderTitle(confirmedTitle)) {
                val tags = com.lokesh.tally.util.TitleTagParser.extract(confirmedTitle)
                when {
                    tags.cleanTitle.isNotBlank() && tags.place.isNotBlank() -> "${tags.cleanTitle} @ ${tags.place}"
                    tags.cleanTitle.isNotBlank() -> tags.cleanTitle
                    else -> confirmedTitle.trim()
                }
            } else ""

            for (other in dao.getActivePendingSmsItems()) {
                val otherIsDebit = other.detectedType == EntryType.EXPENSE ||
                    other.detectedType == EntryType.INVEST_BUY ||
                    other.detectedType == EntryType.LOAN_EMI_PAYMENT
                if (!otherIsDebit) continue
                val otherKey = IndianSmsEngine.extractCounterpartyMemoryKey(other.rawBody, isDebit = true)
                if (otherKey != key) continue

                val nextTitle = if (cleanLearnedTitle.isNotEmpty() && IndianSmsEngine.isGenericExpensePlaceholderTitle(other.suggestedTitle)) {
                    if (other.foreignAmountDisplay.isNotBlank()) "$cleanLearnedTitle (${other.foreignAmountDisplay})" else cleanLearnedTitle
                } else other.suggestedTitle

                when {
                    confirmedType == EntryType.INVEST_BUY && confirmedInvestmentId != null && !other.isCreditCardHint && !isKnownRetail -> {
                        val updated = other.copy(
                            detectedType = EntryType.INVEST_BUY,
                            suggestedInvestmentId = confirmedInvestmentId,
                            suggestedCategoryId = null,
                            suggestedEmiLoanId = null,
                            suggestedTitle = nextTitle,
                        )
                        if (updated != other) dao.updatePendingSms(updated)
                    }
                    confirmedType == EntryType.LOAN_EMI_PAYMENT && confirmedEmiLoanId != null && !isKnownRetail -> {
                        val updated = other.copy(
                            detectedType = EntryType.LOAN_EMI_PAYMENT,
                            suggestedEmiLoanId = confirmedEmiLoanId,
                            suggestedCategoryId = null,
                            suggestedInvestmentId = null,
                            suggestedTitle = nextTitle,
                        )
                        if (updated != other) dao.updatePendingSms(updated)
                    }
                    confirmedType == EntryType.EXPENSE && other.detectedType == EntryType.EXPENSE -> {
                        val nextCat = confirmedCategoryId ?: other.suggestedCategoryId
                        if (nextTitle != other.suggestedTitle || nextCat != other.suggestedCategoryId) {
                            dao.updatePendingSms(other.copy(suggestedTitle = nextTitle, suggestedCategoryId = nextCat))
                        }
                    }
                }
            }
            return
        }

        if (confirmedType == EntryType.INCOME) {
            val creditKey = IndianSmsEngine.extractCounterpartyMemoryKey(confirmedRawBody, isDebit = false)
            if (creditKey.isEmpty()) return
            if (confirmedStreamId == null && confirmedCategoryId != null) {
                // Propagate confirmed Refund category to other pending Refunds from the same counterparty
                for (other in dao.getActivePendingSmsItems()) {
                    if (other.detectedType != EntryType.INCOME) continue
                    val otherIsRefund = other.isCreditCardHint ||
                        other.suggestedStreamId == null ||
                        IndianSmsEngine.isRefundLikeTitle(other.suggestedTitle) ||
                        IndianSmsEngine.isRefundOrWaiverBody(other.rawBody)
                    if (!otherIsRefund) continue
                    val otherKey = IndianSmsEngine.extractCounterpartyMemoryKey(other.rawBody, isDebit = false)
                    if (otherKey != creditKey) continue
                    if (other.suggestedStreamId != null || other.suggestedCategoryId != confirmedCategoryId) {
                        dao.updatePendingSms(other.copy(suggestedStreamId = null, suggestedCategoryId = confirmedCategoryId))
                    }
                }
            } else if (
                confirmedStreamId != null &&
                !IndianSmsEngine.isRefundLikeTitle(confirmedTitle) &&
                !IndianSmsEngine.isRefundOrWaiverBody(confirmedRawBody)
            ) {
                for (other in dao.getActivePendingSmsItems()) {
                    if (other.detectedType != EntryType.INCOME || other.isCreditCardHint) continue
                    if (IndianSmsEngine.isRefundLikeTitle(other.suggestedTitle) || IndianSmsEngine.isRefundOrWaiverBody(other.rawBody)) continue
                    val otherKey = IndianSmsEngine.extractCounterpartyMemoryKey(other.rawBody, isDebit = false)
                    if (otherKey != creditKey) continue
                    val nextTitle = if (
                        (other.suggestedTitle == "Bank Credit" || other.suggestedTitle.startsWith("From ")) &&
                        !IndianSmsEngine.isGenericExpensePlaceholderTitle(confirmedTitle)
                    ) confirmedTitle.trim() else other.suggestedTitle
                    if (other.suggestedStreamId != confirmedStreamId || nextTitle != other.suggestedTitle) {
                        dao.updatePendingSms(
                            other.copy(
                                suggestedStreamId = confirmedStreamId,
                                suggestedCategoryId = null,
                                suggestedTitle = nextTitle,
                            )
                        )
                    }
                }
            }
        }
    }

    private fun buildLedgerEntryFromPendingSms(
        item: PendingSmsItem,
        currencyCode: String,
        batchId: Long?,
        fallbackCategoryId: Long? = null,
        validTimelineIds: Set<Long> = emptySet(),
    ): LedgerEntry {
        val timeMins = java.time.Instant.ofEpochMilli(item.smsTimestampMillis)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalTime()
            .let { it.hour * 60 + it.minute }

        // Only treat an explicit `@Place` typed by the user as a physical `📍` Location;
        // never auto-promote SMS payees / UPI VPAs into `merchantOrPerson`!
        val explicitPlace = if (item.detectedType == EntryType.EXPENSE) {
            com.lokesh.tally.util.TitleTagParser.extract(item.suggestedTitle).place
        } else ""

        val isIncomeRefund = item.detectedType == EntryType.INCOME &&
            (item.isCreditCardHint || item.suggestedStreamId == null)

        val resolvedTimelineId = item.suggestedTimelineId?.takeIf {
            it in validTimelineIds && (item.detectedType == EntryType.EXPENSE || isIncomeRefund)
        }

        return LedgerEntry(
            type = item.detectedType,
            amountMinor = item.amountMinor,
            currencyCode = currencyCode,
            baseAmountMinor = item.amountMinor,
            title = item.suggestedTitle.ifBlank { "Transaction" },
            merchantOrPerson = explicitPlace,
            referenceId = item.referenceId,
            rawSms = IndianSmsEngine.formatStoredRawSms(item.sender, item.rawBody),
            epochDay = item.epochDay,
            timeMinutes = timeMins,
            accountId = item.matchedAccountId,
            targetAccountId = if (item.detectedType == EntryType.CARD_BILL_PAYMENT || item.detectedType == EntryType.ACCOUNT_TRANSFER) {
                item.matchedTargetAccountId
            } else null,
            categoryId = if (item.detectedType == EntryType.EXPENSE || isIncomeRefund) {
                item.suggestedCategoryId ?: fallbackCategoryId
            } else null,
            incomeStreamId = if (item.detectedType == EntryType.INCOME && !isIncomeRefund) item.suggestedStreamId else null,
            investmentId = if (item.detectedType == EntryType.INVEST_BUY || item.detectedType == EntryType.INVEST_SELL) item.suggestedInvestmentId else null,
            personId = if (item.detectedType.startsWith("IOU_")) item.suggestedPersonId else null,
            emiLoanId = if (item.detectedType == EntryType.LOAN_EMI_PAYMENT) item.suggestedEmiLoanId else null,
            timelineId = resolvedTimelineId,
            importBatchId = batchId,
        )
    }
    // ---------- Offline PDF Statement Preparation, Account Creation & Atomic Commit ----------

    suspend fun preparePdfStatementImport(
        statement: com.lokesh.tally.util.ParsedPdfStatement,
        overrideAccountId: Long? = null,
        fromEpochDay: Long? = null,
        toEpochDay: Long? = null,
    ): com.lokesh.tally.util.PreparedStatementImport = withContext(Dispatchers.IO) {
        val s = settings.current()
        val accounts = dao.getAllAccounts()
        val categories = dao.getAllCategories()
        val streams = dao.getAllIncomeStreams()
        val investments = dao.getAllInvestments()
        val loans = dao.getAllEmiLoans()
        val entries = dao.getAllEntriesChronological()
        val activeTimeline = dao.getEffectiveActiveTimeline(Dates.todayEpochDay())

        com.lokesh.tally.util.StatementImportEngine.prepare(
            statement = statement,
            accounts = accounts,
            categories = categories,
            incomeStreams = streams,
            investments = investments,
            emiLoans = loans,
            existingEntries = entries,
            activeTimeline = activeTimeline,
            userName = s.userName,
            defaultLiquidAccountId = s.defaultAccountId,
            overrideAccountId = overrideAccountId,
            fromEpochDay = fromEpochDay,
            toEpochDay = toEpochDay,
        )
    }

    suspend fun createAccountForStatementImport(
        statement: com.lokesh.tally.util.ParsedPdfStatement,
        customName: String = "",
        openingOrLimitMinor: Long = 0L,
    ): Long = withContext(Dispatchers.IO) {
        val s = settings.current()
        val isCard = statement.detectedAccountKind == AccountKind.CREDIT_CARD
        val cleanLast4 = statement.accountLast4.filter { it.isDigit() }.takeLast(4)
        val resolvedName = customName.trim().ifBlank {
            statement.institutionName.ifBlank { if (isCard) "Credit Card" else "Bank Account" }
        }
        var promoteToDefaultBank = false
        val newAccId = db.withTransaction {
            val allAccounts = dao.getAllAccounts()
            val hadNoActiveBank = allAccounts.none { it.kind == AccountKind.BANK && !it.archived }
            val placeFirst = !isCard && hadNoActiveBank
            if (placeFirst) {
                promoteToDefaultBank = true
                allAccounts.forEach { existing ->
                    dao.updateAccount(existing.copy(sortOrder = existing.sortOrder + 1))
                }
            }
            val nextOrder = if (placeFirst) 0 else ((allAccounts.maxOfOrNull { it.sortOrder } ?: -1) + 1)
            val initVal = if (isCard) 0L else openingOrLimitMinor
            val limitVal = if (isCard) {
                openingOrLimitMinor.takeIf { it > 0L } ?: (statement.creditLimitMinor ?: 0L)
            } else 0L
            dao.insertAccount(
                Account(
                    name = resolvedName,
                    kind = if (isCard) AccountKind.CREDIT_CARD else AccountKind.BANK,
                    emoji = if (isCard) "💳" else "🏦",
                    colorIndex = if (isCard) 1 else 3,
                    last4Digits = cleanLast4,
                    currencyCode = s.currencyCode,
                    openingBalanceMinor = initVal,
                    cachedBalanceMinor = initVal,
                    creditLimitMinor = limitVal,
                    billingDayOfMonth = if (isCard) 18 else null,
                    dueDayOfMonth = if (isCard) 7 else null,
                    includeInLiquid = !isCard,
                    sortOrder = nextOrder,
                )
            )
        }
        settings.addStatementCreatedAccountId(newAccId)
        if (promoteToDefaultBank) {
            settings.setDefaultAccountId(newAccId)
        }
        newAccId
    }

    suspend fun createInlineAccountForStatement(
        name: String,
        kind: String,
        last4Digits: String = "",
        openingOrLimitMinor: Long = 0L,
    ): Long = withContext(Dispatchers.IO) {
        val s = settings.current()
        val isCard = kind == AccountKind.CREDIT_CARD
        val cleanLast4 = last4Digits.filter { it.isDigit() }.takeLast(4)
        val cleanName = name.trim().ifBlank { if (isCard) "Credit Card" else "Bank Account" }
        val newAccId = db.withTransaction {
            val allAccounts = dao.getAllAccounts()
            val nextOrder = (allAccounts.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val initVal = if (isCard) 0L else openingOrLimitMinor
            val limitVal = if (isCard) openingOrLimitMinor.coerceAtLeast(0L) else 0L
            dao.insertAccount(
                Account(
                    name = cleanName,
                    kind = if (isCard) AccountKind.CREDIT_CARD else AccountKind.BANK,
                    emoji = if (isCard) "💳" else "🏦",
                    colorIndex = if (isCard) 1 else 3,
                    last4Digits = cleanLast4,
                    currencyCode = s.currencyCode,
                    openingBalanceMinor = initVal,
                    cachedBalanceMinor = initVal,
                    creditLimitMinor = limitVal,
                    billingDayOfMonth = if (isCard) 18 else null,
                    dueDayOfMonth = if (isCard) 7 else null,
                    includeInLiquid = !isCard,
                    sortOrder = nextOrder,
                )
            )
        }
        settings.addStatementCreatedAccountId(newAccId)
        newAccId
    }

    /**
     * Safely deletes accounts originally created inside Statement Review when they remain completely orphaned:
     * zero ledger entries, zero recurring rules, zero EMI loans, zero saved statement drafts referencing them,
     * and never explicitly edited/saved in Vaults.
     */
    private suspend fun hasDraftReferencingAccountInternal(accountId: Long): Boolean {
        return com.lokesh.tally.util.StatementDraftStorage.loadAllDrafts(appContext).any { draft ->
            draft.prepared.matchedAccountId == accountId ||
                draft.prepared.rows.any { it.accountId == accountId || it.targetAccountId == accountId }
        }
    }

    suspend fun cleanupOrphanStatementCreatedAccounts(candidateIds: Set<Long>? = null): Int =
        cleanupOrphanStatementCreatedAccountsReturningDeleted(candidateIds).size

    suspend fun cleanupOrphanStatementCreatedAccountsReturningDeleted(
        candidateIds: Set<Long>? = null,
    ): List<Account> = withContext(Dispatchers.IO) {
        val curSettings = settings.current()
        val tracked = curSettings.statementCreatedAccountIds
        if (tracked.isEmpty()) return@withContext emptyList()
        val targets = if (candidateIds != null) tracked intersect candidateIds else tracked
        if (targets.isEmpty()) return@withContext emptyList()

        val draftReferencedAccIds = buildSet {
            com.lokesh.tally.util.StatementDraftStorage.loadAllDrafts(appContext).forEach { draft ->
                draft.prepared.matchedAccountId?.let { add(it) }
                draft.prepared.rows.forEach { r ->
                    r.accountId?.let { add(it) }
                    r.targetAccountId?.let { add(it) }
                }
            }
        }

        val deletedAccounts = mutableListOf<Account>()
        val deletedIds = mutableSetOf<Long>()
        val missingIds = mutableSetOf<Long>()
        var fallbackLiquidId: Long? = null

        db.withTransaction {
            val allAccounts = dao.getAllAccounts()
            val allEntries = dao.getAllEntriesChronological()
            val allRules = dao.getAllRecurringRules()
            val allLoans = dao.getAllEmiLoans()

            for (accId in targets) {
                if (accId in draftReferencedAccIds) continue
                val acc = allAccounts.firstOrNull { it.id == accId }
                if (acc == null) {
                    missingIds.add(accId)
                    continue
                }
                val hasEntry = allEntries.any { it.accountId == accId || it.targetAccountId == accId }
                val hasRule = allRules.any { it.accountId == accId || it.targetAccountId == accId }
                val hasLoan = allLoans.any { it.linkedCardAccountId == accId }
                if (!hasEntry && !hasRule && !hasLoan) {
                    dao.deleteAccount(acc)
                    deletedAccounts.add(acc)
                    deletedIds.add(accId)
                }
            }
            if (deletedIds.isNotEmpty() && curSettings.defaultAccountId in deletedIds) {
                fallbackLiquidId = allAccounts
                    .firstOrNull { !it.archived && AccountKind.isLiquid(it.kind) && it.id !in deletedIds }
                    ?.id
            }
        }

        if (deletedIds.isNotEmpty() || missingIds.isNotEmpty()) {
            settings.setStatementCreatedAccountIds(tracked - deletedIds - missingIds)
        }
        if (curSettings.defaultAccountId in deletedIds) {
            settings.setDefaultAccountId(fallbackLiquidId)
        }
        deletedAccounts
    }

    suspend fun restoreDeletedStatementCreatedAccounts(accounts: List<Account>) = withContext(Dispatchers.IO) {
        if (accounts.isEmpty()) return@withContext
        db.withTransaction {
            accounts.forEach { acc -> dao.insertAccount(acc.copy(archived = false)) }
            reconcileAllBalancesInternal()
        }
        accounts.forEach { acc -> settings.addStatementCreatedAccountId(acc.id) }
    }

    suspend fun commitPreparedStatementImport(
        statementAccountId: Long,
        selectedRows: List<com.lokesh.tally.util.PreparedStatementRow>,
        statementLabel: String = "",
        keepCurrentBalances: Boolean = false,
    ): SmsBatchConfirmResult? = withContext(Dispatchers.IO) {
        val spec = settings.current().currencySpec
        val ready = selectedRows.filter { isStatementRowReadyToConfirm(it, statementAccountId) }
        if (ready.isEmpty()) return@withContext null

        val result = db.withTransaction {
            val peopleById = dao.getAllPeople().filter { !it.archived }.associateBy { it.id }
            val validated = EntryDraftValidator.filterValidStatementRowBatch(ready, peopleById, spec)
            if (validated.isEmpty()) return@withTransaction null

            val fallbackCatId = dao.getAllCategories().firstOrNull { !it.archived }?.id
            val validTimelineIds = dao.getAllTimelines().filter { !it.archived }.map { it.id }.toSet()
            val labelSuffix = statementLabel.trim().takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
            val batchId = dao.insertImportBatch(
                ImportBatch(
                    source = "PDF_STATEMENT",
                    summary = "Imported ${validated.size} statement entries$labelSuffix",
                    entryCount = validated.size,
                )
            )

            val insertedEntries = mutableListOf<LedgerEntry>()
            for (row in validated) {
                val baseEntry = buildLedgerEntryFromStatementRow(
                    row = row,
                    statementAccountId = statementAccountId,
                    currencyCode = spec.code,
                    batchId = batchId,
                    fallbackCategoryId = fallbackCatId,
                    validTimelineIds = validTimelineIds,
                )
                val extraTokens = listOfNotNull(
                    row.cleanCounterparty.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() },
                    row.vpaHandle.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() },
                ).joinToString(" ")
                val baseSearch = buildSearchableText(baseEntry, emptyList())
                val finalSearch = if (extraTokens.isNotEmpty() && !baseSearch.contains(extraTokens)) {
                    "$baseSearch $extraTokens".trim()
                } else baseSearch
                val insertedId = dao.insertEntry(baseEntry.copy(searchableText = finalSearch))
                if (row.detectedType == EntryType.EXPENSE && row.splits.isNotEmpty()) {
                    val cleanSplits = row.splits.filter { it.personId in peopleById.keys && it.amountMinor > 0L }
                    if (cleanSplits.isNotEmpty()) {
                        dao.insertEntrySplits(
                            cleanSplits.map { sp ->
                                EntrySplit(entryId = insertedId, personId = sp.personId, amountMinor = sp.amountMinor)
                            }
                        )
                    }
                }
                insertedEntries.add(baseEntry.copy(id = insertedId, searchableText = finalSearch))
            }

            // Auto-sync any PENDING SMS items that match newly committed statement entries (1-to-1)
            val activePending = dao.getActivePendingSmsItems()
            val syncedPendingIds = com.lokesh.tally.util.StatementImportEngine.matchPendingSmsToCommittedStatementEntries(
                pendingItems = activePending,
                committedEntries = insertedEntries,
                baseCurrencyCode = spec.code,
            )
            if (syncedPendingIds.isNotEmpty()) {
                updatePendingSmsStatusInChunks(syncedPendingIds, PendingSmsStatus.CONFIRMED)
            }

            // Historical backfill protection: counter-shift openingBalanceMinor on every affected account
            // so importing an older statement adds full Ledger/Insights history without corrupting current balances.
            val appliedOpeningShifts = mutableMapOf<Long, Long>()
            if (keepCurrentBalances) {
                val accountsById = dao.getAllAccounts().associateBy { it.id }
                val deltasByAcc = com.lokesh.tally.util.StatementImportEngine.computeSelectedAccountDeltas(
                    statementAccountId = statementAccountId,
                    selectedRows = validated,
                    accountsById = accountsById,
                )
                for ((accId, delta) in deltasByAcc) {
                    if (delta == 0L) continue
                    val acc = accountsById[accId] ?: continue
                    val shift = -delta
                    dao.updateAccount(acc.copy(openingBalanceMinor = acc.openingBalanceMinor + shift))
                    appliedOpeningShifts[accId] = shift
                }
            }

            reconcileAllBalancesInternal()
            SmsBatchConfirmResult(
                batchId = batchId,
                confirmedPendingIds = syncedPendingIds,
                openingBalanceAdjustments = appliedOpeningShifts,
                committedEntries = insertedEntries,
            )
        }
        if (result != null) {
            val affectedIds = buildSet {
                add(statementAccountId)
                result.committedEntries.forEach { e ->
                    e.accountId?.let(::add)
                    e.targetAccountId?.let(::add)
                }
            }
            settings.removeStatementCreatedAccountIds(affectedIds)
            TallyReminders.rescheduleCardAlertsIfAffected(appContext, this@TallyRepository, affectedIds)
        }
        result
    }

    private fun buildLedgerEntryFromStatementRow(
        row: com.lokesh.tally.util.PreparedStatementRow,
        statementAccountId: Long,
        currencyCode: String,
        batchId: Long?,
        fallbackCategoryId: Long?,
        validTimelineIds: Set<Long>,
    ): LedgerEntry {
        val isIncomeRefund = row.detectedType == EntryType.INCOME && row.suggestedStreamId == null
        val explicitPlace = if (row.detectedType == EntryType.EXPENSE) {
            com.lokesh.tally.util.TitleTagParser.extract(row.suggestedTitle).place
        } else ""
        val resolvedTimelineId = row.suggestedTimelineId?.takeIf {
            it in validTimelineIds && (row.detectedType == EntryType.EXPENSE || isIncomeRefund)
        }
        val resolvedAccId = row.accountId ?: statementAccountId
        val resolvedTargetAccId = if (
            row.detectedType == EntryType.ACCOUNT_TRANSFER ||
            row.detectedType == EntryType.CARD_BILL_PAYMENT
        ) row.targetAccountId else null
        val cleanSplits = if (row.detectedType == EntryType.EXPENSE) {
            row.splits.filter { it.personId > 0L && it.amountMinor > 0L }
        } else emptyList()
        val totalSplitRecoverable = cleanSplits.sumOf { it.amountMinor }.coerceAtMost(row.rawRow.amountMinor)

        return LedgerEntry(
            type = row.detectedType,
            amountMinor = row.rawRow.amountMinor,
            currencyCode = currencyCode,
            baseAmountMinor = row.rawRow.amountMinor,
            title = row.suggestedTitle.ifBlank { "Transaction" },
            merchantOrPerson = explicitPlace,
            referenceId = row.referenceId,
            rawSms = "",
            epochDay = row.rawRow.epochDay,
            timeMinutes = row.rawRow.timeMinutes,
            accountId = resolvedAccId,
            targetAccountId = resolvedTargetAccId,
            categoryId = if (row.detectedType == EntryType.EXPENSE || isIncomeRefund) {
                row.suggestedCategoryId ?: fallbackCategoryId
            } else null,
            incomeStreamId = if (row.detectedType == EntryType.INCOME && !isIncomeRefund) row.suggestedStreamId else null,
            investmentId = if (row.detectedType == EntryType.INVEST_BUY || row.detectedType == EntryType.INVEST_SELL) row.suggestedInvestmentId else null,
            personId = when {
                row.detectedType.startsWith("IOU_") -> row.suggestedPersonId
                row.detectedType == EntryType.EXPENSE && cleanSplits.isNotEmpty() -> cleanSplits.first().personId
                else -> null
            },
            splitRecoverableMinor = totalSplitRecoverable,
            emiLoanId = if (row.detectedType == EntryType.LOAN_EMI_PAYMENT) row.suggestedEmiLoanId else null,
            timelineId = resolvedTimelineId,
            importBatchId = batchId,
        )
    }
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
