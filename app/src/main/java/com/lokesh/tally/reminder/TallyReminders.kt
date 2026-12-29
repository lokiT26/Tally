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
        repo.advanceOverdueRecurringRules()
        val rules = repo.dao.getActiveRecurringRules()
        rules.forEach { scheduleRule(context, it.id, it.nextEpochDay, it.reminderMinutes ?: 540) }

        val cards = repo.dao.getAllAccounts().filter {
            !it.archived && it.kind == AccountKind.CREDIT_CARD && it.reminderEnabled && it.dueDayOfMonth != null
        }
        if (cards.isNotEmpty()) {
            val allEntries = repo.dao.getAllEntriesChronological()
            val allEmis = repo.dao.getAllEmiLoans()
            val today = Dates.todayEpochDay()
            cards.forEach { card ->
                val dueDay = card.dueDayOfMonth ?: return@forEach
                val summary = TallyRepository.computeCreditCardSummary(card, allEntries, allEmis, today)
                val nextDue = summary.nextDueEpochDay ?: Dates.nextDueDateEpochDay(dueDay)
                // Notify 2 days before due date (or today if <= 2 days away / overdue) at 10:00 AM
                val alertEpoch = (nextDue - 2L).coerceAtLeast(today)
                scheduleCardAlert(context, card.id, alertEpoch, 600)
            }
        }
    }

    fun scheduleRule(context: Context, ruleId: Long, epochDay: Long, minutesFromMidnight: Int) {
        val dt = LocalDateTime.of(
            LocalDate.ofEpochDay(epochDay),
            LocalTime.of((minutesFromMidnight / 60).coerceIn(0, 23), (minutesFromMidnight % 60).coerceIn(0, 59))
        )
        val triggerMillis = dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (triggerMillis <= System.currentTimeMillis() - 60_000L) return

        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_RULE
            putExtra(EXTRA_RULE_ID, ruleId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            (10_000 + ruleId.toInt()),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(context, triggerMillis, pi)
    }

    fun cancelRule(context: Context, ruleId: Long) {
        val intent = Intent(context, ReminderReceiver::class.java).apply { action = ACTION_FIRE_RULE }
        val pi = PendingIntent.getBroadcast(
            context,
            (10_000 + ruleId.toInt()),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        ) ?: return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pi)
    }

    private fun scheduleCardAlert(context: Context, cardId: Long, epochDay: Long, minutesFromMidnight: Int) {
        val dt = LocalDateTime.of(
            LocalDate.ofEpochDay(epochDay),
            LocalTime.of((minutesFromMidnight / 60).coerceIn(0, 23), (minutesFromMidnight % 60).coerceIn(0, 59))
        )
        val triggerMillis = dt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (triggerMillis <= System.currentTimeMillis() - 60_000L) return

        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_CARD_DUE
            putExtra(EXTRA_CARD_ID, cardId)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            (50_000 + cardId.toInt()),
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
                        nm.notify(10_000 + ruleId.toInt(), notif)
                    }

                    TallyReminders.ACTION_LOG_PAID -> {
                        val ruleId = intent.getLongExtra(TallyReminders.EXTRA_RULE_ID, -1L)
                        repo.dismissRecurringRuleCycle(ruleId)
                        nm.cancel(10_000 + ruleId.toInt())
                    }

                    TallyReminders.ACTION_SNOOZE_1D -> {
                        val ruleId = intent.getLongExtra(TallyReminders.EXTRA_RULE_ID, -1L)
                        val rule = repo.dao.getRecurringRule(ruleId) ?: return@launch
                        val tomorrow = Dates.todayEpochDay() + 1L
                        TallyReminders.scheduleRule(context, ruleId, tomorrow, rule.reminderMinutes ?: 540)
                        nm.cancel(10_000 + ruleId.toInt())
                    }

                    TallyReminders.ACTION_FIRE_CARD_DUE -> {
                        val cardId = intent.getLongExtra(TallyReminders.EXTRA_CARD_ID, -1L)
                        val card = repo.dao.getAccount(cardId) ?: return@launch
                        if (card.archived || card.cachedBalanceMinor <= 0L) return@launch
                        val summary = TallyRepository.computeCreditCardSummary(
                            card = card,
                            allEntries = repo.dao.getAllEntriesChronological(),
                            activeEmis = repo.dao.getAllEmiLoans(),
                        )
                        val dueMinor = if (card.billingDayOfMonth != null) summary.statementDueMinor else card.cachedBalanceMinor
                        if (dueMinor <= 0L) return@launch
                        val amt = MoneyFormat.format(dueMinor, spec, masked = settings.privacyBlur)
                        val isOverdue = (summary.daysUntilDue ?: 0L) < 0L
                        val openIntent = Intent(context, MainActivity::class.java).apply {
                            putExtra(MainActivity.EXTRA_ACTION, MainActivity.ACTION_VAULTS)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        val openPi = PendingIntent.getActivity(
                            context, 50_000 + cardId.toInt(), openIntent,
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
                        nm.notify(50_000 + cardId.toInt(), notif)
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
