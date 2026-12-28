package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.FxConverter
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.SourceType
import java.text.Normalizer

/**
 * Parses a single reassembled, user-authorized bank alert, without retaining the body.
 * Supply the message's stable timestamp, not the time at which a retry is run. Sender
 * names and signatures are classification hints, not proof of authenticity.
 *
 * Foreign prices without a quoted CNY settlement are left for the repository's FX provider.
 */
class DefaultOverseasSmsParser : OverseasSmsParser {
    override fun parse(sender: String, body: String, receivedAtEpochMs: Long): ParsedTransactionDraft? {
        if (sender.length !in 1..80 || body.length !in 1..4096 || receivedAtEpochMs !in 0..253402300799999L) return null
        val message = normalized(body)
        val origin = normalized(sender).removePrefix("+86").removePrefix("0086").trim().uppercase()
        val digits = origin.filter(Char::isDigit)
        if (origin.isEmpty() || message.length > 4096 ||
            (digits.length >= 10 && !bankShortCode.matches(digits)) ||
            credential.containsMatchIn(message) || exclude.containsMatchIn(message)
        ) return null
        val bank = SmsBanks.identify(origin, message)
        // Customer-service instructions are neither refund events nor merchant names.
        val text = refundHelp.find(message)?.let { message.substring(0, it.range.first) } ?: message
        val tail = cardTail.find(text)?.groupValues?.get(1)
        if (bank == null && !isGenericBankAlert(origin, text, tail)) return null

        val refund = refundEvent.find(text)
        val event = refund ?: spendEvent.find(text) ?: return null
        val type = if (refund != null) EntryType.REFUND else EntryType.EXPENSE
        val amount = SmsAmounts.foreign(text, event.range) ?: return null
        val settled = SmsAmounts.cnyQuote(text) ?: return null
        val money = amount.money
        try {
            if (settled.fen != null) FxConverter.fromSettlement(money, settled.fen)
            else FxConverter.toCnyFen(money)
        } catch (_: ArithmeticException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val party = merchant(text, event.range, amount.range)
        val name = party ?: if (refund != null) "境外退款" else "境外消费"
        val channel = (bank ?: "境外银行卡") + (tail?.let { "(尾号$it)" } ?: "")
        val label = if (refund != null) "退款" else "消费"
        return ParsedTransactionDraft(
            type = type,
            originalAmountMinor = amount.money.amountMinor,
            currency = amount.money.currency,
            explicitCnyFen = settled.fen,
            merchant = name,
            paymentChannel = channel,
            occurredAtEpochMs = receivedAtEpochMs,
            sourceType = SourceType.BANK_SMS_OVERSEAS,
            fingerprint = stableFingerprint("bank-sms", origin, receivedAtEpochMs.toString(), message),
            // The preview never includes the raw sender, full card number, balance or free-form footer.
            rawSnippet = redactedSnippet("$channel · $label ${amount.money.toDisplayString()} · $name"),
            confidence = if (party == null || bank == null) 0.75f else 0.95f,
        )
    }

    private fun normalized(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .replace(invisible, "").replace(space, " ").trim()

    private fun isGenericBankAlert(sender: String, text: String, tail: String?): Boolean {
        if (bankName.containsMatchIn(sender)) return true
        return (bankShortCode.matches(sender) || bankName.containsMatchIn(text)) &&
            (tail != null || cardWord.containsMatchIn(text))
    }

    private fun merchant(text: String, event: IntRange, amount: IntRange): String? {
        // Mask only the matched amount. This also terminates a merchant field before a bare price.
        val fields = text.replaceRange(amount, ",")
        for (regex in merchantFields) {
            for (match in regex.findAll(fields)) {
                val candidate = cleanMerchant(match.groupValues[1])
                if (candidate != null) return candidate
            }
        }
        // Some issuers put a bare merchant between the event and the currency.
        if (amount.first > event.last) {
            val between = text.substring(event.last + 1, amount.first)
                .replace(eventPrefix, "")
            cleanMerchant(between)?.let { return it }
        }
        return null
    }

    private fun cleanMerchant(value: String): String? {
        val candidate = value.split(fieldEnd, 2).first().trim { it.isWhitespace() || it in ":,.;[]()【】<>《》\"'，。" }
        if (candidate.length !in 2..80 || candidate.none(Char::isLetter) ||
            nonMerchant.containsMatchIn(candidate) || sensitive.containsMatchIn(candidate)
        ) return null
        return candidate
    }

    private companion object {
        val invisible = Regex("""\p{Cf}""")
        val space = Regex("""[\s\p{Z}]+""")
        val credential = Regex(
            """验\s*证\s*码|校\s*验\s*码|动态\s*码|一次性密码|\botp(?=\d|\b)|\b(?:validation|confirmation|authori[sz]ation|use|enter|access)\s+code\b""",
            RegexOption.IGNORE_CASE,
        )
        val refundHelp = Regex(
            """(?:如需|如有|若需|若要|有关)(?:办理|申请)?(?:退款|退货)|\b(?:for (?:a )?refund|refund policy)\b""",
            RegexOption.IGNORE_CASE,
        )
        val bankShortCode = Regex("""(?:95\d{3,8}|106\d{3,17})""")
        val bankName = Regex("""银行|bank|card alerts?""", RegexOption.IGNORE_CASE)
        val cardWord = Regex("""信用卡|借记卡|银行卡|尾号|卡号|\b(?:card|visa|mastercard)\b""", RegexOption.IGNORE_CASE)
        val cardTail = Regex(
            """(?:尾号|尾数|末四位|末4位|末尾|卡号|信用卡|借记卡|银行卡|尾码|卡片|卡|ending(?:\s+in)?|last\s*4|card|visa|mastercard|[*x]{2,})""" +
                """\s*(?:为|是|[:#])?\s*[(\[]?[\s*X·-]*(\d{4})(?!\d|年|[./:]\d)""",
            RegexOption.IGNORE_CASE,
        )
        // Reject sensitive, promotional, provisional and unsuccessful messages before inspecting prices.
        val exclude = Regex(
            """验证码|校验码|确认码|授权码|动态(?:口令|码|密码)|安全码|密码|登录|登陆|口令|账单(?:已出|日|生成|出账|通知|金额|汇总)|本期账单|对账单|出账|还款|调额|提额|额度(?:调整|提升|变更|不足)|""" +
            """拒绝|被拒|拒付|未获批准|已取消|已作废|已关闭|交易取消|拟消费|请核实|未通过|未成功|未完成|失败|不成功|余额不足|资金不足|无效交易|未扣款|超限|受限|冻结|拦截|正在|申请|待确认|待处理|处理中|已受理|预计|预授权|拟于|即将|将于|尝试|请确认|""" +
                """优惠|立减|返现|返利|限时|活动|营销|推广|退订|点击|抽奖|消费满|满\s*(?:[A-Z$¥]{0,4}\s*)?\d+.*(?:减|送|享|返)|送积分|即可|有机会|赢取|奖励|广告|""" +
                """取款|取现|转账|汇款|换汇|购汇|结汇|手续费扣款|""" +
                """\b(?:otp|passcode|password|pin|verification|security code|one[- ]time|log[ -]?in|sign[ -]?in|statement|repayment|payment due|payment received|credit limit (?:increase|change)|""" +
                """failed|unsuccessful|cancelled|canceled|awaiting approval|declined|denied|rejected|insufficient|invalid|blocked|not (?:completed|approved|processed|successful|authori[sz]ed)|pending|attempt(?:ed)?|pre[- ]?authori[sz]\w*|""" +
                """offer|promotion|cashback|discount|reward[s]?|withdrawal|transfer|unsubscribe)\b""",
            RegexOption.IGNORE_CASE,
        )
        val refundEvent = Regex(
            """退款|退货|退回|退还|退账|消费撤销|交易撤销|撤销(?:消费|交易)|冲正|\b(?:refund(?:ed)?|revers(?:al|ed)|chargeback)\b""",
            RegexOption.IGNORE_CASE,
        )
        val spendEvent = Regex(
            """消费|支付|支出|扣款|扣账|扣费|刷卡|境外交易|跨境交易|外币交易|交易成功|""" +
                """\b(?:purchased?|spent|paid|charged?|debited|payment|transaction(?:\s+(?:approved|successful))?|used\s+(?:at|for))\b""",
            RegexOption.IGNORE_CASE,
        )
        val merchantFields = listOf(
            """(?:商户(?:名称|名|信息)?|商家|收款方|交易对方|交易地点|商店|merchant(?: name)?)\s*(?:为|是|[:=])?\s*([^,;。!！【】\n]{2,90})""",
            """(?:在|于)([^,;。!！【】]{2,80}?)(?:(?:进行|发生|完成)了?(?:一笔)?)?(?:境外|跨境|网上|线上|POS|刷卡|成功)?(?:消费|支付|退款|退货|扣款|支出)""",
            """\b(?:at|from|to)\s+([^,;。!！【】\n]{2,90})""",
            """(?:消费|退款|支出|支付)\s*[(【\[]([^)\]】]{2,80})[)\]】]""",
        ).map { Regex(it, RegexOption.IGNORE_CASE) }
        val fieldEnd = Regex(
            """(?:交易金额|交易时间|付款金额|本次|金额|消费|支付|退款|退货|退还|撤销|支出|扣款|成功|可用|余[额款]|折合|人民币|卡号|账户|信用卡|编号|订单|流水号|""" +
                """\s+(?:on|via|using|with|for|card|was|has|is|amount|balance|available|ref|dated|at\s+\d)\b)""",
            RegexOption.IGNORE_CASE,
        )
        val eventPrefix = Regex("""^(?:\s|[:,()【】]|成功|一笔|金额|了|商户|在|于|境外|跨境|POS|of\b|at\b|to\b){1,32}""", RegexOption.IGNORE_CASE)
        val nonMerchant = Regex(
            """\d{1,4}月|[0-9]:[0-9]|^编号|^地点|^尾号|^境外$|^跨境$|^网上$|^线上$|^POS$|^为$|^一笔|^(?:your|you|the|a|this|of|on|in|at|for|amount|debit|credit|approved|successful|USD|JPY)\b""",
            RegexOption.IGNORE_CASE,
        )
        val sensitive = Regex("""(?:\d[ -]?){6}|@|https?://""", RegexOption.IGNORE_CASE)
    }
}

/** Classify by exact short code, carrier port suffix or signed bank name. Never retain a sender number. */
private object SmsBanks {
    private data class Issuer(val name: String, val code: String, val aliases: Regex)

    private val issuers = listOf(
        Issuer("招商银行", "95555", Regex("""招商银行|招行|招商信用卡|China Merchants Bank|\bCMB\b""", RegexOption.IGNORE_CASE)),
        Issuer("工商银行", "95588", Regex("""工商银行|工行|工银|ICBC""", RegexOption.IGNORE_CASE)),
        Issuer("建设银行", "95533", Regex("""建设银行|建行|龙卡信用卡|China Construction Bank|\bCCB\b""", RegexOption.IGNORE_CASE)),
        Issuer("农业银行", "95599", Regex("""农业银行|农行|农银|Agricultural Bank of China|\bABC\b""", RegexOption.IGNORE_CASE)),
        Issuer("中国银行", "95566", Regex("""中国银行|中行|中银信用卡|Bank of China|\bBOC\b""", RegexOption.IGNORE_CASE)),
        Issuer("交通银行", "95559", Regex("""交通银行|交行|交银|Bank of Communications|BOCOM""", RegexOption.IGNORE_CASE)),
        Issuer("中信银行", "95558", Regex("""中信银行|中信信用卡|CITIC""", RegexOption.IGNORE_CASE)),
        Issuer("浦发银行", "95528", Regex("""浦发|浦东发展银行|SPDB""", RegexOption.IGNORE_CASE)),
        Issuer("广发银行", "95508", Regex("""广发|China Guangfa Bank|\bCGB\b""", RegexOption.IGNORE_CASE)),
        Issuer("兴业银行", "95561", Regex("""兴业银行|兴业信用卡|Industrial Bank|\bCIB\b""", RegexOption.IGNORE_CASE)),
        Issuer("光大银行", "95595", Regex("""光大银行|光大信用卡|China Everbright Bank|\bCEB\b""", RegexOption.IGNORE_CASE)),
        Issuer("平安银行", "95511", Regex("""平安银行|平安信用卡|Ping An Bank""", RegexOption.IGNORE_CASE)),
        Issuer("汇丰中国", "95366", Regex("""汇丰|HSBC""", RegexOption.IGNORE_CASE)),
    )

    fun identify(sender: String, text: String): String? {
        val code = if (sender.startsWith("106") && sender.all(Char::isDigit)) sender.takeLast(5) else sender
        return issuers.firstOrNull { it.code.isNotEmpty() && it.code == code }?.name
            ?: issuers.firstOrNull { it.aliases.containsMatchIn(sender) }?.name
            ?: issuers.firstOrNull { it.aliases.containsMatchIn(text) }?.name
    }
}
