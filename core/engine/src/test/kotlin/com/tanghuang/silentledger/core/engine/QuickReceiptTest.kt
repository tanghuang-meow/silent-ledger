package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Synthetic node sequences based on reported checkout flows. No saved device trees. */
class QuickReceiptTest {
    private val ali = "com.eg.android.AlipayGphone"
    private val wx = "com.tencent.mm"
    private val takeout = "com.sankuai.meituan.takeoutnew"
    private val mt = "com.sankuai.meituan"
    private val parser = CompositeAccessibilityParser()

    private fun page(pkg: String, vararg lines: String) = ScreenSnapshot(
        packageName = pkg, capturedAtEpochMs = 1234L, nodes = lines.map { UiNodeSnapshot(text = it) },
    )

    private fun diagnose(frame: ScreenSnapshot): ParseDiagnostic {
        val result = AccessibilityParseDiagnostics.diagnose(frame)
        assertEquals(parser.parse(frame), result.draft)
        assertEquals(frame.nodes.size, result.nodeCount)
        assertTrue(result.reason.isNotBlank())
        assertEquals(result, AccessibilityParseDiagnostics.diagnose(frame))
        return result
    }

    @ParameterizedTest
    @ValueSource(strings = ["完成", "知道了", "我知道了", "返回美团", "返回商家", "返回京东", "返回抖音", "返回商户", "返回应用"])
    fun supportedWalletActionsNeverBecomeMerchant(action: String) {
        for (pkg in listOf(wx, ali)) {
            val result = diagnose(page(pkg, "付款成功", "实付 ¥19.90", action))
            assertEquals("付款成功", result.extractedHeading)
            assertEquals(1990L, result.extractedAmountFen)
            assertEquals(if (pkg == wx) "微信消费" else "支付宝消费", result.extractedMerchant)
            assertEquals(result.extractedMerchant, requireNotNull(result.draft).merchant)
        }
    }

    @Test fun alipaySheetCanAutoCloseWithoutAnyButtons() {
        val frame = page(ali, "支付成功", "￥", "19", ".90", "付款方式", "示例银行储蓄卡(1234)")
        val result = diagnose(frame)
        assertEquals("支付宝消费", result.extractedMerchant)
        assertEquals("示例银行储蓄卡(1234)", result.draft?.paymentChannel)
        assertEquals(1990L, result.extractedAmountFen)
        val session = AccessibilitySessionDebouncer()
        assertNull(session.offer(frame))
        assertEquals(result.draft, session.flush(frame.capturedAtEpochMs + 500))
        assertNull(session.flush(frame.capturedAtEpochMs + 501))
    }

    @Test fun inlineSheetCanHaveJustMerchantAndNoMethod() {
        val frame = page(ali).copy(nodes = listOf(
            UiNodeSnapshot(contentDescription = "支付宝支付成功，￥19.90，商户：湖畔餐厅，稍后自动跳转"),
        ))
        val draft = requireNotNull(diagnose(frame).draft)
        assertEquals("湖畔餐厅", draft.merchant)
        assertEquals(1990L, draft.originalAmountMinor)
        assertNull(draft.paymentChannel)
    }

    @ParameterizedTest
    @CsvSource(
        "购买成功,去使用,极速支付",
        "支付完成,立即使用,美团极速支付",
        "已支付,查看券码,银行卡极速支付",
        "出券成功,去核销,极速支付",
        "支付成功,查看团购,美团极速支付",
        "付款成功,查看订单,银行卡极速支付",
        "下单成功,返回首页,美团极速支付",
    )
    fun meituanGroupCouponWithLongRecommendationFeed(title: String, action: String, method: String) {
        val lines = listOf(
            title, "实付金额", "¥19.90", "湖畔餐厅（东门店）", "下午茶双人套餐", "随时退·过期退",
            "有效期至 2027-01-01", "本次享随机立减", "¥2.00", "支付方式", method, action, "查看订单详情",
            "猜你喜欢",
        ) + List(10) { listOf("商品名：无关好物", "已售 50", "抢购", "实付¥1.00", "立即购买") }.flatten()
        for (pkg in listOf(mt, takeout)) {
            val result = diagnose(page(pkg, *lines.toTypedArray()))
            assertTrue(result.nodeCount > 40)
            assertEquals(title, result.extractedHeading)
            assertEquals(1990L, result.extractedAmountFen)
            assertEquals("湖畔餐厅(东门店)", result.extractedMerchant)
            assertEquals(method, result.draft?.paymentChannel)
            assertEquals(SourceType.MEITUAN_ACCESSIBILITY, result.draft?.sourceType)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["猜你喜欢", "为你推荐", "为您推荐", "推荐商品", "更多好物", "你可能还喜欢", "附近推荐", "热销推荐"])
    fun clipRecommendationsBeforeEitherPositiveOrNegativeMatching(section: String) {
        val ad = arrayOf(section, "已售 80", "商品详情", "购物车", "立即购买", "店铺：其他商家", "实付 9.90元")
        val receipt = page(mt, "出券成功", "¥19.90", "查看我的订单", "去使用", *ad)
        val draft = requireNotNull(diagnose(receipt).draft)
        assertEquals("美团消费", draft.merchant)
        assertEquals(1990L, draft.originalAmountMinor)
        assertNull(diagnose(page(mt, "购买成功", "去使用", *ad)).draft)
        assertNull(diagnose(page(mt, "团购", section, "购买成功", "实付 9.90元")).draft)
    }

    @ParameterizedTest
    @ValueSource(strings = ["账单详情", "订单详情", "我的订单", "交易单号", "历史订单", "待支付", "货到付款", "支付失败", "购买失败", "出券失败", "支付密码"])
    fun actualHistoryAndPendingMarkersOverrideEveryResultAction(marker: String) {
        for (pkg in listOf(mt, ali, wx)) {
            val result = diagnose(page(pkg, marker, "支付成功", "实付19.90", "查看订单详情", "我知道了"))
            assertNull(result.draft)
            assertNull(result.extractedMerchant)
            assertNull(result.extractedAmountFen)
        }
    }

    @Test fun navigationIsNotAnOrderTitleAndStatusIsNotEnoughForHistory() {
        for (link in listOf("查看订单详情", "查看我的订单", "查看订单详情，按钮")) {
            assertEquals(1990L, diagnose(page(mt, "购买成功", "实付¥19.90", link)).extractedAmountFen)
            assertNull(diagnose(page(mt, link, "¥19.90")).draft)
            assertNull(diagnose(page(mt, "订单", "详情", "已支付", "实付¥19.90", link)).draft)
        }
        assertNull(diagnose(page(mt, "已支付", "¥19.90")).draft)
        assertNull(diagnose(page(mt, "下单成功", "¥19.90", "查看券码")).draft)
        assertNull(diagnose(page(mt, "购买成功", "实付¥19.90", "立即购买", "猜你喜欢")).draft)
    }

    @Test fun prioritiesAreExplicitShopThenProductThenNearbyName() {
        val common = arrayOf("支付成功", "¥19.90", "随时退·过期退", "湖畔面馆", "有效期至明天", "下午茶套餐")
        for (pkg in listOf(mt, wx, ali)) {
            assertEquals("湖畔面馆", diagnose(page(pkg, *common)).extractedMerchant)
            assertEquals("招牌双人餐", diagnose(page(pkg, *common, "套餐名称：招牌双人餐")).extractedMerchant)
            val known = diagnose(page(pkg, *common, "商品名称：招牌双人餐", "店铺名称", "示例餐厅"))
            assertEquals("示例餐厅", known.extractedMerchant)
            assertEquals("招牌双人餐", known.draft?.note)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "com.tencent.mm,微信消费", "com.eg.android.AlipayGphone,支付宝消费", "com.jingdong.app.mall,京东消费",
        "com.ss.android.ugc.aweme,抖音消费", "com.sankuai.meituan,美团消费", "com.sankuai.meituan.takeoutnew,美团消费",
    )
    fun explicitPaidAmountMayUsePlatformButNeverRandomPersonalNodes(pkg: String, fallback: String) {
        val frame = page(pkg, "支付成功", "实付19.90元", "联系人：示例", "配送地址：示例街", "已售 100", "查看券码",
            "电话：13900001111", "订单号：A1234567", "有效期至明天", "随时退·过期退", "我知道了")
        val result = diagnose(frame)
        assertEquals(fallback, result.draft?.merchant)
        assertTrue("默认" in result.reason)
        assertFalse(result.draft.toString().contains("示例街"))
        assertFalse(result.draft.toString().contains("13900001111"))
    }

    @Test fun currencyTotalCanFollowSeveralCouponNodesButNotAPlainRating() {
        val nodes = arrayOf("购买成功", "使用须知", "随时退·过期退", "共2张", "有效期至明天")
        val far = diagnose(page(mt, *nodes, "¥19.90", "查看券码"))
        assertEquals(1990L, far.draft?.originalAmountMinor)
        assertEquals("美团消费", far.draft?.merchant)
        assertNull(diagnose(page(mt, *nodes, "4.9", "查看券码")).draft)
        assertNull(diagnose(page(mt, *nodes, "优惠", "¥2.00", "查看券码")).draft)
    }

    @Test fun extraPaidStatusBeforeButtonDoesNotEraseTotal() {
        val receipt = page(mt, "购买成功", "出券成功", "¥19.90", "已支付", "查看订单详情", "返回首页")
        assertEquals(1990L, diagnose(receipt).draft?.originalAmountMinor)
        val free = page(mt, "购买成功", "¥19.90", "已支付", "¥0.00", "立即使用")
        assertNull(diagnose(free).draft)
    }

    @Test fun combinedAmountAndReturnActionInSingleDescription() {
        val result = diagnose(page(ali, "付款成功 ¥19.90 返回应用"))
        assertEquals(1990L, result.draft?.originalAmountMinor)
        assertEquals("支付宝消费", result.extractedMerchant)
    }

    @Test fun preciseCardSuffixHasPriorityOverFastPaymentBrand() {
        val draft = diagnose(page(mt, "购买成功", "¥19.90", "美团极速支付", "示例银行", "信用卡", "尾号 4321", "去使用")).draft
        assertEquals("示例银行信用卡(4321)", draft?.paymentChannel)
        assertEquals("美团消费", draft?.merchant)
    }

    @Test fun blockedFramesExplainTheGateWithoutEchoingRawNodes() {
        val cases = listOf(
            page("another.app", "支付成功", "实付¥19.90") to "不支持",
            page(mt) to "无可读",
            page(mt, "订单详情", "实付¥19.90") to "历史",
            page(mt, "出券成功", "支付方式：支付宝", "实付¥19.90") to "钱包",
            page(mt, "支付成功", "原价¥29.90", "已优惠¥10.00") to "未找到实付",
            page(ali, "支付成功", "实付19元", "实付16元") to "多个",
            page(ali, "支付成功", "实付0.00元") to "零元",
            page(ali, "支付成功", "实付1.005元") to "格式",
            page(mt, "支付成功后领取", "¥19.90") to "成功标题",
            page(mt, "支付成功", "¥19.90", "需输入验证码 123456") to "验证",
        )
        for ((frame, reason) in cases) {
            val report = diagnose(frame)
            assertNull(report.draft)
            assertTrue(reason in report.reason, report.toString())
            assertFalse(report.toString().contains("123456"))
        }
        val accepted = diagnose(page(mt, "购买成功", "实付19.90元", "商家：示例私有店", "美团极速支付"))
        for (privateValue in listOf("示例私有店", "1990", "极速支付")) {
            assertFalse(privateValue in accepted.toString())
            assertFalse(privateValue in accepted.reason)
        }
    }

    @Test fun raisedNodeBudgetPreservesLateVetoAndRejectsOversizeRatherThanTruncating() {
        val page = page(mt, "购买成功", "实付19.90元", "去核销")
        val many = page.copy(nodes = page.nodes + List(800) { UiNodeSnapshot(text = "随时退") })
        assertEquals(1990L, diagnose(many).draft?.originalAmountMinor)
        assertNull(diagnose(many.copy(nodes = many.nodes + UiNodeSnapshot(text = "订单详情"))).draft)
        val oversized = diagnose(page.copy(nodes = List(2049) { UiNodeSnapshot(text = "测试") }))
        assertNull(oversized.draft)
        assertTrue("超限" in oversized.reason)
    }

    @ParameterizedTest
    @ValueSource(strings = ["等待买家付款", "等待用户支付", "支付未成功", "本次扣款失败", "交易已关闭", "本单已全额退款", "交易撤销", "未实际扣款"])
    fun negativeOrReversedStateOverridesAStaleSuccessTitle(state: String) {
        for (pkg in listOf(wx, ali, mt)) {
            assertNull(diagnose(page(pkg, "支付成功", "实付19.90元", "示例茶店", state, "完成")).draft)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["购买成功:领券立减", "支付成功：领取红包", "出券成功:下次购买", "支付成功2次", "支付成功:示例广告"])
    fun promotionalTitleSuffixCannotAuthorizeAnUnrelatedPrice(title: String) {
        assertNull(diagnose(page(mt, title, "¥19.90", "返回首页")).draft)
    }

    @ParameterizedTest
    @ValueSource(strings = ["优惠券1张", "本次可省2次", "会员价8折", "已售200份", "店铺评分", "用户评分", "满30减5"])
    fun standalonePriceOrRatingFollowingANumericPromotionIsNotPaymentEvidence(label: String) {
        val amount = if ("评分" in label) "4.9" else "¥19.90"
        assertNull(diagnose(page(mt, "购买成功", label, amount, "查看团购券")).draft)
    }

    @Test fun splitPrivateFieldValuesCannotBecomeMerchantOrProduct() {
        val receipt = diagnose(page(ali, "支付成功", "实付19.90元", "联系人", "示例姓名", "配送地址", "示例小区东门", "完成"))
        assertEquals("支付宝消费", receipt.extractedMerchant)
        val explicit = diagnose(page(mt, "购买成功", "商户", "示例茶店", "实付19.90元", "联系人", "示例姓名"))
        assertEquals("示例茶店", explicit.extractedMerchant)
    }

    @Test fun separatedCardSuffixHasPriorityOverAFormattedGenericChannel() {
        val receipt = diagnose(page(ali, "支付成功", "¥19.90", "付款方式", "示例银行", "储蓄卡", "尾号", "3456"))
        assertEquals("示例银行储蓄卡(3456)", receipt.draft?.paymentChannel)
    }

    @Test fun titleAndAmountCanBeJoinedWithoutAcceptingMarketingSuffixes() {
        assertEquals(1990L, diagnose(page(ali, "支付成功：实付金额19.90元")).extractedAmountFen)
        assertEquals(1990L, diagnose(page(ali, "支付成功：¥19.90")).extractedAmountFen)
    }

    @Test fun malformedThousandsCannotTurnIntoAnUnrelatedSmallCharge() {
        assertNull(diagnose(page(ali, "支付成功", "实付¥1,23.00", "完成")).draft)
    }

    @Test fun diagnosticStringCannotExposeUntrustedReasonOrHeadingEvenAfterCopy() {
        val diag = diagnose(page(ali, "支付成功", "实付19.90元", "商家:示例茶店"))
        val altered = diag.copy(reason = "示例茶店", extractedHeading = "订单号987654")
        assertFalse("示例茶店" in altered.toString())
        assertFalse("987654" in altered.toString())
    }
}
