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
private const val JD = "com.jingdong.app.mall"
private const val MEITUAN = "com.sankuai.meituan"
private const val TAKEOUT = "com.sankuai.meituan.takeoutnew"
private const val DOUYIN = "com.ss.android.ugc.aweme"

/** Used only for expenses with a definite receipt and no trustworthy counterparty. */
fun SourceType.fallbackMerchant(): String? = when (this) {
    SourceType.WECHAT_ACCESSIBILITY -> "微信消费"
    SourceType.ALIPAY_ACCESSIBILITY -> "支付宝消费"
    SourceType.JD_ACCESSIBILITY -> "京东消费"
    SourceType.MEITUAN_ACCESSIBILITY -> "美团消费"
    SourceType.DOUYIN_ACCESSIBILITY -> "抖音消费"
    else -> null
}

private fun ScreenSnapshot.source(): SourceType? = when (packageName) {
    WECHAT -> SourceType.WECHAT_ACCESSIBILITY
    ALIPAY -> SourceType.ALIPAY_ACCESSIBILITY
    JD -> SourceType.JD_ACCESSIBILITY
    MEITUAN, TAKEOUT -> SourceType.MEITUAN_ACCESSIBILITY
    DOUYIN -> SourceType.DOUYIN_ACCESSIBILITY
    else -> null
}

private fun ScreenSnapshot.parseFor(expected: SourceType): ParsedTransactionDraft? =
    if (source() == expected) diagnoseReceipt().draft else null

class WeChatAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        snapshot.parseFor(SourceType.WECHAT_ACCESSIBILITY)
}

class AlipayAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        snapshot.parseFor(SourceType.ALIPAY_ACCESSIBILITY)
}

class JdAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        snapshot.parseFor(SourceType.JD_ACCESSIBILITY)
}

class MeituanAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        snapshot.parseFor(SourceType.MEITUAN_ACCESSIBILITY)
}

class DouyinAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? =
        snapshot.parseFor(SourceType.DOUYIN_ACCESSIBILITY)
}

class CompositeAccessibilityParser : AccessibilityScreenParser {
    override fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft? = snapshot.diagnoseReceipt().draft
}

private val excludedWindow = Regex(
    "(?:Bill|Trade|Order|Transaction|Transfer)Detail|ChattingUI|ConversationActivity|BillList",
    RegexOption.IGNORE_CASE,
)
private val history = Regex(
    "账单详情|查看账单|历史账单|账单记录|交易详情|订单详情|转账详情|交易记录|收支明细|我的订单|订单列表|历史订单|全部订单|订单记录|" +
        "交易单号|交易订单号|商户单号|商户订单号|商家订单号|对此(?:订单|交易|账单)有疑问|电子凭证",
)
private val unsafeState = Regex(
    "(?:支付|付款|扣款|交易|退款|转账|收款|购买|出券)(?:已?取消|失败|处理中|被拒|已?关闭|已?撤销|[未不]成功)|" +
        "未支付|未完成|未实际扣款|待(?:买家|用户|对方)?(?:付款|支付)|已(?:全额|部分)?退款|" +
        "支付中(?!国)|付款中(?!国)|退款中(?!国)|转账中(?!国)|等待收款|余额不足|支付密码|验证码|" +
        "待支付|去支付|去付款|立即支付|支付超时|取消订单|货到付款|等待支付|未付款|下单失败|已取消|未扣款",
)
private val completion = Regex("""(?:完成|我?知道了|返回(?:商家|美团|京东|抖音|商户|应用))(?:\(?(?:按钮|\d+s)\)?)?""")
private val outcomes = mapOf(
    EntryType.EXPENSE to Regex("^(?:微信|支付宝)?(?:支付|付款)成功"),
    EntryType.REFUND to Regex("^(?:退款成功|退款已?到账|退款已退回|退钱成功)"),
    EntryType.INCOME to Regex("^(?:收款成功|收钱成功|收款已?到账|已收款)"),
    EntryType.TRANSFER to Regex("^(?:转账|提现|转入|转出|还款|充值)成功"),
)
private val headingSuffix = Regex(
    """(?:标题|:?(?:(?:实际支付|实付|付款|支付)(?:金额)?:?)?[+−-]?(?:¥|人民币|CNY)?[+−-]?\d[\d,.]{0,30}元?(?:[(]?(?:已优惠|已立减|原价|已省|含优惠|优惠金额|已减免).*)?)?""",
)
private val spaces = Regex("""[\s\p{Z}]+""")
private val invisible = Regex("""\p{Cf}""")
// A content description may announce several fields together. Keep thousands separators.
private val separator = Regex(
    """[\n\r\t;|、。]|(?<!\d),|,(?!\d)|\s+(?=(?:完成|我?知道了|返回(?:商家|美团|京东|抖音|商户|应用)|去使用|查看券码)$|""" +
        """(?:商户|商家|收款方|付款方|付款方式|支付方式|实付金额|实付|店铺|门店|商品名称|商品名|商品):)""",
)

private data class Line(val text: String, val clickable: Boolean) {
    val key = text.replace(" ", "").trim(':')
}

private fun ScreenSnapshot.lines(): List<Line>? {
    // Reject oversized snapshots rather than silently dropping a potential history marker.
    if (nodes.size > 2_048) return null
    val result = mutableListOf<Line>()
    var totalChars = 0
    for (node in nodes) {
        for (raw in listOfNotNull(node.text, node.contentDescription).distinct()) {
            totalChars += raw.length
            if (raw.length > 4_096 || totalChars > 256 * 1024) return null
            val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(invisible, "")
            for (segment in text.split(separator)) {
                val line = Line(segment.trim().replace(spaces, " "), node.isClickable)
                if (line.key.isNotEmpty() && result.lastOrNull()?.key != line.key) result += line
                if (result.size > 4_096) return null
            }
        }
    }
    return result
}

private val shoppingWindow = Regex(
    "ProductDetail|GoodsDetail|SkuDetail|ShopCart|ShoppingCart|OrderList|OrderHistory|LiveRoom|LivePlay|LiveAudience",
    RegexOption.IGNORE_CASE,
)
private val shoppingVeto = Regex(
    "商品详情|商品评价|购物车|直播间|直播中|直播价|立即购买|加入购物袋|立即抢购|退款成功|退款到账",
)
private val shopHeadings = mapOf(
    SourceType.JD_ACCESSIBILITY to Regex("^(?:订单支付成功|京东支付成功|支付成功|付款成功)"),
    SourceType.MEITUAN_ACCESSIBILITY to Regex("^(?:支付成功|美团支付成功|付款成功|购买成功|支付完成|出券成功|已支付|下单成功)"),
    SourceType.DOUYIN_ACCESSIBILITY to Regex("^(?:支付成功|抖音支付成功|付款成功)"),
)
private val orderLink = Regex("""查看(?:订单详情|我的订单)(?:按钮|[>›])?""")
private val resultActions = Regex(
    "(?:查看订单|返回首页|返回商家|返回店铺|继续购物|查看配送进度|返回商城|查看团购券|去使用|立即使用|查看券码|去核销|查看团购)(?:按钮)?",
)
private val retailerMethod = Regex("京东支付|京东白条|白条|美团支付|美团月付|抖音支付|抖音月付|月付|云闪付|银行卡支付|极速支付|美团极速支付|银行卡极速支付")
private val retailerPrefix = Regex("""^(?:京东支付|美团极速支付|银行卡极速支付|极速支付|美团支付|抖音支付|云闪付)[:·/—-]*""")
private const val WALLET_WRAPPER = """(?:(?:京东支付|美团极速支付|银行卡极速支付|极速支付|美团支付|抖音支付|第三方支付|第三方平台)[(:·/—-]*)?"""
private val externalWallet = Regex(
    """^$WALLET_WRAPPER(?:微信(?:支付|钱包)?|支付宝(?:支付)?|WeChatPay|Alipay)(?:$|[():·/—-]|余额|零钱|花呗|信用卡|银行卡|储蓄卡)""",
    RegexOption.IGNORE_CASE,
)
private val explicitWallet = Regex(
    """(?:支付方式|付款方式|支付渠道|付款渠道|支付工具|扣款方式|扣款账户|付款账户|使用|通过):?$WALLET_WRAPPER(?:微信|支付宝|WeChatPay|Alipay)""",
    RegexOption.IGNORE_CASE,
)
private val recommendations = Regex("^(?:猜你喜欢|为你推荐|为您推荐|推荐商品|更多好物|你可能还喜欢|附近推荐|热销推荐)")

private data class Heading(val index: Int, val title: String, val type: EntryType)

private fun List<Line>.headings(source: SourceType): List<Heading> {
    val shop = shopHeadings[source]
    val patterns = if (shop != null) mapOf(EntryType.EXPENSE to shop) else outcomes
    return mapIndexedNotNull { index, line ->
        patterns.firstNotNullOfOrNull { (type, pattern) ->
            val title = pattern.find(line.key)?.value ?: return@firstNotNullOfOrNull null
            if (headingSuffix.matches(line.key.removePrefix(title))) Heading(index, title, type) else null
        }
    }
}

/** Diagnostics and production share every gate. Reasons never echo text from the screen. */
internal fun ScreenSnapshot.diagnoseReceipt(): ParseDiagnostic {
    fun reject(reason: String, heading: String? = null, fen: Long? = null) =
        ParseDiagnostic(null, reason, heading, fen, null, nodes.size)

    val source = source() ?: return reject("不支持的应用")
    val shopping = source.isMerchantCapture()
    val window = windowClassName.orEmpty()
    if (capturedAtEpochMs !in 0..253402300799999L) return reject("采集时间无效")
    if (excludedWindow.containsMatchIn(window) || (shopping && shoppingWindow.containsMatchIn(window))) {
        return reject("历史记录、聊天或商品窗口")
    }
    val frame = lines() ?: return reject("节点数量或文本长度超限")
    if (frame.isEmpty()) return reject("无可读节点")
    // Never take a title, price, button or payment method from the recommendation feed.
    val receipt = frame.takeWhile { !recommendations.containsMatchIn(it.key) }
    val headings = receipt.headings(source)
    val primary = headings.firstOrNull { it.title != "已支付" && it.title != "下单成功" } ?: headings.firstOrNull()
    val title = primary?.title
    // Only a self-contained link BELOW the success heading is navigation. A real order
    // title (even split across nodes) or historical window always takes precedence.
    val region = if (shopping) receipt else frame
    val combined = buildString {
        region.forEachIndexed { index, line ->
            if (primary != null && index > primary.index && orderLink.matches(line.key)) append('|')
            else append(line.key)
        }
    }
    if (history.containsMatchIn(combined)) return reject("历史账单或订单详情", title)
    if (unsafeState.containsMatchIn(combined)) return reject("未付款、交易异常或验证页面", title)
    if (shopping && shoppingVeto.containsMatchIn(combined)) return reject("商品、购物车、直播或退款页面", title)
    if (primary == null) return reject("未找到实时成功标题")
    if (headings.any { it.type != primary.type }) return reject("存在冲突的交易方向", primary.title)
    if (shopping && (explicitWallet.containsMatchIn(combined) || receipt.any { externalWallet.containsMatchIn(it.key) })) {
        return reject("商户页明确使用微信或支付宝，交由钱包记录", primary.title)
    }
    val paid = receipt.paidAmount(primary, shopping)
    val amount = paid.fen ?: return reject(paid.reason, primary.title)
    if (amount == 0L) return reject("零元小票不自动入账", primary.title, amount)
    val method = receipt.paymentMethod(shopping)
    val hasAction = receipt.any {
        completion.matches(it.key) || (shopping && (resultActions.matches(it.key) || orderLink.matches(it.key)))
    }
    if (primary.type != EntryType.EXPENSE && !hasAction) {
        return reject("非消费交易缺少完成按钮", primary.title, amount)
    }
    if (primary.title == "下单成功" && !paid.paymentLabel && method == null) {
        return reject("仅下单，缺少实付证据", primary.title, amount)
    }
    // A status badge in an order list is weaker than a live success title.
    if (primary.title == "已支付" && !hasAction && method == null && !paid.paymentLabel) {
        return reject("仅有已支付状态，缺少回执证据", primary.title, amount)
    }
    val parties = receipt.parties(primary, paid.index)
    if (parties.conflict) return reject("存在多个不同的明确收款方", primary.title, amount)
    val merchant = parties.name ?: source.fallbackMerchant()?.takeIf { primary.type == EntryType.EXPENSE }
        ?: return reject("非消费交易缺少交易对方", primary.title, amount)
    val draft = ParsedTransactionDraft(
        type = primary.type, originalAmountMinor = amount, currency = CurrencyCode.CNY,
        explicitCnyFen = amount, merchant = merchant, paymentChannel = method,
        occurredAtEpochMs = capturedAtEpochMs, sourceType = source,
        fingerprint = stableFingerprint(
            source.name, primary.type.name, amount.toString(), normalizeName(merchant), capturedAtEpochMs.toString(),
        ),
        rawSnippet = redactedSnippet(primary.title + " " + Money(amount).toDisplayString()),
        note = parties.product?.takeUnless { it == merchant }.orEmpty(),
    )
    val reason = if (parties.name == null) "已识别实付，使用平台默认商户" else "已识别交易回执"
    return ParseDiagnostic(draft, reason, primary.title, amount, merchant, nodes.size)
}

private val actualLabel = Regex("(?:本次|订单|本单|合计)?(?:实际支付|实际付款|实际扣款|实付款?|实扣|实收|实际到账)(?:金额)?")
private val amountLabel = Regex("^(?:支付金额|付款金额|交易金额|退款金额|转账金额|收款金额|到账金额|扣款金额|本次支付|本次付款|已支付|金额)")
private val promo = Regex("评分|已售|优惠|立减|已减|原价|原金额|订单金额|应付|券|红包|抵扣|满减|满\\d|省钱|已省|节省|可省|立省|返现|积分|广告|开通|领取|最高|折扣|手续费|余额|补贴|秒杀|到手价|推荐价|会员价|特价|拼团价|市场价")
private val standalone = Regex("""[+−-]?(?:¥|人民币|CNY)?[+−-]?(\d[\d,.]{0,30})(?:元)?""")
private val currencyOnly = Regex("""[+−-]?(?:¥|人民币|CNY)""")
private val fractionalPart = Regex("""\.\d{1,2}元?""")
private val promoTail = Regex("""[(]?(?:已优惠|已立减|原价|已省|含优惠|优惠金额|已减免).*$""")
private val debitLabels = setOf("已支付", "支付金额", "付款金额", "扣款金额")

private data class PaidAmount(
    val fen: Long?, val index: Int, val paymentLabel: Boolean, val reason: String,
)

/** A conflicting top-ranked amount is unsafe. Never fall back to an original price on a bad 实付. */
private fun List<Line>.paidAmount(heading: Heading, shopping: Boolean): PaidAmount {
    var highest = 0
    var anchor = -1
    var paymentLabel = false
    val candidates = mutableSetOf<Long?>()
    for ((index, line) in withIndex()) {
        val text = line.key.removePrefix(heading.title).trim(':')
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
            // A bare decimal far from the heading may be a rating. A currency symbol or unit
            // can identify a monetary line even after several service and product nodes.
            if (shopping && kotlin.math.abs(index - heading.index) > 3 &&
                '¥' !in value && !value.endsWith("元") && !value.startsWith("人民币") && !value.startsWith("CNY")
            ) continue
            if (index != heading.index && previous != heading.title && previous != "出券成功" &&
                promo.containsMatchIn(previous)
            ) continue
            if (currencyOnly.matches(previous) || fractionalPart.matches(value)) continue
        }
        var cursor = index
        if (value.isEmpty()) value = getOrNull(++cursor)?.key.orEmpty()
        if (currencyOnly.matches(value)) value += getOrNull(++cursor)?.key.orEmpty()
        val next = getOrNull(cursor + 1)?.key.orEmpty()
        if (fractionalPart.matches(next)) value += next
        value = value.replace(promoTail, "")
        val number = standalone.matchEntire(value)?.groupValues?.get(1)
        // A standalone status badge can follow the total, before a non-numeric action.
        // It must not erase that total or reinterpret the next node as a malformed payment.
        if (text == "已支付" && number == null && value.none(Char::isDigit)) continue
        // An unlabeled integer might be a coupon code, card suffix or countdown.
        if (rank == 1 && (number == null || (number == value && '.' !in value && next != "元"))) continue
        if (rank > highest) {
            candidates.clear()
            highest = rank
            anchor = cursor
            paymentLabel = actual != null || label?.value in debitLabels
        }
        candidates += number?.let {
            try {
                Money.fromDecimalString(it).amountMinor
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
        }
    }
    val reason = when {
        candidates.isEmpty() -> "未找到实付金额"
        candidates.size > 1 -> "存在多个不同的实付金额"
        null in candidates -> "实付金额格式无效"
        else -> ""
    }
    return PaidAmount(candidates.singleOrNull(), anchor, paymentLabel, reason)
}

private val methodLabel = Regex("^(?:付款方式|支付方式|支付渠道|付款渠道|支付工具|扣款方式|扣款账户|付款账户|收款方式|收款账户|入账账户|退款方式|退款至|付款银行):?")
private val wallet = Regex("(?:微信零钱通?|零钱通?|花呗|余额宝|支付宝余额|余额|亲属卡|信用购)")
private val card = Regex(
    """^((?:[\p{L}]{0,12}(?:银行|信用社|农商行)(?:储蓄卡|信用卡|借记卡|贷记卡|卡)?|银行卡|信用卡|储蓄卡|借记卡))""" +
        """(?:\(?(?:卡号|尾号|尾数)?[:：]?[\d*xX·-]{0,25}(\d{4})\)?)?$""",
)
private val cardKind = Regex("^(?:储蓄卡|信用卡|借记卡|贷记卡)")
private val cardTail = Regex("""\(?(?:尾号|尾数)?[:：]?[*xX·-]*(?:\d{4})\)?""")

private fun List<Line>.paymentMethod(merchantPage: Boolean = false): String? {
    var fallback: String? = null
    for ((index, line) in withIndex()) {
        val label = methodLabel.find(line.key)
        var cursor = index
        var value = line.key.removePrefix(label?.value.orEmpty())
        if (value.isEmpty()) value = getOrNull(++cursor)?.key ?: continue
        if (merchantPage) {
            if (retailerMethod.matches(value)) {
                if (fallback == null) fallback = value
                continue
            }
            value = value.replaceFirst(retailerPrefix, "").removeSurrounding("(", ")").removeSuffix("支付")
        }
        val next = getOrNull(cursor + 1)?.key.orEmpty()
        if (value.endsWith("银行") && cardKind.containsMatchIn(next)) {
            value += next
            cursor++
        }
        val nextPart = getOrNull(cursor + 1)?.key.orEmpty()
        val tail = if (nextPart == "尾号" || nextPart == "尾数") {
            nextPart + getOrNull(cursor + 2)?.key.orEmpty()
        } else nextPart
        if (cardTail.matches(tail)) value += tail
        val bank = card.matchEntire(value)
        val method = when {
            wallet.matches(value) -> value
            bank != null -> bank.groupValues[1] + (bank.groups[2]?.let { "(${it.value})" } ?: "")
            else -> continue
        }
        if (label != null || (merchantPage && bank != null)) return method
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
private val shopLabel = Regex("""^(?:店铺|门店|店家|餐厅|商店)(?:名称|名)?\s*:?\s*""")
private val productLabel = Regex("""^(?:商品(?:名称|名|信息|描述)?|套餐(?:名称|名)?|团购项目|订单商品|购买商品)\s*:?\s*""")
private val personalField = Regex(
    "(?:联系人|收件人|收货人|姓名|手机号|电话|配送地址|收货地址|地址|账号|身份证|邮箱|用户昵称|订单号|券码|券号|取餐号|备注)",
)
private val receiptNoise = Regex(
    "再来一单|配送|收货|地址|电话|手机号|发票|客服|已支付|支付渠道|支付工具|支付中|收银台|安全保护|" +
        "券码|券号|核销|随时退|过期退|未消费退|免预约|无需预约|有效期|有效至|截止|可用|可退|适用|可使用|" +
        "去使用|已售|抢购|领券|已购|优惠|倒计时|自动跳转|正在跳转|跳转中|到账|我的钱包|极速支付|知道了|" +
        "自动关闭|无需操作|详见|请勿|密码|取餐号|联系人|收件人|买家|用户昵称|账号|身份证|邮箱|^按钮$|" +
        "使用须知|使用规则|请稍候|支付结果|稍后返回|已发放|共\\d+(?:张|份|件)|数量|支付凭证|付款凭证",
)
private val likelyShop = Regex("店|餐厅|面馆|饭馆|咖啡|茶饮|茶馆|超市|商场|影院|火锅|烧烤|小吃|便利|书屋|药房|有限公司")
private val likelyProduct = Regex("套餐|双人|单人|代金|团购|人份|规格|仅限")
private val currencyNames = setOf("元", "人民币", "CNY", "银行卡", "微信", "美团", "抖音", "京东")

private fun String.cleanParty(): String? {
    val name = replace(trimParty, "").trim()
    if (name.length !in 1..64 || name.none(Char::isLetter) || name != redactedSnippet(name)) return null
    val key = name.replace(" ", "")
    if (key in currencyNames || completion.matches(key) || resultActions.matches(key) || retailerMethod.matches(key)) return null
    if (methodLabel.containsMatchIn(key) || promo.containsMatchIn(key) || noise.containsMatchIn(key) ||
        receiptNoise.containsMatchIn(key) || actualLabel.containsMatchIn(key) || amountLabel.containsMatchIn(key)
    ) return null
    if (wallet.matches(key) || card.matches(key) || cardKind.containsMatchIn(key)) return null
    return name
}

private data class Parties(val name: String?, val product: String?, val conflict: Boolean)

/** Preserve explicit shops over products. Only rank nearby safe text if both labels are absent. */
private fun List<Line>.parties(heading: Heading, amountIndex: Int): Parties {
    val shops = linkedMapOf<String, String>()
    var product: String? = null
    var nearest: String? = null
    var bestScore = Int.MIN_VALUE
    for ((index, line) in withIndex()) {
        if (line.key.startsWith(heading.title) || methodLabel.containsMatchIn(line.key)) continue
        val item = productLabel.find(line.text)
        val label = item ?: merchantLabel.find(line.text) ?: shopLabel.find(line.text)
        val recipient = payTo.matchEntire(line.text)?.groupValues?.get(1)
        if (label != null || recipient != null) {
            val value = recipient ?: line.text.removePrefix(requireNotNull(label).value)
                .ifBlank { getOrNull(index + 1)?.text.orEmpty() }
            val name = value.cleanParty() ?: continue
            if (item == null) shops.putIfAbsent(normalizeName(name), name)
            else if (product == null) product = name
            continue
        }
        // A private label and its value frequently occupy different nodes.
        if (line.clickable || index == amountIndex || personalField.matches(getOrNull(index - 1)?.key.orEmpty())) continue
        val distance = minOf(kotlin.math.abs(index - heading.index), kotlin.math.abs(index - amountIndex))
        if (distance > 8) continue
        val name = line.text.cleanParty() ?: continue
        val score = when {
            likelyProduct.containsMatchIn(name) -> -10
            likelyShop.containsMatchIn(name) -> 10
            else -> 0
        } - distance
        if (score > bestScore) {
            nearest = name
            bestScore = score
        }
    }
    return Parties(shops.values.firstOrNull() ?: product ?: nearest, product, shops.size > 1)
}
