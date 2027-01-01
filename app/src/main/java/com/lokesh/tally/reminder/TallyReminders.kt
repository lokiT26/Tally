package com.lokesh.tally.reminder

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.lokesh.tally.MainActivity
import com.lokesh.tally.R
import com.lokesh.tally.data.AccountKind
import com.lokesh.tally.data.TallyRepository
import com.lokesh.tally.util.Dates
import com.lokesh.tally.util.MoneyFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

object TallyReminders {
    const val CHANNEL_ID = "tally_bills_and_dues"
    const val ACTION_FIRE_RULE = "com.lokesh.tally.FIRE_RULE"
    const val ACTION_LOG_PAID = "com.lokesh.tally.LOG_RULE_PAID"
    const val ACTION_SNOOZE_1D = "com.lokesh.tally.SNOOZE_RULE_1D"
    const val ACTION_FIRE_CARD_DUE = "com.lokesh.tally.FIRE_CARD_DUE"

    const val EXTRA_RULE_ID = "rule_id"
    const val EXTRA_CARD_ID = "card_id"

    internal const val NOTIF_ID_RULE = 10_000
    internal const val NOTIF_ID_CARD = 50_000

    private val rescheduleMutex = Mutex()

    internal fun ruleTag(ruleId: Long): String = "rule:$ruleId"
    internal fun cardTag(cardId: Long): String = "card:$cardId"

    internal fun toTriggerMillis(
        epochDay: Long,
        minutesFromMidnight: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val dt = LocalDateTime.of(
            LocalDate.ofEpochDay(epochDay),
            LocalTime.of((minutesFromMidnight / 60).coerceIn(0, 23), (minutesFromMidnight % 60).coerceIn(0, 59))
        )
        return dt.atZone(zoneId).toInstant().toEpochMilli()
    }

    internal fun computeRuleAlarmEpochDay(
        ruleNextEpochDay: Long,
        minutesFromMidnight: Int,
        todayEpochDay: Long,
        nowMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val candidateDay = ruleNextEpochDay.coerceAtLeast(todayEpochDay)
        if (toTriggerMillis(candidateDay, minutesFromMidnight, zoneId) > nowMillis - 60_000L) {
            return candidateDay
        }
        return if (ruleNextEpochDay >= todayEpochDay - 2L) todayEpochDay + 1L else null
    }

    internal fun computeCardAlertEpochDay(
        nextDueEpochDay: Long,
        owedMinor: Long,
        todayEpochDay: Long,
        nowMillis: Long,
        minutesFromMidnight: Int = 600,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        if (owedMinor <= 0L) return null
        val baseAlertDay = (nextDueEpochDay - 2L).coerceAtLeast(todayEpochDay)
        return if (toTriggerMillis(baseAlertDay, minutesFromMidnight, zoneId) > nowMillis - 60_000L) {
            baseAlertDay
        } else {
            todayEpochDay + 1L
        }
    }

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Bills, SIPs & Card Dues",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Offline reminders for recurring bills, SIPs, and Credit Card due dates"
            }
            nm.createNotificationChannel(channel)
        }
    }

    suspend fun rescheduleAll(context: Context, repo: TallyRepository) {
        rescheduleMutex.withLock {
            repo.advanceOverdueRecurringRules()
            val today = Dates.todayEpochDay()
            val now = System.currentTimeMillis()
            val rules = repo.dao.getActiveRecurringRules()
            rules.forEach { rule ->
                val minutes = rule.reminderMinutes ?: 540
                val alarmDay = computeRuleAlarmEpochDay(rule.nextEpochDay, minutes, today, now)
                if (alarmDay != null) {
                    scheduleRule(context, rule.id, alarmDay, minutes)
                }
            }

            val allCards = repo.dao.getAllAccounts().filter { it.kind == AccountKind.CREDIT_CARD }
            if (allCards.isNotEmpty()) {
                val eligibleCards = allCards.filter {
                    !it.archived && it.reminderEnabled && it.dueDayOfMonth != null && it.cachedBalanceMinor > 0L
                }
                val allEmis = if (eligibleCards.isNotEmpty()) repo.dao.getAllEmiLoans() else emptyList()
                allCards.forEach { card ->
                    rescheduleSingleCardInternal(context, repo, card, allEmis, today, now)
                }
            }
        }
    }

    suspend fun rescheduleCardAlertsIfAffected(
        context: Context,
        repo: TallyRepository,
        accountIds: Set<Long>,
    ) {
        if (accountIds.isEmpty()) return
        val affectedCards = accountIds
            .mapNotNull { repo.dao.getAccount(it) }
            .filter { it.kind == AccountKind.CREDIT_CARD }
        if (affectedCards.isEmpty()) return

        rescheduleMutex.withLock {
            val today = Dates.todayEpochDay()
            val now = System.currentTimeMillis()
            val hasEligible = affectedCards.any {
                !it.archived && it.reminderEnabled && it.dueDayOfMonth != null && it.cachedBalanceMinor > 0L
            }
            val allEmis = if (hasEligible) repo.dao.getAllEmiLoans() else emptyList()
            affectedCards.forEach { card ->
                rescheduleSingleCardInternal(context, repo, card, allEmis, today, now)
            }
        }
    }

    private suspend fun rescheduleSingleCardInternal(
        context: Context,
        repo: TallyRepository,
        card: com.lokesh.tally.data.Account,
        allEmis: List<com.lokesh.tally.data.EmiLoan>,
        today: Long,
        now: Long,
    ) {
        val dueDay = card.dueDayOfMonth
        if (card.archived || !card.reminderEnabled || dueDay == null || card.cachedBalanceMinor <= 0L) {
            cancelCardAlert(context, card.id)
            return
        }
        val summary = TallyRepository.computeCreditCardSummary(
            card = card,
            allEntries = repo.dao.getEntriesForAccount(card.id),
            activeEmis = allEmis,
            todayEpochDay = today,
        )
        val dueMinor = if (card.billingDayOfMonth != null) summary.statementDueMinor else card.cachedBalanceMinor
        if (dueMinor <= 0L) {
            cancelCardNotification(context, card.id)
        }
        val nextDue = summary.nextDueEpochDay ?: Dates.nextDueDateEpochDay(dueDay)
        val alertEpoch = computeCardAlertEpochDay(nextDue, card.cachedBalanceMinor, today, now)
        if (alertEpoch != null) {
            scheduleCardAlert(context, card.id, alertEpoch, 600)
        } else {
            cancelCardAlert(context, card.id)
        }
    }

    fun scheduleRule(context: Context, ruleId: Long, epochDay: Long, minutesFromMidnight: Int) {
        val triggerMillis = toTriggerMillis(epochDay, minutesFromMidnight)
        if (triggerMillis <= System.currentTimeMillis() - 60_000L) return

        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_RULE
            putExtra(EXTRA_RULE_ID, ruleId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            (NOTIF_ID_RULE + ruleId.toInt()),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(context, triggerMillis, pi)
    }

    fun cancelRuleNotification(context: Context, ruleId: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(ruleTag(ruleId), NOTIF_ID_RULE)
        // Also cancel any legacy untagged notification from pre-Phase-3 builds
        nm.cancel(NOTIF_ID_RULE + ruleId.toInt())
    }

    fun cancelRule(context: Context, ruleId: Long) {
        val intent = Intent(context, ReminderReceiver::class.java).apply { action = ACTION_FIRE_RULE }
        val pi = PendingIntent.getBroadcast(
            context,
            (NOTIF_ID_RULE + ruleId.toInt()),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pi)
        }
        cancelRuleNotification(context, ruleId)
    }

    fun cancelCardNotification(context: Context, cardId: Long) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(cardTag(cardId), NOTIF_ID_CARD)
        // Also cancel any legacy untagged notification from pre-Phase-3 builds
        nm.cancel(NOTIF_ID_CARD + cardId.toInt())
    }

    fun cancelCardAlert(context: Context, cardId: Long) {
        val intent = Intent(context, ReminderReceiver::class.java).apply { action = ACTION_FIRE_CARD_DUE }
        val pi = PendingIntent.getBroadcast(
            context,
            (NOTIF_ID_CARD + cardId.toInt()),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pi != null) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pi)
        }
        cancelCardNotification(context, cardId)
    }

    internal fun scheduleCardAlert(context: Context, cardId: Long, epochDay: Long, minutesFromMidnight: Int) {
        val triggerMillis = toTriggerMillis(epochDay, minutesFromMidnight)
        if (triggerMillis <= System.currentTimeMillis() - 60_000L) return

        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_CARD_DUE
            putExtra(EXTRA_CARD_ID, cardId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            (NOTIF_ID_CARD + cardId.toInt()),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(context, triggerMillis, pi)
    }

    private fun scheduleExactOrAllowIdle(context: Context, triggerAtMillis: Long, pi: PendingIntent) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                TallyReminders.ensureChannel(context)
                val repo = TallyRepository.getInstance(context)
                val settings = repo.settings.current()
                val spec = settings.currencySpec
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

                when (intent.action) {
                    TallyReminders.ACTION_FIRE_RULE -> {
                        val ruleId = intent.getLongExtra(TallyReminders.EXTRA_RULE_ID, -1L)
                        val rule = repo.dao.getRecurringRule(ruleId) ?: return@launch
                        if (!rule.active) return@launch
                        val today = Dates.todayEpochDay()
                        if (rule.nextEpochDay < today - 2L) {
                            repo.advanceOverdueRecurringRules(today)
                            return@launch
                        }

                        val formattedAmt = MoneyFormat.format(rule.amountMinor, spec, masked = settings.privacyBlur)
                        val openIntent = Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        val openPi = PendingIntent.getActivity(
                            context, ruleId.toInt(), openIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        val logPaidIntent = Intent(context, ReminderReceiver::class.java).apply {
                            action = TallyReminders.ACTION_LOG_PAID
                            putExtra(TallyReminders.EXTRA_RULE_ID, ruleId)
                        }
                        val logPaidPi = PendingIntent.getBroadcast(
                            context, 20_000 + ruleId.toInt(), logPaidIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        val snoozeIntent = Intent(context, ReminderReceiver::class.java).apply {
                            action = TallyReminders.ACTION_SNOOZE_1D
                            putExtra(TallyReminders.EXTRA_RULE_ID, ruleId)
                        }
                        val snoozePi = PendingIntent.getBroadcast(
                            context, 30_000 + ruleId.toInt(), snoozeIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )

                        val titleText = if (rule.amountMinor > 0L) {
                            "${rule.title} · $formattedAmt"
                        } else {
                            rule.title
                        }
                        val freqLabel = rule.frequency.lowercase().replaceFirstChar { it.uppercase() }
                        val notif = NotificationCompat.Builder(context, TallyReminders.CHANNEL_ID)
                            .setSmallIcon(R.drawable.ic_notif_tally)
                            .setContentTitle(titleText)
                            .setContentText("Reminder · $freqLabel alert (no auto-logging)")
                            .setPriority(NotificationCompat.PRIORITY_HIGH)
                            .setAutoCancel(true)
                            .setContentIntent(openPi)
                            .addAction(0, "✓ Done", logPaidPi)
                            .addAction(0, "Snooze 1d", snoozePi)
                            .build()
                        nm.notify(TallyReminders.ruleTag(ruleId), TallyReminders.NOTIF_ID_RULE, notif)
                        // Schedule +1d follow-up without advancing rule.nextEpochDay in Room
                        TallyReminders.scheduleRule(context, ruleId, today + 1L, rule.reminderMinutes ?: 540)
                    }

                    TallyReminders.ACTION_LOG_PAID -> {
                        val ruleId = intent.getLongExtra(TallyReminders.EXTRA_RULE_ID, -1L)
                        repo.dismissRecurringRuleCycle(ruleId)
                        TallyReminders.cancelRuleNotification(context, ruleId)
                    }

                    TallyReminders.ACTION_SNOOZE_1D -> {
                        val ruleId = intent.getLongExtra(TallyReminders.EXTRA_RULE_ID, -1L)
                        val rule = repo.dao.getRecurringRule(ruleId) ?: return@launch
                        val tomorrow = Dates.todayEpochDay() + 1L
                        TallyReminders.scheduleRule(context, ruleId, tomorrow, rule.reminderMinutes ?: 540)
                        TallyReminders.cancelRuleNotification(context, ruleId)
                    }

                    TallyReminders.ACTION_FIRE_CARD_DUE -> {
                        val cardId = intent.getLongExtra(TallyReminders.EXTRA_CARD_ID, -1L)
                        val card = repo.dao.getAccount(cardId) ?: return@launch
                        if (card.archived || !card.reminderEnabled || card.cachedBalanceMinor <= 0L) {
                            TallyReminders.cancelCardAlert(context, cardId)
                            return@launch
                        }
                        val today = Dates.todayEpochDay()
                        val summary = TallyRepository.computeCreditCardSummary(
                            card = card,
                            allEntries = repo.dao.getEntriesForAccount(card.id),
                            activeEmis = repo.dao.getAllEmiLoans(),
                            todayEpochDay = today,
                        )
                        val dueMinor = if (card.billingDayOfMonth != null) summary.statementDueMinor else card.cachedBalanceMinor
                        if (dueMinor <= 0L) {
                            if (card.dueDayOfMonth != null) {
                                TallyReminders.rescheduleCardAlertsIfAffected(context, repo, setOf(cardId))
                            }
                            return@launch
                        }
                        val amt = MoneyFormat.format(dueMinor, spec, masked = settings.privacyBlur)
                        val isOverdue = (summary.daysUntilDue ?: 0L) < 0L
                        val openIntent = Intent(context, MainActivity::class.java).apply {
                            putExtra(MainActivity.EXTRA_ACTION, MainActivity.ACTION_VAULTS)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        val openPi = PendingIntent.getActivity(
                            context, TallyReminders.NOTIF_ID_CARD + cardId.toInt(), openIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        val notif = NotificationCompat.Builder(context, TallyReminders.CHANNEL_ID)
                            .setSmallIcon(R.drawable.ic_notif_tally)
                            .setContentTitle(if (isOverdue) "${card.name} Bill Overdue" else "${card.name} Bill Due Soon")
                            .setContentText(if (card.billingDayOfMonth != null) "Statement due: $amt" else "Outstanding balance: $amt")
                            .setPriority(NotificationCompat.PRIORITY_HIGH)
                            .setAutoCancel(true)
                            .setContentIntent(openPi)
                            .build()
                        nm.notify(TallyReminders.cardTag(cardId), TallyReminders.NOTIF_ID_CARD, notif)
                        // Schedule +1d follow-up at 10:00 AM so unpaid bills keep reminding daily
                        TallyReminders.scheduleCardAlert(context, cardId, today + 1L, 600)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            -> Unit
            else -> return
        }
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                TallyReminders.rescheduleAll(context, TallyRepository.getInstance(context))
            } finally {
                pending.finish()
            }
        }
    }
}
