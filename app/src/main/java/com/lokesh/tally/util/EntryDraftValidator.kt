package com.lokesh.tally.util

import com.lokesh.tally.data.Account
import com.lokesh.tally.data.AccountKind
import com.lokesh.tally.data.EntryType
import com.lokesh.tally.data.Investment
import com.lokesh.tally.data.LedgerEntry
import com.lokesh.tally.data.PendingSmsItem
import com.lokesh.tally.data.Person
import com.lokesh.tally.data.VirtualFund

/**
 * Pure-Kotlin shared domain validator for manual entries (`QuickLogSheet`),
 * repository commit guards (`TallyRepository.saveEntry`), and chronological
 * batch SMS / PDF statement validation.
 *
 * Keeps accounting invariants identical across all entry paths without merging
 * the intentionally distinct UI state machines of the 3 sheets.
 */
object EntryDraftValidator {

    fun validateDraft(
        entryType: String,
        amountMinor: Long,
        accountId: Long?,
        targetAccountId: Long?,
        fundId: Long?,
        investmentId: Long?,
        personId: Long?,
        newPersonName: String,
        emiLoanId: Long?,
        accountsById: Map<Long, Account>,
        fundsById: Map<Long, VirtualFund>,
        investmentsById: Map<Long, Investment>,
        peopleById: Map<Long, Person>,
        validLoanIds: Set<Long>,
        spec: CurrencySpec,
        existingEntry: LedgerEntry? = null,
        itemsExceedMain: Boolean = false,
        splitExceedsMain: Boolean = false,
    ): String? {
        if (amountMinor <= 0L) return "Enter an amount greater than 0"

        return when (entryType) {
            EntryType.EXPENSE -> when {
                accountId == null || !accountsById.containsKey(accountId) -> "Add or select an account first"
                itemsExceedMain -> "Line items exceed total amount"
                splitExceedsMain -> "Split amounts exceed total amount"
                else -> null
            }

            EntryType.LOAN_EMI_PAYMENT -> when {
                accountId == null || !accountsById.containsKey(accountId) -> "Add or select an account first"
                emiLoanId == null || emiLoanId !in validLoanIds -> "Create or select an active EMI / Loan"
                else -> null
            }

            EntryType.INCOME -> if (accountId == null || !accountsById.containsKey(accountId)) {
                "Add or select an account first"
            } else null

            EntryType.ACCOUNT_TRANSFER -> when {
                accountId == null || !accountsById.containsKey(accountId) ||
                    targetAccountId == null || !accountsById.containsKey(targetAccountId) ->
                    "Select both From and To accounts"
                accountId == targetAccountId -> "From and To accounts must be different"
                else -> null
            }

            EntryType.CARD_BILL_PAYMENT -> {
                val targetAcc = targetAccountId?.let { accountsById[it] }
                when {
                    accountId == null || !accountsById.containsKey(accountId) -> "Add or select a paying account first"
                    targetAcc == null || targetAcc.kind != AccountKind.CREDIT_CARD -> "Select a Credit Card to pay"
                    accountId == targetAccountId -> "From and To accounts must be different"
                    else -> null
                }
            }

            EntryType.FUND_ALLOCATION -> if (fundId == null || !fundsById.containsKey(fundId)) {
                "Create or select a Purpose Fund first"
            } else null

            EntryType.FUND_RELEASE -> {
                val fund = fundId?.let { fundsById[it] }
                    ?: return "Create or select a Purpose Fund first"
                val editCredit = if (existingEntry?.type == EntryType.FUND_RELEASE && existingEntry.virtualFundId == fund.id) {
                    existingEntry.baseAmountMinor
                } else 0L
                val effectiveAllocated = fund.allocatedMinor + editCredit
                when {
                    effectiveAllocated <= 0L -> "${fund.name} has no allocated balance to release"
                    amountMinor > effectiveAllocated -> "Exceeds ${MoneyFormat.format(effectiveAllocated, spec)} allocated in ${fund.name}"
                    else -> null
                }
            }

            EntryType.IOU_LEND, EntryType.IOU_BORROW -> {
                val hasPerson = (personId != null && peopleById.containsKey(personId)) || newPersonName.isNotBlank()
                when {
                    accountId == null || !accountsById.containsKey(accountId) -> "Add or select an account first"
                    !hasPerson -> "Select or enter a person's name"
                    else -> null
                }
            }

            EntryType.IOU_SETTLE_IN -> {
                val person = personId?.let { peopleById[it] }
                if (accountId == null || !accountsById.containsKey(accountId)) {
                    return "Add or select an account first"
                }
                if (person == null) return "Select an existing person who owes you money"
                val editCredit = if (existingEntry?.type == EntryType.IOU_SETTLE_IN && existingEntry.personId == person.id) {
                    existingEntry.baseAmountMinor
                } else 0L
                val effectiveOwedToYou = person.netBalanceMinor + editCredit
                when {
                    effectiveOwedToYou <= 0L -> "${person.name} doesn't owe you right now (use 'I Borrowed' or 'Lent to')"
                    amountMinor > effectiveOwedToYou -> "Exceeds the ${MoneyFormat.format(effectiveOwedToYou, spec)} ${person.name} owes you"
                    else -> null
                }
            }

            EntryType.IOU_SETTLE_OUT -> {
                val person = personId?.let { peopleById[it] }
                if (accountId == null || !accountsById.containsKey(accountId)) {
                    return "Add or select an account first"
                }
                if (person == null) return "Select an existing person you owe"
                val editCredit = if (existingEntry?.type == EntryType.IOU_SETTLE_OUT && existingEntry.personId == person.id) {
                    existingEntry.baseAmountMinor
                } else 0L
                val effectiveYouOwe = (-person.netBalanceMinor) + editCredit
                when {
                    effectiveYouOwe <= 0L -> "You don't owe ${person.name} right now (use 'Lent to' if giving money)"
                    amountMinor > effectiveYouOwe -> "Exceeds the ${MoneyFormat.format(effectiveYouOwe, spec)} you owe ${person.name}"
                    else -> null
                }
            }

            EntryType.INVEST_BUY, EntryType.INVEST_SELL -> when {
                accountId == null || !accountsById.containsKey(accountId) -> "Add or select an account first"
                investmentId == null || !investmentsById.containsKey(investmentId) -> "Create or select an Investment asset first"
                else -> null
            }

            else -> "Unsupported entry type"
        }
    }

    /**
     * Defensive structural guard invoked inside `TallyRepository.saveEntry` so no entry
     * with missing required entity foreign-key pointers or zero amount can corrupt balances.
     */
    fun isCommittedEntryStructurallyValid(entry: LedgerEntry): Boolean {
        if (entry.amountMinor <= 0L || entry.baseAmountMinor <= 0L) return false
        return when (entry.type) {
            EntryType.EXPENSE, EntryType.INCOME -> entry.accountId != null && entry.accountId > 0L
            EntryType.LOAN_EMI_PAYMENT ->
                entry.accountId != null && entry.accountId > 0L &&
                    entry.emiLoanId != null && entry.emiLoanId > 0L
            EntryType.ACCOUNT_TRANSFER, EntryType.CARD_BILL_PAYMENT ->
                entry.accountId != null && entry.accountId > 0L &&
                    entry.targetAccountId != null && entry.targetAccountId > 0L &&
                    entry.accountId != entry.targetAccountId
            EntryType.FUND_ALLOCATION, EntryType.FUND_RELEASE ->
                entry.virtualFundId != null && entry.virtualFundId > 0L
            EntryType.INVEST_BUY, EntryType.INVEST_SELL ->
                entry.accountId != null && entry.accountId > 0L &&
                    entry.investmentId != null && entry.investmentId > 0L
            EntryType.IOU_LEND, EntryType.IOU_BORROW,
            EntryType.IOU_SETTLE_IN, EntryType.IOU_SETTLE_OUT,
            -> entry.accountId != null && entry.accountId > 0L &&
                entry.personId != null && entry.personId > 0L
            else -> false
        }
    }

    /**
     * Chronologically validates a batch of pending SMS items while updating a running
     * `netBalanceMinor` map per person so same-batch borrow -> repay sequences succeed
     * and over-settlements across multiple rows are rejected.
     */
    fun filterValidPendingSmsBatch(
        items: List<PendingSmsItem>,
        peopleById: Map<Long, Person>,
        spec: CurrencySpec,
    ): List<PendingSmsItem> {
        if (items.isEmpty()) return emptyList()
        val runningNet = peopleById.mapValues { it.value.netBalanceMinor }.toMutableMap()
        val acceptedIds = HashSet<Long>(items.size)
        val sorted = items.withIndex().sortedWith(
            compareBy<IndexedValue<PendingSmsItem>>({ it.value.epochDay }, { it.value.smsTimestampMillis }, { it.index })
        )
        for ((_, item) in sorted) {
            if (!item.detectedType.startsWith("IOU_")) {
                acceptedIds.add(item.id)
                continue
            }
            val personId = item.suggestedPersonId
            if (personId == null || !peopleById.containsKey(personId) || item.amountMinor <= 0L) {
                continue
            }
            val curNet = runningNet[personId] ?: 0L
            when (item.detectedType) {
                EntryType.IOU_LEND -> {
                    runningNet[personId] = curNet + item.amountMinor
                    acceptedIds.add(item.id)
                }
                EntryType.IOU_BORROW -> {
                    runningNet[personId] = curNet - item.amountMinor
                    acceptedIds.add(item.id)
                }
                EntryType.IOU_SETTLE_IN -> {
                    if (curNet > 0L && item.amountMinor <= curNet) {
                        runningNet[personId] = curNet - item.amountMinor
                        acceptedIds.add(item.id)
                    }
                }
                EntryType.IOU_SETTLE_OUT -> {
                    val youOwe = -curNet
                    if (youOwe > 0L && item.amountMinor <= youOwe) {
                        runningNet[personId] = curNet + item.amountMinor
                        acceptedIds.add(item.id)
                    }
                }
            }
        }
        // Preserve caller's original order
        return items.filter { it.id in acceptedIds }
    }

    /**
     * Chronologically validates a batch of statement rows while updating a running
     * `netBalanceMinor` map per person across `IOU_*` and split `EXPENSE` rows so
     * same-statement borrow -> repay sequences succeed and double partial settlements
     * cannot exceed total owed.
     */
    fun filterValidStatementRowBatch(
        rows: List<PreparedStatementRow>,
        peopleById: Map<Long, Person>,
        spec: CurrencySpec,
    ): List<PreparedStatementRow> {
        if (rows.isEmpty()) return emptyList()
        val runningNet = peopleById.mapValues { it.value.netBalanceMinor }.toMutableMap()
        val acceptedIndices = HashSet<Int>(rows.size)
        val sorted = rows.withIndex().sortedWith(
            compareBy<IndexedValue<PreparedStatementRow>>({ it.value.rawRow.epochDay }, { it.value.rawRow.rowIndex }, { it.index })
        )
        for ((origIdx, row) in sorted) {
            val amt = row.rawRow.amountMinor
            if (row.detectedType == EntryType.EXPENSE) {
                for (sp in row.splits) {
                    if (sp.personId in runningNet && sp.amountMinor > 0L) {
                        runningNet[sp.personId] = (runningNet[sp.personId] ?: 0L) + sp.amountMinor
                    }
                }
                acceptedIndices.add(origIdx)
                continue
            }
            if (!row.detectedType.startsWith("IOU_")) {
                acceptedIndices.add(origIdx)
                continue
            }
            val personId = row.suggestedPersonId
            if (personId == null || !peopleById.containsKey(personId) || amt <= 0L) {
                continue
            }
            val curNet = runningNet[personId] ?: 0L
            when (row.detectedType) {
                EntryType.IOU_LEND -> {
                    runningNet[personId] = curNet + amt
                    acceptedIndices.add(origIdx)
                }
                EntryType.IOU_BORROW -> {
                    runningNet[personId] = curNet - amt
                    acceptedIndices.add(origIdx)
                }
                EntryType.IOU_SETTLE_IN -> {
                    if (curNet > 0L && amt <= curNet) {
                        runningNet[personId] = curNet - amt
                        acceptedIndices.add(origIdx)
                    }
                }
                EntryType.IOU_SETTLE_OUT -> {
                    val youOwe = -curNet
                    if (youOwe > 0L && amt <= youOwe) {
                        runningNet[personId] = curNet + amt
                        acceptedIndices.add(origIdx)
                    }
                }
            }
        }
        // Preserve caller's original order
        return rows.filterIndexed { idx, _ -> idx in acceptedIndices }
    }
}
