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

internal class BalanceReconciler(
    private val appContext: Context,
    private val db: TallyDatabase,
    private val dao: TallyDao,
) {
    // ---------- Deterministic Balance & Integrity Engine ----------

    /**
     * Replays all ledger entries deterministically from each entity's `opening...Minor` baseline.
     * Guarantees 100% mathematical consistency across edits, type switches, deletes, imports, and undos.
     */
    internal suspend fun reconcileAllBalancesInternal() {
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
}
