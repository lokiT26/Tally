package com.lokesh.tally.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface TallyDao {

    // ---------- Currencies ----------
    @Query("SELECT * FROM currencies ORDER BY code ASC")
    fun observeCurrencies(): Flow<List<CurrencyProfile>>

    @Query("SELECT * FROM currencies")
    suspend fun getAllCurrencies(): List<CurrencyProfile>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCurrencies(items: List<CurrencyProfile>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCurrency(item: CurrencyProfile)

    // ---------- Accounts & Credit Cards ----------
    @Query("SELECT * FROM accounts WHERE archived = 0 ORDER BY sortOrder ASC, id ASC")
    fun observeAccounts(): Flow<List<Account>>

    @Query("SELECT * FROM accounts ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllAccounts(): List<Account>

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun getAccount(id: Long): Account?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAccount(account: Account): Long

    @Update
    suspend fun updateAccount(account: Account)

    @Update
    suspend fun updateAccounts(accounts: List<Account>)

    @Delete
    suspend fun deleteAccount(account: Account)

    // ---------- Virtual Purpose Funds ----------
    @Query("SELECT * FROM virtual_funds WHERE archived = 0 ORDER BY sortOrder ASC, id ASC")
    fun observeVirtualFunds(): Flow<List<VirtualFund>>

    @Query("SELECT * FROM virtual_funds ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllVirtualFunds(): List<VirtualFund>

    @Query("SELECT * FROM virtual_funds WHERE id = :id")
    suspend fun getVirtualFund(id: Long): VirtualFund?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVirtualFund(fund: VirtualFund): Long

    @Update
    suspend fun updateVirtualFund(fund: VirtualFund)

    @Update
    suspend fun updateVirtualFunds(funds: List<VirtualFund>)

    @Delete
    suspend fun deleteVirtualFund(fund: VirtualFund)

    // ---------- Investments (Principal-Only) ----------
    @Query("SELECT * FROM investments WHERE archived = 0 ORDER BY sortOrder ASC, id ASC")
    fun observeInvestments(): Flow<List<Investment>>

    @Query("SELECT * FROM investments ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllInvestments(): List<Investment>

    @Query("SELECT * FROM investments WHERE id = :id")
    suspend fun getInvestment(id: Long): Investment?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertInvestment(investment: Investment): Long

    @Update
    suspend fun updateInvestment(investment: Investment)

    @Update
    suspend fun updateInvestments(investments: List<Investment>)

    @Delete
    suspend fun deleteInvestment(investment: Investment)

    // ---------- Income Streams ----------
    @Query("SELECT * FROM income_streams WHERE archived = 0 ORDER BY sortOrder ASC, id ASC")
    fun observeIncomeStreams(): Flow<List<IncomeStream>>

    @Query("SELECT * FROM income_streams ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllIncomeStreams(): List<IncomeStream>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIncomeStream(stream: IncomeStream): Long

    @Update
    suspend fun updateIncomeStream(stream: IncomeStream)

    @Delete
    suspend fun deleteIncomeStream(stream: IncomeStream)

    @Query("UPDATE income_streams SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateIncomeStreamSortOrder(id: Long, sortOrder: Int)

    // ---------- Categories ----------
    @Query("SELECT * FROM categories WHERE archived = 0 ORDER BY sortOrder ASC, id ASC")
    fun observeCategories(): Flow<List<Category>>

    @Query("SELECT * FROM categories ORDER BY sortOrder ASC, id ASC")
    suspend fun getAllCategories(): List<Category>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCategory(category: Category): Long

    @Update
    suspend fun updateCategory(category: Category)

    @Delete
    suspend fun deleteCategory(category: Category)

    @Query("UPDATE categories SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateCategorySortOrder(id: Long, sortOrder: Int)

    // ---------- People / IOUs ----------
    @Query("SELECT * FROM people WHERE archived = 0 ORDER BY ABS(netBalanceMinor) DESC, name ASC")
    fun observePeople(): Flow<List<Person>>

    @Query("SELECT * FROM people ORDER BY id ASC")
    suspend fun getAllPeople(): List<Person>

    @Query("SELECT * FROM people WHERE id = :id")
    suspend fun getPerson(id: Long): Person?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPerson(person: Person): Long

    @Update
    suspend fun updatePerson(person: Person)

    @Update
    suspend fun updatePeople(people: List<Person>)

    @Delete
    suspend fun deletePerson(person: Person)

    // ---------- EMI & Standalone Loans ----------
    @Query("SELECT * FROM emi_loans ORDER BY active DESC, nextDueEpochDay ASC, id DESC")
    fun observeEmiLoans(): Flow<List<EmiLoan>>

    @Query("SELECT * FROM emi_loans ORDER BY id ASC")
    suspend fun getAllEmiLoans(): List<EmiLoan>

    @Query("SELECT * FROM emi_loans WHERE id = :id")
    suspend fun getEmiLoan(id: Long): EmiLoan?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEmiLoan(emiLoan: EmiLoan): Long

    @Update
    suspend fun updateEmiLoan(emiLoan: EmiLoan)

    @Update
    suspend fun updateEmiLoans(emiLoans: List<EmiLoan>)

    @Delete
    suspend fun deleteEmiLoan(emiLoan: EmiLoan)

    // ---------- Ledger Entries & Line Items ----------
    @Transaction
    @Query("SELECT * FROM ledger_entries ORDER BY epochDay DESC, COALESCE(timeMinutes, 1440) DESC, createdAt DESC, id DESC")
    fun observeAllEntriesWithItems(): Flow<List<EntryWithItems>>

    @Query("SELECT * FROM ledger_entries ORDER BY epochDay DESC, COALESCE(timeMinutes, 1440) DESC, createdAt DESC, id DESC")
    fun observeAllEntriesOrdered(): Flow<List<LedgerEntry>>

    @Query("SELECT * FROM entry_line_items ORDER BY entryId ASC, sortOrder ASC")
    fun observeAllLineItems(): Flow<List<EntryLineItem>>

    @Query("SELECT * FROM entry_splits ORDER BY entryId ASC, id ASC")
    fun observeAllEntrySplits(): Flow<List<EntrySplit>>

    @Transaction
    @Query("SELECT * FROM ledger_entries WHERE id = :id")
    suspend fun getEntryWithItems(id: Long): EntryWithItems?

    @Query("SELECT * FROM ledger_entries ORDER BY epochDay ASC, id ASC")
    suspend fun getAllEntriesChronological(): List<LedgerEntry>

    @Query(
        "SELECT id, type, baseAmountMinor, accountId, targetAccountId, virtualFundId, " +
            "investmentId, personId, splitRecoverableMinor, emiLoanId " +
            "FROM ledger_entries ORDER BY epochDay ASC, id ASC"
    )
    suspend fun getAllEntryBalanceProjections(): List<EntryBalanceProjection>

    @Query("SELECT * FROM ledger_entries WHERE id = :id LIMIT 1")
    suspend fun getEntryById(id: Long): LedgerEntry?

    @Query("SELECT * FROM ledger_entries WHERE accountId = :accountId OR targetAccountId = :accountId ORDER BY epochDay ASC, id ASC")
    suspend fun getEntriesForAccount(accountId: Long): List<LedgerEntry>

    @Query("SELECT EXISTS(SELECT 1 FROM ledger_entries WHERE accountId = :accountId OR targetAccountId = :accountId)")
    suspend fun hasEntriesForAccount(accountId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM recurring_rules WHERE accountId = :accountId OR targetAccountId = :accountId)")
    suspend fun hasRecurringRulesForAccount(accountId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM emi_loans WHERE linkedCardAccountId = :accountId)")
    suspend fun hasEmiLoansForAccount(accountId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM ledger_entries WHERE virtualFundId = :fundId)")
    suspend fun hasEntriesForVirtualFund(fundId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM recurring_rules WHERE virtualFundId = :fundId)")
    suspend fun hasRecurringRulesForVirtualFund(fundId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM ledger_entries WHERE investmentId = :investmentId)")
    suspend fun hasEntriesForInvestment(investmentId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM recurring_rules WHERE investmentId = :investmentId)")
    suspend fun hasRecurringRulesForInvestment(investmentId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM ledger_entries WHERE personId = :personId)")
    suspend fun hasEntriesForPerson(personId: Long): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM entry_splits WHERE personId = :personId)")
    suspend fun hasSplitsForPerson(personId: Long): Boolean

    @Query("SELECT id FROM ledger_entries WHERE emiLoanId = :emiLoanId")
    suspend fun getEntryIdsForEmiLoan(emiLoanId: Long): List<Long>

    @Query("UPDATE ledger_entries SET emiLoanId = :emiLoanId WHERE id IN (:entryIds)")
    suspend fun assignEmiLoanToEntries(emiLoanId: Long, entryIds: List<Long>)

    @Query("SELECT id FROM ledger_entries WHERE importBatchId = :batchId AND type = 'INCOME'")
    suspend fun getIncomeEntryIdsForImportBatch(batchId: Long): List<Long>

    @Query("SELECT DISTINCT attachmentPath FROM ledger_entries WHERE attachmentPath IS NOT NULL AND attachmentPath != ''")
    suspend fun getDistinctAttachmentPaths(): List<String>

    @Query("SELECT id FROM ledger_entries WHERE timelineId = :timelineId")
    suspend fun getEntryIdsForTimeline(timelineId: Long): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntries(entries: List<LedgerEntry>)

    @Query("SELECT * FROM entry_line_items ORDER BY entryId ASC, sortOrder ASC")
    suspend fun getAllLineItems(): List<EntryLineItem>

    @Query("SELECT COUNT(*) FROM ledger_entries")
    suspend fun countEntries(): Int

    @Query("SELECT COUNT(*) FROM entry_line_items")
    suspend fun countLineItems(): Int

    @Query("SELECT COUNT(*) FROM ledger_entries WHERE referenceId != '' AND referenceId = :refId")
    suspend fun countByReferenceId(refId: String): Int

    @Query("SELECT * FROM ledger_entries WHERE referenceId != '' AND referenceId = :refId")
    suspend fun findEntriesByReferenceId(refId: String): List<LedgerEntry>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntry(entry: LedgerEntry): Long

    @Update
    suspend fun updateEntry(entry: LedgerEntry)

    @Delete
    suspend fun deleteEntry(entry: LedgerEntry)

    @Query("DELETE FROM ledger_entries WHERE id = :id")
    suspend fun deleteEntryById(id: Long)

    @Query("SELECT * FROM ledger_entries WHERE type = 'FUND_ALLOCATION' AND referenceId = :refId")
    suspend fun getLinkedFundAllocations(refId: String): List<LedgerEntry>

    @Query("DELETE FROM ledger_entries WHERE type = 'FUND_ALLOCATION' AND referenceId = :refId")
    suspend fun deleteLinkedFundAllocations(refId: String)

    @Query("DELETE FROM entry_line_items WHERE entryId = :entryId")
    suspend fun deleteLineItemsForEntry(entryId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLineItems(items: List<EntryLineItem>)

    @Query("SELECT * FROM entry_splits ORDER BY entryId ASC, id ASC")
    suspend fun getAllEntrySplits(): List<EntrySplit>

    @Query("DELETE FROM entry_splits WHERE entryId = :entryId")
    suspend fun deleteSplitsForEntry(entryId: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntrySplits(splits: List<EntrySplit>)

    // ---------- Recurring Rules ----------
    @Query("SELECT * FROM recurring_rules ORDER BY active DESC, nextEpochDay ASC, id ASC")
    fun observeRecurringRules(): Flow<List<RecurringRule>>

    @Query("SELECT * FROM recurring_rules WHERE active = 1 ORDER BY nextEpochDay ASC")
    suspend fun getActiveRecurringRules(): List<RecurringRule>

    @Query("SELECT * FROM recurring_rules ORDER BY id ASC")
    suspend fun getAllRecurringRules(): List<RecurringRule>

    @Query("SELECT * FROM recurring_rules WHERE id = :id")
    suspend fun getRecurringRule(id: Long): RecurringRule?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecurringRule(rule: RecurringRule): Long

    @Update
    suspend fun updateRecurringRule(rule: RecurringRule)

    @Delete
    suspend fun deleteRecurringRule(rule: RecurringRule)

    // ---------- Import Batches (1-Tap Undo) ----------
    @Query("SELECT * FROM import_batches WHERE id = :batchId LIMIT 1")
    suspend fun getImportBatchById(batchId: Long): ImportBatch?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertImportBatch(batch: ImportBatch): Long

    @Query("DELETE FROM ledger_entries WHERE importBatchId = :batchId")
    suspend fun deleteEntriesByImportBatch(batchId: Long)

    @Delete
    suspend fun deleteImportBatch(batch: ImportBatch)

    @Query("DELETE FROM import_batches WHERE createdAt < :cutoffMillis")
    suspend fun pruneOldImportBatches(cutoffMillis: Long)

    // ---------- Pending SMS Staging Queue (Zero Silent Ledger Mutation) ----------
    @Query("SELECT * FROM pending_sms_items WHERE status = 'PENDING' ORDER BY smsTimestampMillis DESC, id DESC")
    fun observePendingSmsItems(): Flow<List<PendingSmsItem>>

    @Query("SELECT * FROM pending_sms_items WHERE status = 'PENDING' ORDER BY smsTimestampMillis DESC, id DESC")
    suspend fun getActivePendingSmsItems(): List<PendingSmsItem>

    @Query("SELECT * FROM pending_sms_items ORDER BY id ASC")
    suspend fun getAllPendingSmsItems(): List<PendingSmsItem>

    @Query("SELECT * FROM pending_sms_items WHERE id = :id LIMIT 1")
    suspend fun getPendingSmsById(id: Long): PendingSmsItem?

    @Query("SELECT * FROM pending_sms_items WHERE externalKey = :key LIMIT 1")
    suspend fun findPendingSmsByExternalKey(key: String): PendingSmsItem?

    @Query("SELECT * FROM pending_sms_items WHERE referenceId = :ref AND referenceId != ''")
    suspend fun findPendingSmsByReferenceId(ref: String): List<PendingSmsItem>

    @Query("SELECT * FROM pending_sms_items WHERE status = 'PENDING' AND smsTimestampMillis BETWEEN :minMillis AND :maxMillis")
    suspend fun findPendingSmsInWindow(minMillis: Long, maxMillis: Long): List<PendingSmsItem>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPendingSmsIgnore(item: PendingSmsItem): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPendingSmsAll(items: List<PendingSmsItem>)

    @Update
    suspend fun updatePendingSms(item: PendingSmsItem)

    @Query("UPDATE pending_sms_items SET status = :status WHERE id = :id")
    suspend fun updatePendingSmsStatus(id: Long, status: String)

    @Query("UPDATE pending_sms_items SET status = :status WHERE id IN (:ids)")
    suspend fun updatePendingSmsStatusByIds(ids: List<Long>, status: String)

    @Query("UPDATE pending_sms_items SET matchedAccountId = :accountId WHERE status = 'PENDING' AND matchedAccountId IS NULL AND accountLast4 = :last4 AND isCreditCardHint = :isCreditCard")
    suspend fun assignAccountToUnmatchedPendingSms(last4: String, accountId: Long, isCreditCard: Boolean)

    @Query(
        "UPDATE pending_sms_items SET matchedTargetAccountId = :accountId " +
            "WHERE status = 'PENDING' AND matchedTargetAccountId IS NULL AND targetAccountLast4 = :last4 " +
            "AND ((:isCreditCard = 1 AND detectedType = 'CARD_BILL_PAYMENT') OR (:isCreditCard = 0 AND detectedType = 'ACCOUNT_TRANSFER'))"
    )
    suspend fun assignTargetAccountToUnmatchedPendingSms(last4: String, accountId: Long, isCreditCard: Boolean)

    @Query("DELETE FROM pending_sms_items")
    suspend fun clearAllPendingSmsItems()

    @Query("DELETE FROM pending_sms_items WHERE status != 'PENDING' AND smsTimestampMillis > 0 AND smsTimestampMillis < :cutoffMillis")
    suspend fun pruneOldPendingSmsTombstones(cutoffMillis: Long)

    // ---------- Trips & Timelines ----------
    @Query("SELECT * FROM timeline_events WHERE archived = 0 ORDER BY isActive DESC, startEpochDay DESC, id DESC")
    fun observeTimelines(): Flow<List<TimelineEvent>>

    @Query("SELECT * FROM timeline_events ORDER BY startEpochDay DESC, id DESC")
    suspend fun getAllTimelines(): List<TimelineEvent>

    @Query("SELECT * FROM timeline_events WHERE id = :id LIMIT 1")
    suspend fun getTimeline(id: Long): TimelineEvent?

    @Query("SELECT * FROM timeline_events WHERE archived = 0 AND isActive = 1 AND (endEpochDay IS NULL OR endEpochDay >= :todayEpochDay) ORDER BY startEpochDay DESC, id DESC LIMIT 1")
    suspend fun getEffectiveActiveTimeline(todayEpochDay: Long): TimelineEvent?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTimeline(timeline: TimelineEvent): Long

    @Update
    suspend fun updateTimeline(timeline: TimelineEvent)

    @Query("DELETE FROM timeline_events WHERE id = :id")
    suspend fun deleteTimeline(id: Long)

    @Query("UPDATE timeline_events SET isActive = 0 WHERE isActive = 1 AND endEpochDay IS NOT NULL AND endEpochDay < :todayEpochDay")
    suspend fun closeExpiredActiveTimelines(todayEpochDay: Long)

    @Query("UPDATE timeline_events SET isActive = 0 WHERE isActive = 1 AND id != :keepId")
    suspend fun deactivateOtherTimelines(keepId: Long)

    @Query("UPDATE ledger_entries SET timelineId = :timelineId WHERE id IN (:entryIds)")
    suspend fun assignTimelineToEntries(timelineId: Long, entryIds: List<Long>)

    @Query("UPDATE ledger_entries SET timelineId = NULL WHERE timelineId = :timelineId")
    suspend fun clearTimelineFromEntries(timelineId: Long)

    @Query("UPDATE ledger_entries SET timelineId = NULL WHERE timelineId = :timelineId AND id NOT IN (:keepIds)")
    suspend fun detachEntriesNotInList(timelineId: Long, keepIds: List<Long>)

    @Query("UPDATE pending_sms_items SET suggestedTimelineId = NULL WHERE suggestedTimelineId = :timelineId")
    suspend fun clearTimelineFromPendingSms(timelineId: Long)

    @Query("DELETE FROM timeline_events")
    suspend fun clearAllTimelines()

    // ---------- Sample Data & Full Wipe Helpers ----------
    @Query("DELETE FROM ledger_entries WHERE isSample = 1")
    suspend fun deleteSampleEntries()

    @Query("DELETE FROM emi_loans WHERE isSample = 1")
    suspend fun deleteSampleEmiLoans()

    @Query("DELETE FROM people WHERE isSample = 1")
    suspend fun deleteSamplePeople()

    @Query("DELETE FROM investments WHERE isSample = 1")
    suspend fun deleteSampleInvestments()

    @Query("DELETE FROM virtual_funds WHERE isSample = 1")
    suspend fun deleteSampleVirtualFunds()

    @Query("DELETE FROM accounts WHERE isSample = 1")
    suspend fun deleteSampleAccounts()

    @Query("DELETE FROM recurring_rules WHERE isSample = 1")
    suspend fun deleteSampleRecurringRules()

    @Query("DELETE FROM ledger_entries")
    suspend fun clearAllEntries()

    @Query("DELETE FROM emi_loans")
    suspend fun clearAllEmiLoans()

    @Query("DELETE FROM people")
    suspend fun clearAllPeople()

    @Query("DELETE FROM investments")
    suspend fun clearAllInvestments()

    @Query("DELETE FROM virtual_funds")
    suspend fun clearAllVirtualFunds()

    @Query("DELETE FROM accounts")
    suspend fun clearAllAccounts()

    @Query("DELETE FROM income_streams")
    suspend fun clearAllIncomeStreams()

    @Query("DELETE FROM categories")
    suspend fun clearAllCategories()

    @Query("DELETE FROM recurring_rules")
    suspend fun clearAllRecurringRules()

    @Query("DELETE FROM import_batches")
    suspend fun clearAllImportBatches()
}
