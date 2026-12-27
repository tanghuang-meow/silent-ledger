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
private val captures = setOf(SourceType.WECHAT_ACCESSIBILITY, SourceType.ALIPAY_ACCESSIBILITY)

private fun merchantKey(raw: String): String = normalizeName(raw)
    .removePrefix("财付通").removePrefix("微信支付").removePrefix("支付宝")
    .takeUnless { it in setOf("未知", "未知商户", "收款方", "商户", "个人", "扫码付款", "其他", "unknown") }
    .orEmpty()

private fun highMatch(a: String, b: String): Boolean {
    if (a.length < 2 || b.length < 2) return false
    if (a == b) return true
    val (short, long) = if (a.length < b.length) a to b else b to a
    // Do not fuse two distinct branches whose names merely share a chain prefix.
    return short.length >= 4 && long.startsWith(short) && long.removePrefix(short) in
        setOf("有限公司", "有限责任公司", "官方旗舰店", "旗舰店", "自营店", "小程序")
}

class DefaultDeduplicationEngine : DeduplicationEngine {
    private data class Match(
        val id: String, val key: String, val delta: Long,
        val high: Boolean, val complementary: Boolean, val attach: Boolean, val conflictingCard: Boolean,
    )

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
        for (s in existingSources) {
            val sameTrade = trade != null && trade == s.sourceType.tradeKey(s.externalTradeNo) &&
                existingEntries.none { it.id == s.entryId && (it.type == EntryType.REFUND) != (incoming.type == EntryType.REFUND) }
            if (sameTrade || incoming.fingerprint == s.fingerprint) {
                return DedupDecision.AutoSkipDuplicate(s.entryId, if (sameTrade) "相同平台交易单号" else "相同来源指纹")
            }
        }
        val byEntry = existingSources.filter { it.deletedAtEpochMs == null }.groupBy { it.entryId }
        val merchant = merchantKey(incoming.merchant)
        val matches = existingEntries.mapNotNull { e ->
            if (e.deletedAtEpochMs != null || e.type != incoming.type || e.currency != incoming.currency ||
                e.originalAmountMinor != incoming.originalAmountMinor || e.occurredAtEpochMs < 0
            ) return@mapNotNull null
            val delta = kotlin.math.abs(incoming.occurredAtEpochMs - e.occurredAtEpochMs)
            if (delta > 600_000) return@mapNotNull null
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
            val complementary = when (incoming.sourceType) {
                in importSources -> own.any { it.sourceType in captures }
                in captures -> own.any { it.sourceType in importSources }
                else -> false
            }
            val high = highMatch(merchantKey(e.merchant), merchant) ||
                own.any { highMatch(merchantKey(it.rawMerchant), merchant) }
            val conflict = own.any { other ->
                val left = cardSuffix(other.paymentChannel)
                val right = cardSuffix(incoming.paymentChannel)
                left != null && right != null && left != right
            }
            val attach = complementary && delta <= 120_000 && high && !conflict &&
                own.none { it.sourceType == incoming.sourceType }
            Match(e.id, keys.min(), delta, high, complementary, attach, conflict)
        }
        if (matches.isEmpty()) return DedupDecision.InsertAsNew
        val best = matches.minWith(compareByDescending<Match> { it.attach }
            .thenByDescending { it.high }.thenByDescending { it.complementary }.thenBy { it.delta }.thenBy { it.id })
        val ambiguous = matches.count { it.attach } > 1
        if (best.attach && !ambiguous) {
            return DedupDecision.AutoAttachSource(best.id, "同一支付平台、金额相同、两分钟内且商户高度相似")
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
        fun pairFingerprint(left: String, right: String): String =
            stableFingerprint("pair-v1", minOf(left, right), maxOf(left, right))

        private val suffix = Regex("""(?<!\d)(\d{4})(?!\d)""")
        private fun cardSuffix(channel: String?) = channel?.let { suffix.find(it)?.value }
    }
}
