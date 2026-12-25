package com.reminder.general.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.reminder.general.ReminderApp
import com.reminder.general.data.local.ReminderOccurrenceEntity
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.UserAlertAction
import kotlinx.coroutines.launch

/**
 * Lock-screen & Multi-Reminder Full Action Sheet.
 * Displays all simultaneously alerting occurrences on ONE unified screen
 * and allows handling each reminder independently with all 4 actions:
 * - Completed (shown ONLY if completionTracking == true)
 * - Snooze (+10m)
 * - Dismiss
 * - Dismiss for Today
 */
class AlertActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext as ReminderApp
        val repo = app.container.reminderRepository
        val sync = app.container.syncManager
        val prefs = app.container.preferences

        setContent {
            MaterialTheme {
                val activeOccurrences by repo.observeActiveAlerts().collectAsState(initial = null)
                val reminders by repo.observeReminders().collectAsState(initial = emptyList())
                val lang by prefs.language.collectAsState()
                val scope = rememberCoroutineScope()

                val reminderMap = reminders.associateBy { it.id }

                // Automatically close the alert screen once all simultaneous reminders have been handled
                LaunchedEffect(activeOccurrences) {
                    if (activeOccurrences != null && activeOccurrences!!.isEmpty()) {
                        finish()
                    }
                }

                MultiAlertScreen(
                    occurrences = activeOccurrences ?: emptyList(),
                    reminderById = reminderMap,
                    language = lang,
                    onAction = { occ, act ->
                        scope.launch {
                            repo.applyUserAction(
                                occurrenceId = occ.id,
                                reminderId = occ.reminderId,
                                scheduledDateIso = occ.scheduledDateIso,
                                scheduledTimeIso = occ.scheduledTimeIso,
                                action = act
                            )
                            sync.triggerImmediateSyncAsync()
                        }
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultiAlertScreen(
    occurrences: List<ReminderOccurrenceEntity>,
    reminderById: Map<String, ReminderDomainModel>,
    language: AppLanguage,
    onAction: (ReminderOccurrenceEntity, UserAlertAction) -> Unit
) {
    val isTh = language == AppLanguage.TH
    Scaffold { padding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                Text(
                    text = if (isTh) "แจ้งเตือนที่กำลังทำงาน (${occurrences.size})"
                    else "Active Reminders (${occurrences.size})",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(12.dp))

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(occurrences, key = { it.id }) { occ ->
                        val rem = reminderById[occ.reminderId]
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = occ.scheduledTimeIso.take(5),
                                        style = MaterialTheme.typography.titleLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (occ.isLate) {
                                        Text(
                                            text = if (isTh) "ย้อนหลัง" else "LATE",
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = rem?.title ?: "Reminder",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )

                                if (!rem?.description.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = rem!!.description,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }

                                val fieldsLine = rem?.customFields
                                    ?.filter { it.value.isNotBlank() }
                                    ?.joinToString(" · ") { "${it.label}: ${it.value}" }
                                    .orEmpty()
                                if (fieldsLine.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = fieldsLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (rem?.completionTracking != false) {
                                        Button(
                                            onClick = { onAction(occ, UserAlertAction.COMPLETE) }
                                        ) {
                                            Text(if (isTh) "เสร็จสิ้น" else "Completed")
                                        }
                                    }
                                    Button(
                                        onClick = { onAction(occ, UserAlertAction.SNOOZE) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.secondary
                                        )
                                    ) {
                                        Text(if (isTh) "เลื่อน +10 นาที" else "Snooze +10m")
                                    }
                                    OutlinedButton(
                                        onClick = { onAction(occ, UserAlertAction.DISMISS) }
                                    ) {
                                        Text(if (isTh) "ปิดแจ้งเตือน" else "Dismiss")
                                    }
                                    OutlinedButton(
                                        onClick = { onAction(occ, UserAlertAction.DISMISS_FOR_TODAY) }
                                    ) {
                                        Text(if (isTh) "ปิดของวันนี้ทั้งหมด" else "Dismiss for Today")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
