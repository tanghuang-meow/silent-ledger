package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.engine.DefaultCategoryRuleEngine
import com.tanghuang.silentledger.core.engine.IgnoreRuleEngine
import com.tanghuang.silentledger.core.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.YearMonth

internal fun FixedExpenseItem.validate() {
    require(id.isNotBlank() && title.isNotBlank() && categoryId.isNotBlank())
    require(dueDayOfMonth in 1..31 && amountCnyFen > 0)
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

private const val FORMAT_VERSION = 2
private val codec = Json { encodeDefaults = true }

/** A backup is a complete replacement, never a best-effort merge. No network or file access. */
@Serializable
internal data class LedgerBackup(
    val version: Int,
    val entries: List<LedgerEntry>,
    val sources: List<EntrySource>,
    val reviews: List<DuplicateCandidate>,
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
                require(id.isNotBlank() && seen.add(id)) { "备份主键缺失或重复" }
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
        val keys = mutableSetOf<String>()
        val trades = mutableSetOf<String>()
        for (s in sources) {
            val owner = requireNotNull(byId[s.entryId]) { "来源缺少所属账单" }
            require(s.fingerprint.isNotBlank() && keys.add(s.fingerprint) && s.confidence in 0f..1f)
            require(s.rawTimestampEpochMs in 0..253402300799999L)
            SourceRow.forEntry(s, owner.originalType ?: owner.type).tradeKey?.let { require(trades.add(it)) }
            if (s.deletedAtEpochMs == null) seenSources.add(s.entryId)
        }
        val remaining = mutableMapOf<String, Long>()
        for (e in entries) {
            require(e.merchant.isNotBlank() && e.categoryId.isNotBlank() && e.occurredAtEpochMs in 0..253402300799999L)
            require(e.originalAmountMinor >= 0 && e.amountCnyFen >= 0 && e.fxRateToCnyMicros > 0)
            if (e.originalAmountMinor == 0L) require(version >= 2 && e.amountCnyFen == 0L)
            require(e.originalType != EntryType.IGNORED)
            if (e.type == EntryType.IGNORED) {
                require(version >= 2 && e.originalType != null && !e.ignoreReason.isNullOrBlank())
            } else require(e.ignoreReason == null)
            require(e.fxRateSource.isNotBlank() && e.reimbursableCnyFen >= 0)
            verifyQuote(e.originalAmountMinor, e.currency,
                FxConversionResult(e.amountCnyFen, e.fxRateToCnyMicros, e.fxRateSource))
            require(e.deletedAtEpochMs != null || e.id in seenSources) { "账单没有有效来源" }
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
        for (review in reviews) {
            val e = requireNotNull(byId[review.existingEntryId])
            val d = review.incomingDraft.checked()
            require(e.currency == d.currency && e.originalAmountMinor == d.originalAmountMinor && e.type == d.type)
            require(d.type != EntryType.IGNORED && d.originalAmountMinor > 0L)
            require(review.score in 0..100 && review.reasons.isNotEmpty())
            if (review.status == ReviewStatus.KEPT_BOTH) require(review.pairFingerprint in kept)
            if (review.status == ReviewStatus.PENDING && review.deletedAtEpochMs == null) {
                require(review.pairFingerprint !in kept && e.deletedAtEpochMs == null && keys.add(d.fingerprint))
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
