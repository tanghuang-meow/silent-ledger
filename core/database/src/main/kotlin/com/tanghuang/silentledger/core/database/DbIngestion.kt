package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.engine.*
import com.tanghuang.silentledger.core.model.*
import java.util.UUID

internal fun newId() = UUID.randomUUID().toString()

// A merchant receipt can append its note to a wallet entry with an existing note.
internal const val MAX_MERGED_NOTE = 65_536

internal fun ParsedTransactionDraft.checked(): ParsedTransactionDraft {
    require(fingerprint.isNotBlank() && fingerprint.length <= 512 && merchant.isNotBlank())
    require(originalAmountMinor >= 0 && occurredAtEpochMs in 0..253402300799999L && confidence in 0f..1f)
    if (originalAmountMinor == 0L) require(explicitCnyFen == null || explicitCnyFen == 0L)
    require(merchant.length <= 4096 && note.length <= 16384 && rawSnippet.length <= 1024)
    require(ignoreReason.orEmpty().length <= 4096)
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
    private val ignore: IgnoreRuleEngine,
) {
    private val deferredRefunds = linkedSetOf<String>()
    private var deferLinks = false
    private var mayHaveUnlinkedRefunds = true

    // In separate monthly exports a refund may carry the *purchase* ID in its
    // trade column. It is then a link, not a unique refund ID. Preserve the exact
    // source fingerprint so replaying that row alone or with its purchase is idempotent.
    private suspend fun prepare(draft: ParsedTransactionDraft): ParsedTransactionDraft {
        val d = ignore.apply(draft.checked())
        if ((d.originalType ?: d.type) != EntryType.REFUND ||
            (d.sourceType != SourceType.ALIPAY_BILL_IMPORT && d.sourceType != SourceType.WECHAT_BILL_IMPORT) ||
            (d.externalTradeNo != null && d.relatedExternalTradeNo != null)
        ) return d
        val reference = d.externalTradeNo ?: d.relatedExternalTradeNo ?: return d
        val prior = dao.matchingRefund(d.sourceType, d.occurredAtEpochMs, d.currency, d.originalAmountMinor,
            d.sourceType.tradeKey(reference, EntryType.REFUND), reference)
        if (prior != null) return d.copy(fingerprint = prior)
        if (d.externalTradeNo == null) return d
        val purchase = dao.purchases(d.sourceType.tradeKey(reference), null).singleOrNull()?.entry
        return if (purchase != null && purchase.currency == d.currency &&
            purchase.occurredAtEpochMs <= d.occurredAtEpochMs + 120_000L
        ) d.copy(externalTradeNo = null, relatedExternalTradeNo = d.externalTradeNo) else d
    }

    suspend fun ingest(draft: ParsedTransactionDraft): IngestOutcome {
        val d = prepare(draft)
        return existing(d.fingerprint, d.sourceType.tradeKey(d.externalTradeNo, d.originalType ?: d.type))
            ?: record(d, dedup)
    }

    /** Reserve only new identities before matching. No second pass over the database is needed. */
    suspend fun ingestAll(drafts: List<ParsedTransactionDraft>): List<IngestOutcome> {
        val rows = drafts.map { prepare(it) }
        val tradeKeys = rows.map { it.sourceType.tradeKey(it.externalTradeNo, it.originalType ?: it.type) }
        val fingerprints = HashMap<String, IngestOutcome.Skipped>()
        val trades = HashMap<String, IngestOutcome.Skipped>()
        fun reserve(fingerprint: String, trade: String?, reason: IngestOutcome.Skipped) {
            fingerprints[fingerprint] = reason
            if (trade != null) trades[trade] = reason
        }
        // 450 pairs leave room under the 999-variable limit on older Android SQLite.
        // Read only identities: decoding the queued draft or the entire source here is unnecessary.
        val known = IngestOutcome.Skipped("已记录的来源或平台交易单号")
        val pending = IngestOutcome.Skipped("已在待核对列表")
        val repeated = IngestOutcome.Skipped("批次内重复来源或平台交易单号")
        for (start in rows.indices step 450) {
            val end = minOf(rows.size, start + 450)
            val keys = rows.subList(start, end).map { it.fingerprint }
            val numbers = tradeKeys.subList(start, end).filterNotNull()
            dao.knownKeys(keys, numbers).forEach { reserve(it.fingerprint, it.tradeKey, known) }
            dao.waitingKeys(keys, numbers).forEach { reserve(it.fingerprint, it.tradeKey, pending) }
        }
        val skipped = rows.mapIndexed { i, row ->
            val trade = tradeKeys[i]
            val prior = fingerprints[row.fingerprint] ?: trade?.let(trades::get)
            if (prior == null) reserve(row.fingerprint, trade, repeated)
            prior
        }
        val fresh = rows.filterIndexed { i, _ -> skipped[i] == null }
        if (fresh.isEmpty()) return skipped.requireNoNulls()
        // A refund may precede two purchases sharing the same merchant order. Only
        // after all sources are inserted can we decide whether that order is unique.
        mayHaveUnlinkedRefunds = dao.hasUnresolvedRefunds()
        deferLinks = true
        val engine = DefaultDeduplicationEngine(fresh)
        val results = rows.mapIndexed { i, d -> skipped[i] ?: record(d, engine) }
        for (id in deferredRefunds) {
            val refund = dao.entry(id)?.entry ?: continue
            if (refund.linkedEntryId == null) tryLink(refund)
        }
        return results
    }

    private suspend fun existing(fingerprint: String, trade: String?): IngestOutcome.Skipped? = when {
        dao.known(fingerprint, trade) != null -> IngestOutcome.Skipped("已记录的来源或平台交易单号")
        dao.waiting(fingerprint, trade) != null -> IngestOutcome.Skipped("已在待核对列表")
        else -> null
    }

    private suspend fun record(d: ParsedTransactionDraft, engine: DeduplicationEngine): IngestOutcome {
        val fx = if (d.originalAmountMinor == 0L) {
            FxConversionResult(0, d.currency.defaultRateToCnyMicros, "zero-receipt")
        } else d.resolveFx(rates)
        require(fx.rateSource.length <= 4096)
        // Zero receipts are separate observations, even if multiple swipes occur within a second.
        // Exact source/trade identity above is still authoritative after a restore or rule change.
        if (d.type == EntryType.IGNORED || d.originalAmountMinor == 0L) {
            return IngestOutcome.Inserted(insert(d, fx), ignored = d.type == EntryType.IGNORED)
        }
        val t = d.occurredAtEpochMs
        val entries = dao.nearby(t - 600_000L, t + 600_000L, d.originalAmountMinor, d.currency, d.type)
            .map { it.entry }
        val sources = entries.map { it.id }.chunked(500).flatMap { dao.sourcesFor(it) }.map { it.source }
        val keys = sources.map { DefaultDeduplicationEngine.pairFingerprint(it.fingerprint, d.fingerprint) }
        val kept = keys.chunked(500).flatMap { dao.kept(it) }.toSet()
        return when (val decision = engine.evaluate(d, entries, sources, kept, now)) {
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
        val category = if (d.type == EntryType.IGNORED) CategoryMatchResult(DefaultCategories.UNCATEGORIZED, null)
            else categories.categorize(d.copy(explicitCnyFen = fx.amountCnyFen), rules)
        val entry = LedgerEntry(
            id = newId(), type = d.type, originalAmountMinor = d.originalAmountMinor, currency = d.currency,
            amountCnyFen = fx.amountCnyFen, fxRateToCnyMicros = fx.rateToCnyMicros, fxRateSource = fx.rateSource,
            merchant = d.merchant, categoryId = category.categoryId, accountName = d.paymentChannel.orEmpty(),
            note = d.note.ifBlank { category.suggestedNote.orEmpty() }, occurredAtEpochMs = d.occurredAtEpochMs,
            needsCategoryReview = d.originalAmountMinor > 0 && category.needsReview,
            isRecurring = d.sourceType == SourceType.RECURRING,
            originalType = d.originalType, ignoreReason = d.ignoreReason,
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
        val merchantApp = d.sourceType.isMerchantCapture()
        val wallet = d.sourceType.isWalletCapture()
        val previousSources = dao.sourcesFor(id).map { it.source }
        // Another review may have been resolved since this draft was queued. Recheck
        // inside the write transaction, keeping a conflicting review available for "keep both".
        if (d.externalTradeNo != null) {
            require(previousSources.none {
                it.sourceType.platform() == d.sourceType.platform() &&
                    !it.externalTradeNo.isNullOrBlank() && it.externalTradeNo != d.externalTradeNo
            }) { "该账单已有同平台的不同交易单号，请选择两笔都保留" }
        }
        val fromStore = previousSources.any { it.sourceType.isMerchantCapture() }
        val hasWallet = previousSources.any { it.sourceType.isWalletCapture() }
        val imported = d.sourceType == SourceType.WECHAT_BILL_IMPORT || d.sourceType == SourceType.ALIPAY_BILL_IMPORT
        val lacksCard = !entry.accountName.any(Char::isDigit)
        val prefer = entry.accountName.isBlank() || (lacksCard &&
            (channel.any(Char::isDigit) || (wallet && fromStore) || imported))
        // A display name that no longer matches any source may have been edited. Replace
        // only an untouched fallback, or a wallet label with the actual shop on handoff.
        val originalNames = previousSources.filter { it.rawMerchant == entry.merchant }
        val placeholder = originalNames.any { it.rawMerchant == it.sourceType.fallbackMerchant() }
        val shopDetail = merchantApp && hasWallet && !fromStore &&
            originalNames.any { it.sourceType.isWalletCapture() }
        val useIncomingName = d.merchant != d.sourceType.fallbackMerchant() &&
            (shopDetail || (placeholder && (merchantApp || wallet || imported)))
        val note = if (merchantApp && hasWallet && d.note.isNotBlank()) {
            listOf(entry.note, d.note).filter { it.isNotBlank() }.distinct().joinToString(" · ")
        } else entry.note.ifBlank { d.note }
        require(note.length <= MAX_MERGED_NOTE) { "合并后的备注过长" }
        val revised = if (entry.needsCategoryReview && useIncomingName) categories.categorize(d, rules) else null
        val updated = entry.copy(
            accountName = if (channel.isNotBlank() && prefer) channel else entry.accountName,
            merchant = if (useIncomingName) d.merchant else entry.merchant,
            note = note, updatedAtEpochMs = now,
            categoryId = revised?.categoryId ?: entry.categoryId,
            needsCategoryReview = revised?.needsReview ?: entry.needsCategoryReview,
        )
        dao.updateEntry(EntryRow(updated))
        if (updated.type == EntryType.EXPENSE && updated.categoryId != entry.categoryId) {
            dao.categorizeRefunds(listOf(updated.id), updated.categoryId, now)
        }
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
        dao.insertSource(SourceRow.forEntry(source, entry.originalType ?: entry.type))
        reconcile(entry, source)
    }

    /** Restore in place, preserving the source, exchange-rate snapshot and original trade identity. */
    suspend fun restore(entry: LedgerEntry, target: EntryType) {
        val sources = dao.sourcesFor(entry.id).map { it.source }
        val source = sources.first()
        val draft = ParsedTransactionDraft(
            target, entry.originalAmountMinor, entry.currency, entry.amountCnyFen,
            entry.merchant, source.paymentChannel, entry.occurredAtEpochMs, source.sourceType,
            fingerprint = source.fingerprint,
        )
        val category = categories.categorize(draft, rules)
        val restored = entry.copy(
            type = target, ignoreReason = null, updatedAtEpochMs = now,
            categoryId = category.categoryId, note = entry.note.ifBlank { category.suggestedNote.orEmpty() },
            needsCategoryReview = entry.originalAmountMinor > 0 && category.needsReview,
        )
        dao.updateEntry(EntryRow(restored))
        if (restored.originalAmountMinor > 0) sources.forEach { reconcile(restored, it) }
    }

    private suspend fun requestLink(refund: LedgerEntry) {
        if (deferLinks) deferredRefunds.add(refund.id) else tryLink(refund)
    }

    private suspend fun reconcile(entry: LedgerEntry, d: EntrySource) {
        when (entry.type) {
            EntryType.REFUND -> if (entry.linkedEntryId == null) requestLink(entry)
            EntryType.EXPENSE -> if (mayHaveUnlinkedRefunds && (d.externalTradeNo != null || d.merchantOrderNo != null)) {
                // Exports are often newest first. Reconsider older unmatched refund rows.
                dao.unresolved(d.externalTradeNo, d.merchantOrderNo).forEach { requestLink(it.entry) }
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
