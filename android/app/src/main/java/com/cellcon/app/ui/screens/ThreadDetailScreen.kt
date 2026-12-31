package com.cellcon.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cellcon.app.data.local.AnnotationEntity
import com.cellcon.app.data.local.DeviceEntity
import com.cellcon.app.ui.viewmodel.ThreadEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadDetailScreen(
    displayAddress: String,
    events: List<ThreadEvent>,
    annotation: AnnotationEntity?,
    devices: List<DeviceEntity>,
    currentDeviceId: String,
    onBack: () -> Unit,
    onMarkRead: () -> Unit,
    onSendSms: (body: String, targetDeviceId: String?) -> Unit,
    onPlaceCall: (targetDeviceId: String?) -> Unit,
    onSaveAnnotation: (labels: List<String>, note: String, isUnread: Boolean, followUp: Boolean, pinned: Boolean) -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var selectedDeviceId by remember { mutableStateOf(currentDeviceId) }
    var showDeviceMenu by remember { mutableStateOf(false) }
    var showAnnotationDialog by remember { mutableStateOf(false) }

    LaunchedEffect(displayAddress) {
        onMarkRead()
    }

    val activeDevices = devices.filter { it.revokedAt == null }
    val selectedDeviceName = activeDevices.firstOrNull { it.deviceId == selectedDeviceId }?.name
        ?: "This device"
    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(displayAddress, maxLines = 1)
                        Text(
                            "Via: $selectedDeviceName",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showAnnotationDialog = true }) {
                        Icon(Icons.Default.EditNote, contentDescription = "Labels & note")
                    }
                    IconButton(onClick = { onPlaceCall(selectedDeviceId) }) {
                        Icon(Icons.Default.Call, contentDescription = "Call")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (annotation != null && (annotation.labelsCsv.isNotBlank() || annotation.note.isNotBlank() || annotation.followUp)) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        val tags = buildList {
                            if (annotation.pinned) add("Pinned")
                            if (annotation.followUp) add("Follow-up")
                            addAll(annotation.labelsCsv.split(",").filter { it.isNotBlank() })
                        }
                        if (tags.isNotEmpty()) {
                            Text(tags.joinToString(" • "), style = MaterialTheme.typography.labelMedium)
                        }
                        if (annotation.note.isNotBlank()) {
                            Text(annotation.note, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item { Spacer(Modifier.height(4.dp)) }
                items(events) { ev ->
                    when (ev) {
                        is ThreadEvent.Sms -> {
                            val outgoing = ev.item.direction == 2 || ev.item.direction == 4
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (outgoing) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    modifier = Modifier.widthIn(max = 290.dp),
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text(ev.item.body, style = MaterialTheme.typography.bodyMedium)
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            dateFmt.format(Date(ev.item.timestamp)),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                        is ThreadEvent.Call -> {
                            val label = when (ev.item.callType) {
                                1 -> "Incoming call"
                                2 -> "Outgoing call"
                                3 -> "Missed call"
                                5 -> "Rejected call"
                                6 -> "Blocked call"
                                else -> "Call"
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                ) {
                                    Text(
                                        "$label • ${ev.item.durationSec}s • ${dateFmt.format(Date(ev.item.timestamp))}",
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(4.dp)) }
            }

            // Bottom composer with target device selector
            Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(8.dp)) {
                    if (activeDevices.size > 1) {
                        Box {
                            OutlinedButton(onClick = { showDeviceMenu = true }) {
                                Text("Send/Call via: $selectedDeviceName")
                            }
                            DropdownMenu(
                                expanded = showDeviceMenu,
                                onDismissRequest = { showDeviceMenu = false },
                            ) {
                                activeDevices.forEach { dev ->
                                    DropdownMenuItem(
                                        text = {
                                            val suffix = when {
                                                dev.isCurrent -> " (this)"
                                                dev.online -> " (online)"
                                                else -> " (offline)"
                                            }
                                            Text("${dev.name}$suffix")
                                        },
                                        onClick = {
                                            selectedDeviceId = dev.deviceId
                                            showDeviceMenu = false
                                        },
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            placeholder = { Text("Type SMS message…") },
                            modifier = Modifier.weight(1f),
                            maxLines = 4,
                        )
                        Spacer(Modifier.width(6.dp))
                        IconButton(
                            enabled = draft.isNotBlank(),
                            onClick = {
                                val text = draft.trim()
                                draft = ""
                                onSendSms(text, selectedDeviceId)
                            },
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send SMS")
                        }
                    }
                }
            }
        }
    }

    if (showAnnotationDialog) {
        var labelsText by remember { mutableStateOf(annotation?.labelsCsv.orEmpty()) }
        var noteText by remember { mutableStateOf(annotation?.note.orEmpty()) }
        var isUnread by remember { mutableStateOf(annotation?.isUnread ?: false) }
        var followUp by remember { mutableStateOf(annotation?.followUp ?: false) }
        var pinned by remember { mutableStateOf(annotation?.pinned ?: false) }

        AlertDialog(
            onDismissRequest = { showAnnotationDialog = false },
            title = { Text("Shared Labels & Notes") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = labelsText,
                        onValueChange = { labelsText = it },
                        label = { Text("Labels (comma-separated)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        label = { Text("Shared note") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = isUnread, onCheckedChange = { isUnread = it })
                        Text("Mark unread across devices")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = followUp, onCheckedChange = { followUp = it })
                        Text("Flag for follow-up")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                        Text("Pin conversation")
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAnnotationDialog = false
                        onSaveAnnotation(
                            labelsText.split(",").map { it.trim() }.filter { it.isNotEmpty() },
                            noteText,
                            isUnread,
                            followUp,
                            pinned,
                        )
                    },
                ) { Text("Save & Sync") }
            },
            dismissButton = {
                TextButton(onClick = { showAnnotationDialog = false }) { Text("Cancel") }
            },
        )
    }
}
