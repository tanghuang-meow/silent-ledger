package com.tanghuang.silentledger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * Silent SMS receiver exclusively for overseas bank transaction SMS parsing.
 * Non-overseas / OTP / marketing SMS are discarded immediately in :core:engine.
 */
class OverseasSmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isEmpty()) return

        val sender = messages.firstOrNull()?.displayOriginatingAddress.orEmpty()
        val body = messages.joinToString(separator = "") { it.displayMessageBody.orEmpty() }
        if (body.isBlank()) return

        // Core engine OverseasSmsParser + Room repository ingestion wired in integration milestone.
    }
}
