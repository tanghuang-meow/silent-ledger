package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import java.util.UUID

/** A trade id belongs to a provider. Same-number orders on different wallets are unrelated. */
fun SourceType.tradeKey(tradeNo: String?): String? =
    tradeNo?.trim()?.takeIf(String::isNotEmpty)?.let { platform() + ":" + it }

/** A refund may repeat the purchase number on a different statement. */
fun SourceType.tradeKey(tradeNo: String?, type: EntryType): String? =
    tradeKey(tradeNo)?.let { if (type == EntryType.REFUND) "refund:" + it else it }

private val importSources = setOf(SourceType.WECHAT_BILL_IMPORT, SourceType.ALIPAY_BILL_IMPORT)
fun SourceType.isWalletCapture(): Boolean =
    this == SourceType.WECHAT_ACCESSIBILITY || this == SourceType.ALIPAY_ACCESSIBILITY

fun SourceType.isMerchantCapture(): Boolean = this == SourceType.JD_ACCESSIBILITY ||
    this == SourceType.MEITUAN_ACCESSIBILITY || this == SourceType.DOUYIN_ACCESSIBILITY

/** Pair one shopping receipt with one wallet result. Use observation time, not a later DB write. */
private fun ParsedTransactionDraft.handoffDelta(sources: List<EntrySource>): Long? {
    if (type != EntryType.EXPENSE || originalAmountMinor <= 0 || currency != CurrencyCode.CNY) return null
    val wallet = sourceType.isWalletCapture()
    if (!wallet && !sourceType.isMerchantCapture()) return null
    if (sources.any { if (wallet) it.sourceType.isWalletCapture() else it.sourceType.isMerchantCapture() }) return null
    if (wallet && sources.any { it.sourceType in importSources && it.sourceType.platform() != sourceType.platform() }) return null
    return sources.asSequence()
        .filter { if (wallet) it.sourceType.isMerchantCapture() else it.sourceType.isWalletCapture() }
        .map { it.rawTimestampEpochMs }
        .filter { it >= 0 }
        .minOfOrNull { kotlin.math.abs(occurredAtEpochMs - it) }
        ?.takeIf { it <= 90_000L }
}

private val fallbackNames = SourceType.entries.mapNotNull { it.fallbackMerchant() }.toSet()

private fun merchantKey(raw: String): String = if (raw in fallbackNames) "" else normalizeName(raw)
    .removePrefix("财付通").removePrefix("微信支付").removePrefix("支付宝")
    .takeUnless { it in setOf("未知", "未知商户", "收款方", "商户", "个人", "扫码付款", "其他", "unknown") }
    .orEmpty()

private val shopSuffixes = setOf("有限公司", "有限责任公司", "官方旗舰店", "旗舰店", "自营店", "小程序")

private fun highMatch(a: String, b: String): Boolean {
    if (a.length < 2 || b.length < 2) return false
    if (a == b) return true
    val (short, long) = if (a.length < b.length) a to b else b to a
    // Do not fuse two distinct branches whose names merely share a chain prefix.
    return short.length >= 4 && long.startsWith(short) && long.removePrefix(short) in shopSuffixes
}

/** [batch] contains the new, distinct observations in this transaction, in either export order. */
class DefaultDeduplicationEngine(batch: List<ParsedTransactionDraft> = emptyList()) : DeduplicationEngine {
    private data class BillTimes(val all: List<Long>, val byCard: Map<String?, List<Long>>)

    private data class BillIndex(val all: BillTimes, val byMerchant: Map<String, BillTimes>)

    // Prevent the first row of an export claiming a capture which also matches a later order.
    // Count only rows with compatible card evidence, and, for a named capture, matching shops.
    private fun times(rows: List<ParsedTransactionDraft>) = BillTimes(
        rows.map { it.occurredAtEpochMs },
        rows.groupBy({ cardSuffix(it.paymentChannel) }, { it.occurredAtEpochMs }),
    )
    private val billTimes = batch.asSequence().filter {
        it.sourceType in importSources && it.type == EntryType.EXPENSE && it.currency == CurrencyCode.CNY &&
            it.originalAmountMinor > 0 && merchantKey(it.merchant).isNotBlank()
    }.groupBy { it.sourceType to it.originalAmountMinor }.filterValues { it.size > 1 }.mapValues { (_, rows) ->
        val sorted = rows.sortedBy { it.occurredAtEpochMs }
        BillIndex(times(sorted), sorted.groupBy { merchantKey(it.merchant) }.mapValues { times(it.value) })
    }

    private fun competingBills(incoming: ParsedTransactionDraft, capture: EntrySource, name: String?): Boolean {
        val index = billTimes[incoming.sourceType to incoming.originalAmountMinor] ?: return false
        val t = capture.rawTimestampEpochMs
        fun count(values: List<Long>): Int {
            // Use insertion points so equal timestamps on both endpoints are counted.
            val start = values.binarySearch { if (it < t - BILL_WINDOW_MS) -1 else 1 }.inv()
            val end = values.binarySearch { if (it <= t + BILL_WINDOW_MS) -1 else 1 }.inv()
            return end - start
        }
        val card = cardSuffix(capture.paymentChannel)
        fun compatible(times: BillTimes): Int = if (card == null) count(times.all)
            else count(times.byCard[card].orEmpty()) + count(times.byCard[null].orEmpty())
        if (compatible(index.all) <= 1) return false
        if (name == null) return true
        val aliases = buildSet {
            add(name)
            if (name.length >= 4) for (suffix in shopSuffixes) {
                add(name + suffix)
                if (name.endsWith(suffix) && name.length - suffix.length >= 4) add(name.removeSuffix(suffix))
            }
        }
        return aliases.sumOf { index.byMerchant[it]?.let(::compatible) ?: 0 } > 1
    }

    private data class Match(
        val id: String, val key: String, val delta: Long,
        val high: Boolean, val complementary: Boolean, val billCandidate: Boolean, val fallback: Boolean,
        val conflictingCard: Boolean, val competingBills: Boolean,
        val handoffMs: Long?,
    ) {
        val attach get() = billCandidate && (high || fallback)
    }

    override fun evaluate(
        incoming: ParsedTransactionDraft,
        existingEntries: List<LedgerEntry>,
        existingSources: List<EntrySource>,
        keptBothPairFingerprints: Set<String>,
        nowEpochMs: Long,
    ): DedupDecision {
        require(incoming.fingerprint.isNotBlank() && incoming.occurredAtEpochMs >= 0)
        val platform = incoming.sourceType.platform()
        val trade = incoming.sourceType.tradeKey(incoming.externalTradeNo)
        val refund = (incoming.originalType ?: incoming.type) == EntryType.REFUND
        for (s in existingSources) {
            val sameTrade = trade != null && trade == s.sourceType.tradeKey(s.externalTradeNo) &&
                existingEntries.none { it.id == s.entryId && ((it.originalType ?: it.type) == EntryType.REFUND) != refund }
            if (sameTrade || incoming.fingerprint == s.fingerprint) {
                return DedupDecision.AutoSkipDuplicate(s.entryId, if (sameTrade) "相同平台交易单号" else "相同来源指纹")
            }
        }
        // Quarantine rows still reserve their exact source identifiers but never enter fuzzy matching.
        if (incoming.type == EntryType.IGNORED || incoming.originalAmountMinor == 0L) return DedupDecision.InsertAsNew
        val byEntry = existingSources.filter { it.deletedAtEpochMs == null }.groupBy { it.entryId }
        val merchant = merchantKey(incoming.merchant)
        val matches = existingEntries.mapNotNull { e ->
            if (e.deletedAtEpochMs != null || e.type != incoming.type || e.currency != incoming.currency ||
                e.originalAmountMinor != incoming.originalAmountMinor || e.occurredAtEpochMs < 0
            ) return@mapNotNull null
            val sources = byEntry[e.id].orEmpty()
            val own = sources.filter { it.sourceType.platform() == platform }
            // Independent, numbered purchases are stronger evidence than time or amount.
            if (trade != null && own.any { !it.externalTradeNo.isNullOrBlank() }) return@mapNotNull null
            if (incoming.sourceType == SourceType.MANUAL && sources.any { it.sourceType == SourceType.MANUAL }) {
                return@mapNotNull null
            }
            val prior = sources.map { it.fingerprint }.ifEmpty { listOf(e.id) }
            val keys = prior.map { pairFingerprint(it, incoming.fingerprint) }
            if (keys.any { it in keptBothPairFingerprints }) return@mapNotNull null
            val handoff = incoming.handoffDelta(sources)
            val counterparts = when {
                incoming.sourceType in importSources -> own.filter { it.sourceType.isWalletCapture() }
                incoming.sourceType.isWalletCapture() -> own.filter { it.sourceType in importSources }
                else -> emptyList()
            }
            val complementary = counterparts.isNotEmpty()
            val delta = handoff ?: counterparts.asSequence().map { it.rawTimestampEpochMs }.filter { it >= 0 }
                .minOfOrNull { kotlin.math.abs(incoming.occurredAtEpochMs - it) }
                ?: kotlin.math.abs(incoming.occurredAtEpochMs - e.occurredAtEpochMs)
            if (delta > 600_000) return@mapNotNull null
            val high = highMatch(merchantKey(e.merchant), merchant) ||
                own.any { highMatch(merchantKey(it.rawMerchant), merchant) }
            // The shopping receipt may hold the only bank tail even after a wallet
            // observation was attached. It remains evidence when the statement arrives.
            val evidence = if (handoff != null || complementary) sources else own
            val conflict = evidence.any { other ->
                val left = cardSuffix(other.paymentChannel)
                val right = cardSuffix(incoming.paymentChannel)
                left != null && right != null && left != right
            }
            val billCandidate = complementary && delta <= BILL_WINDOW_MS && !conflict &&
                own.none { it.sourceType == incoming.sourceType }
            // Only a wallet's own synthetic label may stand in for missing merchant evidence.
            // Use original observations: the displayed name may already be a shop or user edit.
            val counterpart = counterparts.singleOrNull()
            val fallback = billCandidate && counterpart != null && incoming.type == EntryType.EXPENSE &&
                incoming.currency == CurrencyCode.CNY && if (incoming.sourceType.isWalletCapture()) {
                    incoming.merchant == incoming.sourceType.fallbackMerchant() &&
                        merchantKey(counterpart.rawMerchant).isNotBlank()
                } else {
                    counterpart.rawMerchant == counterpart.sourceType.fallbackMerchant() && merchant.isNotBlank()
                }
            val competing = billCandidate && (fallback || high) && counterpart != null && competingBills(
                incoming, counterpart, if (high) {
                    merchantKey(counterpart.rawMerchant).takeIf { highMatch(it, merchant) } ?: merchantKey(e.merchant)
                } else null,
            )
            Match(e.id, keys.min(), delta, high, complementary, billCandidate, fallback, conflict, competing,
                handoff?.takeUnless { conflict })
        }
        if (matches.isEmpty()) return DedupDecision.InsertAsNew
        // A wallet round trip can have unrelated merchant strings ("聚合收款" vs. product name).
        // For rapid same-price payments, use the nearest still-unpaired capture, once per side.
        val handoff = matches.filter { it.handoffMs != null }
            .minWithOrNull(compareBy<Match> { it.delta }.thenByDescending { it.high }.thenBy { it.id })
        val tied = handoff != null && matches.count {
            it.handoffMs == handoff.handoffMs && it.high == handoff.high
        } > 1
        if (handoff != null && !tied) return DedupDecision.AutoAttachSource(
            handoff.id, "钱包与商户 App 支付回跳，金额相同，时间相差 " + (handoff.delta / 1000) + " 秒",
        )
        val best = handoff ?: matches.minWith(compareByDescending<Match> { it.attach }
            .thenByDescending { it.high }.thenByDescending { it.complementary }.thenBy { it.delta }.thenBy { it.id })
        // A fallback has no name to rule out another same-wallet transaction in the window.
        val ambiguous = tied || best.competingBills || if (best.fallback && !best.high) {
            matches.count { it.billCandidate } > 1
        } else matches.count { it.attach } > 1
        if (best.attach && !ambiguous) {
            return DedupDecision.AutoAttachSource(best.id, if (best.high) {
                "同一支付平台、金额相同、两分钟内且商户高度相似"
            } else {
                "同平台两分钟内唯一同额支出，支付页缺少商户，按官方账单补全"
            })
        }
        val reasons = buildList {
            add("金额相同 " + Money(incoming.originalAmountMinor, incoming.currency).toDisplayString())
            add("时间相差 " + (best.delta / 1000) + " 秒")
            add(if (best.high) "商户高度相似" else "商户信息待核对")
            if (best.complementary) add("支付页与官方账单")
            if (best.conflictingCard) add("付款卡尾号不一致")
            if (ambiguous) add("存在多笔可匹配记录")
        }
        return DedupDecision.QueueForReview(
            DuplicateCandidate(
                id = UUID.nameUUIDFromBytes(best.key.toByteArray()).toString(),
                existingEntryId = best.id,
                incomingDraft = incoming,
                score = 50 + (if (best.high) 25 else 0) + (if (best.delta <= 120_000) 15 else 0) +
                    (if (best.complementary) 5 else 0),
                reasons = reasons, pairFingerprint = best.key, createdAtEpochMs = nowEpochMs,
            ),
        )
    }

    companion object {
        private const val BILL_WINDOW_MS = 120_000L

        fun pairFingerprint(left: String, right: String): String =
            stableFingerprint("pair-v1", minOf(left, right), maxOf(left, right))

        private val suffix = Regex("""(?<!\d)(\d{4})(?!\d)""")
        private fun cardSuffix(channel: String?) = channel?.let { suffix.find(it)?.value }
    }
}
