package com.reminder.general.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Today
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.reminder.general.ble.BleProvisionState
import com.reminder.general.ble.DiscoveredEsp32
import com.reminder.general.data.local.CustomTemplateEntity
import com.reminder.general.data.local.NotificationHistoryEntity
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.DateTimeFormats
import com.reminder.general.domain.OccurrenceState
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.ReminderStatus
import com.reminder.general.domain.ScheduleCalculator
import com.reminder.general.domain.SyncUiStatus
import com.reminder.general.domain.UuidV5
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onRequestBlePermissions: () -> Unit
) {
    val context = LocalContext.current
    val lang by viewModel.language.collectAsState()
    val isTh = lang == AppLanguage.TH
    val syncStatus by viewModel.syncStatus.collectAsState()
    val lastSyncError by viewModel.lastSyncError.collectAsState()
    val authSession by viewModel.authSession.collectAsState()
    val pairedEsp32 by viewModel.pairedEsp32Name.collectAsState()
    val reminders by viewModel.reminders.collectAsState()
    val todayOccurrences by viewModel.todayOccurrences.collectAsState()
    val activeAlerts by viewModel.activeAlerts.collectAsState()
    val history by viewModel.history.collectAsState()
    val customTemplates by viewModel.customTemplates.collectAsState()
    val outboxCount by viewModel.outboxCount.collectAsState()
    val discoveredEsp32 by viewModel.discoveredEsp32.collectAsState()
    val bleState by viewModel.bleState.collectAsState()
    val currentSupabaseUrl by viewModel.supabaseUrl.collectAsState()
    val currentSupabaseAnonKey by viewModel.supabaseAnonKey.collectAsState()
    val googleAuthState by viewModel.googleAuthUiState.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showEditor by remember { mutableStateOf(false) }
    var editingReminder by remember { mutableStateOf<ReminderDomainModel?>(null) }
    var showBleDialog by remember { mutableStateOf(false) }

    fun launchOAuthBrowser(uri: Uri) {
        val launched = runCatching {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(context, uri)
        }.recoverCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
        if (launched.isFailure) {
            viewModel.reportBrowserLaunchError(
                if (isTh) "ไม่พบเบราว์เซอร์สำหรับเปิดหน้าล็อกอิน Google"
                else "No browser available to open Google Sign-In."
            )
        }
    }

    LaunchedEffect(bleState) {
        val st = bleState
        if (st is BleProvisionState.PairedSuccess) {
            viewModel.onEsp32PairedConfirmed(st.displayName)
            showBleDialog = false
        }
    }

    val syncBadgeText = when (syncStatus) {
        SyncUiStatus.SYNCING -> if (isTh) "กำลังซิงก์..." else "Syncing..."
        SyncUiStatus.SYNCED -> if (isTh) "ซิงก์แล้ว" else "Synced"
        SyncUiStatus.OFFLINE -> if (isTh) "ออฟไลน์" else "Offline"
        SyncUiStatus.FAILED -> if (isTh) "ซิงก์ล้มเหลว" else "Failed"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = if (isTh) "ระบบแจ้งเตือนทั่วไป" else "General Reminder",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "$syncBadgeText${if (outboxCount > 0) " ($outboxCount)" else ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = when (syncStatus) {
                                SyncUiStatus.FAILED -> MaterialTheme.colorScheme.error
                                SyncUiStatus.SYNCED -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                },
                actions = {
                    if (activeAlerts.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                context.startActivity(Intent(context, AlertActivity::class.java))
                            }
                        ) {
                            Icon(
                                Icons.Default.NotificationsActive,
                                contentDescription = "Active Alerts",
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    IconButton(onClick = { viewModel.manualSync() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Manual Sync")
                    }
                }
            )
        },
        floatingActionButton = {
            if (selectedTab == 0 || selectedTab == 1) {
                FloatingActionButton(
                    onClick = {
                        editingReminder = null
                        showEditor = true
                    }
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add Reminder")
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Today, null) },
                    label = { Text(if (isTh) "วันนี้" else "Today") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.List, null) },
                    label = { Text(if (isTh) "รายการ" else "Reminders") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.ViewModule, null) },
                    label = { Text(if (isTh) "เทมเพลต" else "Templates") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.History, null) },
                    label = { Text(if (isTh) "ประวัติ" else "History") }
                )
                NavigationBarItem(
                    selected = selectedTab == 4,
                    onClick = { selectedTab = 4 },
                    icon = { Icon(Icons.Default.Settings, null) },
                    label = { Text(if (isTh) "ตั้งค่า" else "Settings") }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            if (activeAlerts.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .clickable {
                            context.startActivity(Intent(context, AlertActivity::class.java))
                        }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (isTh) "มีแจ้งเตือนกำลังทำงาน ${activeAlerts.size} รายการ — แตะเพื่อจัดการ"
                            else "${activeAlerts.size} Active Alert(s) — Tap to Handle",
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            when (selectedTab) {
                0 -> TodayTab(
                    reminders = reminders,
                    todayOccurrences = todayOccurrences,
                    language = lang,
                    onEdit = {
                        editingReminder = it
                        showEditor = true
                    }
                )
                1 -> RemindersListTab(
                    reminders = reminders,
                    language = lang,
                    onEdit = {
                        editingReminder = it
                        showEditor = true
                    },
                    onToggle = { id, en -> viewModel.toggleEnabled(id, en) },
                    onDuplicate = { id -> viewModel.duplicateReminder(id) },
                    onDelete = { id -> viewModel.deleteReminder(id) }
                )
                2 -> CustomTemplatesTab(
                    templates = customTemplates,
                    parseFields = viewModel::parseTemplateFields,
                    language = lang,
                    onCreate = { name, fields -> viewModel.saveCustomTemplate(name, fields) },
                    onDelete = { id -> viewModel.deleteCustomTemplate(id) }
                )
                3 -> HistoryTab(
                    history = history,
                    language = lang
                )
                4 -> SettingsTab(
                    language = lang,
                    syncStatus = syncStatus,
                    lastSyncError = lastSyncError,
                    googleAuthState = googleAuthState,
                    isSignedIn = authSession.isSignedIn,
                    userEmail = authSession.email,
                    pairedEsp32Name = pairedEsp32,
                    initialSupabaseUrl = currentSupabaseUrl,
                    initialAnonKey = currentSupabaseAnonKey,
                    onSetLanguage = { viewModel.setLanguage(it) },
                    onSignInUsername = { u, p -> viewModel.signInWithUsername(u, p) },
                    onSignUpUsername = { u, p -> viewModel.signUpWithUsername(u, p) },
                    onSignInGoogle = {
                        viewModel.startGoogleSignIn { uri -> launchOAuthBrowser(uri) }
                    },
                    onSignOut = { viewModel.signOut(wipeLocalData = false) },
                    onManualSync = { viewModel.manualSync() },
                    onOpenBlePair = {
                        onRequestBlePermissions()
                        viewModel.startBleScan()
                        showBleDialog = true
                    },
                    onUnpairEsp32 = { viewModel.unpairEsp32() },
                    onSaveEndpoint = { url, key -> viewModel.updateSupabaseEndpoint(url, key) }
                )
            }
        }
    }

    if (googleAuthState is GoogleAuthUiState.NeedsSupabaseConfig) {
        SupabaseGoogleSetupDialog(
            language = lang,
            initialUrl = currentSupabaseUrl,
            initialAnonKey = currentSupabaseAnonKey,
            onDismiss = { viewModel.dismissGoogleAuthDialogOrError() },
            onSaveAndConnect = { url, key ->
                viewModel.saveEndpointAndStartGoogleSignIn(url, key) { uri ->
                    launchOAuthBrowser(uri)
                }
            }
        )
    }

    if (showEditor) {
        ReminderEditorSheet(
            initial = editingReminder,
            customTemplates = customTemplates,
            parseCustomTemplateFields = viewModel::parseTemplateFields,
            language = lang,
            onDismiss = { showEditor = false },
            onSave = { model ->
                viewModel.saveReminder(model)
                showEditor = false
            }
        )
    }

    if (showBleDialog) {
        Esp32BleProvisionDialog(
            language = lang,
            discovered = discoveredEsp32,
            bleState = bleState,
            onRescan = { viewModel.startBleScan() },
            onProvision = { dev, ssid, pass -> viewModel.startEsp32Provisioning(dev, ssid, pass) },
            onDismiss = {
                viewModel.resetBleProvisioning()
                showBleDialog = false
            }
        )
    }
}

@Composable
private fun TodayTab(
    reminders: List<ReminderDomainModel>,
    todayOccurrences: List<ReminderOccurrenceEntity>,
    language: AppLanguage,
    onEdit: (ReminderDomainModel) -> Unit
) {
    val isTh = language == AppLanguage.TH
    val today = LocalDate.now(DateTimeFormats.DEFAULT_ZONE)
    val occById = todayOccurrences.associateBy { it.id }

    data class TodaySlot(
        val occId: String,
        val timeText: String,
        val reminder: ReminderDomainModel,
        val state: OccurrenceState
    )

    val slots = reminders
        .filter { it.status == ReminderStatus.ENABLED && ScheduleCalculator.matchesDate(it.schedule, today) }
        .flatMap { rem ->
            rem.schedule.effectiveDailyTimes().map { t ->
                val occId = UuidV5.occurrenceId(rem.id, today, t)
                val st = occById[occId]?.state?.let {
                    runCatching { OccurrenceState.valueOf(it) }.getOrNull()
                } ?: OccurrenceState.PENDING
                TodaySlot(
                    occId = occId,
                    timeText = DateTimeFormats.formatTime24(t),
                    reminder = rem,
                    state = st
                )
            }
        }
        .sortedBy { it.timeText }

    Column(modifier = Modifier.fillMaxSize()) {
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "${if (isTh) "ตารางแจ้งเตือนวันนี้" else "Today's Schedule"} (${DateTimeFormats.formatDisplayDate(today)})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(8.dp))

        if (slots.isEmpty()) {
            Text(
                text = if (isTh) "ยังไม่มีรายการแจ้งเตือนสำหรับวันนี้ กดปุ่ม + เพื่อเพิ่มรายการ"
                else "No reminders scheduled for today. Tap + to create one.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(slots, key = { it.occId }) { slot ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onEdit(slot.reminder) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${slot.timeText} · ${slot.reminder.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = slot.reminder.templateType.label(language),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            AssistChip(
                                onClick = { onEdit(slot.reminder) },
                                label = { Text(slot.state.label(language)) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemindersListTab(
    reminders: List<ReminderDomainModel>,
    language: AppLanguage,
    onEdit: (ReminderDomainModel) -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onDuplicate: (String) -> Unit,
    onDelete: (String) -> Unit
) {
    val isTh = language == AppLanguage.TH
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 8.dp)
    ) {
        items(reminders, key = { it.id }) { rem ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = rem.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${rem.templateType.label(language)} · ${rem.schedule.formatSummary(language)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${if (isTh) "เริ่ม" else "Start"}: ${DateTimeFormats.formatDisplayDate(rem.schedule.startDate)}" +
                                    (rem.schedule.endDate?.let { " → ${DateTimeFormats.formatDisplayDate(it)}" } ?: ""),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Switch(
                            checked = rem.status == ReminderStatus.ENABLED,
                            onCheckedChange = { onToggle(rem.id, it) }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                        IconButton(onClick = { onEdit(rem) }) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit")
                        }
                        IconButton(onClick = { onDuplicate(rem.id) }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Duplicate")
                        }
                        IconButton(onClick = { onDelete(rem.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomTemplatesTab(
    templates: List<CustomTemplateEntity>,
    parseFields: (CustomTemplateEntity) -> List<com.reminder.general.domain.TemplateFieldSpec>,
    language: AppLanguage,
    onCreate: (String, List<String>) -> Unit,
    onDelete: (String) -> Unit
) {
    val isTh = language == AppLanguage.TH
    var name by remember { mutableStateOf("") }
    var fieldsCsv by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = if (isTh) "เทมเพลตที่ผู้ใช้สร้างเอง" else "User-Defined Custom Templates",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(if (isTh) "ชื่อเทมเพลต (เช่น รดน้ำต้นไม้)" else "Template Name (e.g. Plant Care)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = fieldsCsv,
            onValueChange = { fieldsCsv = it },
            label = { Text(if (isTh) "ช่องข้อมูล คั่นด้วยจุลภาค (เช่น ชื่อต้นไม้, ปุ๋ย มล.)" else "Field Labels, comma-separated") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(
            onClick = {
                if (name.isNotBlank()) {
                    onCreate(name.trim(), fieldsCsv.split(","))
                    name = ""
                    fieldsCsv = ""
                }
            }
        ) {
            Text(if (isTh) "+ บันทึกเทมเพลตใหม่" else "+ Save Custom Template")
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(templates, key = { it.id }) { tpl ->
                val fields = parseFields(tpl)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tpl.name, fontWeight = FontWeight.Bold)
                            Text(
                                text = fields.joinToString(", ") { it.label(language) },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        IconButton(onClick = { onDelete(tpl.id) }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete Template")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTab(
    history: List<NotificationHistoryEntity>,
    language: AppLanguage
) {
    val isTh = language == AppLanguage.TH
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 8.dp)
    ) {
        Text(
            text = if (isTh) "ประวัติการแจ้งเตือน (เก็บ 30 รายการล่าสุด)"
            else "Notification History (Latest 30 items)",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(8.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(history, key = { it.id }) { h ->
                val displayDate = DateTimeFormats.parseDisplayOrIsoDate(h.notificationDateIso)
                    ?.let { DateTimeFormats.formatDisplayDate(it) }
                    ?: h.notificationDateIso
                val stLabel = runCatching { OccurrenceState.valueOf(h.finalStatus).label(language) }
                    .getOrDefault(h.finalStatus)

                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(h.reminderTitle, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "$displayDate · ${h.notificationTimeIso.take(5)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = stLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsTab(
    language: AppLanguage,
    syncStatus: SyncUiStatus,
    lastSyncError: String?,
    googleAuthState: GoogleAuthUiState,
    isSignedIn: Boolean,
    userEmail: String?,
    pairedEsp32Name: String?,
    initialSupabaseUrl: String,
    initialAnonKey: String,
    onSetLanguage: (AppLanguage) -> Unit,
    onSignInUsername: (String, String) -> Unit,
    onSignUpUsername: (String, String) -> Unit,
    onSignInGoogle: () -> Unit,
    onSignOut: () -> Unit,
    onManualSync: () -> Unit,
    onOpenBlePair: () -> Unit,
    onUnpairEsp32: () -> Unit,
    onSaveEndpoint: (String, String) -> Unit
) {
    val isTh = language == AppLanguage.TH
    var supaUrl by remember(initialSupabaseUrl) { mutableStateOf(initialSupabaseUrl) }
    var anonKey by remember(initialAnonKey) { mutableStateOf(initialAnonKey) }
    var showBackendConfig by remember { mutableStateOf(initialSupabaseUrl.isBlank()) }
    var endpointSavedHint by remember { mutableStateOf(false) }
    val isCheckingAuth = googleAuthState is GoogleAuthUiState.CheckingEndpoint

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 8.dp)
    ) {
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isTh) "ภาษาและรูปแบบเวลา" else "Language & Regional Format",
                        fontWeight = FontWeight.Bold
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = language == AppLanguage.TH,
                            onClick = { onSetLanguage(AppLanguage.TH) },
                            label = { Text("ไทย (Thai)") }
                        )
                        FilterChip(
                            selected = language == AppLanguage.EN,
                            onClick = { onSetLanguage(AppLanguage.EN) },
                            label = { Text("English") }
                        )
                    }
                    Text(
                        text = "DD/MM/YYYY · 24-hour · Asia/Bangkok",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (isTh) "บัญชีผู้ใช้ & การซิงก์ข้อมูล" else "Account & Cloud Sync",
                        fontWeight = FontWeight.Bold
                    )
                    if (isSignedIn) {
                        Text("${if (isTh) "เข้าสู่ระบบแล้ว" else "Signed in"}: ${userEmail ?: ""}")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onManualSync) {
                                Text(if (isTh) "ซิงก์ข้อมูลทันที" else "Sync Now")
                            }
                            OutlinedButton(onClick = onSignOut) {
                                Text(if (isTh) "ออกจากระบบ" else "Sign Out")
                            }
                        }
                    } else {
                        var usernameInput by remember { mutableStateOf("") }
                        var passwordInput by remember { mutableStateOf("") }

                        Text(
                            text = if (isTh) "สมัครหรือเข้าสู่ระบบด้วย Username และ Password เพื่อซิงก์กับจอ ESP32 (ฟรีตลอด ไม่ต้องใช้ Google)"
                            else "Sign up or sign in with Username & Password to sync with ESP32 (no Google required).",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            value = usernameInput,
                            onValueChange = { usernameInput = it },
                            label = { Text("Username") },
                            placeholder = { Text(if (isTh) "เช่น somchai" else "e.g. somchai") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text("Password") },
                            placeholder = { Text(if (isTh) "อย่างน้อย 6 ตัวอักษร" else "At least 6 characters") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onSignInUsername(usernameInput, passwordInput) },
                                enabled = !isCheckingAuth && usernameInput.isNotBlank() && passwordInput.isNotBlank()
                            ) {
                                Text(
                                    if (isCheckingAuth) {
                                        if (isTh) "กำลังเชื่อมต่อ..." else "Connecting..."
                                    } else {
                                        if (isTh) "เข้าสู่ระบบ" else "Sign In"
                                    }
                                )
                            }
                            OutlinedButton(
                                onClick = { onSignUpUsername(usernameInput, passwordInput) },
                                enabled = !isCheckingAuth && usernameInput.isNotBlank() && passwordInput.isNotBlank()
                            ) {
                                Text(if (isTh) "สมัครสมาชิก" else "Sign Up")
                            }
                        }
                        OutlinedButton(
                            onClick = onSignInGoogle,
                            enabled = !isCheckingAuth
                        ) {
                            Text(if (isTh) "หรือเข้าสู่ระบบด้วย Google" else "Or sign in with Google")
                        }
                    }

                    val authErr = (googleAuthState as? GoogleAuthUiState.Error)?.message
                    val displayErr = authErr ?: lastSyncError?.takeIf { syncStatus == SyncUiStatus.FAILED }
                    if (!displayErr.isNullOrBlank()) {
                        Text(
                            text = displayErr,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Bluetooth, contentDescription = null)
                        Text(
                            text = if (isTh) " จอแสดงผล ESP32 (จับคู่ได้ 1 เครื่องต่อบัญชี)"
                            else " ESP32 Display (1 Paired Device per Account)",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (!pairedEsp32Name.isNullOrBlank()) {
                        Text("${if (isTh) "จับคู่แล้วกับ" else "Paired with"}: $pairedEsp32Name")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onOpenBlePair) {
                                Text(if (isTh) "ตั้งค่า Wi-Fi / จับคู่ใหม่" else "Re-pair / Wi-Fi")
                            }
                            OutlinedButton(onClick = onUnpairEsp32) {
                                Text(if (isTh) "ยกเลิกการจับคู่" else "Unpair ESP32")
                            }
                        }
                    } else {
                        Button(
                            onClick = onOpenBlePair,
                            enabled = isSignedIn
                        ) {
                            Text(if (isTh) "จับคู่จอ ESP32 ผ่านบลูทูธ (BLE)" else "Pair ESP32 via Bluetooth (BLE)")
                        }
                        if (!isSignedIn) {
                            Text(
                                text = if (isTh) "* กรุณาเข้าสู่ระบบด้านบนก่อนจับคู่จอ ESP32"
                                else "* Sign in above first to bind ESP32 to your account",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isTh) "ตั้งค่าเซิร์ฟเวอร์ Supabase" else "Supabase Endpoint",
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (initialSupabaseUrl.isNotBlank()) initialSupabaseUrl
                                else if (isTh) "ยังไม่ได้ตั้งค่า (จำเป็นสำหรับเชื่อม Google)" else "Not configured yet",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (initialSupabaseUrl.isNotBlank()) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.error
                            )
                        }
                        OutlinedButton(onClick = { showBackendConfig = !showBackendConfig }) {
                            Text(if (showBackendConfig) (if (isTh) "ซ่อน" else "Hide") else (if (isTh) "ตั้งค่า" else "Configure"))
                        }
                    }
                    if (showBackendConfig) {
                        OutlinedTextField(
                            value = supaUrl,
                            onValueChange = {
                                supaUrl = it
                                endpointSavedHint = false
                            },
                            label = { Text("SUPABASE_URL") },
                            placeholder = { Text("https://xxxx.supabase.co") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = anonKey,
                            onValueChange = {
                                anonKey = it
                                endpointSavedHint = false
                            },
                            label = { Text("SUPABASE_ANON_KEY (Public Anon Key)") },
                            placeholder = { Text("eyJhbGciOi... / sb_publishable_...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                onSaveEndpoint(supaUrl, anonKey)
                                endpointSavedHint = true
                            }
                        ) {
                            Text(if (isTh) "บันทึกการตั้งค่าเซิร์ฟเวอร์" else "Save Endpoint")
                        }
                        if (endpointSavedHint) {
                            Text(
                                text = if (isTh) "บันทึกค่าเซิร์ฟเวอร์แล้ว กดปุ่ม 'เข้าสู่ระบบด้วย Google' ด้านบนได้เลย"
                                else "Saved! You can now tap 'Sign in with Google' above.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SupabaseGoogleSetupDialog(
    language: AppLanguage,
    initialUrl: String,
    initialAnonKey: String,
    onDismiss: () -> Unit,
    onSaveAndConnect: (String, String) -> Unit
) {
    val isTh = language == AppLanguage.TH
    var urlInput by remember(initialUrl) { mutableStateOf(initialUrl) }
    var keyInput by remember(initialAnonKey) { mutableStateOf(initialAnonKey) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (isTh) "ตั้งค่า Supabase เพื่อเชื่อม Google"
                else "Configure Supabase for Google Sign-In"
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (isTh) {
                        "ใส่ Project URL และ Public Anon Key จากหน้า Supabase Dashboard → Project Settings → API (และเพิ่ม Redirect URL: com.reminder.general://auth-callback)"
                    } else {
                        "Enter your Project URL and Public Anon Key from Supabase Dashboard → Project Settings → API (with Redirect URL: com.reminder.general://auth-callback)."
                    },
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("SUPABASE_URL") },
                    placeholder = { Text("https://xxxx.supabase.co") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text("SUPABASE_ANON_KEY") },
                    placeholder = { Text("eyJhbGciOi... / sb_publishable_...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = urlInput.isNotBlank() && keyInput.isNotBlank(),
                onClick = { onSaveAndConnect(urlInput, keyInput) }
            ) {
                Text(if (isTh) "บันทึก & เชื่อมต่อ Google" else "Save & Sign in with Google")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(if (isTh) "ยกเลิก" else "Cancel")
            }
        }
    )
}

@Composable
private fun Esp32BleProvisionDialog(
    language: AppLanguage,
    discovered: List<DiscoveredEsp32>,
    bleState: BleProvisionState,
    onRescan: () -> Unit,
    onProvision: (DiscoveredEsp32, String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val isTh = language == AppLanguage.TH
    var selectedDevice by remember { mutableStateOf<DiscoveredEsp32?>(null) }
    var ssid by remember { mutableStateOf("") }
    var wifiPass by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isTh) "จับคู่จอ ESP32-2432S028R (BLE)" else "Pair ESP32 Display (BLE)")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = when (bleState) {
                        is BleProvisionState.Idle -> if (isTh) "เลือกอุปกรณ์ GRS-CYD ด้านล่าง" else "Select your GRS-CYD device"
                        is BleProvisionState.Scanning -> if (isTh) "กำลังค้นหาบลูทูธ GRS-CYD..." else "Scanning for GRS-CYD..."
                        is BleProvisionState.Connecting -> "Connecting to ${bleState.targetName}..."
                        is BleProvisionState.Progress -> "Status: ${bleState.step}"
                        is BleProvisionState.PairedSuccess -> "Paired: ${bleState.displayName}"
                        is BleProvisionState.Error -> "Error: ${bleState.reason}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (bleState is BleProvisionState.Error) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary
                )

                discovered.forEach { dev ->
                    FilterChip(
                        selected = selectedDevice?.address == dev.address,
                        onClick = { selectedDevice = dev },
                        label = { Text("${dev.name} (${dev.rssi} dBm)") }
                    )
                }

                OutlinedButton(onClick = onRescan) {
                    Text(if (isTh) "ค้นหาอีกครั้ง" else "Rescan BLE")
                }

                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("Wi-Fi 2.4GHz SSID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = wifiPass,
                    onValueChange = { wifiPass = it },
                    label = { Text(if (isTh) "รหัสผ่าน Wi-Fi" else "Wi-Fi Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = selectedDevice != null && ssid.isNotBlank(),
                onClick = {
                    selectedDevice?.let { onProvision(it, ssid.trim(), wifiPass) }
                }
            ) {
                Text(if (isTh) "ส่งค่า Wi-Fi & จับคู่" else "Provision & Pair")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(if (isTh) "ปิด" else "Close")
            }
        }
    )
}
