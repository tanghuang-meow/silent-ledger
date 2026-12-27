package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.SourceType
import java.text.Normalizer

private const val WECHAT = "com.tencent.mm"
private const val ALIPAY = "com.eg.android.AlipayGphone"

class WeChatAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        if (snapshot.packageName == WECHAT) snapshot.readResult(SourceType.WECHAT_ACCESSIBILITY) else null
}

class AlipayAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        if (snapshot.packageName == ALIPAY) snapshot.readResult(SourceType.ALIPAY_ACCESSIBILITY) else null
}

class CompositeAccessibilityParser : AccessibilityScreenParser {
    private val weChat = WeChatAccessibilityParser()
    private val alipay = AlipayAccessibilityParser()

    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? = when (snapshot.packageName) {
        WECHAT -> weChat.parse(snapshot)
        ALIPAY -> alipay.parse(snapshot)
        else -> null
    }
}

// A package match alone is insufficient. History, messages and pending/failed transactions
// always veto the entire frame, even when the page also contains an old success heading.
private val excludedWindow = Regex(
    "(?:Bill|Trade|Order|Transaction|Transfer)Detail|ChattingUI|ConversationActivity|BillList",
    RegexOption.IGNORE_CASE,
)
private val excludedText = Regex(
    "账单详情|查看账单|历史账单|账单记录|交易详情|订单详情|转账详情|交易记录|收支明细|" +
        "交易单号|交易订单号|商户单号|商户订单号|商家订单号|对此(?:订单|交易|账单)有疑问|电子凭证|" +
        "(?:支付|付款|交易|退款|转账|收款)(?:已取消|失败|处理中|被拒|关闭)|未支付|待付款|等待付款|" +
        "支付中|付款中|退款中|转账中|等待收款|余额不足|支付密码|验证码",
)
private val completion = Regex("""完成(?:\(?(?:按钮|\d+s)\)?)?""")
private val outcomes = mapOf(
    EntryType.EXPENSE to Regex("^(?:微信|支付宝)?(?:支付|付款)成功"),
    EntryType.REFUND to Regex("^(?:退款成功|退款已?到账|退款已退回|退钱成功)"),
    EntryType.INCOME to Regex("^(?:收款成功|收钱成功|收款已?到账|已收款)"),
    EntryType.TRANSFER to Regex("^(?:转账|提现|转入|转出|还款|充值)成功"),
)
private val headingSuffix = Regex("""^(?:$|标题$|[:¥+\-\d]|人民币|CNY)""")
private val spaces = Regex("""[\s\p{Z}]+""")
private val invisible = Regex("""\p{Cf}""")
// A content description may announce several fields together. Keep thousands separators.
private val separator = Regex("""[\n\r\t;|、。]|(?<!\d),|,(?!\d)|\s+(?=完成$|(?:商户|商家|收款方|付款方|付款方式|支付方式|实付金额|实付):)""")

private data class Line(val text: String, val clickable: Boolean) {
    val key = text.replace(" ", "").trim(':')
}

private fun ScreenSnapshot.lines(): List<Line> {
    // Reject oversized snapshots rather than silently dropping a potential history marker.
    if (nodes.size > 512) return emptyList()
    val result = mutableListOf<Line>()
    for (node in nodes) {
        for (raw in listOfNotNull(node.text, node.contentDescription).distinct()) {
            if (raw.length > 1_024) return emptyList()
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(invisible, "")
            for (segment in text.split(separator)) {
                val line = Line(segment.trim().replace(spaces, " "), node.isClickable)
                if (line.key.isNotEmpty() && result.lastOrNull()?.key != line.key) result += line
                if (result.size > 1_024) return emptyList()
            }
        }
    }
    return result
}

private fun ScreenSnapshot.readResult(source: SourceType): ParsedTransactionDraft? {
    if (capturedAtEpochMs < 0 || excludedWindow.containsMatchIn(windowClassName.orEmpty())) return null
    val lines = lines()
    if (lines.none { completion.matches(it.key) }) return null
    if (excludedText.containsMatchIn(lines.joinToString("") { it.key })) return null

    val headings = lines.mapNotNull { line ->
        outcomes.firstNotNullOfOrNull { (type, pattern) ->
            val heading = pattern.find(line.key)?.value ?: return@firstNotNullOfOrNull null
            if (headingSuffix.containsMatchIn(line.key.removePrefix(heading))) type to heading else null
        }
    }
    val type = headings.map { it.first }.distinct().singleOrNull() ?: return null
    val heading = headings.first().second
    val amount = lines.paidAmount(heading) ?: return null
    val merchant = lines.counterparty(heading) ?: return null

    return ParsedTransactionDraft(
        type = type,
        originalAmountMinor = amount,
        currency = CurrencyCode.CNY,
        explicitCnyFen = amount,
        merchant = merchant,
        paymentChannel = lines.paymentMethod(),
        occurredAtEpochMs = capturedAtEpochMs,
        sourceType = source,
        fingerprint = stableFingerprint(
            source.name, type.name, amount.toString(), normalizeName(merchant), capturedAtEpochMs.toString(),
        ),
        // Do not serialize the node tree, unrelated text, or the payer's card number.
        rawSnippet = redactedSnippet("$heading " + Money(amount).toDisplayString()),
    )
}

private val actualLabel = Regex("(?:本次)?(?:实际支付|实际付款|实际扣款|实付|实扣|实收|实际到账)(?:金额)?")
private val amountLabel = Regex("^(?:支付金额|付款金额|交易金额|退款金额|转账金额|收款金额|到账金额|扣款金额|本次支付|本次付款|已支付|金额)")
private val promo = Regex("优惠|立减|已减|原价|原金额|订单金额|应付|券|红包|抵扣|满减|满\\d|省钱|已省|节省|可省|立省|返现|积分|广告|开通|领取|最高|折扣|手续费|余额")
private val standalone = Regex("""[+−-]?(?:¥|人民币|CNY)?[+−-]?(\d[\d,.]{0,30})(?:元)?""")
private val currencyOnly = Regex("""[+−-]?(?:¥|人民币|CNY)""")
private val fractionalPart = Regex("""\.\d{1,2}元?""")
private val promoTail = Regex("""[(]?(?:已优惠|已立减|原价|已省|含优惠|优惠金额|已减免).*$""")

/** A conflicting top-ranked amount is unsafe. Never fall back to an original price on a bad 实付. */
private fun List<Line>.paidAmount(heading: String): Long? {
    var highest = 0
    val candidates = mutableSetOf<Long?>()
    for ((index, line) in withIndex()) {
        val text = line.key.removePrefix(heading).trim(':')
        if (text.isEmpty()) continue
        val actual = actualLabel.find(text)?.takeIf {
            it.range.first == 0 || text.startsWith("原价") || text.startsWith("订单金额") || text.startsWith("已优惠")
        }
        val label = actual ?: amountLabel.find(text)
        val rank = when {
            actual != null -> 3
            label != null -> 2
            else -> 1
        }
        if (rank < highest) continue
        var value = text.substring(label?.range?.last?.plus(1) ?: 0).trim(':')
        val previous = getOrNull(index - 1)?.key.orEmpty()
        if (rank == 1) {
            if (promo.containsMatchIn(previous) && previous.none(Char::isDigit)) continue
            if (currencyOnly.matches(previous) || fractionalPart.matches(value)) continue
        }
        var cursor = index
        if (value.isEmpty()) value = getOrNull(++cursor)?.key.orEmpty()
        if (currencyOnly.matches(value)) value += getOrNull(++cursor)?.key.orEmpty()
        val next = getOrNull(cursor + 1)?.key.orEmpty()
        if (fractionalPart.matches(next)) value += next
        value = value.replace(promoTail, "")
        val number = standalone.matchEntire(value)?.groupValues?.get(1)
        if (rank == 1 && (number == null || (number == value && '.' !in value && next != "元" && previous != heading))) continue
        if (rank > highest) {
            candidates.clear()
            highest = rank
        }
        candidates += number?.let {
            try {
                Money.fromDecimalString(it).amountMinor.takeIf { fen -> fen > 0L }
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
        }
    }
    return candidates.singleOrNull()
}

private val methodLabel = Regex("^(?:付款方式|支付方式|扣款方式|扣款账户|付款账户|收款方式|收款账户|入账账户|退款方式|退款至|付款银行):?")
private val wallet = Regex("(?:微信零钱通?|零钱通?|花呗|余额宝|支付宝余额|余额|亲属卡|信用购)")
private val card = Regex(
    """^((?:[\p{L}]{0,12}(?:银行|信用社|农商行)(?:储蓄卡|信用卡|借记卡|贷记卡)?|银行卡|信用卡|储蓄卡|借记卡))""" +
        """(?:\(?(?:卡号|尾号|尾数)?[:：]?[\d*xX·-]{0,25}(\d{4})\)?)?$""",
)
private val cardKind = Regex("^(?:储蓄卡|信用卡|借记卡|贷记卡)")
private val cardTail = Regex("""\(?(?:尾号|尾数)?[:：]?[*xX·-]*(?:\d{4})\)?""")

private fun List<Line>.paymentMethod(): String? {
    var fallback: String? = null
    for ((index, line) in withIndex()) {
        val label = methodLabel.find(line.key)
        var cursor = index
        var value = line.key.removePrefix(label?.value.orEmpty())
        if (value.isEmpty()) value = getOrNull(++cursor)?.key ?: continue
        val next = getOrNull(cursor + 1)?.key.orEmpty()
        if (value.endsWith("银行") && cardKind.containsMatchIn(next)) {
            value += next
            cursor++
        }
        val tail = getOrNull(cursor + 1)?.key.orEmpty()
        if (cardTail.matches(tail)) value += tail
        val bank = card.matchEntire(value)
        val method = when {
            wallet.matches(value) -> value
            bank != null -> bank.groupValues[1] + (bank.groups[2]?.let { "(${it.value})" } ?: "")
            else -> continue
        }
        if (label != null) return method
        if (fallback == null) fallback = method
    }
    return fallback
}

private val merchantLabel = Regex(
    """^(?:商户(?:名称|全称|名)?|商家(?:名称|全称|名)?|收款方(?:名称)?|收款人|付款方|付款人|交易对方|对方户名|收款单位|支付给|付款给|转账给|来自)\s*:?\s*""",
)
private val payTo = Regex("""^(?:已)?向\s*(.+?)\s*(?:付款|支付|转账)(?:成功)?$""")
private val noise = Regex(
    "完成|返回|按钮|标题|成功|金额|付款方式|支付方式|支付安全|支付有保障|保障中|微信支付|支付宝|查看|详情|订单|" +
        "时间|备注|服务|更多|继续|关注|推荐|奖励|立即|提示|分享|加载|处理中|尾号|到账|退款至|¥|\\d元|^向$|^给$",
)
private val trimParty = Regex("""^[\s:•·*|>—-]+|[\s:>]+$""")

private fun String.cleanParty(): String? {
    val name = replace(trimParty, "").trim()
    if (name.length !in 1..64 || name.none(Char::isLetter) || name != redactedSnippet(name)) return null
    if (methodLabel.containsMatchIn(name) || promo.containsMatchIn(name) || noise.containsMatchIn(name)) return null
    if (actualLabel.containsMatchIn(name) || amountLabel.containsMatchIn(name) || name in setOf("元", "人民币", "CNY")) return null
    if (wallet.matches(name) || card.matches(name) || cardKind.containsMatchIn(name)) return null
    return name
}

private fun List<Line>.counterparty(heading: String): String? {
    val labeled = mutableSetOf<String>()
    val plain = mutableSetOf<String>()
    for ((index, line) in withIndex()) {
        if (methodLabel.containsMatchIn(line.key)) continue // 付款方式 must not match 付款方.
        val label = merchantLabel.find(line.text)
        val recipient = payTo.matchEntire(line.text)?.groupValues?.get(1)
        if (label != null || recipient != null) {
            val value = recipient ?: line.text.removePrefix(label!!.value).ifBlank { getOrNull(index + 1)?.text.orEmpty() }
            value.cleanParty()?.let(labeled::add)
        } else if (!line.clickable && !line.key.startsWith(heading)) {
            line.text.cleanParty()?.let(plain::add)
        }
    }
    return if (labeled.isEmpty()) plain.singleOrNull() else labeled.singleOrNull()
}
