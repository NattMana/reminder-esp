package com.reminder.general

import android.app.Application
import com.reminder.general.alarm.AlarmScheduler
import com.reminder.general.alarm.NotificationHelper
import com.reminder.general.ble.Esp32BleProvisioner
import com.reminder.general.data.local.AppDatabase
import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.data.remote.SupabaseApiClient
import com.reminder.general.data.repository.ReminderRepository
import com.reminder.general.data.sync.SyncManager
import com.reminder.general.data.sync.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(context: Application) {
    val database = AppDatabase.getInstance(context)
    val dao = database.reminderDao()
    val preferences = AppPreferences(context)
    val alarmScheduler = AlarmScheduler(context)
    val notificationHelper = NotificationHelper(context)
    val reminderRepository = ReminderRepository(dao, preferences, alarmScheduler, notificationHelper)
    val apiClient = SupabaseApiClient(preferences)
    val syncManager = SyncManager(
        context = context,
        dao = dao,
        prefs = preferences,
        api = apiClient,
        repository = reminderRepository,
        notificationHelper = notificationHelper
    )
    val bleProvisioner = Esp32BleProvisioner(context)
}

class ReminderApp : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        SyncWorker.schedulePeriodicSync(this)
        appScope.launch {
            container.reminderRepository.evaluateGracePeriodAndRescheduleAll()
            container.syncManager.syncNow()
        }
    }
}
