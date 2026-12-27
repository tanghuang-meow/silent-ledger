package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ScreenSnapshot

/**
 * Feed snapshots in capture order. Two distinct captures with matching payment details
 * confirm a result. If no further event arrives, call [flush] after [settleMs] using the
 * same epoch clock. An incomplete or disallowed page cancels the pending result.
 *
 * Only the parsed fields are buffered. Once emitted, only a signature and time remain.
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

    private data class Pending(val signature: String, val draft: ParsedTransactionDraft)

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
        val signature = stableFingerprint(
            snapshot.packageName, draft.originalAmountMinor.toString(), normalizeName(draft.merchant),
        )
        if (signature in emitted) return null
        if (previous == null || previous.signature != signature || previous.draft.type != draft.type) {
            pending = Pending(signature, draft)
            return null
        }
        val candidate = previous.copy(
            draft = previous.draft.copy(
                paymentChannel = draft.paymentChannel ?: previous.draft.paymentChannel,
                note = draft.note.ifBlank { previous.draft.note },
            ),
        )
        if (now == previous.draft.occurredAtEpochMs) {
            pending = candidate
            return null
        }
        return emit(candidate)
    }

    @Synchronized
    fun flush(nowEpochMs: Long): ParsedTransactionDraft? {
        if (nowEpochMs < latestCapture) return null
        expire(nowEpochMs)
        val candidate = pending ?: return null
        if (nowEpochMs - candidate.draft.occurredAtEpochMs < settleMs) return null
        return emit(candidate)
    }

    @Synchronized
    fun reset() {
        pending = null
        emitted.clear()
        latestCapture = -1L
    }

    private fun expire(now: Long) {
        emitted.entries.removeIf { now - it.value >= cooldownMs }
        pending?.let { if (now - it.draft.occurredAtEpochMs > bufferMs) pending = null }
    }

    private fun emit(result: Pending): ParsedTransactionDraft {
        emitted[result.signature] = result.draft.occurredAtEpochMs
        pending = null
        return result.draft
    }
}
