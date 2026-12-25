package com.reminder.general.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.reminder.general.ble.BleProvisionState
import com.reminder.general.ble.DiscoveredEsp32
import com.reminder.general.ble.Esp32BleProvisioner
import com.reminder.general.data.local.CustomTemplateEntity
import com.reminder.general.data.local.NotificationHistoryEntity
import com.reminder.general.data.local.ReminderDao
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.data.prefs.AuthSessionState
import com.reminder.general.data.remote.SupabaseApiClient
import com.reminder.general.data.repository.ReminderRepository
import com.reminder.general.data.sync.SyncManager
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.SyncUiStatus
import com.reminder.general.domain.TemplateFieldSpec
import com.reminder.general.domain.UserAlertAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface GoogleAuthUiState {
    data object Idle : GoogleAuthUiState
    data object CheckingEndpoint : GoogleAuthUiState
    data object NeedsSupabaseConfig : GoogleAuthUiState
    data class Error(val message: String) : GoogleAuthUiState
}

class MainViewModel(
    private val dao: ReminderDao,
    private val repository: ReminderRepository,
    private val prefs: AppPreferences,
    private val apiClient: SupabaseApiClient,
    private val syncManager: SyncManager,
    private val bleProvisioner: Esp32BleProvisioner
) : ViewModel() {

    val language: StateFlow<AppLanguage> = prefs.language
    val syncStatus: StateFlow<SyncUiStatus> = prefs.syncStatus
    val lastSyncError: StateFlow<String?> = prefs.lastSyncError
    val authSession: StateFlow<AuthSessionState> = prefs.authSession
    val pairedEsp32Name: StateFlow<String?> = prefs.pairedEsp32Name
    val supabaseUrl: StateFlow<String> = prefs.supabaseUrlFlow
    val supabaseAnonKey: StateFlow<String> = prefs.supabaseAnonKeyFlow

    private val _googleAuthUiState = MutableStateFlow<GoogleAuthUiState>(GoogleAuthUiState.Idle)
    val googleAuthUiState: StateFlow<GoogleAuthUiState> = _googleAuthUiState.asStateFlow()

    val reminders: StateFlow<List<ReminderDomainModel>> = repository.observeReminders()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todayOccurrences: StateFlow<List<ReminderOccurrenceEntity>> = repository.observeTodayOccurrences()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeAlerts: StateFlow<List<ReminderOccurrenceEntity>> = repository.observeActiveAlerts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val history: StateFlow<List<NotificationHistoryEntity>> = repository.observeHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val customTemplates: StateFlow<List<CustomTemplateEntity>> = repository.observeCustomTemplates()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val outboxCount: StateFlow<Int> = repository.observeOutboxCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val discoveredEsp32: StateFlow<List<DiscoveredEsp32>> = bleProvisioner.discoveredDevices
    val bleState: StateFlow<BleProvisionState> = bleProvisioner.state

    fun saveReminder(model: ReminderDomainModel) {
        viewModelScope.launch {
            repository.saveReminder(model)
            syncManager.syncNow()
        }
    }

    fun toggleEnabled(reminderId: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.toggleReminderEnabled(reminderId, enabled)
            syncManager.syncNow()
        }
    }

    fun duplicateReminder(reminderId: String) {
        viewModelScope.launch {
            repository.duplicateReminder(reminderId)
            syncManager.syncNow()
        }
    }

    fun deleteReminder(reminderId: String) {
        viewModelScope.launch {
            repository.deleteReminder(reminderId)
            syncManager.syncNow()
        }
    }

    fun handleAlertAction(occ: ReminderOccurrenceEntity, action: UserAlertAction) {
        viewModelScope.launch {
            repository.applyUserAction(
                occurrenceId = occ.id,
                reminderId = occ.reminderId,
                scheduledDateIso = occ.scheduledDateIso,
                scheduledTimeIso = occ.scheduledTimeIso,
                action = action
            )
            syncManager.syncNow()
        }
    }

    fun saveCustomTemplate(name: String, fieldLabels: List<String>) {
        viewModelScope.launch {
            val specs = fieldLabels
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapIndexed { idx, lbl ->
                    TemplateFieldSpec(
                        key = "f_${idx + 1}_${lbl.lowercase().replace("\\s+".toRegex(), "_")}",
                        labelEn = lbl,
                        labelTh = lbl,
                        type = "TEXT"
                    )
                }
            repository.saveCustomTemplate(name = name, fields = specs)
            syncManager.syncNow()
        }
    }

    fun deleteCustomTemplate(id: String) {
        viewModelScope.launch {
            repository.deleteCustomTemplate(id)
            syncManager.syncNow()
        }
    }

    fun parseTemplateFields(entity: CustomTemplateEntity): List<TemplateFieldSpec> =
        repository.parseTemplateFields(entity)

    fun setLanguage(lang: AppLanguage) {
        prefs.setLanguage(lang, markDirty = true)
        viewModelScope.launch {
            syncManager.syncNow()
        }
    }

    fun updateSupabaseEndpoint(url: String, anonKey: String) {
        prefs.supabaseUrl = url
        prefs.supabaseAnonKey = anonKey
        _googleAuthUiState.value = GoogleAuthUiState.Idle
    }

    fun dismissGoogleAuthDialogOrError() {
        _googleAuthUiState.value = GoogleAuthUiState.Idle
    }

    fun signInWithUsername(username: String, password: String) {
        viewModelScope.launch {
            _googleAuthUiState.value = GoogleAuthUiState.CheckingEndpoint
            prefs.setSyncStatus(SyncUiStatus.SYNCING)
            val result = apiClient.signInWithUsername(username, password, prefs.language.value)
            if (result.isSuccess) {
                _googleAuthUiState.value = GoogleAuthUiState.Idle
                prefs.lastPulledSeq = 0L
                syncManager.syncNow()
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Sign in failed"
                _googleAuthUiState.value = GoogleAuthUiState.Error(msg)
                prefs.setSyncStatus(SyncUiStatus.FAILED, msg)
            }
        }
    }

    fun signUpWithUsername(username: String, password: String) {
        viewModelScope.launch {
            _googleAuthUiState.value = GoogleAuthUiState.CheckingEndpoint
            prefs.setSyncStatus(SyncUiStatus.SYNCING)
            val result = apiClient.signUpWithUsername(username, password, prefs.language.value)
            if (result.isSuccess) {
                _googleAuthUiState.value = GoogleAuthUiState.Idle
                prefs.lastPulledSeq = 0L
                syncManager.syncNow()
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Sign up failed"
                _googleAuthUiState.value = GoogleAuthUiState.Error(msg)
                prefs.setSyncStatus(SyncUiStatus.FAILED, msg)
            }
        }
    }

    /**
     * Validates Supabase endpoint & Google OAuth provider availability first, then invokes [onLaunchUri]
     * only when the endpoint is ready—never opening an unconfigured placeholder domain in Chrome.
     */
    fun startGoogleSignIn(onLaunchUri: (Uri) -> Unit) {
        if (!prefs.isSupabaseConfigured()) {
            _googleAuthUiState.value = GoogleAuthUiState.NeedsSupabaseConfig
            return
        }
        viewModelScope.launch {
            _googleAuthUiState.value = GoogleAuthUiState.CheckingEndpoint
            val result = apiClient.preflightAndBuildGoogleOAuthUri(prefs.language.value)
            result.fold(
                onSuccess = { uri ->
                    _googleAuthUiState.value = GoogleAuthUiState.Idle
                    onLaunchUri(uri)
                },
                onFailure = { err ->
                    _googleAuthUiState.value = GoogleAuthUiState.Error(
                        err.message ?: "Google OAuth preflight failed"
                    )
                }
            )
        }
    }

    fun saveEndpointAndStartGoogleSignIn(
        url: String,
        anonKey: String,
        onLaunchUri: (Uri) -> Unit
    ) {
        prefs.supabaseUrl = url
        prefs.supabaseAnonKey = anonKey
        if (!prefs.isSupabaseConfigured()) {
            val isTh = prefs.language.value == AppLanguage.TH
            _googleAuthUiState.value = GoogleAuthUiState.Error(
                if (isTh) "รูปแบบ SUPABASE_URL หรือ SUPABASE_ANON_KEY ไม่ถูกต้อง (ตัวอย่าง: https://xxxx.supabase.co)"
                else "Invalid SUPABASE_URL or SUPABASE_ANON_KEY format (e.g., https://xxxx.supabase.co)."
            )
            return
        }
        startGoogleSignIn(onLaunchUri)
    }

    fun handleOAuthRedirect(uri: Uri) {
        viewModelScope.launch {
            _googleAuthUiState.value = GoogleAuthUiState.CheckingEndpoint
            prefs.setSyncStatus(SyncUiStatus.SYNCING)
            val result = apiClient.completeOAuthCallback(uri)
            if (result.isSuccess) {
                _googleAuthUiState.value = GoogleAuthUiState.Idle
                // Reset cursor to 0 so a fresh login auto-restores 100% of reminders, templates & history
                prefs.lastPulledSeq = 0L
                syncManager.syncNow()
            } else {
                val msg = result.exceptionOrNull()?.message ?: "Google sign-in failed"
                _googleAuthUiState.value = GoogleAuthUiState.Error(msg)
                prefs.setSyncStatus(SyncUiStatus.FAILED, msg)
            }
        }
    }

    fun reportBrowserLaunchError(msg: String) {
        _googleAuthUiState.value = GoogleAuthUiState.Error(msg)
    }

    fun signOut(wipeLocalData: Boolean = false) {
        viewModelScope.launch {
            if (wipeLocalData) {
                dao.clearAllUserData()
            }
            prefs.clearAuthAndSyncCursor()
            _googleAuthUiState.value = GoogleAuthUiState.Idle
        }
    }

    fun manualSync() {
        viewModelScope.launch {
            syncManager.syncNow()
        }
    }

    // ---- BLE ESP32 Provisioning ----
    fun startBleScan() = bleProvisioner.startScan()
    fun resetBleProvisioning() = bleProvisioner.resetState()

    fun startEsp32Provisioning(
        target: DiscoveredEsp32,
        wifiSsid: String,
        wifiPass: String
    ) {
        viewModelScope.launch {
            runCatching {
                val pairInit = apiClient.requestEsp32PairingToken()
                bleProvisioner.provisionDevice(
                    target = target,
                    wifiSsid = wifiSsid,
                    wifiPassword = wifiPass,
                    pairingToken = pairInit.pairingToken,
                    supabaseUrl = prefs.supabaseUrl,
                    supabaseAnonKey = prefs.supabaseAnonKey,
                    languageCode = prefs.language.value.code
                )
            }.onFailure { err ->
                prefs.setSyncStatus(SyncUiStatus.FAILED, err.message)
            }
        }
    }

    fun onEsp32PairedConfirmed(displayName: String) {
        prefs.setPairedEsp32(displayName)
        bleProvisioner.resetState()
        manualSync()
    }

    fun unpairEsp32() {
        viewModelScope.launch {
            runCatching { apiClient.unpairEsp32Device() }
            prefs.setPairedEsp32(null)
        }
    }

    companion object {
        fun factory(
            dao: ReminderDao,
            repository: ReminderRepository,
            prefs: AppPreferences,
            apiClient: SupabaseApiClient,
            syncManager: SyncManager,
            bleProvisioner: Esp32BleProvisioner
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return MainViewModel(dao, repository, prefs, apiClient, syncManager, bleProvisioner) as T
            }
        }
    }
}
