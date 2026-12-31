package com.cellcon.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cellcon.app.data.remote.BackupChunkDto
import com.cellcon.app.data.remote.BackupStatusResponse
import com.cellcon.app.ui.viewmodel.BackupFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsBackupScreen(
    serverUrl: String,
    username: String,
    deviceName: String,
    requireRemoteConfirm: Boolean,
    backupStatus: BackupStatusResponse?,
    backupChunks: List<BackupChunkDto>,
    onToggleRemoteConfirm: (Boolean) -> Unit,
    onRequestPermissions: () -> Unit,
    onSyncNow: () -> Unit,
    onTriggerCloudBackup: () -> Unit,
    onVerifyCloudBackup: () -> Unit,
    onRestoreCloudBackup: () -> Unit,
    onRebuildBackupIndex: () -> Unit,
    onExport: (BackupFormat) -> Unit,
    onImport: (BackupFormat) -> Unit,
    onLogout: (clearLocal: Boolean) -> Unit,
) {
    val dateFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Account & Device", style = MaterialTheme.typography.titleMedium)
                    Text("User: $username", style = MaterialTheme.typography.bodyMedium)
                    Text("Device: $deviceName", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Server: $serverUrl",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onSyncNow) { Text("Sync Now") }
                        OutlinedButton(onClick = onRequestPermissions) { Text("Permissions") }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Confirm remote SMS/calls", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Ask before executing commands sent from another device",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = requireRemoteConfirm, onCheckedChange = onToggleRemoteConfirm)
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Chunked Cloud Backup (E2EE)", style = MaterialTheme.typography.titleMedium)
                    if (backupStatus != null) {
                        Text(
                            "Backend: ${backupStatus.backend.uppercase()} • Outer CCBK encryption: ${
                                if (backupStatus.outerEncryptionEnabled) "ON" else "OFF (inner E2EE still active)"
                            }",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Chunks: ${backupStatus.chunkCount} • Pending records: ${backupStatus.pendingRecords} • Stored: ${backupStatus.totalStoredBytes} bytes",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        backupStatus.lastBackupAt?.let {
                            Text(
                                "Last upload: ${dateFmt.format(Date(it))}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Text(
                            "Sync to load server backup status.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onTriggerCloudBackup) { Text("Backup Chunks") }
                        OutlinedButton(onClick = onVerifyCloudBackup) { Text("Verify") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onRestoreCloudBackup) { Text("Restore") }
                        OutlinedButton(onClick = onRebuildBackupIndex) { Text("Rebuild Index") }
                    }
                }
            }
        }

        if (backupChunks.isNotEmpty()) {
            item {
                Text("Uploaded Chunks (${backupChunks.size})", style = MaterialTheme.typography.titleSmall)
            }
            items(backupChunks.take(15), key = { it.chunkId }) { chunk ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            "Seq ${chunk.startSeq}–${chunk.endSeq} • ${chunk.recordCount} recs • ${chunk.storedBytes} B (${chunk.status})",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "SHA-256: ${chunk.sha256.take(20)}…",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Local Import / Export", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Import or export SMS Backup & Restore XML, CSV, or JSON (includes shared labels & notes).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    BackupFormat.entries.forEach { fmt ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(fmt.label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { onImport(fmt) }) { Text("Import") }
                                OutlinedButton(onClick = { onExport(fmt) }) { Text("Export") }
                            }
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onLogout(false) },
                    modifier = Modifier.weight(1f),
                ) { Text("Sign Out") }
                Button(
                    onClick = { onLogout(true) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.weight(1f),
                ) { Text("Sign Out & Wipe") }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
