package com.tanghuang.silentledger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.tanghuang.silentledger.SilentLedgerApplication
import com.tanghuang.silentledger.core.engine.DefaultOverseasSmsParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Silent SMS receiver exclusively for overseas bank transaction SMS parsing.
 * Reassembles multipart SMS preserving the original message timestamp, parses via
 * DefaultOverseasSmsParser, and never logs or persists raw SMS bodies.
 */
class OverseasSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext as? SilentLedgerApplication ?: return
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (parts.isEmpty()) return

        val sender = parts.firstOrNull()?.displayOriginatingAddress.orEmpty()
        val body = parts.joinToString(separator = "") { it.displayMessageBody.orEmpty() }
        val originalTimestampMs = parts.firstOrNull()?.timestampMillis ?: return
        if (sender.isBlank() || body.isBlank()) return

        val draft = parser.parse(sender = sender, body = body, receivedAtEpochMs = originalTimestampMs) ?: return

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                runCatching { appContext.repository.ingestDraft(draft) }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val parser = DefaultOverseasSmsParser()
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
