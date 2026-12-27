package com.lokesh.tally

import android.app.Application
import com.lokesh.tally.data.TallyRepository
import com.lokesh.tally.reminder.TallyReminders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class TallyApplication : Application() {
    val repository: TallyRepository by lazy { TallyRepository.getInstance(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        TallyReminders.ensureChannel(this)
        appScope.launch {
            repository.ensureDefaultCurrenciesAndMasterData()
            TallyReminders.rescheduleAll(this@TallyApplication, repository)
        }
    }
}
