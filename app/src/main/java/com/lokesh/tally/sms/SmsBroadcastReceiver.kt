package com.lokesh.tally.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.lokesh.tally.data.TallyRepository
import com.lokesh.tally.util.IndianFinancialSenders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 100% Silent, Opt-in incoming SMS listener.
 * - Immediately exits if the user has not enabled SMS tracking in Settings.
 * - Concatenates multi-part SMS PDUs per originating sender so long bank alerts are never truncated.
 * - Stages detected bank/card/UPI transactions ONLY into `pending_sms_items` for user confirmation
 *   (zero silent ledger edits and zero status-bar notifications).
 */
class SmsBroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return

        // Pre-filter senders before goAsync() / Room init so personal SMS never wake SQLite/DataStore
        val allowedGroups = messages
            .groupBy { it.displayOriginatingAddress ?: it.originatingAddress.orEmpty() }
            .filterKeys { sender -> sender.isNotBlank() && IndianFinancialSenders.analyze(sender).allowed }
        if (allowedGroups.isEmpty()) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val repo = TallyRepository.getInstance(appContext)
                val s = repo.settings.current()
                if (!s.smsTrackingEnabled || s.smsEnabledAnchorMillis <= 0L) return@launch

                for ((sender, parts) in allowedGroups) {
                    val fullBody = parts.joinToString("") { it.displayMessageBody ?: it.messageBody.orEmpty() }.trim()
                    if (fullBody.isBlank()) continue
                    val ts = parts.maxOfOrNull { it.timestampMillis }?.takeIf { it > 0L }
                        ?: System.currentTimeMillis()
                    repo.ingestIncomingSms(
                        sender = sender,
                        body = fullBody,
                        smsTimestampMillis = ts,
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
