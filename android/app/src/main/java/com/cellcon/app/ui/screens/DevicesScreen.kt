package com.cellcon.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.cellcon.app.data.local.DeviceEntity
import com.cellcon.app.data.local.RemoteCommandEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DevicesScreen(
    devices: List<DeviceEntity>,
    commands: List<RemoteCommandEntity>,
    onRevokeDevice: (String) -> Unit,
    onRequestRemoteSync: (String) -> Unit,
    onSendRemoteSms: (targetDeviceId: String, number: String, body: String) -> Unit,
    onTriggerRemoteCall: (targetDeviceId: String, number: String) -> Unit,
) {
    var smsTarget by remember { mutableStateOf<DeviceEntity?>(null) }
    var callTarget by remember { mutableStateOf<DeviceEntity?>(null) }
    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("Paired Devices", style = MaterialTheme.typography.titleLarge)
            Text(
                "Send encrypted remote SMS, place calls, request sync, or revoke lost devices.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        items(devices, key = { it.deviceId }) { dev ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        dev.revokedAt != null -> Color.Gray
                                        dev.online -> Color(0xFF2E7D32)
                                        else -> Color(0xFFEF6C00)
                                    }
                                ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                dev.name + (if (dev.isCurrent) " (This device)" else ""),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            val statusLabel = when {
                                dev.revokedAt != null -> "Revoked"
                                dev.online -> "Online"
                                else -> "Last seen ${dateFmt.format(Date(dev.lastSeenAt))}"
                            }
                            Text(
                                "${dev.platform.uppercase()} • $statusLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!dev.isCurrent && dev.revokedAt == null) {
                            IconButton(onClick = { onRevokeDevice(dev.deviceId) }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Revoke device",
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }

                    if (!dev.isCurrent && dev.revokedAt == null) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { smsTarget = dev }) {
                                Icon(Icons.Default.Sms, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("SMS")
                            }
                            OutlinedButton(onClick = { callTarget = dev }) {
                                Icon(Icons.Default.Call, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Call")
                            }
                            OutlinedButton(onClick = { onRequestRemoteSync(dev.deviceId) }) {
                                Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Sync")
                            }
                        }
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(6.dp))
            Text("Recent Remote Commands", style = MaterialTheme.typography.titleMedium)
        }

        if (commands.isEmpty()) {
            item {
                Text(
                    "No remote commands yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(commands.take(30), key = { it.commandId }) { cmd ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                cmd.commandType.uppercase().replace('_', ' '),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                cmd.status.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (cmd.targetNumber.isNotBlank()) {
                            Text("To: ${cmd.targetNumber}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (cmd.messageBody.isNotBlank()) {
                            Text(cmd.messageBody, style = MaterialTheme.typography.bodySmall)
                        }
                        cmd.resultMessage?.let {
                            Text(
                                "Result: $it",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Text(
                            dateFmt.format(Date(cmd.updatedAt)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    smsTarget?.let { target ->
        var number by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { smsTarget = null },
            title = { Text("Send SMS via ${target.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = number,
                        onValueChange = { number = it },
                        label = { Text("Recipient Phone Number") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text("Message") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = number.isNotBlank() && body.isNotBlank(),
                    onClick = {
                        onSendRemoteSms(target.deviceId, number.trim(), body.trim())
                        smsTarget = null
                    },
                ) { Text("Queue E2EE SMS") }
            },
            dismissButton = {
                TextButton(onClick = { smsTarget = null }) { Text("Cancel") }
            },
        )
    }

    callTarget?.let { target ->
        var number by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { callTarget = null },
            title = { Text("Place Call via ${target.name}") },
            text = {
                OutlinedTextField(
                    value = number,
                    onValueChange = { number = it },
                    label = { Text("Phone Number") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = number.isNotBlank(),
                    onClick = {
                        onTriggerRemoteCall(target.deviceId, number.trim())
                        callTarget = null
                    },
                ) { Text("Send Call Request") }
            },
            dismissButton = {
                TextButton(onClick = { callTarget = null }) { Text("Cancel") }
            },
        )
    }
}
