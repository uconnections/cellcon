package com.cellcon.app.telephony

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat

data class ExecutionResult(val ok: Boolean, val message: String)

/**
 * Executes local or remotely-requested SMS sends and phone call placements.
 * Always verifies runtime permissions before invoking Telephony APIs.
 */
class TelephonyExecutor(private val context: Context) {

    fun sendSms(recipient: String, body: String): ExecutionResult {
        val cleanNumber = recipient.trim()
        if (cleanNumber.isEmpty() || body.isEmpty()) {
            return ExecutionResult(false, "Recipient and message body are required")
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return ExecutionResult(false, "SEND_SMS permission is not granted on this device")
        }
        return try {
            val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = manager.divideMessage(body)
            if (parts.size <= 1) {
                manager.sendTextMessage(cleanNumber, null, body, null, null)
            } else {
                manager.sendMultipartTextMessage(cleanNumber, null, parts, null, null)
            }
            ExecutionResult(true, "SMS queued to carrier (${parts.size} part(s))")
        } catch (exc: Exception) {
            ExecutionResult(false, "SMS failed: ${exc.message ?: exc::class.java.simpleName}")
        }
    }

    fun triggerCall(number: String, directCall: Boolean = false): ExecutionResult {
        val cleanNumber = number.trim()
        if (cleanNumber.isEmpty()) {
            return ExecutionResult(false, "Phone number is required")
        }
        val hasCallPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED

        val action = if (directCall && hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return try {
            val intent = Intent(action, Uri.parse("tel:${Uri.encode(cleanNumber)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            if (action == Intent.ACTION_CALL) {
                ExecutionResult(true, "Call initiated to $cleanNumber")
            } else {
                ExecutionResult(true, "Dialer opened for $cleanNumber (grant CALL_PHONE for direct call)")
            }
        } catch (exc: Exception) {
            ExecutionResult(false, "Call failed: ${exc.message ?: exc::class.java.simpleName}")
        }
    }
}
