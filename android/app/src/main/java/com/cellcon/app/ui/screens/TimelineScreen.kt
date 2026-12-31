package com.cellcon.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallMissed
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cellcon.app.data.repo.PhoneNormalizer
import com.cellcon.app.ui.viewmodel.ThreadSummary
import com.cellcon.app.ui.viewmodel.TimelineFilter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TimelineScreen(
    threads: List<ThreadSummary>,
    searchQuery: String,
    activeFilter: TimelineFilter,
    wsConnected: Boolean,
    pendingOutbox: Int,
    onSearchChange: (String) -> Unit,
    onFilterChange: (TimelineFilter) -> Unit,
    onSyncNow: () -> Unit,
    onOpenThread: (normalizedKey: String, displayAddress: String) -> Unit,
    onComposeNew: (recipient: String, message: String) -> Unit,
) {
    var showCompose by remember { mutableStateOf(false) }

    Scaffold(
        floatingActionButton = {
            FloatingActionButton(onClick = { showCompose = true }) {
                Icon(Icons.Default.Add, contentDescription = "New message")
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (wsConnected) Color(0xFF2E7D32) else Color(0xFFC62828)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (wsConnected) "Live E2EE Sync" else "Offline / Reconnecting",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (pendingOutbox > 0) {
                    Text(
                        "$pendingOutbox queued",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    Spacer(Modifier.width(6.dp))
                }
                IconButton(onClick = onSyncNow) {
                    Icon(Icons.Default.Sync, contentDescription = "Sync now")
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search SMS, calls, notes, labels…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TimelineFilter.entries.forEach { f ->
                    FilterChip(
                        selected = activeFilter == f,
                        onClick = { onFilterChange(f) },
                        label = { Text(f.label) },
                    )
                }
            }

            if (threads.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "No conversations or call logs yet",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Grant SMS/Call permissions, sync from a paired device, or import XML/CSV/JSON in Settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(threads, key = { it.normalizedKey }) { thread ->
                        ThreadCard(
                            thread = thread,
                            onClick = { onOpenThread(thread.normalizedKey, thread.displayAddress) },
                        )
                    }
                    item { Spacer(Modifier.height(72.dp)) }
                }
            }
        }
    }

    if (showCompose) {
        var number by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCompose = false },
            title = { Text("New SMS / Conversation") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = number,
                        onValueChange = { number = it },
                        label = { Text("Phone Number") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text("Message (optional to just open thread)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = number.isNotBlank(),
                    onClick = {
                        showCompose = false
                        if (body.isNotBlank()) {
                            onComposeNew(number.trim(), body.trim())
                        }
                        onOpenThread(PhoneNormalizer.normalize(number), number.trim())
                    },
                ) { Text("Send / Open") }
            },
            dismissButton = {
                TextButton(onClick = { showCompose = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun ThreadCard(thread: ThreadSummary, onClick: () -> Unit) {
    val formatter = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = when {
                        thread.lastIsCall && thread.lastCallType == 3 -> Icons.Default.CallMissed
                        thread.lastIsCall -> Icons.Default.Call
                        else -> Icons.Default.Sms
                    },
                    contentDescription = null,
                    tint = if (thread.lastIsCall && thread.lastCallType == 3) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = thread.contactName ?: thread.displayAddress,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (thread.unreadCount > 0) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (thread.pinned) {
                    Icon(
                        Icons.Default.PushPin,
                        contentDescription = "Pinned",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(4.dp))
                }
                if (thread.followUp) {
                    Icon(
                        Icons.Default.Flag,
                        contentDescription = "Follow-up",
                        modifier = Modifier.size(16.dp),
                        tint = Color(0xFFE65100),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                if (thread.unreadCount > 0) {
                    Badge { Text(thread.unreadCount.toString()) }
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = if (thread.lastTimestamp > 0) formatter.format(Date(thread.lastTimestamp)) else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = thread.previewText,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (thread.labels.isNotEmpty() || thread.note.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    thread.labels.forEach { label ->
                        AssistChip(onClick = onClick, label = { Text(label) })
                    }
                    if (thread.note.isNotBlank()) {
                        Text(
                            "Note: ${thread.note}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.align(Alignment.CenterVertically),
                        )
                    }
                }
            }
        }
    }
}
