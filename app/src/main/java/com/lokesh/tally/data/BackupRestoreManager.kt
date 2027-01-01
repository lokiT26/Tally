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

internal class BackupRestoreManager(
    private val appContext: Context,
    private val db: TallyDatabase,
    private val dao: TallyDao,
    private val settings: SettingsStore,
    private val balanceReconciler: BalanceReconciler,
    private val sampleDataSeeder: SampleDataSeeder,
    private val pruneUnreferencedReceiptFiles: suspend (Long) -> Unit,
    private val onRescheduleReminders: suspend () -> Unit,
) {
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
                    entriesToInsert.add(e.copy(searchableText = TallyRepository.buildSearchableText(e, items)))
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

            sampleDataSeeder.seedDefaultCurrenciesAndCategoriesIfEmptyInternal()
            balanceReconciler.reconcileAllBalancesInternal()
        }

        if (pruneOrphanReceipts) {
            pruneUnreferencedReceiptFiles(0L)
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
            val restoredAdjustedDays = TallyRepository.filterRestoredAccountBalanceAdjustedDays(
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
        onRescheduleReminders()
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
        val (isZip, pbStream) = TallyRepository.peekIsZipArchive(inputStream)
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
                                jsonPayload = TallyRepository.readLimitedUtf8(zis, TallyRepository.MAX_RESTORE_JSON_BYTES)
                            } else if (entry.name.startsWith("receipts/")) {
                                val safeName = TallyRepository.sanitizeZipReceiptFileName(entry.name)
                                if (safeName != null) {
                                    var entryBytes = 0L
                                    FileOutputStream(File(tmpDir, safeName)).use { fos ->
                                        while (true) {
                                            val r = zis.read(buf)
                                            if (r <= 0) break
                                            entryBytes += r
                                            totalReceiptBytes += r
                                            if (entryBytes > TallyRepository.MAX_RESTORE_RECEIPT_FILE_BYTES || totalReceiptBytes > TallyRepository.MAX_RESTORE_TOTAL_RECEIPT_BYTES) {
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
                pruneUnreferencedReceiptFiles(0L)
            } finally {
                tmpDir.deleteRecursively()
            }
        } else {
            val jsonText = TallyRepository.readLimitedUtf8(pbStream, TallyRepository.MAX_RESTORE_JSON_BYTES)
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
}
