package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.SourceType
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale

class WeChatBillCsvParser : OfficialBillParser by BillCsvParser(SourceType.WECHAT_BILL_IMPORT)
class AlipayBillCsvParser : OfficialBillParser by BillCsvParser(SourceType.ALIPAY_BILL_IMPORT)

/** Detect the platform from column names, never from the user's file name or preamble. */
class CompositeBillCsvParser : OfficialBillParser by BillCsvParser(null)

private class BillCsvParser(private val expectedSource: SourceType?) : OfficialBillParser {
    override fun parse(rawBytes: ByteArray, fileName: String): BillImportParseResult = try {
        val reader = BillCsvReader(decodeBillCsv(rawBytes))
        val rows = StatementRows(reader.findHeader(), expectedSource)
        while (!rows.reachedFooter) {
            val line = reader.line
            val values = try {
                reader.next() ?: break
            } catch (e: InvalidBillCsv) {
                if (!e.truncatedRecord) throw e
                rows.skip(e.diagnostic)
                break
            }
            rows.add(line, values)
        }
        rows.finish()
    } catch (e: InvalidBillCsv) {
        BillImportParseResult(emptyList(), 0, listOf(e.diagnostic))
    }
}

/** Both CSV and XLSX feed trimmed cells into this same mapper, including refund reconciliation. */
internal class StatementRows(header: List<String>, expectedSource: SourceType? = null) {
    private val columns = BillHeader(header)
    private val parsed = mutableListOf<BillRow>()
    private val warnings = mutableListOf<String>()
    private var skipped = 0
    var reachedFooter = false
        private set

    init {
        if (expectedSource != null && expectedSource != columns.source) {
            throw InvalidBillCsv("账单表头与所选平台不符。")
        }
    }

    private fun warn(message: String) {
        if (warnings.size < 20) warnings.add(message)
    }

    private fun checkLimit() {
        if (parsed.size + skipped >= 50_000) throw InvalidBillCsv("账单超过 5 万行，请分段导出。")
    }

    /** Only pass fixed, non-sensitive diagnostics. Never attach file names or cell values. */
    fun skip(diagnostic: String) {
        if (reachedFooter) return
        checkLimit()
        skipped++
        warn(diagnostic)
    }

    fun add(line: Int, values: List<String>) {
        if (reachedFooter || values.all { it.isEmpty() }) return
        if (values.first().startsWith("-----") && values.drop(1).all { it.isEmpty() }) {
            reachedFooter = true
            return
        }
        checkLimit()
        try {
            val row = columns.parse(values, line)
            if (row == null) skipped++ else parsed.add(row)
        } catch (e: InvalidRow) {
            skip("第 $line 行" + e.reason + "，已跳过。")
        }
    }

    fun finish(): BillImportParseResult =
        BillImportParseResult(relateRefunds(parsed, ::warn), skipped, warnings.toList())
}

private class InvalidRow(val reason: String) : Exception()
private data class BillRow(val line: Int, val draft: ParsedTransactionDraft, val refundStatus: Boolean)

private val whitespace = Regex("""[\s\p{Z}]+""")
private val placeholder = setOf("", "/", "-", "--", "无")
private val originalTradeLabel = Regex(
    """(?:原交易订单号|原交易单号|原交易号|原订单号|关联交易单号|关联订单号)\s*[:：]\s*([a-zA-Z0-9_-]+)""",
)

internal fun normalizedBillHeading(name: String): String =
    name.replace('（', '(').replace('）', ')').replace('／', '/').replace(whitespace, "")

internal val billTimeHeadings = setOf("交易时间", "交易创建时间", "创建时间", "支付时间", "付款时间")
private val billAmounts = setOf("金额(元)", "金额", "交易金额(元)", "交易金额")

internal fun isStatementHeading(fields: List<String>): Boolean {
    val names = fields.map(::normalizedBillHeading)
    return "交易对方" in names && names.any { it in billAmounts } && names.any { it in billTimeHeadings }
}

private class BillHeader(fields: List<String>) {
    private val names = fields.map(::normalizedBillHeading).dropLastWhile { it.isEmpty() }

    private fun uniqueColumn(vararg aliases: String): Int {
        val matches = names.indices.filter { names[it] in aliases }
        if (matches.size > 1) throw InvalidBillCsv("账单表头含多个同义字段，无法确定交易列。")
        return matches.singleOrNull() ?: -1
    }

    private fun column(vararg aliases: String): Int =
        aliases.firstNotNullOfOrNull { alias -> names.indexOf(alias).takeIf { it >= 0 } } ?: -1

    val source = when {
        column("交易订单号", "交易号", "支付宝交易号", "交易分类", "收/付款方式") >= 0 -> SourceType.ALIPAY_BILL_IMPORT
        column("当前状态", "微信支付单号", "商户单号") >= 0 -> SourceType.WECHAT_BILL_IMPORT
        column("交易状态", "商家订单号") >= 0 -> SourceType.ALIPAY_BILL_IMPORT
        else -> throw InvalidBillCsv("无法识别账单平台，请使用官方账单。")
    }
    private val time = column("交易时间", "交易创建时间", "创建时间")
    private val paid = uniqueColumn("付款时间", "支付时间")
    private val kind = column("交易分类", "交易类型", "类型")
    private val peer = column("交易对方")
    private val item = column("商品说明", "商品名称", "商品")
    private val flow = uniqueColumn("收/支", "收支", "收支类型")
    private val amount = uniqueColumn(*billAmounts.toTypedArray())
    private val method = uniqueColumn("收/付款方式", "支付方式", "付款方式", "收付款方式")
    private val status = uniqueColumn("当前状态", "交易状态")
    private val trade = uniqueColumn("交易单号", "交易订单号", "交易号", "支付宝交易号", "微信支付单号")
    private val order = uniqueColumn("商户单号", "商家订单号", "商户订单号")
    private val remark = column("备注")
    private val original = uniqueColumn("原交易订单号", "原交易单号", "原交易号", "原订单号", "关联交易单号", "关联订单号")
    private val refund = uniqueColumn("退款交易号", "退款单号", "退款订单号")
    private val refunded = column("成功退款(元)", "成功退款", "退款金额(元)", "退款金额")

    init {
        val nonBlank = names.filter { it.isNotEmpty() }
        if (nonBlank.distinct().size != nonBlank.size ||
            minOf(peer, flow, amount, status) < 0 || maxOf(time, paid) < 0
        ) throw InvalidBillCsv("账单表头重复或缺失必要字段。")
    }

    fun parse(values: List<String>, line: Int): BillRow? {
        if (values.size < names.size || (names.size until values.size).any { values[it].isNotEmpty() }) {
            throw InvalidRow("列数与表头不符")
        }
        fun get(index: Int) = values.getOrNull(index).orEmpty()
        fun optional(index: Int) = get(index).takeUnless { it in placeholder }
        val state = get(status).replace(whitespace, "")
        val category = get(kind)
        val type = classify(source, get(flow), category, state, get(item)) ?: return null
        val cents = parseCny(get(amount))
        val timestamp = parseTime(optional(paid) ?: get(time))
        val merchant = optional(peer) ?: optional(item) ?: optional(kind) ?: throw InvalidRow("缺少交易对方")
        val channel = optional(method)
        val merchantNo = optional(order)
        val tradeNo = optional(trade)
        val refundNo = if (type == EntryType.REFUND) optional(refund) else null
        val originalNo = if (type == EntryType.REFUND) {
            optional(original)
                ?: tradeNo?.takeIf { refundNo != null && refundNo != it }
                ?: originalTradeLabel.find(get(remark))?.groupValues?.get(1)
                ?: originalTradeLabel.find(get(item))?.groupValues?.get(1)
        } else null

        if (merchant.length > 4096 || listOf(channel, merchantNo, tradeNo, refundNo, originalNo).any {
                it != null && it.length > 1024
            }
        ) throw InvalidRow("商户、支付方式或单号过长")

        // Do not reuse the original expense identifier as the refund's own trade number.
        val external = (refundNo ?: tradeNo)?.takeUnless { it == originalNo }
        val fingerprint = if (external != null && type != EntryType.REFUND) {
            stableFingerprint(source.name, type.name, external)
        } else {
            stableFingerprint(
                source.name, type.name, timestamp.toString(), cents.toString(), merchant,
                channel.orEmpty(), merchantNo.orEmpty(), external.orEmpty(), originalNo.orEmpty(), get(item),
            )
        }
        // A prepaid receipt retains its original direction and trade identity. The repository
        // may restore it later without assigning a different fingerprint on the next import.
        val zero = cents == 0L
        val draft = ParsedTransactionDraft(
            type = if (zero) EntryType.IGNORED else type,
            originalType = if (zero) type else null,
            ignoreReason = if (zero) "零元预付/小票记录" else null,
            originalAmountMinor = cents,
            currency = CurrencyCode.CNY,
            explicitCnyFen = cents,
            merchant = merchant,
            paymentChannel = channel,
            occurredAtEpochMs = timestamp,
            sourceType = source,
            externalTradeNo = external,
            relatedExternalTradeNo = originalNo,
            merchantOrderNo = merchantNo,
            fingerprint = fingerprint,
            rawSnippet = redactedSnippet("$category $state $merchant"),
            note = optional(remark)?.let(::redactedSnippet).orEmpty(),
        )
        val hint = draft.type == EntryType.EXPENSE &&
            (isRefundState(state) || optional(refunded)?.any { it in '1'..'9' } == true)
        return BillRow(line, draft, hint)
    }
}

private val billTime = DateTimeFormatter.ofPattern("uuuu-M-d H:mm[:ss]", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val chinaOffset = ZoneOffset.ofHours(8)

private fun parseTime(raw: String): Long = try {
    val normalized = raw.replace('/', '-').replace(whitespace, " ")
    val instant = if ('T' in normalized) {
        val parsed = DateTimeFormatter.ISO_DATE_TIME.parse(normalized)
        if (parsed.isSupported(java.time.temporal.ChronoField.OFFSET_SECONDS)) OffsetDateTime.from(parsed).toInstant()
        else LocalDateTime.from(parsed).toInstant(chinaOffset)
    } else LocalDateTime.parse(normalized, billTime).toInstant(chinaOffset)
    // LocalDateTime allows signed nine-digit years. Bound seconds before
    // converting to Long milliseconds so an invalid row cannot abort a whole CSV.
    if (instant.epochSecond !in 0..253402300799L) throw InvalidRow("时间无效")
    instant.toEpochMilli()
} catch (_: DateTimeParseException) {
    throw InvalidRow("时间无效")
}

private fun parseCny(raw: String): Long {
    val decimal = if (raw.startsWith('¥') || raw.startsWith('￥')) raw.substring(1) else raw
    return try {
        Money.fromDecimalString(decimal).amountMinor
    } catch (_: IllegalArgumentException) {
        throw InvalidRow("金额无效")
    } catch (_: ArithmeticException) {
        throw InvalidRow("金额超出范围")
    }
}

private val unpaid = Regex(
    "关闭|等待[^已]{0,32}付款|待(?:买家|用户|对方)?(?:支付|付款)|未(?:付款|支付|扣款|成功|完成)|货到付款|" +
        "不成功|未(?:交易|支付|付款|扣款)(?:成功|完成)|预授权|冻结|拒付|" +
        "失败|拒绝|取消|已撤销|已冲正|已作废|已冲销|处理中|支付中|付款中|退款中|进行中|待收款|待入账",
)
private val settled = Regex(
    "^(?:成功|完成)$|(?:交易|支付|付款|消费|扣款|收钱|收款|入账|转账|转入|转出|充值|存入|提现|还款|到账|发放|领取|退还|退款|汇款)(?:成功|完成)|" +
        "已(?:支付|付款|扣款|收钱|收款|存入|到账|入账|转入|转出|转账|提现|还款|领取|接收|发放|汇入)",
)
private val refundAttempt = Regex("退款(?:中|失败|已取消|已关闭|处理中)")
private val shipped = Regex("^(?:卖家|商家)?已发货(?:[，,]?(?:等待|待)(?:买家)?(?:确认)?收货)?$")
private val awaitingFulfilment = Regex("(?:等待|待)(?:(?:卖家|商家|对方)?发货|(?:买家)?(?:确认)?收货)")
private val refundedState = Regex("已(?:全额|部分)?退款|退款成功|退款完成|已退还|已退回|已原路退回")
private val accountMoves = Regex("信用卡还款|花呗还款|零钱提现|零钱充值|零钱通转[入出]|余额宝转[入出]|余额提现|余额充值")
private val neutral = setOf("/", "不计收支", "不计入收支", "中性", "其他")
private fun isRefundState(state: String) = refundedState.containsMatchIn(state)

private fun classify(source: SourceType, flow: String, kind: String, state: String, item: String): EntryType? {
    // An unsuccessful refund does not undo an explicitly posted purchase.
    val paymentState = if (flow == "支出") refundAttempt.replace(state, "") else state
    if (unpaid.containsMatchIn(paymentState) || paymentState.isBlank() && state.isNotBlank()) return null
    // An Alipay buyer has paid into escrow before confirming delivery. The same fulfilment
    // status on a seller's statement does not establish receipt of funds.
    val paidOrder = source == SourceType.ALIPAY_BILL_IMPORT && flow == "支出" &&
        (awaitingFulfilment.matches(paymentState) || shipped.matches(paymentState))
    if (!paidOrder && !settled.containsMatchIn(paymentState) && !isRefundState(paymentState)) {
        throw InvalidRow("未确认交易状态")
    }
    if (flow == "退款") return EntryType.REFUND
    // A debit marked '已全额退款' is still the original purchase. A separate credit can be
    // neutral in Alipay or an income in WeChat and must not inflate ordinary income.
    if ((flow == "收入" || flow in neutral) &&
        (isRefundState(state) || "退款" in kind || "退还" in kind || item.startsWith("退款-"))
    ) return EntryType.REFUND
    return when {
        flow in neutral || accountMoves.containsMatchIn(kind) -> EntryType.TRANSFER
        flow == "支出" -> EntryType.EXPENSE
        flow == "收入" -> EntryType.INCOME
        else -> throw InvalidRow("收支方向无效")
    }
}

/**
 * Resolve in a second pass, since exports are commonly newest first. An expense's refund
 * status is a cumulative hint, not an extra transaction with a trustworthy time or identity.
 */
private fun relateRefunds(rows: List<BillRow>, warn: (String) -> Unit): List<ParsedTransactionDraft> {
    val expenses = rows.asSequence().map { it.draft }.filter { it.type == EntryType.EXPENSE }
    val tradeNumbers = expenses.mapNotNull { it.externalTradeNo }.toHashSet()
    val merchantOrders = expenses.filter { it.merchantOrderNo != null }.groupBy { it.merchantOrderNo }
    val linked = mutableSetOf<String>()
    val drafts = rows.map { row ->
        val refund = row.draft
        if (refund.type != EntryType.REFUND) return@map refund
        val reference = refund.relatedExternalTradeNo
            ?: refund.externalTradeNo?.takeIf { it in tradeNumbers }
            ?: refund.merchantOrderNo?.let { key ->
                merchantOrders[key]?.singleOrNull()?.takeIf {
                    it.merchant == refund.merchant && it.occurredAtEpochMs <= refund.occurredAtEpochMs &&
                        it.originalAmountMinor >= refund.originalAmountMinor
                }?.externalTradeNo
            }
        if (reference != null) linked.add(reference)
        refund.copy(
            relatedExternalTradeNo = reference,
            externalTradeNo = refund.externalTradeNo?.takeUnless { it == reference },
        )
    }
    for (row in rows) {
        if (row.refundStatus && row.draft.externalTradeNo !in linked) {
            warn("第 " + row.line + " 行显示已退款，未匹配退款明细。已保留原支出，请补充退款流水。")
        }
    }
    return drafts
}
