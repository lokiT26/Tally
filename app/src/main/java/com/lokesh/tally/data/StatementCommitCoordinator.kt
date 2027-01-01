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

internal class StatementCommitCoordinator(
    private val appContext: Context,
    private val db: TallyDatabase,
    private val dao: TallyDao,
    private val settings: SettingsStore,
    private val balanceReconciler: BalanceReconciler,
    private val onUpdatePendingSmsStatusInChunks: suspend (List<Long>, String) -> Unit,
    private val onRescheduleCardAlertsIfAffected: suspend (Set<Long>) -> Unit,
) {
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
    internal suspend fun hasDraftReferencingAccountInternal(accountId: Long): Boolean {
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
            balanceReconciler.reconcileAllBalancesInternal()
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
                val baseSearch = TallyRepository.buildSearchableText(baseEntry, emptyList())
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
                onUpdatePendingSmsStatusInChunks(syncedPendingIds, PendingSmsStatus.CONFIRMED)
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

            balanceReconciler.reconcileAllBalancesInternal()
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
            onRescheduleCardAlertsIfAffected(affectedIds)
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
