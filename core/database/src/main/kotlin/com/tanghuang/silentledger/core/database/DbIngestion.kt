package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.engine.*
import com.tanghuang.silentledger.core.model.*
import java.util.UUID

internal fun newId() = UUID.randomUUID().toString()

internal fun ParsedTransactionDraft.checked(): ParsedTransactionDraft {
    require(fingerprint.isNotBlank() && fingerprint.length <= 512 && merchant.isNotBlank())
    require(originalAmountMinor > 0 && occurredAtEpochMs in 0..253402300799999L && confidence in 0f..1f)
    require(merchant.length <= 4096 && note.length <= 16384 && rawSnippet.length <= 1024)
    require(listOf(paymentChannel, externalTradeNo, relatedExternalTradeNo, merchantOrderNo).all {
        it == null || it.length <= 1024
    })
    fun clean(s: String?) = s?.trim()?.takeIf { it.isNotEmpty() }
    return copy(
        merchant = merchant.trim(), paymentChannel = clean(paymentChannel),
        externalTradeNo = clean(externalTradeNo), relatedExternalTradeNo = clean(relatedExternalTradeNo),
        merchantOrderNo = clean(merchantOrderNo),
    )
}

/** All methods run within the caller's single Room transaction, including reads used to decide writes. */
internal class Ingestion(
    private val dao: LedgerDao,
    private val rules: List<CategoryRule>,
    private val categories: DefaultCategoryRuleEngine,
    private val dedup: DeduplicationEngine,
    private val rates: FxRateProvider,
    private val now: Long,
) {
    suspend fun ingest(draft: ParsedTransactionDraft): IngestOutcome {
        if (draft.type == EntryType.IGNORED) return IngestOutcome.Skipped("非记账项目")
        val d = draft.checked()
        val trade = d.sourceType.tradeKey(d.externalTradeNo, d.type)
        val known = dao.known(d.fingerprint, trade)
        if (known != null) return IngestOutcome.Skipped("已记录的来源或平台交易单号")
        if (dao.waiting(d.fingerprint, trade) != null) return IngestOutcome.Skipped("已在待核对列表")
        val fx = d.resolveFx(rates)
        val t = d.occurredAtEpochMs
        val entries = dao.nearby(t - 600_000L, t + 600_000L).map { it.entry }
            .filter { it.originalAmountMinor == d.originalAmountMinor && it.currency == d.currency && it.type == d.type }
        val sources = entries.map { it.id }.chunked(500).flatMap { dao.sourcesFor(it) }.map { it.source }
        val keys = sources.map { DefaultDeduplicationEngine.pairFingerprint(it.fingerprint, d.fingerprint) }
        val kept = keys.chunked(500).flatMap { dao.kept(it) }.toSet()
        return when (val decision = dedup.evaluate(d, entries, sources, kept, now)) {
            is DedupDecision.AutoSkipDuplicate -> IngestOutcome.Skipped(decision.reason)
            is DedupDecision.AutoAttachSource -> {
                attach(decision.matchedEntryId, d)
                IngestOutcome.AttachedToExisting(decision.matchedEntryId)
            }
            is DedupDecision.QueueForReview -> {
                val candidate = decision.candidate.copy(pendingFx = fx)
                dao.insertReview(ReviewRow(candidate))
                IngestOutcome.QueuedDuplicate(candidate.id)
            }
            DedupDecision.InsertAsNew -> IngestOutcome.Inserted(insert(d, fx))
        }
    }

    suspend fun insert(d: ParsedTransactionDraft, fx: FxConversionResult): String {
        val category = categories.categorize(d.copy(explicitCnyFen = fx.amountCnyFen), rules)
        val entry = LedgerEntry(
            id = newId(), type = d.type, originalAmountMinor = d.originalAmountMinor, currency = d.currency,
            amountCnyFen = fx.amountCnyFen, fxRateToCnyMicros = fx.rateToCnyMicros, fxRateSource = fx.rateSource,
            merchant = d.merchant, categoryId = category.categoryId, accountName = d.paymentChannel.orEmpty(),
            note = d.note.ifBlank { category.suggestedNote.orEmpty() }, occurredAtEpochMs = d.occurredAtEpochMs,
            needsCategoryReview = category.needsReview, isRecurring = d.sourceType == SourceType.RECURRING,
            createdAtEpochMs = now, updatedAtEpochMs = now,
        )
        dao.insertEntry(EntryRow(entry))
        saveSource(entry, d)
        return entry.id
    }

    suspend fun attach(id: String, d: ParsedTransactionDraft) {
        val entry = requireNotNull(dao.entry(id)).entry
        require(entry.type == d.type && entry.currency == d.currency && entry.originalAmountMinor == d.originalAmountMinor)
        val channel = d.paymentChannel.orEmpty()
        val imported = d.sourceType == SourceType.WECHAT_BILL_IMPORT || d.sourceType == SourceType.ALIPAY_BILL_IMPORT
        val precise = channel.any(Char::isDigit) && !entry.accountName.any(Char::isDigit)
        val prefer = entry.accountName.isBlank() || precise || (imported && !entry.accountName.any(Char::isDigit))
        val updated = entry.copy(
            accountName = if (channel.isNotBlank() && prefer) channel else entry.accountName,
            note = entry.note.ifBlank { d.note }, updatedAtEpochMs = now,
        )
        dao.updateEntry(EntryRow(updated))
        saveSource(updated, d)
    }

    private suspend fun saveSource(entry: LedgerEntry, d: ParsedTransactionDraft) {
        val source = EntrySource(
            id = newId(), entryId = entry.id, sourceType = d.sourceType,
            externalTradeNo = d.externalTradeNo, paymentChannel = d.paymentChannel,
            rawMerchant = d.merchant, rawTimestampEpochMs = d.occurredAtEpochMs,
            fingerprint = d.fingerprint, rawSnippet = d.rawSnippet, confidence = d.confidence,
            merchantOrderNo = d.merchantOrderNo, relatedExternalTradeNo = d.relatedExternalTradeNo,
            createdAtEpochMs = now,
        )
        dao.insertSource(SourceRow.forEntry(source, entry.type))
        when (entry.type) {
            EntryType.REFUND -> if (entry.linkedEntryId == null) tryLink(entry)
            EntryType.EXPENSE -> if (d.externalTradeNo != null || d.merchantOrderNo != null) {
                // Exports are often newest first. Reconsider older unmatched refund rows.
                dao.unresolved(d.externalTradeNo, d.merchantOrderNo).forEach { tryLink(it.entry) }
            }
            else -> Unit
        }
    }

    private suspend fun tryLink(refund: LedgerEntry) {
        val sources = dao.sourcesFor(refund.id).map { it.source }
        val explicit = sources.filter { it.relatedExternalTradeNo != null }
        val candidates = if (explicit.isNotEmpty()) {
            explicit.flatMap { dao.purchases(it.sourceType.tradeKey(it.relatedExternalTradeNo), null) }
        } else {
            val sameNumber = sources.filter { it.externalTradeNo != null }.flatMap { s ->
                dao.purchases(s.sourceType.tradeKey(s.externalTradeNo), null)
            }
            sameNumber.ifEmpty {
                sources.filter { it.merchantOrderNo != null }.flatMap { s ->
                    dao.purchases(null, s.merchantOrderNo).filter { row ->
                        dao.sourcesFor(row.entry.id).any {
                            val a = it.source
                            a.merchantOrderNo == s.merchantOrderNo &&
                                a.rawMerchant.equals(s.rawMerchant, ignoreCase = true) &&
                                a.sourceType.platform() == s.sourceType.platform()
                        }
                    }
                }
            }
        }
        val original = candidates.distinctBy { it.entry.id }.singleOrNull()?.entry ?: return
        if (canLink(refund, original)) link(refund, original)
    }

    suspend fun canLink(refund: LedgerEntry, original: LedgerEntry): Boolean {
        if (refund.type != EntryType.REFUND || original.type != EntryType.EXPENSE ||
            refund.currency != original.currency || original.occurredAtEpochMs > refund.occurredAtEpochMs + 120_000L
        ) return false
        var remaining = original.originalAmountMinor
        for (row in dao.refundsFor(original.id)) {
            if (row.entry.id == refund.id) continue
            if (row.entry.originalAmountMinor > remaining) return false
            remaining -= row.entry.originalAmountMinor
        }
        return refund.originalAmountMinor <= remaining
    }

    suspend fun link(refund: LedgerEntry, original: LedgerEntry) {
        dao.updateEntry(EntryRow(refund.copy(
            linkedEntryId = original.id, categoryId = original.categoryId,
            needsCategoryReview = false, updatedAtEpochMs = now,
        )))
    }
}
