package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.engine.DefaultCategoryRuleEngine
import com.tanghuang.silentledger.core.engine.DefaultDeduplicationEngine
import com.tanghuang.silentledger.core.engine.IgnoreRuleEngine
import com.tanghuang.silentledger.core.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.jsonObject
import java.time.YearMonth

internal fun FixedExpenseItem.validate() {
    require(id.isNotBlank() && title.isNotBlank() && categoryId.isNotBlank())
    require(dueDayOfMonth in 1..31 && amountCnyFen > 0)
    require(id.length <= 4096 && title.length <= 4096 && categoryId.length <= 4096)
    require(matchMerchantKeyword.orEmpty().length <= 4096)
}

private fun verifyQuote(amount: Long, currency: CurrencyCode, quote: FxConversionResult) {
    require(quote.rateToCnyMicros > 0 && quote.rateSource.isNotBlank() && quote.amountCnyFen >= 0)
    val expected = if (currency != CurrencyCode.CNY && amount > 0 && quote.rateSource == "explicit-cny") {
        // The bank's settlement is authoritative; its rounded micros may not convert back exactly.
        FxConverter.fromSettlement(Money(amount, currency), quote.amountCnyFen)
    } else FxConverter.toCnyFen(Money(amount, currency), quote.rateToCnyMicros, quote.rateSource)
    require(quote.amountCnyFen == expected.amountCnyFen && quote.rateToCnyMicros == expected.rateToCnyMicros) {
        "备份中的折算金额与汇率不一致"
    }
}

// Room stores sparse JSON for an individual draft, while both backup versions encode defaults.
// Validate each backup review separately, without building a JSON tree for the entire ledger.
private object BackupReviewSerializer : JsonTransformingSerializer<DuplicateCandidate>(DuplicateCandidate.serializer()) {
    private val keys = setOf("externalTradeNo", "relatedExternalTradeNo", "merchantOrderNo", "explicitCnyFen", "paymentChannel")

    override fun transformDeserialize(element: JsonElement): JsonElement {
        val draft = requireNotNull(element.jsonObject["incomingDraft"]).jsonObject
        require(draft.keys.containsAll(keys)) { "待核对交易信息缺失" }
        return element
    }
}

// Lists become a single TEXT column through Room's converter. Bound the complete column,
// including the number of empty elements, so it can still be read into a cursor window.
private fun List<String>.fitsColumn() = size <= 4096 && sumOf { it.length.toLong() } <= 16_384L

private const val FORMAT_VERSION = 2
private val codec = Json { encodeDefaults = true }

/** A backup is a complete replacement, never a best-effort merge. No network or file access. */
@Serializable
internal data class LedgerBackup(
    val version: Int,
    val entries: List<LedgerEntry>,
    val sources: List<EntrySource>,
    val reviews: List<@Serializable(with = BackupReviewSerializer::class) DuplicateCandidate>,
    val rules: List<CategoryRule>,
    val fixedExpenses: List<FixedExpenseItem>,
    val keptBoth: List<KeptPairRow>,
    val budgets: List<BudgetRow>,
    val ignoreRules: List<IgnoreRule>? = null, // absent only in the original v1 format
) {
    fun encode(): String = codec.encodeToString(this)

    companion object {
        suspend fun snapshot(dao: LedgerDao) = LedgerBackup(
            FORMAT_VERSION, dao.entries().map { it.entry }, dao.sources().map { it.source },
            dao.reviews().map { it.review }, dao.rules().map { it.rule }, dao.fixed().map { it.item },
            dao.pairs(), dao.budgets(), dao.ignoreRules().map { it.rule },
        )

        fun decode(json: String): LedgerBackup {
            val snapshot = try {
                codec.decodeFromString<LedgerBackup>(json)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("备份格式不完整或损坏")
            }
            require(snapshot.version in 1..FORMAT_VERSION) { "不支持该版本的账本备份" }
            require((snapshot.version == 1) == (snapshot.ignoreRules == null)) { "隔离规则备份不完整" }
            snapshot.validate()
            return snapshot
        }
    }

    private fun validate() {
        fun <T> List<T>.unique(key: (T) -> String) {
            val seen = HashSet<String>()
            for (v in this) {
                val id = key(v)
                require(id.isNotBlank() && id.length <= 4096 && seen.add(id)) { "备份主键缺失、过长或重复" }
            }
        }
        entries.unique { it.id }
        sources.unique { it.id }
        reviews.unique { it.id }
        reviews.unique { it.pairFingerprint }
        rules.unique { it.id }
        fixedExpenses.unique { it.id }
        keptBoth.unique { it.pairFingerprint }
        budgets.unique { it.id }
        ignoreRules.orEmpty().unique { it.id }
        ignoreRules.orEmpty().forEach(IgnoreRuleEngine::validate)

        val byId = entries.associateBy { it.id }
        val seenSources = mutableSetOf<String>()
        val reviewed = reviews.mapTo(HashSet()) { it.existingEntryId }
        val reviewedSources = mutableMapOf<String, MutableList<String>>()
        val ownerByFingerprint = HashMap<String, String>()
        val trades = mutableSetOf<String>()
        for (s in sources) {
            val owner = requireNotNull(byId[s.entryId]) { "来源缺少所属账单" }
            require(s.fingerprint.isNotBlank() && s.fingerprint.length <= 512 && s.confidence in 0f..1f)
            require(ownerByFingerprint.put(s.fingerprint, s.entryId) == null) { "来源指纹重复" }
            if (s.entryId in reviewed) reviewedSources.getOrPut(s.entryId) { ArrayList() }.add(s.fingerprint)
            require(s.rawMerchant.isNotBlank() && s.rawMerchant.length <= 4096 && s.rawSnippet.length <= 1024)
            require(listOf(s.externalTradeNo, s.relatedExternalTradeNo, s.merchantOrderNo, s.paymentChannel)
                .all { it == null || it.length <= 1024 })
            require(s.rawTimestampEpochMs in 0..253402300799999L)
            SourceRow.forEntry(s, owner.originalType ?: owner.type).tradeKey?.let { require(trades.add(it)) }
            if (s.deletedAtEpochMs == null) seenSources.add(s.entryId)
        }
        val remaining = mutableMapOf<String, Long>()
        for (e in entries) {
            require(e.merchant.isNotBlank() && e.merchant.length <= 4096 && e.categoryId.isNotBlank())
            require(e.occurredAtEpochMs in 0..253402300799999L && e.accountName.length <= 1024)
            require(e.note.length <= MAX_MERGED_NOTE && e.tags.fitsColumn() && e.categoryId.length <= 4096)
            require(e.fxRateSource.length <= 4096 && e.ignoreReason.orEmpty().length <= 4096)
            require(e.originalAmountMinor >= 0 && e.amountCnyFen >= 0 && e.fxRateToCnyMicros > 0)
            if (e.originalAmountMinor == 0L) require(version >= 2 && e.amountCnyFen == 0L)
            require(e.originalType != EntryType.IGNORED)
            if (e.type == EntryType.IGNORED) {
                require(version >= 2 && e.originalType != null && !e.ignoreReason.isNullOrBlank())
            } else require(e.ignoreReason == null)
            require(e.fxRateSource.isNotBlank() && e.reimbursableCnyFen >= 0)
            verifyQuote(e.originalAmountMinor, e.currency,
                FxConversionResult(e.amountCnyFen, e.fxRateToCnyMicros, e.fxRateSource))
            // A deliberate deletion still relies on its source for reimport suppression.
            require(e.id in seenSources) { "账单或删除记录没有有效来源" }
            if (e.linkedEntryId != null) {
                val purchase = requireNotNull(byId[e.linkedEntryId])
                require(e.type == EntryType.REFUND && purchase.type == EntryType.EXPENSE && e.currency == purchase.currency)
                require(purchase.occurredAtEpochMs <= e.occurredAtEpochMs + 120_000L) { "退款时间早于原消费" }
                if (e.deletedAtEpochMs == null) {
                    require(purchase.deletedAtEpochMs == null)
                    val unrefunded = remaining[purchase.id] ?: purchase.originalAmountMinor
                    require(unrefunded >= e.originalAmountMinor)
                    remaining[purchase.id] = unrefunded - e.originalAmountMinor
                }
            }
        }
        val kept = keptBoth.mapTo(mutableSetOf()) { it.pairFingerprint }
        val waiting = mutableSetOf<String>()
        for (review in reviews) {
            val e = requireNotNull(byId[review.existingEntryId])
            val d = review.incomingDraft.checked()
            require(e.currency == d.currency && e.originalAmountMinor == d.originalAmountMinor && e.type == d.type)
            require(d.type != EntryType.IGNORED && d.originalAmountMinor > 0L)
            require(review.score in 0..100 && review.reasons.isNotEmpty() && review.reasons.fitsColumn())
            require(review.status != ReviewStatus.DISMISSED) { "不支持丢弃待核对交易" }
            require(review.pendingFx?.rateSource.orEmpty().length <= 4096)
            require(reviewedSources[e.id].orEmpty().any { prior ->
                prior != d.fingerprint &&
                    DefaultDeduplicationEngine.pairFingerprint(prior, d.fingerprint) == review.pairFingerprint
            }) { "复核记录与来源指纹不一致" }
            val owner = ownerByFingerprint[d.fingerprint]
            if (review.status == ReviewStatus.KEPT_BOTH) {
                require(review.pairFingerprint in kept && owner != null && owner != e.id) { "缺少保留的另一笔账单" }
            } else if (review.status == ReviewStatus.MERGED) {
                require(owner == e.id) { "缺少已合并的来源" }
            }
            if (review.status == ReviewStatus.PENDING && review.deletedAtEpochMs == null) {
                require(review.pairFingerprint !in kept && e.deletedAtEpochMs == null)
                require(owner == null && waiting.add(d.fingerprint))
                ReviewRow(review).tradeKey?.let { require(trades.add(it)) }
                val quote = requireNotNull(review.pendingFx)
                verifyQuote(d.originalAmountMinor, d.currency, quote)
                if (d.explicitCnyFen != null) require(d.explicitCnyFen == quote.amountCnyFen)
            }
        }
        val engine = DefaultCategoryRuleEngine()
        rules.forEach { engine.validate(it) }
        fixedExpenses.forEach { it.validate() }
        budgets.forEach { require(it.amountCnyFen >= 0 && YearMonth.parse(it.id).toString() == it.id) }
    }

    /** Caller owns the transaction. Inserts abort on conflict, rolling the entire operation back. */
    suspend fun restore(dao: LedgerDao): Int {
        dao.clearReviews()
        dao.clearSources()
        dao.clearEntries()
        dao.clearRules()
        dao.clearFixed()
        dao.clearBudgets()
        dao.clearPairs()
        dao.clearIgnoreRules()
        val types = entries.associate { it.id to (it.originalType ?: it.type) }
        entries.chunked(500).forEach { chunk -> dao.insertEntries(chunk.map(::EntryRow)) }
        sources.chunked(500).forEach { chunk ->
            dao.insertSources(chunk.map { SourceRow.forEntry(it, types.getValue(it.entryId)) })
        }
        reviews.forEach { dao.insertReview(ReviewRow(it)) }
        rules.forEach { dao.saveRule(RuleRow(it)) }
        fixedExpenses.forEach { dao.saveFixed(FixedRow(it)) }
        budgets.forEach { dao.saveBudget(it) }
        keptBoth.forEach { dao.remember(it) }
        ignoreRules.orEmpty().forEach { dao.saveIgnoreRule(IgnoreRow(it)) }
        dao.checkDashboardRange()
        return entries.count { it.deletedAtEpochMs == null && it.type != EntryType.IGNORED }
    }
}
