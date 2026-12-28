package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.SourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Synthetic fixtures only. No personal messages or credentials. */
class OverseasSmsTest {
    private val parser: OverseasSmsParser = DefaultOverseasSmsParser()
    private val timestamp = 1_735_804_800_000L

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "95555|招商银行|1024|USD|1299|APPLE.COM/BILL|您尾号1024信用卡12月04日16:22在APPLE.COM/BILL消费美元12.99，折合人民币94.12元。可用额度人民币3,000元。",
            "95566|中国银行|2086|JPY|12800|AMAZON JP|尊敬的客户，您的信用卡(2086)于12月07日境外消费12,800日元，商户名称：AMAZON JP。【中国银行】",
            "95588|工商银行|3056|HKD|123456|7-ELEVEN|您尾号为3056的卡12月10日21:06境外消费支出(7-ELEVEN)1,234.56港币，余额港币9,000.01元。",
            "106980095533|建设银行|4803|EUR|650|CARREFOUR|您尾号4803的龙卡信用卡在CARREFOUR消费€6.50，可用额度折合人民币300.00元。[建设银行]",
            "95599|农业银行|5167|GBP|1590|TESCO UK|您尾号5167账户于11月21日消费支出英镑15.90，交易地点:TESCO UK，余额1200元。",
            "95559|交通银行|6805|SGD|4200|FAIRPRICE|您末四位6805信用卡境外消费交易，新加坡元42，商户：FAIRPRICE。",
            "95558|中信银行|7930|AUD|1199|COLES|您尾号7930的信用卡在COLES刷卡消费AUD 11.99，剩余额度5,000元。",
            "95528|浦发银行|8336|CAD|12990|BEST BUY|您的卡片8336境外消费，加元129.90，商户名 BEST BUY，账户可用额度为3000元。",
            "95508|广发银行|9300|KRW|34100|LOTTE|广发信用卡尾号9300于03-10消费(LOTTE)韩元34,100。可用额度美元999.00。",
            "95561|兴业银行|0538|THB|3320|GRAB|您尾号0538信用卡于GRAB进行了一笔境外消费泰铢33.20，交易成功。",
            "95595|光大银行|1054|TWD|40000|台北车站|尾号1054的信用卡发生境外交易，商户名称：台北车站，金额：新台币400元。",
            "95511|平安银行|2503|MOP|7500|MACAU PASS|您的卡号末四位2503，境外支付75.00澳门元，收款方：MACAU PASS。",
            "HSBC|汇丰中国|3302|USD|888|MCDONALD'S|HSBC: Your card ending in 3302 was charged US$8.88 at MCDONALD'S on 12/24. Available balance USD1,000.00.",
        ],
    )
    fun bankFormats(
        sender: String,
        bank: String,
        tail: String,
        code: String,
        minor: Long,
        merchant: String,
        body: String,
    ) {
        val draft = requireNotNull(parser.parse(sender, body, timestamp)) { bank }
        assertEquals(EntryType.EXPENSE, draft.type)
        assertEquals(SourceType.BANK_SMS_OVERSEAS, draft.sourceType)
        assertEquals(timestamp, draft.occurredAtEpochMs)
        assertEquals("$bank(尾号$tail)", draft.paymentChannel)
        assertEquals(code, draft.currency.code)
        assertEquals(minor, draft.originalAmountMinor)
        assertEquals(merchant, draft.merchant)
        assertEquals(if (sender == "95555") 9412L else null, draft.explicitCnyFen)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "招商银行|招行|退货入账",
            "中国银行|中国银行|已退款",
            "工商银行|工行|消费撤销",
            "建设银行|建行|商户退还",
            "农业银行|农业银行|交易撤销",
            "交通银行|交通银行|撤销消费",
            "中信银行|中信银行|消费退款",
            "浦发银行|浦发银行|原路退回",
            "广发银行|广发银行|消费冲正",
            "兴业银行|兴业银行|退款到账",
            "光大银行|光大银行|退账",
            "平安银行|平安银行|入账退款",
            "汇丰中国|HSBC|Refunded",
        ],
    )
    fun refundsWithSignedIssuer(bank: String, signature: String, action: String) {
        val text = "【$signature】尾号0009  $action USD 42.25, 商户: STEAM GAMES。"
        val draft = requireNotNull(parser.parse("106100000", text, timestamp))
        assertEquals("$bank(尾号0009)", draft.paymentChannel)
        assertEquals(EntryType.REFUND, draft.type)
        assertEquals(4225L, draft.originalAmountMinor)
        assertEquals(CurrencyCode.USD, draft.currency)
        assertEquals("STEAM GAMES", draft.merchant)
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = [
            "$1,234.56|USD|123456",
            "ＵＳＤ１２．３４|USD|1234",
            "12.34 US dollars|USD|1234",
            "HK$75.20|HKD|7520",
            "JP¥12800|JPY|12800",
            "¥12,800日元|JPY|12800",
            "JPY ¥12,800|JPY|12800",
            "JPY12,800.00|JPY|12800",
            "12,800 Japanese yen|JPY|12800",
            "€1.12|EUR|112",
            "£9|GBP|900",
            "Singapore dollars 123.45|SGD|12345",
            "A$16.90|AUD|1690",
            "CA$1|CAD|100",
            "₩12,350|KRW|12350",
            "฿1.50|THB|150",
            "NT$1,234|TWD|123400",
            "MOP$99.00|MOP|9900",
        ],
    )
    fun denominationVariants(price: String, code: String, minor: Long) {
        val draft = requireNotNull(parser.parse("NewBank", "A purchase of $price at DELI", timestamp)) { price }
        assertEquals(code, draft.currency.code)
        assertEquals(minor, draft.originalAmountMinor)
        assertNull(draft.explicitCnyFen)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "动态密码123456，本次境外消费USD19.90，请勿泄露。",
            "短信验证​码881205，您正在进行消费USD1.00",
            "您的账号在异地登录，消费USD2.25",
            "本期账单USD43，境外消费折合人民币300元",
            "境外消费USD19.00，您的还款日为26号",
            "额度调整通知：境外消费上限USD1,000",
            "消费USD100立减USD9.99",
            "本月境外消费满USD50送200积分",
            "境外消费USD999.00失败，余额不足",
            "您的卡发生境外交易USD39.99被拒",
            "交易未成功，境外消费USD100.00",
            "您的消费USD99.9尚未完成",
            "消费退款USD100.00已受理，预计3日到账",
            "境外商户预授权消费USD50.00",
            "尾号7804消费人民币12.80元，余额为美元99.00",
            "境外消费20.00元，可用额度USD1,250.00",
            "国内支付¥1.25",
            "日本旅游返现，消费¥100",
            "您信用卡余额美元123.45",
            "用卡注意安全，谨防电信诈骗。",
            "您有一笔境外消费金额USD0.00",
            "消费金额USD12.345",
            "消费金额HKD12,34.56",
            "消费金额12,34.56HKD",
            "消费USD1.23.45",
            "消费JPY8.8",
            "消费USD123456789012345678901234567890",
            "消费USD17.00，折合人民币12.123元",
            "消费USD12.50，折合人民币金额未知",
            "消费USD5.00，消费EUR18.80",
            "Your card payment USD15.00 was declined",
            "Your OTP is 123456 for a USD 12.95 purchase",
            "You attempted a purchase of USD 1.12 at BOOKS",
            "Your card payment USD18.99 is pending",
            "Payment of $3.20 was unsuccessful",
            "Your payment due is USD12.00",
            "Your purchase of USD15 was not authorized.",
            "Your transaction for US$75.00 FAILED.",
            "Your credit card payment received: USD 15.00",
        ],
    )
    fun rejectsSensitiveDomesticAmbiguousOrUnsettledTexts(text: String) {
        assertNull(parser.parse("95555", text, timestamp), text)
    }

    @Test
    fun rejectsPersonalTextsAndOversizedInputs() {
        assertNull(parser.parse("13900000000", "在APPLE消费USD19.90", timestamp))
        assertNull(parser.parse("95566", "消费USD500" + "9".repeat(8_000), timestamp))
        assertNull(parser.parse("95566", "消费USD500", -1L))
    }

    @Test
    fun bankQuoteOverridesOfflineRate() {
        val text = "您在日本消费¥12,800，折合人民币613.29元。"
        val draft = requireNotNull(parser.parse("+8695566", text, timestamp))
        assertEquals(12_800L, draft.originalAmountMinor)
        assertEquals(CurrencyCode.JPY, draft.currency)
        assertEquals(61_329L, draft.explicitCnyFen)
        val result = draft.resolveFx()
        assertEquals(61_329L, result.amountCnyFen)
        assertEquals(47_913L, result.rateToCnyMicros)
        assertEquals("explicit-cny", result.rateSource)
    }

    @Test
    fun genericCardRefundAndEnglishConversion() {
        val text = "Refund of USD5.50 from OPEN STORE, card ending 0021, equivalent to CNY 39.60."
        val draft = requireNotNull(parser.parse("1061234567", text, timestamp))
        assertEquals(EntryType.REFUND, draft.type)
        assertEquals("OPEN STORE", draft.merchant)
        assertEquals("境外银行卡(尾号0021)", draft.paymentChannel)
        assertEquals(3960L, draft.explicitCnyFen)
    }

    @Test
    fun senderFingerprintAndMinimalSnippet() {
        val message = "卡号6222000012345678消费USD2.01，商户：APPLE.COM/BILL，余额人民币7200元。客服电话01012345678。"
        val draft = requireNotNull(parser.parse("95533", message, timestamp))
        assertEquals(draft, parser.parse("95533", message, timestamp))
        assertNotEquals(draft.fingerprint, parser.parse("95533", message, timestamp + 1)?.fingerprint)
        assertFalse(draft.toString().contains("62220000"))
        assertFalse(draft.toString().contains("7200元"))
        assertFalse(draft.toString().contains("01012345678"))
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "境外消费USD12.34，折合人民币1e3元", "境外消费USD12，折合人民币1 234.56元",
        "境外消费USD12，折合人民币120.50USD", "您的卡交易已取消，消费USD12.34",
        "您的银行卡境外交易USD12.34已作废", "尾号1234的信用卡尚未扣款，支付USD12.34",
        "支付USD5.00，短信验证 码 321654", "您的境外消费USD12，授权失败",
        "银行卡消费USD12，交易未获批准", "您的卡消费USD12，交易拒付",
        "您的卡拟消费USD12，请核实", "Card 1234 payment USD 15.99 was cancelled.",
        "Card 1234 payment USD 15.99 was canceled.", "Your card purchase USD 8.50 was not processed.",
        "Your payment USD 9 is awaiting approval.", "Use code 123456 to confirm a USD 19 purchase.",
        "Your validation code is 654321 for a payment of USD18.99.", "Your OTP123456 for card payment USD22",
        "USD 1,200.00 available balance. Your card purchase is complete.",
        "美元990.00为当前余额，您本次消费人民币18元",
        "本次境外消费USD12.00，原交易USD20.00，退款USD10.00",
    ])
    fun malformedSettlementsCredentialsAndUnpostedAlertsDoNotBecomeCharges(body: String) {
        assertNull(parser.parse("95555", body, timestamp), body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["+86 139 0000 0000", "139-0000-0000", "+1 202 555 0110", "008613900000000"])
    fun signatureInPersonalMessageIsNotARecognizedSender(sender: String) {
        assertNull(parser.parse(sender, "【招行】信用卡尾号1234消费USD12.34", timestamp))
    }

    @Test fun refundInstructionsDoNotInvertAPayment() {
        val draft = requireNotNull(parser.parse("95555",
            "尾号1001的信用卡境外消费USD12.80，商户：OPEN STORE。如需退款请联系商户。", timestamp))
        assertEquals(EntryType.EXPENSE, draft.type)
        assertEquals("OPEN STORE", draft.merchant)
    }

    @Test fun realRefundAmountWinsOverOriginalPurchaseAmount() {
        val draft = requireNotNull(parser.parse("95555", "原消费USD49.95，本次退款USD10.00，商户：OPEN STORE", timestamp))
        assertEquals(EntryType.REFUND, draft.type)
        assertEquals(1000, draft.originalAmountMinor)
    }

    @Test fun aBalanceBeforeAnActualPaymentCannotOverrideThePrice() {
        val draft = requireNotNull(parser.parse("95555", "USD 500.00 available balance. Your card was charged USD 10.00 at DELI.", timestamp))
        assertEquals(1000, draft.originalAmountMinor)
        assertEquals("DELI", draft.merchant)
    }

    @Test fun malformedLargeGroupingRemainsBounded() {
        assertNull(parser.parse("95555", "消费USD1" + ",1".repeat(2000), timestamp))
        assertNull(parser.parse("95555", "消费USD1.00，折合人民币" + "约".repeat(3700) + "1元", timestamp))
    }

    @Test fun transactionTimestampAcceptedByParserCanReachTheLedger() {
        assertNull(parser.parse("95555", "境外消费USD3.00", Long.MAX_VALUE))
        assertNull(parser.parse("95555", "境外消费JPY1，折合人民币92233720368547758.07元", timestamp))
    }
}
