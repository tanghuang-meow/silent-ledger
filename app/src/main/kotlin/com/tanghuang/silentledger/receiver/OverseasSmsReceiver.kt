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
 *
 * V0.3.1 audit hardening (A08):
 * - Calls goAsync() immediately after action check before reading PDUs.
 * - Moves PDU extraction, sender-grouped reassembly, and parsing onto Dispatchers.IO.
 * - Isolates parser throwables and enqueues minimal parsed drafts into durable DraftIngestionQueue
 *   (fast spool return ensures finish() completes well inside broadcast timeout even during imports).
 * - Never persists or logs raw SMS bodies.
 */
class OverseasSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val appContext = context?.applicationContext as? SilentLedgerApplication ?: return
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()
                if (parts.isNullOrEmpty()) return@launch

                // Group non-empty segments by sender preserving system order and earliest part timestamp
                data class SegmentGroup(var timestampMs: Long, val body: StringBuilder)
                val grouped = LinkedHashMap<String, SegmentGroup>()
                for (part in parts) {
                    val sender = runCatching { part?.displayOriginatingAddress?.trim() }.getOrNull()
                    val text = runCatching { part?.displayMessageBody }.getOrNull()
                    val ts = runCatching { part?.timestampMillis }.getOrNull() ?: 0L
                    if (sender.isNullOrEmpty() || text.isNullOrEmpty()) continue

                    val group = grouped[sender]
                    if (group == null) {
                        grouped[sender] = SegmentGroup(timestampMs = ts, body = StringBuilder(text))
                    } else {
                        if (ts in 1 until group.timestampMs || group.timestampMs <= 0L) {
                            group.timestampMs = ts
                        }
                        group.body.append(text)
                    }
                }

                for ((sender, group) in grouped) {
                    val fullBody = group.body.toString()
                    if (fullBody.isBlank() || group.timestampMs <= 0L) continue
                    val draft = try {
                        parser.parse(
                            sender = sender,
                            body = fullBody,
                            receivedAtEpochMs = group.timestampMs,
                        )
                    } catch (_: Throwable) {
                        null
                    } ?: continue

                    appContext.draftQueue.enqueue(draft)
                }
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
