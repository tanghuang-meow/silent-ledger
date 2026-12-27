package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ScreenSnapshot

enum class CaptureStage { REJECTED, WAITING, COOLDOWN, EMITTED }

/** The diagnostic describes this one frame. Only [emitted] may be submitted to ingestDraft. */
class AccessibilityOfferResult internal constructor(
    val diagnostic: ParseDiagnostic,
    val stage: CaptureStage,
    val emitted: ParsedTransactionDraft?,
) {
    override fun toString() = "AccessibilityOfferResult(stage=$stage, diagnostic=$diagnostic)"
}

private val maskedSuffix = Regex("""\((\d{4})\)$""")

/**
 * Two distinct captures with matching payment details confirm a result. A platform
 * placeholder waits at least [settleMs] for a real merchant. Invalid frames cancel
 * only the same package: a merchant redirect must not discard a fast wallet sheet.
 *
 * Feed captures in order, using the same epoch clock for [flushReady]. Schedule at
 * [nextFlushAtEpochMs] after each event or timer. No screen trees are retained.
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

    private data class Pending(
        val packageName: String,
        val payment: String,
        val signature: String,
        val draft: ParsedTransactionDraft,
    ) {
        val fallback get() = draft.merchant == draft.sourceType.fallbackMerchant()
        val card = draft.paymentChannel?.let { maskedSuffix.find(it) }?.let {
            stableFingerprint(payment, it.groupValues[1])
        }
    }

    private data class Recent(val started: Long, val lastSeen: Long, val fallback: Boolean, val card: String?) {
        fun compatible(other: String?) = card == null || other == null || card == other
    }

    private val recent = mutableMapOf<String, Recent>()
    private val emitted = mutableMapOf<String, Recent>()
    private val pending = mutableMapOf<String, Pending>()
    private var latestCapture = -1L

    fun offer(snapshot: ScreenSnapshot): ParsedTransactionDraft? = offerDiagnosed(snapshot).emitted

    /** Parse once, including when diagnostics are enabled. No storage or logging. */
    @Synchronized
    fun offerDiagnosed(snapshot: ScreenSnapshot): AccessibilityOfferResult {
        val now = snapshot.capturedAtEpochMs
        if (now !in 0..253402300799999L || now < latestCapture) {
            val invalid = ParseDiagnostic(null, "采集时间无效或乱序", null, null, null, snapshot.nodes.size)
            return AccessibilityOfferResult(invalid, CaptureStage.REJECTED, null)
        }
        latestCapture = now
        expire(now)
        val previous = pending.remove(snapshot.packageName)
        val diagnostic = if (parser is CompositeAccessibilityParser) snapshot.diagnoseReceipt() else {
            val draft = parser.parse(snapshot)
            ParseDiagnostic(draft, "自定义解析器", null, draft?.originalAmountMinor, draft?.merchant, snapshot.nodes.size)
        }
        val draft = diagnostic.draft
        if (draft == null || draft.originalAmountMinor <= 0L || draft.merchant.isBlank()) {
            return AccessibilityOfferResult(diagnostic, CaptureStage.REJECTED, null)
        }
        val payment = stableFingerprint(
            snapshot.packageName, draft.sourceType.name, draft.type.name, draft.currency.name,
            draft.originalAmountMinor.toString(),
        )
        val signature = stableFingerprint(payment, normalizeName(draft.merchant))
        val current = Pending(snapshot.packageName, payment, signature, draft)
        val result = accept(current, previous, now)
        val stage = when {
            result != null -> CaptureStage.EMITTED
            current.packageName in pending -> CaptureStage.WAITING
            else -> CaptureStage.COOLDOWN
        }
        return AccessibilityOfferResult(diagnostic, stage, result)
    }

    private fun accept(current: Pending, previous: Pending?, now: Long): ParsedTransactionDraft? {
        val prior = previous?.takeIf {
            it.payment == current.payment && (it.card == null || current.card == null || it.card == current.card)
        }
        val last = recent[current.payment]?.takeIf { it.compatible(current.card) }
        val exact = current.card?.let { emitted[current.signature + it] }
            ?: emitted[current.signature]?.takeIf { it.compatible(current.card) }
        if (current.fallback && prior != null) {
            val enriched = prior.withDetails(current)
            pending[current.packageName] = enriched
            return emitIfSettled(enriched, now)
        }
        when {
            current.fallback && last != null -> recent[current.payment] = last.copy(lastSeen = now)
            exact != null -> {
                // A placeholder replay after a quiet gap must not absorb an unrelated merchant.
                if (!current.fallback) remember(current, exact.started, now, current.card ?: exact.card)
            }
            last?.fallback == true -> remember(current, last.started, now, current.card ?: last.card)
            else -> return confirm(current, prior, now)
        }
        return null
    }

    private fun confirm(current: Pending, prior: Pending?, now: Long): ParsedTransactionDraft? {
        if (prior == null || prior.signature != current.signature) {
            pending[current.packageName] = if (prior?.fallback == true) current.withDetails(prior) else current
            return null
        }
        val candidate = prior.withDetails(current)
        if (now == prior.draft.occurredAtEpochMs) {
            pending[current.packageName] = candidate
            return null
        }
        return emit(candidate, now)
    }

    private fun Pending.withDetails(other: Pending): Pending {
        val first = if (!fallback && other.fallback) draft else other.draft
        val second = if (first === draft) other.draft else draft
        val channel = when {
            card != null -> draft.paymentChannel
            other.card != null -> other.draft.paymentChannel
            else -> first.paymentChannel ?: second.paymentChannel
        }
        return copy(draft = draft.copy(paymentChannel = channel, note = first.note.ifBlank { second.note }))
    }

    @get:Synchronized
    val nextFlushAtEpochMs: Long?
        get() = pending.values.minOfOrNull { it.draft.occurredAtEpochMs.coerceAtMost(Long.MAX_VALUE - settleMs) + settleMs }

    /** Compatibility API. Drain with [flushReady] when tracking multiple packages. */
    @Synchronized
    fun flush(nowEpochMs: Long): ParsedTransactionDraft? {
        if (nowEpochMs < latestCapture) return null
        expire(nowEpochMs)
        val first = pending.values.minByOrNull { it.draft.occurredAtEpochMs } ?: return null
        return emitIfSettled(first, nowEpochMs)
    }

    @Synchronized
    fun flushReady(nowEpochMs: Long): List<ParsedTransactionDraft> {
        if (nowEpochMs < latestCapture) return emptyList()
        expire(nowEpochMs)
        return pending.values.sortedBy { it.draft.occurredAtEpochMs }.mapNotNull { emitIfSettled(it, nowEpochMs) }
    }

    private fun emitIfSettled(candidate: Pending, now: Long): ParsedTransactionDraft? {
        if (now - candidate.draft.occurredAtEpochMs < settleMs) return null
        return emit(candidate, now)
    }

    @Synchronized
    fun reset() {
        pending.clear()
        emitted.clear()
        recent.clear()
        latestCapture = -1L
    }

    private fun expire(now: Long) {
        emitted.entries.removeIf { now - it.value.started >= cooldownMs }
        recent.entries.removeIf { now - it.value.lastSeen > bufferMs || now - it.value.started >= cooldownMs }
        pending.entries.removeIf { now - it.value.draft.occurredAtEpochMs > bufferMs }
    }

    private fun remember(result: Pending, started: Long, now: Long, card: String?) {
        val stamp = Recent(started, now, result.fallback, card)
        emitted[result.signature] = stamp
        if (card != null) emitted[result.signature + card] = stamp
        recent[result.payment] = stamp
    }

    private fun emit(result: Pending, now: Long): ParsedTransactionDraft {
        remember(result, result.draft.occurredAtEpochMs, now, result.card)
        pending.remove(result.packageName)
        return result.draft
    }
}
