package com.cellcon.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.cellcon.app.data.local.RemoteCommandEntity

@Composable
fun RemoteConfirmDialog(
    command: RemoteCommandEntity,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val title = when (command.commandType) {
        "send_sms" -> "Remote SMS Request"
        "place_call" -> "Remote Call Request"
        else -> "Remote Command"
    }
    AlertDialog(
        onDismissRequest = onReject,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    "Another paired device requested an action on this phone:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Text("Number: ${command.targetNumber}", style = MaterialTheme.typography.bodyMedium)
                if (command.messageBody.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Message: ${command.messageBody}", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onApprove) { Text("Allow & Execute") }
        },
        dismissButton = {
            TextButton(onClick = onReject) { Text("Reject") }
        },
    )
}
