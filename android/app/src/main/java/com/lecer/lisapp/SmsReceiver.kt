package com.lecer.lisapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.lis_ffi.ConnectionState

/**
 * Texts that arrive go to the PC. If the connection isn't up, as when the app leaves the foreground
 * and background connection is off, this opens it just long enough to deliver the text, then closes
 * it again unless the app is showing or keeping the connection is asked for.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!Prefs.current.forwardMessages) return
        if (Lis.client.pairedPc() == null) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull().orEmpty()
        if (parts.isEmpty()) return
        val from = parts.firstNotNullOfOrNull { it.displayOriginatingAddress ?: it.originatingAddress } ?: return
        // A long text arrives as parts, each with a piece of it
        val body = parts.joinToString("") { it.displayMessageBody ?: it.messageBody.orEmpty() }
        if (body.isEmpty()) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                if (Lis.state.value.connection != ConnectionState.CONNECTED) {
                    Lis.connectToPc()
                    withTimeoutOrNull(CONNECT_LIMIT_MS) {
                        Lis.state.first { it.connection == ConnectionState.CONNECTED }
                    }
                }
                // Queued in the client until the connection is up
                Lis.client.sendMessage(from, body)
                val oneOff = !Prefs.current.keepConnected && !Lis.appVisible
                if (oneOff && Lis.state.value.connection == ConnectionState.CONNECTED) {
                    delay(DISCONNECT_AFTER_MS)
                    if (!Lis.appVisible && !Prefs.current.keepConnected) Lis.client.disconnect()
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val CONNECT_LIMIT_MS = 6_000L
        const val DISCONNECT_AFTER_MS = 2_000L
    }
}
