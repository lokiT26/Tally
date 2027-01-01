package com.lokesh.tally.data

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.lokesh.tally.util.CurrencySpec
import com.lokesh.tally.util.GroupingStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.MessageDigest

private val Context.tallyDataStore by preferencesDataStore("tally_settings")

object AppLockMode {
    const val NONE = 0
    const val PIN = 1
    const val DEVICE_CREDENTIAL = 2
}

data class AppSettings(
    val userName: String = "",
    /** 0 = system, 1 = light, 2 = dark */
    val themeMode: Int = 0,
    val amoled: Boolean = false,
    /** 0 = Fresh Mint (Tally default), 1 = Lavender, 2 = Peach, 3 = Sky, 4 = Rose, 5 = Butter, 6 = Graphite */
    val accentIndex: Int = 0,
    val haptics: Boolean = true,
    /** 1-tap header eye toggle to blur/mask sensitive amounts in public. */
    val privacyBlur: Boolean = false,
    val blurOnStartup: Boolean = false,
    /** 0 = off, 1 = 4-digit PIN, 2 = System Biometric / Screen Lock */
    val appLockMode: Int = AppLockMode.NONE,
    val pinHash: String = "",
    val pinSalt: String = "",
    /** Adaptive Base Currency configuration */
    val currencyCode: String = "INR",
    val currencySymbol: String = "₹",
    val minorDigits: Int = 2,
    val groupingStyle: String = GroupingStyle.INDIAN.name,
    val symbolPrefix: Boolean = true,
    /** Optional Monthly Spend Cap in minor units (OFF by default on fresh setup) */
    val monthlySpendCapMinor: Long = 30_000_00L,
    val useMonthlySpendCap: Boolean = false,
    val defaultAccountId: Long? = null,
    val lastExpenseAccountId: Long? = null,
    val lastIncomeAccountId: Long? = null,
    val onboardingCompleted: Boolean = false,
    val hasSampleData: Boolean = false,
    /** Hourly Worth & Pulse Hero Card customization */
    val hourlyWorthAuto: Boolean = true,
    val hourlyWorthWorkHoursPerMonth: Int = 160,
    val hourlyWorthCustomMinor: Long = 500_00L,
    val pulseShowTodaySpend: Boolean = true,
    val pulseShowBudgetBar: Boolean = true,
    val pulseShowHourlyWorth: Boolean = false,
    val pulseShowTodayHours: Boolean = false,
    val pulseShowUnallocated: Boolean = false,
    val pulseShowSavingsRate: Boolean = false,
    val pulseShowZeroSpendDays: Boolean = false,
    /** Opt-in, 100% silent, future-only SMS Transaction Assistant (OFF by default) */
    val smsTrackingEnabled: Boolean = false,
    val smsEnabledAnchorMillis: Long = 0L,
    val smsLastScannedMillis: Long = 0L,
    val smsMutedSenders: Set<String> = emptySet(),
    /** Maps accountId -> epochDay of last explicit opening/current balance setup or adjustment. */
    val accountBalanceAdjustedDays: Map<Long, Long> = emptyMap(),
    /** Accounts created directly inside Statement Review (auto-swept if orphaned with zero entries/drafts/edits). */
    val statementCreatedAccountIds: Set<Long> = emptySet(),
) {
    val pulseEnabledInsightCount: Int
        get() = listOf(
            pulseShowTodaySpend,
            useMonthlySpendCap && pulseShowBudgetBar,
            pulseShowHourlyWorth,
            pulseShowTodayHours,
            pulseShowUnallocated,
            pulseShowSavingsRate,
            pulseShowZeroSpendDays,
        ).count { it }
    val currencySpec: CurrencySpec
        get() = CurrencySpec(
            code = currencyCode,
            name = currencyCode,
            symbol = currencySymbol,
            minorDigits = minorDigits,
            grouping = if (groupingStyle == GroupingStyle.INTERNATIONAL.name) {
                GroupingStyle.INTERNATIONAL
            } else {
                GroupingStyle.INDIAN
            },
            symbolPrefix = symbolPrefix,
        )
}

class SettingsStore(private val context: Context) {
    private object K {
        val userName = stringPreferencesKey("user_name")
        val themeMode = intPreferencesKey("theme_mode")
        val amoled = booleanPreferencesKey("amoled")
        val accentIndex = intPreferencesKey("accent_index")
        val haptics = booleanPreferencesKey("haptics")
        val privacyBlur = booleanPreferencesKey("privacy_blur")
        val blurOnStartup = booleanPreferencesKey("blur_on_startup")
        val appLockMode = intPreferencesKey("app_lock_mode")
        val pinHash = stringPreferencesKey("pin_hash")
        val pinSalt = stringPreferencesKey("pin_salt")
        val currencyCode = stringPreferencesKey("currency_code")
        val currencySymbol = stringPreferencesKey("currency_symbol")
        val minorDigits = intPreferencesKey("minor_digits")
        val groupingStyle = stringPreferencesKey("grouping_style")
        val symbolPrefix = booleanPreferencesKey("symbol_prefix")
        val monthlySpendCapMinor = longPreferencesKey("monthly_spend_cap_minor")
        val useMonthlySpendCap = booleanPreferencesKey("use_monthly_spend_cap")
        val defaultAccountId = longPreferencesKey("default_account_id")
        val lastExpenseAccountId = longPreferencesKey("last_expense_account_id")
        val lastIncomeAccountId = longPreferencesKey("last_income_account_id")
        val onboardingCompleted = booleanPreferencesKey("onboarding_completed")
        val hasSampleData = booleanPreferencesKey("has_sample_data")
        val hourlyWorthAuto = booleanPreferencesKey("hourly_worth_auto")
        val hourlyWorthWorkHoursPerMonth = intPreferencesKey("hourly_worth_work_hours_per_month")
        val hourlyWorthCustomMinor = longPreferencesKey("hourly_worth_custom_minor")
        val pulseShowTodaySpend = booleanPreferencesKey("pulse_show_today_spend")
        val pulseShowBudgetBar = booleanPreferencesKey("pulse_show_budget_bar")
        val pulseShowHourlyWorth = booleanPreferencesKey("pulse_show_hourly_worth")
        val pulseShowTodayHours = booleanPreferencesKey("pulse_show_today_hours")
        val pulseShowUnallocated = booleanPreferencesKey("pulse_show_unallocated")
        val pulseShowSavingsRate = booleanPreferencesKey("pulse_show_savings_rate")
        val pulseShowZeroSpendDays = booleanPreferencesKey("pulse_show_zero_spend_days")
        val smsTrackingEnabled = booleanPreferencesKey("sms_tracking_enabled")
        val smsEnabledAnchorMillis = longPreferencesKey("sms_enabled_anchor_millis")
        val smsLastScannedMillis = longPreferencesKey("sms_last_scanned_millis")
        val smsMutedSenders = stringSetPreferencesKey("sms_muted_senders")
        val accountBalanceAdjustedDays = stringPreferencesKey("account_balance_adjusted_days")
        val statementCreatedAccountIds = stringSetPreferencesKey("statement_created_account_ids")
    }

    val flow: Flow<AppSettings> = context.tallyDataStore.data.map { p ->
        AppSettings(
            userName = p[K.userName] ?: "",
            themeMode = p[K.themeMode] ?: 0,
            amoled = p[K.amoled] ?: false,
            accentIndex = p[K.accentIndex] ?: 0,
            haptics = p[K.haptics] ?: true,
            privacyBlur = p[K.privacyBlur] ?: false,
            blurOnStartup = p[K.blurOnStartup] ?: false,
            appLockMode = p[K.appLockMode] ?: AppLockMode.NONE,
            pinHash = p[K.pinHash] ?: "",
            pinSalt = p[K.pinSalt] ?: "",
            currencyCode = p[K.currencyCode] ?: "INR",
            currencySymbol = p[K.currencySymbol] ?: "₹",
            minorDigits = p[K.minorDigits] ?: 2,
            groupingStyle = p[K.groupingStyle] ?: GroupingStyle.INDIAN.name,
            symbolPrefix = p[K.symbolPrefix] ?: true,
            monthlySpendCapMinor = p[K.monthlySpendCapMinor] ?: 30_000_00L,
            useMonthlySpendCap = p[K.useMonthlySpendCap] ?: false,
            defaultAccountId = p[K.defaultAccountId]?.takeIf { it > 0L },
            lastExpenseAccountId = p[K.lastExpenseAccountId]?.takeIf { it > 0L },
            lastIncomeAccountId = p[K.lastIncomeAccountId]?.takeIf { it > 0L },
            onboardingCompleted = p[K.onboardingCompleted] ?: false,
            hasSampleData = p[K.hasSampleData] ?: false,
            hourlyWorthAuto = p[K.hourlyWorthAuto] ?: true,
            hourlyWorthWorkHoursPerMonth = (p[K.hourlyWorthWorkHoursPerMonth] ?: 160).coerceIn(1, 744),
            hourlyWorthCustomMinor = (p[K.hourlyWorthCustomMinor] ?: 500_00L).coerceAtLeast(0L),
            pulseShowTodaySpend = p[K.pulseShowTodaySpend] ?: true,
            pulseShowBudgetBar = p[K.pulseShowBudgetBar] ?: true,
            pulseShowHourlyWorth = p[K.pulseShowHourlyWorth] ?: false,
            pulseShowTodayHours = p[K.pulseShowTodayHours] ?: false,
            pulseShowUnallocated = p[K.pulseShowUnallocated] ?: false,
            pulseShowSavingsRate = p[K.pulseShowSavingsRate] ?: false,
            pulseShowZeroSpendDays = p[K.pulseShowZeroSpendDays] ?: false,
            smsTrackingEnabled = p[K.smsTrackingEnabled] ?: false,
            smsEnabledAnchorMillis = p[K.smsEnabledAnchorMillis] ?: 0L,
            smsLastScannedMillis = p[K.smsLastScannedMillis] ?: 0L,
            smsMutedSenders = p[K.smsMutedSenders] ?: emptySet(),
            accountBalanceAdjustedDays = parseAccountBalanceAdjustedDays(p[K.accountBalanceAdjustedDays]),
            statementCreatedAccountIds = (p[K.statementCreatedAccountIds] ?: emptySet())
                .mapNotNull { it.toLongOrNull()?.takeIf { id -> id > 0L } }
                .toSet(),
        )
    }.distinctUntilChanged()

    suspend fun current(): AppSettings = flow.first()

    suspend fun setUserName(v: String) = context.tallyDataStore.edit { it[K.userName] = v.trim() }
    suspend fun setThemeMode(v: Int) = context.tallyDataStore.edit { it[K.themeMode] = v }
    suspend fun setAmoled(v: Boolean) = context.tallyDataStore.edit { it[K.amoled] = v }
    suspend fun setAccentIndex(v: Int) = context.tallyDataStore.edit { it[K.accentIndex] = v }
    suspend fun setHaptics(v: Boolean) = context.tallyDataStore.edit { it[K.haptics] = v }
    suspend fun setPrivacyBlur(v: Boolean) = context.tallyDataStore.edit { it[K.privacyBlur] = v }
    suspend fun setBlurOnStartup(v: Boolean) = context.tallyDataStore.edit {
        it[K.blurOnStartup] = v
        if (v) it[K.privacyBlur] = true
    }

    suspend fun setAppLock(mode: Int, rawPin: String? = null) = context.tallyDataStore.edit {
        it[K.appLockMode] = mode
        if (mode == AppLockMode.NONE) {
            it[K.pinHash] = ""
            it[K.pinSalt] = ""
        } else if (rawPin != null) {
            val salt = generatePinSalt()
            it[K.pinSalt] = salt
            it[K.pinHash] = hashPinSaltedV2(rawPin, salt)
        }
    }

    suspend fun migratePinToSaltedV2(rawPin: String) = context.tallyDataStore.edit {
        val salt = generatePinSalt()
        it[K.pinSalt] = salt
        it[K.pinHash] = hashPinSaltedV2(rawPin, salt)
    }

    suspend fun setCurrencySpec(spec: CurrencySpec) = context.tallyDataStore.edit {
        it[K.currencyCode] = spec.code
        it[K.currencySymbol] = spec.symbol
        it[K.minorDigits] = spec.minorDigits
        it[K.groupingStyle] = spec.grouping.name
        it[K.symbolPrefix] = spec.symbolPrefix
    }

    suspend fun setMonthlyCap(useCap: Boolean, capMinor: Long) = context.tallyDataStore.edit {
        it[K.useMonthlySpendCap] = useCap
        it[K.monthlySpendCapMinor] = capMinor.coerceAtLeast(0L)
    }

    suspend fun setDefaultAccountId(id: Long?) = context.tallyDataStore.edit {
        it[K.defaultAccountId] = id ?: -1L
    }

    suspend fun setLastAccountForFlow(type: String, accountId: Long?) = context.tallyDataStore.edit {
        if (accountId == null || accountId <= 0L) return@edit
        when (type) {
            EntryType.EXPENSE -> it[K.lastExpenseAccountId] = accountId
            EntryType.INCOME -> it[K.lastIncomeAccountId] = accountId
        }
    }

    suspend fun completeOnboarding(userName: String, hasSample: Boolean, capMinor: Long?, useCap: Boolean) =
        context.tallyDataStore.edit {
            if (userName.isNotBlank()) it[K.userName] = userName.trim()
            it[K.onboardingCompleted] = true
            it[K.hasSampleData] = hasSample
            if (capMinor != null) it[K.monthlySpendCapMinor] = capMinor
            it[K.useMonthlySpendCap] = useCap
        }

    suspend fun setHasSampleData(v: Boolean) = context.tallyDataStore.edit { it[K.hasSampleData] = v }

    suspend fun resetOnboardingForFreshStart() = context.tallyDataStore.edit {
        // Keep only visual/device preferences: themeMode, amoled, accentIndex, haptics.
        it[K.userName] = ""
        it[K.onboardingCompleted] = false
        it[K.hasSampleData] = false
        it[K.privacyBlur] = false
        it[K.blurOnStartup] = false
        it[K.appLockMode] = AppLockMode.NONE
        it[K.pinHash] = ""
        it[K.pinSalt] = ""
        it[K.currencyCode] = "INR"
        it[K.currencySymbol] = "₹"
        it[K.minorDigits] = 2
        it[K.groupingStyle] = GroupingStyle.INDIAN.name
        it[K.symbolPrefix] = true
        it[K.monthlySpendCapMinor] = 30_000_00L
        it[K.useMonthlySpendCap] = false
        it[K.pulseShowBudgetBar] = true
        it[K.defaultAccountId] = -1L
        it[K.lastExpenseAccountId] = -1L
        it[K.lastIncomeAccountId] = -1L
        it[K.hourlyWorthAuto] = true
        it[K.hourlyWorthWorkHoursPerMonth] = 160
        it[K.hourlyWorthCustomMinor] = 500_00L
        it[K.pulseShowTodaySpend] = true
        it[K.pulseShowHourlyWorth] = false
        it[K.pulseShowTodayHours] = false
        it[K.pulseShowUnallocated] = false
        it[K.pulseShowSavingsRate] = false
        it[K.pulseShowZeroSpendDays] = false
        it[K.smsTrackingEnabled] = false
        it[K.smsEnabledAnchorMillis] = 0L
        it[K.smsLastScannedMillis] = 0L
        it[K.smsMutedSenders] = emptySet()
        it[K.accountBalanceAdjustedDays] = ""
        it[K.statementCreatedAccountIds] = emptySet()
    }

    suspend fun addStatementCreatedAccountId(accountId: Long) {
        if (accountId <= 0L) return
        context.tallyDataStore.edit { p ->
            val cur = p[K.statementCreatedAccountIds] ?: emptySet()
            p[K.statementCreatedAccountIds] = cur + accountId.toString()
        }
    }

    suspend fun removeStatementCreatedAccountIds(accountIds: Set<Long>) {
        val valid = accountIds.filter { it > 0L }.toSet()
        if (valid.isEmpty()) return
        if (current().statementCreatedAccountIds.none { it in valid }) return
        val removeStrings = valid.map { it.toString() }.toSet()
        context.tallyDataStore.edit { p ->
            val cur = p[K.statementCreatedAccountIds] ?: emptySet()
            val next = cur - removeStrings
            if (next.size != cur.size) p[K.statementCreatedAccountIds] = next
        }
    }

    suspend fun removeStatementCreatedAccountId(accountId: Long) {
        removeStatementCreatedAccountIds(setOf(accountId))
    }

    suspend fun setStatementCreatedAccountIds(ids: Set<Long>) {
        context.tallyDataStore.edit { p ->
            p[K.statementCreatedAccountIds] = ids.filter { it > 0L }.map { it.toString() }.toSet()
        }
    }

    suspend fun markAccountBalanceAdjusted(
        accountId: Long,
        epochDay: Long = com.lokesh.tally.util.Dates.todayEpochDay(),
    ) {
        if (accountId <= 0L) return
        context.tallyDataStore.edit { p ->
            val map = parseAccountBalanceAdjustedDays(p[K.accountBalanceAdjustedDays]).toMutableMap()
            map[accountId] = epochDay
            p[K.accountBalanceAdjustedDays] = formatAccountBalanceAdjustedDays(map)
        }
    }

    suspend fun clearAccountBalanceAdjustedDays() {
        context.tallyDataStore.edit { p ->
            p[K.accountBalanceAdjustedDays] = ""
        }
    }

    /**
     * Enables future-only SMS tracking anchored strictly at [anchorMillis] (default = now).
     * Never reads any SMS older than [anchorMillis].
     */
    suspend fun enableSmsTrackingFromNow(anchorMillis: Long = System.currentTimeMillis()) =
        context.tallyDataStore.edit {
            it[K.smsTrackingEnabled] = true
            it[K.smsEnabledAnchorMillis] = anchorMillis
            it[K.smsLastScannedMillis] = anchorMillis
        }

    suspend fun disableSmsTracking() = context.tallyDataStore.edit {
        it[K.smsTrackingEnabled] = false
    }

    suspend fun updateSmsLastScannedMillis(millis: Long) = context.tallyDataStore.edit {
        val prev = it[K.smsLastScannedMillis] ?: 0L
        if (millis > prev) {
            it[K.smsLastScannedMillis] = millis
        }
    }

    suspend fun muteSmsSenderCore(senderCore: String) = context.tallyDataStore.edit {
        val clean = senderCore.trim().uppercase()
        if (clean.isNotEmpty()) {
            val cur = it[K.smsMutedSenders] ?: emptySet()
            it[K.smsMutedSenders] = cur + clean
        }
    }

    suspend fun unmuteSmsSenderCore(senderCore: String) = context.tallyDataStore.edit {
        val clean = senderCore.trim().uppercase()
        val cur = it[K.smsMutedSenders] ?: emptySet()
        it[K.smsMutedSenders] = cur - clean
    }

    suspend fun setPulseCardPreferences(
        hourlyAuto: Boolean,
        workHoursPerMonth: Int,
        customHourlyMinor: Long,
        showTodaySpend: Boolean,
        showBudgetBar: Boolean,
        showHourlyWorth: Boolean,
        showTodayHours: Boolean,
        showUnallocated: Boolean,
        showSavingsRate: Boolean,
        showZeroSpendDays: Boolean,
    ) = context.tallyDataStore.edit {
        it[K.hourlyWorthAuto] = hourlyAuto
        it[K.hourlyWorthWorkHoursPerMonth] = workHoursPerMonth.coerceIn(1, 744)
        it[K.hourlyWorthCustomMinor] = customHourlyMinor.coerceAtLeast(0L)
        it[K.pulseShowTodaySpend] = showTodaySpend
        it[K.pulseShowBudgetBar] = showBudgetBar
        it[K.pulseShowHourlyWorth] = showHourlyWorth
        it[K.pulseShowTodayHours] = showTodayHours
        it[K.pulseShowUnallocated] = showUnallocated
        it[K.pulseShowSavingsRate] = showSavingsRate
        it[K.pulseShowZeroSpendDays] = showZeroSpendDays
    }

    suspend fun restoreFromBackup(
        userName: String,
        themeMode: Int,
        amoled: Boolean,
        accentIndex: Int,
        haptics: Boolean,
        blurOnStartup: Boolean,
        currencySpec: CurrencySpec,
        monthlySpendCapMinor: Long,
        useMonthlySpendCap: Boolean,
        defaultAccountId: Long?,
        lastExpenseAccountId: Long?,
        lastIncomeAccountId: Long?,
        hourlyWorthAuto: Boolean,
        hourlyWorthWorkHoursPerMonth: Int,
        hourlyWorthCustomMinor: Long,
        pulseShowTodaySpend: Boolean,
        pulseShowBudgetBar: Boolean,
        pulseShowHourlyWorth: Boolean,
        pulseShowTodayHours: Boolean,
        pulseShowUnallocated: Boolean,
        pulseShowSavingsRate: Boolean,
        pulseShowZeroSpendDays: Boolean,
        smsTrackingEnabled: Boolean,
        smsEnabledAnchorMillis: Long,
        smsLastScannedMillis: Long,
        smsMutedSenders: Set<String>,
        accountBalanceAdjustedDays: Map<Long, Long> = emptyMap(),
    ) = context.tallyDataStore.edit {
        it[K.userName] = userName.trim()
        it[K.onboardingCompleted] = true
        it[K.hasSampleData] = false
        it[K.themeMode] = themeMode.coerceIn(0, 2)
        it[K.amoled] = amoled
        it[K.accentIndex] = accentIndex.coerceAtLeast(0)
        it[K.haptics] = haptics
        it[K.blurOnStartup] = blurOnStartup
        if (blurOnStartup) it[K.privacyBlur] = true
        it[K.currencyCode] = currencySpec.code
        it[K.currencySymbol] = currencySpec.symbol
        it[K.minorDigits] = currencySpec.minorDigits
        it[K.groupingStyle] = currencySpec.grouping.name
        it[K.symbolPrefix] = currencySpec.symbolPrefix
        it[K.monthlySpendCapMinor] = monthlySpendCapMinor.coerceAtLeast(0L)
        it[K.useMonthlySpendCap] = useMonthlySpendCap
        it[K.defaultAccountId] = defaultAccountId?.takeIf { id -> id > 0L } ?: -1L
        it[K.lastExpenseAccountId] = lastExpenseAccountId?.takeIf { id -> id > 0L } ?: -1L
        it[K.lastIncomeAccountId] = lastIncomeAccountId?.takeIf { id -> id > 0L } ?: -1L
        it[K.hourlyWorthAuto] = hourlyWorthAuto
        it[K.hourlyWorthWorkHoursPerMonth] = hourlyWorthWorkHoursPerMonth.coerceIn(1, 744)
        it[K.hourlyWorthCustomMinor] = hourlyWorthCustomMinor.coerceAtLeast(0L)
        it[K.pulseShowTodaySpend] = pulseShowTodaySpend
        it[K.pulseShowBudgetBar] = pulseShowBudgetBar
        it[K.pulseShowHourlyWorth] = pulseShowHourlyWorth
        it[K.pulseShowTodayHours] = pulseShowTodayHours
        it[K.pulseShowUnallocated] = pulseShowUnallocated
        it[K.pulseShowSavingsRate] = pulseShowSavingsRate
        it[K.pulseShowZeroSpendDays] = pulseShowZeroSpendDays
        it[K.smsTrackingEnabled] = smsTrackingEnabled
        it[K.smsEnabledAnchorMillis] = smsEnabledAnchorMillis.coerceAtLeast(0L)
        it[K.smsLastScannedMillis] = smsLastScannedMillis.coerceAtLeast(0L)
        it[K.smsMutedSenders] = smsMutedSenders.map { s -> s.trim().uppercase() }.filter { s -> s.isNotEmpty() }.toSet()
        it[K.accountBalanceAdjustedDays] = formatAccountBalanceAdjustedDays(accountBalanceAdjustedDays)
        it[K.statementCreatedAccountIds] = emptySet()
    }

    companion object {
        internal fun parseAccountBalanceAdjustedDays(raw: String?): Map<Long, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<Long, Long>()
            for (token in raw.split(',')) {
                val sep = token.indexOf(':')
                if (sep <= 0 || sep >= token.lastIndex) continue
                val accId = token.substring(0, sep).trim().toLongOrNull() ?: continue
                val day = token.substring(sep + 1).trim().toLongOrNull() ?: continue
                if (accId > 0L) out[accId] = day
            }
            return out
        }

        internal fun formatAccountBalanceAdjustedDays(map: Map<Long, Long>): String {
            return map.entries
                .filter { it.key > 0L }
                .joinToString(",") { "${it.key}:${it.value}" }
        }

        private const val PIN_V2_ITERATIONS = 10_000

        fun generatePinSalt(): String {
            val bytes = ByteArray(16)
            java.security.SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun hashPinLegacyV1(pin: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest(("tally_pin_salt_v1:$pin").toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun hashPin(pin: String): String = hashPinLegacyV1(pin)

        fun hashPinSaltedV2(pin: String, salt: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            var digest = md.digest(("tally_pin_salt_v2:$salt:$pin").toByteArray(Charsets.UTF_8))
            repeat(PIN_V2_ITERATIONS - 1) {
                md.reset()
                digest = md.digest(digest)
            }
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun needsPinSaltMigration(pinSalt: String): Boolean = pinSalt.isEmpty()

        fun verifyPin(enteredPin: String, expectedPinHash: String, pinSalt: String): Boolean {
            if (expectedPinHash.isEmpty()) return false
            val computed = if (pinSalt.isEmpty()) {
                hashPinLegacyV1(enteredPin)
            } else {
                hashPinSaltedV2(enteredPin, pinSalt)
            }
            return MessageDigest.isEqual(
                computed.toByteArray(Charsets.UTF_8),
                expectedPinHash.toByteArray(Charsets.UTF_8),
            )
        }

        fun computePinCooldownSeconds(failedAttempts: Int): Int = when {
            failedAttempts < 5 -> 0
            failedAttempts == 5 -> 30
            failedAttempts == 6 -> 60
            failedAttempts == 7 -> 120
            else -> 300
        }
    }
}
