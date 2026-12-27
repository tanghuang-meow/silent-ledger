package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ScreenSnapshot

/**
 * Feed snapshots in capture order. Two distinct captures with matching payment details
 * confirm a result. A platform placeholder waits at least [settleMs] for a real merchant.
 * If no further event arrives, call [flush] after [settleMs] using the same epoch clock.
 * An incomplete or disallowed page cancels the pending result.
 *
 * Only the parsed fields are buffered. After emission only hashes, timing and a flag remain.
 * No scheduler, Android object, original message or node tree is retained here.
 */
class AccessibilitySessionDebouncer(
    private val cooldownMs: Long = 45_000L,
    val settleMs: Long = 500L,
    private val bufferMs: Long = 2_000L,
    private val parser: AccessibilityScreenParser = CompositeAccessibilityParser(),
) {
    init {
        require(cooldownMs >= 0L && settleMs > 0L && bufferMs >= settleMs)
    }

    private data class Pending(val payment: String, val signature: String, val draft: ParsedTransactionDraft) {
        val fallback get() = draft.merchant == draft.sourceType.fallbackMerchant()
    }

    // A page can briefly lose its merchant label during redraw. Only an adjacent placeholder
    // may bridge two signatures. Two different known names never match on amount alone.
    private data class Recent(val started: Long, val lastSeen: Long, val fallback: Boolean)
    private val recent = mutableMapOf<String, Recent>()
    private val emitted = mutableMapOf<String, Long>()
    private var pending: Pending? = null
    private var latestCapture = -1L

    @Synchronized
    fun offer(snapshot: ScreenSnapshot): ParsedTransactionDraft? {
        val now = snapshot.capturedAtEpochMs
        if (now < 0 || now < latestCapture) return null
        latestCapture = now
        expire(now)
        val previous = pending
        pending = null
        val draft = parser.parse(snapshot) ?: return null
        if (draft.originalAmountMinor <= 0L || draft.merchant.isBlank()) return null
        val payment = stableFingerprint(
            snapshot.packageName, draft.sourceType.name, draft.type.name, draft.currency.name,
            draft.originalAmountMinor.toString(),
        )
        val signature = stableFingerprint(payment, normalizeName(draft.merchant))
        val current = Pending(payment, signature, draft)
        val prior = previous?.takeIf { it.payment == payment }
        val last = recent[payment]
        val exact = emitted[signature]
        if (current.fallback && prior != null) {
            // A partial redraw can add card details but must not erase a pending merchant.
            pending = prior.withDetails(draft)
            return emitIfSettled(now)
        }
        when {
            current.fallback && last != null -> recent[payment] = last.copy(lastSeen = now)
            exact != null -> {
                // An old placeholder is still on cooldown, but must not start a new window
                // capable of absorbing an unrelated real merchant after a quiet gap.
                if (!current.fallback) recent[payment] = Recent(exact, now, false)
            }
            last?.fallback == true -> {
                // Bind only the first late-arriving name to the existing placeholder.
                emitted[signature] = last.started
                recent[payment] = Recent(last.started, now, false)
            }
            else -> return confirm(current, prior, now)
        }
        return null
    }

    private fun confirm(current: Pending, prior: Pending?, now: Long): ParsedTransactionDraft? {
        if (prior == null || prior.signature != current.signature) {
            // A new real name needs its own two matching frames and timestamp.
            pending = if (prior?.fallback == true) current.withDetails(prior.draft) else current
            return null
        }
        val candidate = prior.withDetails(current.draft)
        if (now == prior.draft.occurredAtEpochMs) {
            pending = candidate
            return null
        }
        return emit(candidate, now)
    }

    private fun Pending.withDetails(other: ParsedTransactionDraft): Pending {
        val preferThis = !fallback && other.merchant == other.sourceType.fallbackMerchant()
        val first = if (preferThis) draft else other
        val second = if (preferThis) other else draft
        return copy(draft = draft.copy(
            paymentChannel = first.paymentChannel ?: second.paymentChannel,
            note = first.note.ifBlank { second.note },
        ))
    }

    @Synchronized
    fun flush(nowEpochMs: Long): ParsedTransactionDraft? {
        if (nowEpochMs < latestCapture) return null
        expire(nowEpochMs)
        return emitIfSettled(nowEpochMs)
    }

    private fun emitIfSettled(nowEpochMs: Long): ParsedTransactionDraft? {
        val candidate = pending ?: return null
        if (nowEpochMs - candidate.draft.occurredAtEpochMs < settleMs) return null
        return emit(candidate, nowEpochMs)
    }

    @Synchronized
    fun reset() {
        pending = null
        emitted.clear()
        recent.clear()
        latestCapture = -1L
    }

    private fun expire(now: Long) {
        emitted.entries.removeIf { now - it.value >= cooldownMs }
        recent.entries.removeIf { now - it.value.lastSeen > bufferMs || now - it.value.started >= cooldownMs }
        pending?.let { if (now - it.draft.occurredAtEpochMs > bufferMs) pending = null }
    }

    private fun emit(result: Pending, now: Long): ParsedTransactionDraft {
        emitted[result.signature] = result.draft.occurredAtEpochMs
        recent[result.payment] = Recent(result.draft.occurredAtEpochMs, now, result.fallback)
        pending = null
        return result.draft
    }
}
