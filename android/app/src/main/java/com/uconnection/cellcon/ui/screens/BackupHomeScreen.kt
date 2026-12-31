package com.uconnection.cellcon.ui.screens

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.uconnection.cellcon.data.remote.VaultStatsResponse
import com.uconnection.cellcon.ui.viewmodel.ExportTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackupHomeScreen(
    username: String,
    deviceName: String,
    wsConnected: Boolean,
    callsCount: Int,
    smsCount: Int,
    contactsCount: Int,
    pendingOutbox: Int,
    lastBackupAtMs: Long,
    vaultStats: VaultStatsResponse?,
    busy: Boolean,
    onBackupNow: () -> Unit,
    onOpenDevices: () -> Unit,
    onExport: (ExportTarget) -> Unit,
    onImport: (ExportTarget) -> Unit,
) {
    val fmt = remember { SimpleDateFormat("MMM d, HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (wsConnected) Color(0xFF2E7D32) else Color(0xFFEF6C00)),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (wsConnected) "Real-Time E2EE Vault Connected" else "Auto-Sync Ready (Reconnects Automatically)",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(username, style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Device: $deviceName • Private SQLite Vault (Cloudflare)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    if (lastBackupAtMs > 0) "Last backup: ${fmt.format(Date(lastBackupAtMs))}" else "Waiting for first backup…",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (pendingOutbox > 0) {
                    Text(
                        "$pendingOutbox change(s) coalescing for next batched upload",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onBackupNow,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Backup Now", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onOpenDevices,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Devices, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Devices", maxLines = 1)
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatCard(
                icon = Icons.Default.Call,
                label = "Calls",
                localCount = callsCount,
                cloudCount = vaultStats?.calls,
                modifier = Modifier.weight(1f),
            )
            StatCard(
                icon = Icons.Default.Sms,
                label = "SMS",
                localCount = smsCount,
                cloudCount = vaultStats?.sms,
                modifier = Modifier.weight(1f),
            )
            StatCard(
                icon = Icons.Default.Contacts,
                label = "Contacts",
                localCount = contactsCount,
                cloudCount = vaultStats?.contacts,
                modifier = Modifier.weight(1f),
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("How Real-Time Backup Saves Data", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Changes to Call Logs, SMS Logs, and Contacts are watched in read-only mode. CellCon waits ~12 seconds to group nearby changes together and uploads them in one tiny encrypted batch.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Export & Import", style = MaterialTheme.typography.titleMedium)

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Contacts (.vcf)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Standard vCard 3.0 file — import into any phone or Contacts app.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onImport(ExportTarget.CONTACTS_VCF) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Import VCF", maxLines = 1) }
                        Button(
                            onClick = { onExport(ExportTarget.CONTACTS_VCF) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Export VCF", maxLines = 1) }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Full Backup (.json)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Includes Call Logs, SMS Logs, and Contacts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onImport(ExportTarget.ALL_JSON) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Import JSON", maxLines = 1) }
                        Button(
                            onClick = { onExport(ExportTarget.ALL_JSON) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Export JSON", maxLines = 1) }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatCard(
    icon: ImageVector,
    label: String,
    localCount: Int,
    cloudCount: Int?,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(4.dp))
            Text(localCount.toString(), style = MaterialTheme.typography.titleLarge)
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            cloudCount?.let {
                Text(
                    "Vault: $it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    maxLines = 1,
                )
            }
        }
    }
}
