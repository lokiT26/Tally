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

internal class SmsStagingCoordinator(
    private val appContext: Context,
    private val db: TallyDatabase,
    private val dao: TallyDao,
    private val settings: SettingsStore,
    private val balanceReconciler: BalanceReconciler,
    private val onRescheduleCardAlertsIfAffected: suspend (Collection<Long?>) -> Unit,
) {
    private val smsInboxSyncMutex = Mutex()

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
                val incomingLegs = TallyRepository.entryDirectionLegs(parsed.detectedType, matchedAcc?.id, matchedTargetAcc?.id)
                val sameRefLedger = dao.findEntriesByReferenceId(parsed.referenceId)
                if (sameRefLedger.any { e ->
                        TallyRepository.sharesCompatibleDirectionLeg(incomingLegs, TallyRepository.entryDirectionLegs(e.type, e.accountId, e.targetAccountId))
                    }
                ) {
                    continue
                }

                val sameRefPending = dao.findPendingSmsByReferenceId(parsed.referenceId)
                for (existing in sameRefPending) {
                    if (existing.amountMinor == parsed.amountMinor && existing.status == PendingSmsStatus.PENDING) {
                        val mergedCardPay = TallyRepository.tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                        if (mergedCardPay != null) {
                            dao.updatePendingSms(mergedCardPay)
                            skipCurrent = true
                            break
                        }
                        val mergedTransfer = TallyRepository.tryMergeIntoSelfTransfer(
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
                    val existingLegs = TallyRepository.entryDirectionLegs(
                        existing.detectedType,
                        existing.matchedAccountId,
                        existing.matchedTargetAccountId,
                    )
                    // Only drop when the same direction leg already exists; allow opposite-direction reversals/mandate refunds!
                    if (TallyRepository.sharesCompatibleDirectionLeg(incomingLegs, existingLegs)) {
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

            val incomingNormRef = TallyRepository.normalizeReferenceForPairing(parsed.referenceId)
            if (incomingNormRef.length >= 7) {
                for (existing in window24h) {
                    val existingNormRef = TallyRepository.normalizeReferenceForPairing(existing.referenceId)
                    if (existingNormRef == incomingNormRef) {
                        val mergedCardPay = TallyRepository.tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                        if (mergedCardPay != null) {
                            dao.updatePendingSms(mergedCardPay)
                            skipCurrent = true
                            break
                        }
                        val mergedTransfer = TallyRepository.tryMergeIntoSelfTransfer(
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
                val mergedCardPay = TallyRepository.tryMergeIntoCardBillPayment(existing, parsed, matchedAcc, matchedTargetAcc, allAccounts)
                if (mergedCardPay != null) {
                    dao.updatePendingSms(mergedCardPay)
                    skipCurrent = true
                    break
                }
            }
            if (skipCurrent) continue

            for (existing in window24h) {
                val deltaMillis = kotlin.math.abs(existing.smsTimestampMillis - parsed.smsTimestampMillis)
                val maxAllowedMillis = if (TallyRepository.hasSelfOrUserHint(existing, parsed, s.userName)) 7_200_000L else 1_800_000L
                if (deltaMillis <= maxAllowedMillis) {
                    val mergedTransfer = TallyRepository.tryMergeIntoSelfTransfer(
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
            balanceReconciler.reconcileAllBalancesInternal()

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

    internal suspend fun updatePendingSmsStatusInChunks(ids: List<Long>, status: String) {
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
                if (TallyRepository.validatePendingSmsIouError(item, peopleById, spec) != null) return@withTransaction null
            }
            val fallbackCatId = dao.getAllCategories().firstOrNull { !it.archived }?.id
            val validTimelineIds = dao.getAllTimelines().filter { !it.archived }.map { it.id }.toSet()
            val entry = buildLedgerEntryFromPendingSms(
                item, spec.code, batchId = null,
                fallbackCategoryId = fallbackCatId,
                validTimelineIds = validTimelineIds,
            )
            val searchable = TallyRepository.buildSearchableText(entry, emptyList())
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
            balanceReconciler.reconcileAllBalancesInternal()
            entry.copy(id = id, searchableText = searchable)
        }
        if (savedEntry != null) {
            val affectedIds = setOfNotNull(savedEntry.accountId, savedEntry.targetAccountId)
            settings.removeStatementCreatedAccountIds(affectedIds)
            onRescheduleCardAlertsIfAffected(affectedIds)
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
                val searchable = TallyRepository.buildSearchableText(entry, emptyList())
                val id = dao.insertEntry(entry.copy(searchableText = searchable))
                insertedEntries.add(entry.copy(id = id, searchableText = searchable))
            }
            updatePendingSmsStatusInChunks(ready.map { it.id }, PendingSmsStatus.CONFIRMED)
            balanceReconciler.reconcileAllBalancesInternal()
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
            onRescheduleCardAlertsIfAffected(affectedIds)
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
}
