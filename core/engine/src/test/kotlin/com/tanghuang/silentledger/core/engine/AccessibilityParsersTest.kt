package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.SourceType
import com.tanghuang.silentledger.core.model.UiNodeSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

private const val WX = "com.tencent.mm"
private const val ALI = "com.eg.android.AlipayGphone"
private const val TIME = 1_800_000_000_000L

private fun screen(vararg values: String, pkg: String = WX, time: Long = TIME) = ScreenSnapshot(
    packageName = pkg,
    capturedAtEpochMs = time,
    nodes = values.map { UiNodeSnapshot(text = it, isClickable = it == "完成") },
)

private fun paid(time: Long = TIME, shop: String = "小南面馆", amount: String = "24.50", pkg: String = WX) =
    screen("支付成功", "¥$amount", "收款方：$shop", "完成", pkg = pkg, time = time)

class AccessibilityParsersTest {
    private val parser = CompositeAccessibilityParser()

    @Test
    fun wechatCardAndSplitDiscounts() {
        val snapshot = screen(
            "微信支付", "支付成功", "原价", "¥30.00", "商户名称", "  •  小南面馆  ",
            "已优惠", "¥5.50", "实付金额", "￥24.50", "支付方式", "招商银行储蓄卡（尾号 1234）",
            "开通省钱卡立省18元", "满100减20", "完成",
        )
        val draft = requireNotNull(WeChatAccessibilityParser().parse(snapshot))
        assertEquals(SourceType.WECHAT_ACCESSIBILITY, draft.sourceType)
        assertEquals(EntryType.EXPENSE, draft.type)
        assertEquals(CurrencyCode.CNY, draft.currency)
        assertEquals(2450L, draft.originalAmountMinor)
        assertEquals(2450L, draft.explicitCnyFen)
        assertEquals(TIME, draft.occurredAtEpochMs)
        assertEquals("小南面馆", draft.merchant)
        assertEquals("招商银行储蓄卡(1234)", draft.paymentChannel)
        assertNull(draft.externalTradeNo)
        assertFalse(draft.rawSnippet.contains("省钱卡"))
    }

    @Test
    fun alipayGroupedDescriptionAndThousands() {
        val snapshot = ScreenSnapshot(
            packageName = ALI,
            capturedAtEpochMs = TIME,
            nodes = listOf(
                UiNodeSnapshot(contentDescription = "付款成功，实付：￥1,234.56，商家：Tea    Room，付款方式：花呗"),
                UiNodeSnapshot(contentDescription = "完成，按钮", isClickable = true),
            ),
        )
        val draft = requireNotNull(AlipayAccessibilityParser().parse(snapshot))
        assertEquals(SourceType.ALIPAY_ACCESSIBILITY, draft.sourceType)
        assertEquals(123456L, draft.originalAmountMinor)
        assertEquals("Tea Room", draft.merchant)
        assertEquals("花呗", draft.paymentChannel)
    }

    @Test
    fun parsersDoNotCrossPackagesOrCheckForSubstrings() {
        assertNull(AlipayAccessibilityParser().parse(paid()))
        assertNull(WeChatAccessibilityParser().parse(paid(pkg = ALI)))
        assertNull(parser.parse(paid(pkg = "$WX.fake")))
        assertNull(parser.parse(paid(pkg = ALI.lowercase())))
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "账单详情", "查看账单", "查 看 账 单", "交易单号", "商户单号", "交易订单号",
        "商家订单号", "对此订单有疑问", "对此交易有疑问", "交易详情", "历史账单", "转账详情",
    ])
    fun historyInSecondaryDescriptionOverridesAllSuccessMarkers(marker: String) {
        for (pkg in listOf(WX, ALI)) {
            val page = paid(pkg = pkg)
            val nodes = page.nodes + UiNodeSnapshot(text = "更多", contentDescription = marker)
            assertNull(parser.parse(page.copy(nodes = nodes)))
        }
    }

    @Test
    fun splitHistoryMarkerAlsoVetoesThePage() {
        val page = paid()
        assertNull(parser.parse(page.copy(nodes = page.nodes + screen("查看", "账单").nodes)))
    }

    @Test
    fun rejectsKnownHistoricalOrChatWindow() {
        assertNull(parser.parse(paid().copy(windowClassName = "TradeDetailActivity")))
        assertNull(parser.parse(paid().copy(windowClassName = "com.tencent.mm.ui.chatting.ChattingUI")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["支付失败", "交易关闭", "支付处理中", "余额不足", "等待付款", "验证码 000000", "支付密码"])
    fun failedPendingAndAuthenticationFramesAreNeverParsed(message: String) {
        assertNull(parser.parse(screen("支付成功", "¥1.00", "收款方：商店", message, "完成")))
    }

    @Test
    fun quickPaymentDoesNotRequireAButtonButStillRequiresUnambiguousSuccess() {
        assertEquals("小南面馆", parser.parse(screen("支付成功", "¥32.50", "小南面馆"))?.merchant)
        assertNull(parser.parse(screen("支付成功后可领取", "¥32.50", "小南面馆", "完成")))
        assertNull(parser.parse(screen("支付成功", "¥32.50", "小南面馆", "未完成")))
        assertNull(parser.parse(screen("支付成功", "退款成功", "¥32.50", "小南面馆", "完成")))
    }

    @Test
    fun missingAmountStillRejectsButMissingMerchantUsesThePlatform() {
        assertNull(parser.parse(screen("支付成功", "小南面馆", "完成")))
        assertEquals("微信消费", parser.parse(screen("支付成功", "¥32.50", "付款方式", "零钱", "完成"))?.merchant)
        assertEquals("微信消费", parser.parse(screen("支付成功", "¥32.50", "收款方：加载中", "完成"))?.merchant)
        assertEquals("微信消费", parser.parse(screen("支付成功", "实付", "24.50", "付款方式", "花呗", "完成"))?.merchant)
        assertNull(parser.parse(screen("退款成功", "¥32.50", "付款方式", "零钱", "完成")))
    }

    @Test
    fun noPurchaseAmountCanBeInferredFromAdsOrSavings() {
        val page = screen(
            "支付成功", "收款方：便利店", "原价", "¥35.00", "已优惠", "¥5.00", "红包抵扣：3.00元",
            "满100减20", "开通省钱卡立省18元", "余额", "¥400.00", "完成",
        )
        assertNull(parser.parse(page))
    }

    @Test
    fun standaloneAmountAndMerchantAdjacentToPromotions() {
        val page = screen("支付成功", "¥26.80", "便利店", "已优惠 ¥3.20", "付款方式", "零钱通", "完成")
        val draft = requireNotNull(parser.parse(page))
        assertEquals(2680L, draft.originalAmountMinor)
        assertEquals("便利店", draft.merchant)
        assertEquals("零钱通", draft.paymentChannel)
    }

    @Test
    fun splitCurrencyWholeAndFractionFields() {
        val page = screen("支付成功", "￥", "24", ".09", "元", "收款方", "地铁", "完成")
        assertEquals(2409L, parser.parse(page)?.originalAmountMinor)
    }

    @Test
    fun inlineDiscountDoesNotChangeFinalPrice() {
        val page = screen("支付成功", "支付金额：50元", "原价¥50.00 实付¥38.00 已优惠12元", "商家：花店", "完成")
        assertEquals(3800L, parser.parse(page)?.originalAmountMinor)
    }

    @Test
    fun acceptsExplicitPlainIntegerAndFullWidthNumbers() {
        val page = screen("支付成功", "实际支付金额：３２", "向  7-ELEVEN   付款", "完成")
        assertEquals(3200L, parser.parse(page)?.originalAmountMinor)
        assertEquals("7-ELEVEN", parser.parse(page)?.merchant)
    }

    @Test
    fun refusesAmbiguousAmountsOrPayees() {
        assertNull(parser.parse(screen("支付成功", "¥30.00", "¥20.00", "商户：茶店", "完成")))
        assertNull(parser.parse(screen("支付成功", "实付10元", "实付15元", "商户：茶店", "完成")))
        assertNull(parser.parse(screen("支付成功", "实付10元", "商户：茶店", "商户：酒店", "完成")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "0.00", "1.234", "1,22.00", "1e4", "100000000000000000000", "USD 23.00", "--"])
    fun invalidOrFreeActualAmountNeverFallsBackToGross(badAmount: String) {
        assertNull(parser.parse(screen("付款成功", "¥66.00", "实付：$badAmount", "商家：茶店", "完成", pkg = ALI)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["零钱", "零钱通", "微信零钱", "余额宝", "余额", "支付宝余额", "花呗"])
    fun walletChannelIsPreserved(channel: String) {
        val page = screen("支付成功", "9.99元", "支付给 美团外卖", "支付方式：$channel", "完成")
        assertEquals(channel, parser.parse(page)?.paymentChannel)
    }

    @Test
    fun bankNameCardTypeAndSuffixMayRenderSeparately() {
        val page = screen("付款成功", "6.88", "早餐摊", "付款方式", "中国银行", "信用卡", "(尾号 0321)", "完成", pkg = ALI)
        assertEquals("中国银行信用卡(0321)", parser.parse(page)?.paymentChannel)
    }

    @Test
    fun stripsCardDigitsAndDoesNotSaveIncidentalText() {
        val page = screen(
            "支付成功", "3.20元", "收款方：便利店", "付款方式：招商银行信用卡 6222333344441234",
            "电话：13900001111", "example@test.com", "完成",
        )
        val draft = requireNotNull(parser.parse(page))
        assertEquals("招商银行信用卡(1234)", draft.paymentChannel)
        assertFalse("62223333" in draft.toString())
        assertFalse("13900001111" in draft.toString())
        assertFalse("example@test.com" in draft.toString())
    }

    @Test
    fun separatesReceiptTransferAndRefundFromExpense() {
        val cases = mapOf(
            "收款成功" to EntryType.INCOME, "转账成功" to EntryType.TRANSFER,
            "退款成功" to EntryType.REFUND, "退款已到账" to EntryType.REFUND,
        )
        for ((status, type) in cases) {
            val page = screen(status, "金额：12.00元", "交易对方：小林", "完成", pkg = ALI)
            assertEquals(type, parser.parse(page)?.type)
        }
    }

    @Test
    fun fingerprintsAreDeterministicButTimeAndSourceSpecific() {
        val id = requireNotNull(parser.parse(paid())).fingerprint
        assertTrue(id.isNotBlank())
        assertEquals(id, parser.parse(paid())?.fingerprint)
        assertNotEquals(id, parser.parse(paid(TIME + 50_000))?.fingerprint)
        assertNotEquals(id, parser.parse(paid(pkg = ALI))?.fingerprint)
    }
}

class AccessibilitySessionDebouncerTest {
    private val session = AccessibilitySessionDebouncer()

    @Test
    fun waitsForStableFramesAndUsesLaterPaymentChannel() {
        assertNull(session.offer(screen("支付成功", "¥24.50", "完成", time = 0)))
        assertNull(session.offer(paid(100)))
        val next = paid(180)
        val draft = requireNotNull(session.offer(next.copy(nodes = next.nodes + UiNodeSnapshot(text = "零钱"))))
        assertEquals(100L, draft.occurredAtEpochMs)
        assertEquals("零钱", draft.paymentChannel)
        assertNull(session.flush(1_000))
    }

    @Test
    fun repeatedSameCaptureIsNotAnotherStableFrame() {
        assertNull(session.offer(paid(0)))
        assertNull(session.offer(paid(0)))
        assertNull(session.flush(499))
        assertEquals(0L, session.flush(500)?.occurredAtEpochMs)
        assertNull(session.flush(501))
    }

    @Test
    fun hundredsOfEventsProduceOneDraftAndCooldownEventuallyExpires() {
        val results = (0L until 45_000L step 100L).mapNotNull { session.offer(paid(it)) }
        assertEquals(1, results.size)
        assertNull(session.offer(paid(45_000)))
        assertEquals(45_000L, session.offer(paid(45_100))?.occurredAtEpochMs)
    }

    @Test
    fun differentAmountOrMerchantStartsANewPendingResult() {
        assertNull(session.offer(paid(0, "甲店", "1.00")))
        assertNull(session.offer(paid(200, "甲店", "2.00")))
        assertNull(session.offer(paid(400, "乙店", "2.00")))
        val draft = requireNotNull(session.offer(paid(500, "乙店", "2.00")))
        assertEquals(200L, draft.originalAmountMinor)
        assertEquals("乙店", draft.merchant)
        assertEquals(400L, draft.occurredAtEpochMs)
    }

    @Test
    fun cooldownAppliesPerPackageMerchantAndAmount() {
        val drafts = listOf(
            paid(0, "茶 店"), paid(1_000, "茶店"), paid(2_000, "茶店", pkg = ALI),
            paid(3_000, "书店"), paid(4_000, "书店", "5.00"), paid(5_000, "茶店"),
        ).map { first ->
            assertNull(session.offer(first))
            session.offer(first.copy(capturedAtEpochMs = first.capturedAtEpochMs + 60))
        }
        assertEquals(listOf(true, false, true, true, true, false), drafts.map { it != null })
    }

    @Test
    fun staleFramesCannotResurrectExpiredResult() {
        assertNull(session.offer(paid(10)))
        assertNull(session.offer(paid(2_011)))
        assertNull(session.offer(paid(500)))
        assertNull(session.flush(4_012))
    }

    @Test
    fun browsingHistoryCancelsPendingAndCannotBeFlushed() {
        assertNull(session.offer(paid(0)))
        assertNull(session.offer(screen("支付成功", "¥24.50", "小南面馆", "查看账单", "完成", time = 100)))
        assertNull(session.flush(500))
    }

    @Test
    fun incompleteFramesAreNeverStitchedAcrossTransactions() {
        assertNull(session.offer(screen("支付成功", "¥24.50", "完成", time = 0)))
        assertNull(session.offer(screen("支付成功", "小南面馆", "完成", time = 100)))
        assertNull(session.flush(600))
    }

    @Test
    fun timingAndResetAreExplicit() {
        val custom = AccessibilitySessionDebouncer(cooldownMs = 4_000L, settleMs = 100L, bufferMs = 300L)
        assertNull(custom.offer(paid(0)))
        assertEquals(0L, custom.flush(100)?.occurredAtEpochMs)
        assertNull(custom.offer(paid(3_999)))
        assertNull(custom.flush(4_100))
        assertNull(custom.offer(paid(4_101)))
        assertEquals(4_101L, custom.flush(4_201)?.occurredAtEpochMs)
        custom.reset()
        assertNull(custom.offer(paid(4_202)))
        assertEquals(4_202L, custom.flush(4_302)?.occurredAtEpochMs)
    }
}
