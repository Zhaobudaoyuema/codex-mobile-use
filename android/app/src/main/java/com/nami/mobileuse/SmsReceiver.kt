package com.nami.mobileuse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        SmsDiagnostics.stage(context, "broadcast_entered")
        if (!SmsBridge.enabled(context)) { SmsDiagnostics.stage(context, "sync_disabled"); return }
        if (!SmsBridge.permission(context)) { SmsDiagnostics.stage(context, "permission_denied"); return }
        val parts = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (error: Exception) {
            SmsDiagnostics.stage(context, "parse_failed", error)
            return
        }
        if (parts.isNullOrEmpty()) { SmsDiagnostics.stage(context, "empty_pdus"); return }
        SmsDiagnostics.stage(context, "parsed")
        val pending = goAsync()
        Thread {
            try {
                SmsBridge.receive(context.applicationContext, parts[0].originatingAddress.orEmpty(),
                    parts.joinToString("") { it.messageBody.orEmpty() }, parts[0].timestampMillis,
                    intent.getIntExtra("subscription", -1))
            } catch (error: Exception) {
                SmsDiagnostics.stage(context, "receive_failed", error)
                SmsBridge.reportLocalFailure(context)
            } finally { pending.finish() }
        }.start()
    }
}
