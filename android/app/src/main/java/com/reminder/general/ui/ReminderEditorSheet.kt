package com.reminder.general.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.reminder.general.data.local.CustomTemplateEntity
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.BuiltInTemplates
import com.reminder.general.domain.CustomFieldType
import com.reminder.general.domain.CustomFieldValue
import com.reminder.general.domain.DateTimeFormats
import com.reminder.general.domain.FrequencyType
import com.reminder.general.domain.ReminderDomainModel
import com.reminder.general.domain.ReminderScheduleModel
import com.reminder.general.domain.ReminderStatus
import com.reminder.general.domain.TemplateFieldSpec
import com.reminder.general.domain.TemplateType
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

private sealed interface ActiveTimePickerTarget {
    data object AddNew : ActiveTimePickerTarget
    data class EditExisting(val index: Int) : ActiveTimePickerTarget
    data object WindowStart : ActiveTimePickerTarget
    data object WindowEnd : ActiveTimePickerTarget
}

private enum class ActiveDatePickerTarget {
    START_DATE,
    END_DATE
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReminderEditorSheet(
    initial: ReminderDomainModel?,
    customTemplates: List<CustomTemplateEntity>,
    parseCustomTemplateFields: (CustomTemplateEntity) -> List<TemplateFieldSpec>,
    language: AppLanguage,
    onDismiss: () -> Unit,
    onSave: (ReminderDomainModel) -> Unit
) {
    val isTh = language == AppLanguage.TH
    val defaultToday = LocalDate.now(DateTimeFormats.DEFAULT_ZONE)
    val defaultNextTime = remember {
        val now = LocalTime.now(DateTimeFormats.DEFAULT_ZONE).withSecond(0).withNano(0)
        val roundedMin = ((now.minute / 5) + 1) * 5
        if (roundedMin >= 60) now.plusHours(1).withMinute(0) else now.withMinute(roundedMin)
    }

    var title by remember(initial) { mutableStateOf(initial?.title ?: "") }
    var description by remember(initial) { mutableStateOf(initial?.description ?: "") }
    var templateType by remember(initial) { mutableStateOf(initial?.templateType ?: TemplateType.STANDARD) }
    var selectedCustomTemplateId by remember(initial) { mutableStateOf(initial?.customTemplateId) }
    var frequency by remember(initial) { mutableStateOf(initial?.schedule?.frequency ?: FrequencyType.DAILY) }
    var intervalDaysText by remember(initial) { mutableStateOf((initial?.schedule?.intervalDays ?: 1).toString()) }
    var intervalMinutesText by remember(initial) {
        mutableStateOf((initial?.schedule?.intervalMinutes ?: 30).toString())
    }

    var startDate by remember(initial) { mutableStateOf(initial?.schedule?.startDate ?: defaultToday) }
    var endDate by remember(initial) { mutableStateOf(initial?.schedule?.endDate) }

    var windowStartTime by remember(initial) {
        mutableStateOf(
            if (initial?.schedule?.frequency == FrequencyType.INTERVAL_MINUTES) {
                initial.schedule.times.getOrNull(0) ?: LocalTime.of(8, 0)
            } else {
                LocalTime.of(8, 0)
            }
        )
    }
    var windowEndTime by remember(initial) {
        mutableStateOf(
            if (initial?.schedule?.frequency == FrequencyType.INTERVAL_MINUTES) {
                initial.schedule.times.getOrNull(1) ?: LocalTime.of(22, 0)
            } else {
                LocalTime.of(22, 0)
            }
        )
    }

    var completionTracking by remember(initial) { mutableStateOf(initial?.completionTracking ?: true) }
    var repeatEnabled by remember(initial) { mutableStateOf(initial?.repeatNotifEnabled ?: false) }
    var repeatIntervalText by remember(initial) { mutableStateOf((initial?.repeatIntervalMin ?: 5).toString()) }
    var repeatMaxText by remember(initial) { mutableStateOf((initial?.repeatMaxCount ?: 3).toString()) }

    val times = remember(initial) {
        mutableStateListOf<LocalTime>().apply {
            val initTimes = if (initial?.schedule?.frequency == FrequencyType.INTERVAL_MINUTES) {
                listOf(initial.schedule.times.firstOrNull() ?: defaultNextTime)
            } else {
                initial?.schedule?.times ?: listOf(defaultNextTime)
            }
            addAll(initTimes)
        }
    }
    val selectedDays = remember(initial) {
        mutableStateListOf<Int>().apply {
            addAll(initial?.schedule?.daysOfWeek ?: emptySet())
        }
    }
    val customFields = remember(initial) {
        mutableStateListOf<CustomFieldValue>().apply {
            addAll(initial?.customFields ?: emptyList())
        }
    }

    var timePickerTarget by remember { mutableStateOf<ActiveTimePickerTarget?>(null) }
    var datePickerTarget by remember { mutableStateOf<ActiveDatePickerTarget?>(null) }
    var validationError by remember { mutableStateOf<String?>(null) }

    fun applyBuiltInTemplateFields(type: TemplateType) {
        templateType = type
        selectedCustomTemplateId = null
        val specs = BuiltInTemplates.fieldsFor(type)
        val prevByKey = customFields.associateBy { it.key }
        customFields.clear()
        specs.forEachIndexed { idx, spec ->
            customFields += CustomFieldValue(
                key = spec.key,
                label = spec.label(language),
                type = runCatching { CustomFieldType.valueOf(spec.type) }.getOrDefault(CustomFieldType.TEXT),
                value = prevByKey[spec.key]?.value ?: "",
                sortOrder = idx
            )
        }
    }

    fun applyUserCustomTemplate(entity: CustomTemplateEntity) {
        templateType = TemplateType.CUSTOM
        selectedCustomTemplateId = entity.id
        val specs = parseCustomTemplateFields(entity)
        val prevByKey = customFields.associateBy { it.key }
        customFields.clear()
        specs.forEachIndexed { idx, spec ->
            customFields += CustomFieldValue(
                key = spec.key,
                label = spec.label(language),
                type = runCatching { CustomFieldType.valueOf(spec.type) }.getOrDefault(CustomFieldType.TEXT),
                value = prevByKey[spec.key]?.value ?: "",
                sortOrder = idx
            )
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = if (initial == null) {
                    if (isTh) "สร้างการแจ้งเตือนใหม่" else "Create Reminder"
                } else {
                    if (isTh) "แก้ไขการแจ้งเตือน" else "Edit Reminder"
                },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // 1. Built-in & User-Defined Templates
            Text(
                text = if (isTh) "เทมเพลต" else "Template",
                style = MaterialTheme.typography.labelLarge
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TemplateType.entries.forEach { t ->
                    FilterChip(
                        selected = templateType == t && selectedCustomTemplateId == null,
                        onClick = { applyBuiltInTemplateFields(t) },
                        label = { Text(t.label(language)) }
                    )
                }
                customTemplates.forEach { ct ->
                    FilterChip(
                        selected = selectedCustomTemplateId == ct.id,
                        onClick = { applyUserCustomTemplate(ct) },
                        label = { Text("★ ${ct.name}") }
                    )
                }
            }

            // 2. Title & Description
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(if (isTh) "หัวข้อการแจ้งเตือน *" else "Title *") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text(if (isTh) "รายละเอียด" else "Description") },
                modifier = Modifier.fillMaxWidth()
            )

            // 3. Dynamic Template Custom Fields
            if (customFields.isNotEmpty() || templateType == TemplateType.CUSTOM) {
                Text(
                    text = if (isTh) "ข้อมูลเพิ่มเติมตามเทมเพลต" else "Template Fields",
                    style = MaterialTheme.typography.labelLarge
                )
                customFields.forEachIndexed { index, field ->
                    OutlinedTextField(
                        value = field.value,
                        onValueChange = { newVal ->
                            customFields[index] = field.copy(value = newVal)
                        },
                        label = { Text(field.label) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (templateType == TemplateType.CUSTOM) {
                    var adHocLabel by remember { mutableStateOf("") }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = adHocLabel,
                            onValueChange = { adHocLabel = it },
                            label = { Text(if (isTh) "เพิ่มชื่อช่องข้อมูลเอง" else "New Custom Field Label") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                val clean = adHocLabel.trim()
                                if (clean.isNotEmpty()) {
                                    val key = "custom_${customFields.size + 1}_${clean.lowercase().replace("\\s+".toRegex(), "_")}"
                                    customFields += CustomFieldValue(
                                        key = key,
                                        label = clean,
                                        value = "",
                                        sortOrder = customFields.size
                                    )
                                    adHocLabel = ""
                                }
                            }
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Add Field")
                        }
                    }
                }
            }

            // 4. Frequency Selector (including ทุกๆ N นาที / INTERVAL_MINUTES)
            Text(
                text = if (isTh) "รูปแบบความถี่" else "Frequency",
                style = MaterialTheme.typography.labelLarge
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FrequencyType.entries.forEach { freq ->
                    FilterChip(
                        selected = frequency == freq,
                        onClick = { frequency = freq },
                        label = { Text(freq.label(language)) }
                    )
                }
            }

            // 5. Time & Interval Controls (Interactive 24h Clock Picker — Zero String Typing!)
            if (frequency == FrequencyType.INTERVAL_MINUTES) {
                Text(
                    text = if (isTh) "แจ้งเตือนทุกๆ กี่นาที" else "Notify Every N Minutes",
                    style = MaterialTheme.typography.labelLarge
                )
                val minutePresets = listOf(5, 10, 15, 30, 45, 60, 120)
                val currentMinutes = intervalMinutesText.toIntOrNull() ?: 30
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    minutePresets.forEach { m ->
                        FilterChip(
                            selected = currentMinutes == m,
                            onClick = { intervalMinutesText = m.toString() },
                            label = { Text(if (isTh) "$m นาที" else "${m}m") }
                        )
                    }
                }
                OutlinedTextField(
                    value = intervalMinutesText,
                    onValueChange = { intervalMinutesText = it.filter { c -> c.isDigit() }.take(4) },
                    label = { Text(if (isTh) "กำหนดจำนวนนาทีเอง (1–720 นาที)" else "Custom Minutes (1–720)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = if (isTh) "ช่วงเวลาที่ให้เตือนในแต่ละวัน (แตะเพื่อเลือกจากนาฬิกา)"
                    else "Active Daily Time Window (tap to pick)",
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { timePickerTarget = ActiveTimePickerTarget.WindowStart },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.AccessTime, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            (if (isTh) "เริ่ม " else "From ") + DateTimeFormats.formatTime24(windowStartTime)
                        )
                    }
                    OutlinedButton(
                        onClick = { timePickerTarget = ActiveTimePickerTarget.WindowEnd },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.AccessTime, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            (if (isTh) "ถึง " else "Until ") + DateTimeFormats.formatTime24(windowEndTime)
                        )
                    }
                }
                AssistChip(
                    onClick = {
                        windowStartTime = LocalTime.of(0, 0)
                        windowEndTime = LocalTime.of(23, 59)
                    },
                    label = {
                        Text(if (isTh) "ตั้งเป็นตลอด 24 ชั่วโมง (00:00–23:59)" else "All Day 24h (00:00–23:59)")
                    }
                )
            } else {
                Text(
                    text = if (isTh) "เวลาแจ้งเตือน (แตะเวลาเพื่อแก้ไข หรือกด + เพิ่มเวลา)"
                    else "Reminder Times (tap chip to edit, or + to add)",
                    style = MaterialTheme.typography.labelLarge
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val sortedWithIndex = times.withIndex().sortedBy { it.value }
                    sortedWithIndex.forEach { (origIdx, t) ->
                        InputChip(
                            selected = true,
                            onClick = { timePickerTarget = ActiveTimePickerTarget.EditExisting(origIdx) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.AccessTime,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = DateTimeFormats.formatTime24(t),
                                    fontWeight = FontWeight.SemiBold
                                )
                            },
                            trailingIcon = if (times.size > 1) {
                                {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Remove time",
                                        modifier = Modifier
                                            .size(18.dp)
                                            .clickable { times.removeAt(origIdx) }
                                    )
                                }
                            } else null
                        )
                    }

                    OutlinedButton(
                        onClick = { timePickerTarget = ActiveTimePickerTarget.AddNew }
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isTh) "เลือกเวลาเพิ่ม" else "Pick Time")
                    }
                }
            }

            if (frequency == FrequencyType.WEEKLY) {
                val dayLabels = if (isTh) {
                    listOf(1 to "จ.", 2 to "อ.", 3 to "พ.", 4 to "พฤ.", 5 to "ศ.", 6 to "ส.", 7 to "อา.")
                } else {
                    listOf(1 to "Mon", 2 to "Tue", 3 to "Wed", 4 to "Thu", 5 to "Fri", 6 to "Sat", 7 to "Sun")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    dayLabels.forEach { (iso, label) ->
                        val active = iso in selectedDays
                        FilterChip(
                            selected = active,
                            onClick = {
                                if (active) selectedDays.remove(iso) else selectedDays.add(iso)
                            },
                            label = { Text(label) }
                        )
                    }
                }
            } else if (frequency == FrequencyType.INTERVAL_DAYS) {
                OutlinedTextField(
                    value = intervalDaysText,
                    onValueChange = { intervalDaysText = it.filter { c -> c.isDigit() }.take(3) },
                    label = { Text(if (isTh) "ทุกๆ กี่วัน (N)" else "Interval Days (N)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // 6. Start Date & End Date (Interactive Calendar DatePicker — Zero String Typing!)
            Text(
                text = if (isTh) "ช่วงวันที่ใช้งาน (แตะเพื่อเลือกจากปฏิทิน)" else "Date Range (tap to pick)",
                style = MaterialTheme.typography.labelLarge
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { datePickerTarget = ActiveDatePickerTarget.START_DATE },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CalendarMonth, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        (if (isTh) "เริ่ม: " else "Start: ") + DateTimeFormats.formatDisplayDate(startDate)
                    )
                }
                OutlinedButton(
                    onClick = { datePickerTarget = ActiveDatePickerTarget.END_DATE },
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Default.CalendarMonth, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        endDate?.let { (if (isTh) "ถึง: " else "End: ") + DateTimeFormats.formatDisplayDate(it) }
                            ?: (if (isTh) "สิ้นสุด: ไม่กำหนด" else "End: None")
                    )
                }
            }

            // 7. Completion Tracking & Repeat Notification Toggles
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (isTh) "ติดตามสถานะเสร็จสิ้น (ปุ่ม Completed)" else "Completion Tracking")
                Switch(checked = completionTracking, onCheckedChange = { completionTracking = it })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (isTh) "แจ้งเตือนซ้ำอัตโนมัติเมื่อยังไม่กดรับ" else "Repeat Unhandled Alert")
                Switch(checked = repeatEnabled, onCheckedChange = { repeatEnabled = it })
            }

            if (repeatEnabled) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = repeatIntervalText,
                        onValueChange = { repeatIntervalText = it.filter { c -> c.isDigit() } },
                        label = { Text(if (isTh) "ซ้ำทุกๆ (นาที)" else "Every (min)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = repeatMaxText,
                        onValueChange = { repeatMaxText = it.filter { c -> c.isDigit() } },
                        label = { Text(if (isTh) "สูงสุด (ครั้ง)" else "Max Repeats") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (validationError != null) {
                Text(
                    text = validationError!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                OutlinedButton(onClick = onDismiss) {
                    Text(if (isTh) "ยกเลิก" else "Cancel")
                }
                Spacer(modifier = Modifier.padding(horizontal = 6.dp))
                Button(
                    onClick = {
                        val cleanTitle = title.trim()
                        val parsedIntervalMin = (intervalMinutesText.toIntOrNull() ?: 0)
                        when {
                            cleanTitle.isEmpty() -> {
                                validationError = if (isTh) "กรุณาระบุหัวข้อการแจ้งเตือน" else "Title is required"
                            }
                            frequency == FrequencyType.INTERVAL_MINUTES && parsedIntervalMin !in 1..720 -> {
                                validationError = if (isTh) "กรุณาระบุจำนวนนาทีระหว่าง 1 ถึง 720 นาที"
                                else "Interval must be between 1 and 720 minutes"
                            }
                            frequency == FrequencyType.INTERVAL_MINUTES && windowEndTime.isBefore(windowStartTime) -> {
                                validationError = if (isTh) "เวลาสิ้นสุดของวันต้องไม่น้อยกว่าเวลาเริ่ม"
                                else "Window end time must be >= start time"
                            }
                            endDate != null && endDate!!.isBefore(startDate) -> {
                                validationError = if (isTh) "วันสิ้นสุดต้องไม่ก่อนวันเริ่มต้น" else "End date must be >= start date"
                            }
                            else -> {
                                val scheduleTimes = if (frequency == FrequencyType.INTERVAL_MINUTES) {
                                    listOf(windowStartTime.withSecond(0).withNano(0), windowEndTime.withSecond(0).withNano(0))
                                } else {
                                    times.toList().distinct().sorted()
                                }

                                val model = ReminderDomainModel(
                                    id = initial?.id ?: UUID.randomUUID().toString(),
                                    templateType = templateType,
                                    customTemplateId = selectedCustomTemplateId,
                                    title = cleanTitle,
                                    description = description.trim(),
                                    status = initial?.status ?: ReminderStatus.ENABLED,
                                    completionTracking = completionTracking,
                                    repeatNotifEnabled = repeatEnabled,
                                    repeatIntervalMin = (repeatIntervalText.toIntOrNull() ?: 5).coerceIn(1, 120),
                                    repeatMaxCount = (repeatMaxText.toIntOrNull() ?: 3).coerceIn(1, 20),
                                    schedule = ReminderScheduleModel(
                                        frequency = frequency,
                                        times = scheduleTimes,
                                        daysOfWeek = selectedDays.toSet(),
                                        intervalDays = (intervalDaysText.toIntOrNull() ?: 1).coerceAtLeast(1),
                                        intervalMinutes = parsedIntervalMin.coerceIn(1, 720),
                                        startDate = startDate,
                                        endDate = endDate,
                                        timezone = "Asia/Bangkok"
                                    ),
                                    customFields = customFields.toList()
                                )
                                onSave(model)
                            }
                        }
                    }
                ) {
                    Text(if (isTh) "บันทึก" else "Save")
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // ---- Material 3 24-Hour TimePicker Dialog (Clock Dial + Number Pad Toggle) ----
    val activeTimeTarget = timePickerTarget
    if (activeTimeTarget != null) {
        val seedTime = when (activeTimeTarget) {
            is ActiveTimePickerTarget.AddNew -> times.maxOrNull()?.plusHours(1) ?: defaultNextTime
            is ActiveTimePickerTarget.EditExisting -> times.getOrNull(activeTimeTarget.index) ?: defaultNextTime
            is ActiveTimePickerTarget.WindowStart -> windowStartTime
            is ActiveTimePickerTarget.WindowEnd -> windowEndTime
        }
        val pickerState = rememberTimePickerState(
            initialHour = seedTime.hour,
            initialMinute = seedTime.minute,
            is24Hour = true
        )
        var useKeyboardInput by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { timePickerTarget = null },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(if (isTh) "เลือกเวลา (24 ชั่วโมง)" else "Select Time (24h)")
                    IconButton(onClick = { useKeyboardInput = !useKeyboardInput }) {
                        Icon(
                            imageVector = if (useKeyboardInput) Icons.Default.Schedule else Icons.Default.Dialpad,
                            contentDescription = "Toggle Dial / Keypad"
                        )
                    }
                }
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (useKeyboardInput) {
                        TimeInput(state = pickerState)
                    } else {
                        TimePicker(state = pickerState)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val picked = LocalTime.of(pickerState.hour, pickerState.minute)
                        when (activeTimeTarget) {
                            is ActiveTimePickerTarget.AddNew -> {
                                if (picked !in times) times += picked
                            }
                            is ActiveTimePickerTarget.EditExisting -> {
                                if (activeTimeTarget.index in times.indices) {
                                    times[activeTimeTarget.index] = picked
                                }
                            }
                            is ActiveTimePickerTarget.WindowStart -> windowStartTime = picked
                            is ActiveTimePickerTarget.WindowEnd -> windowEndTime = picked
                        }
                        timePickerTarget = null
                    }
                ) {
                    Text(if (isTh) "ตกลง" else "OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { timePickerTarget = null }) {
                    Text(if (isTh) "ยกเลิก" else "Cancel")
                }
            }
        )
    }

    // ---- Material 3 Calendar DatePicker Dialog ----
    val activeDateTarget = datePickerTarget
    if (activeDateTarget != null) {
        val seedDate = when (activeDateTarget) {
            ActiveDatePickerTarget.START_DATE -> startDate
            ActiveDatePickerTarget.END_DATE -> endDate ?: startDate.plusDays(7)
        }
        val seedUtcMs = seedDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val dateState = rememberDatePickerState(initialSelectedDateMillis = seedUtcMs)

        DatePickerDialog(
            onDismissRequest = { datePickerTarget = null },
            confirmButton = {
                Button(
                    onClick = {
                        val pickedMs = dateState.selectedDateMillis
                        if (pickedMs != null) {
                            val pickedDate = Instant.ofEpochMilli(pickedMs).atZone(ZoneOffset.UTC).toLocalDate()
                            if (activeDateTarget == ActiveDatePickerTarget.START_DATE) {
                                startDate = pickedDate
                                if (endDate != null && endDate!!.isBefore(pickedDate)) {
                                    endDate = pickedDate
                                }
                            } else {
                                endDate = pickedDate
                            }
                        }
                        datePickerTarget = null
                    }
                ) {
                    Text(if (isTh) "ตกลง" else "OK")
                }
            },
            dismissButton = {
                Row {
                    if (activeDateTarget == ActiveDatePickerTarget.END_DATE && endDate != null) {
                        TextButton(
                            onClick = {
                                endDate = null
                                datePickerTarget = null
                            }
                        ) {
                            Text(if (isTh) "ไม่กำหนดวันสิ้นสุด" else "Clear End Date")
                        }
                    }
                    TextButton(onClick = { datePickerTarget = null }) {
                        Text(if (isTh) "ยกเลิก" else "Cancel")
                    }
                }
            }
        ) {
            DatePicker(state = dateState)
        }
    }
}
