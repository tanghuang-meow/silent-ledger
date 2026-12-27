package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/** Synthetic Android node fragments. No production identifiers or personal exports. */
class MerchantAccessibilityTest {
    private val parser = CompositeAccessibilityParser()
    private val mall = "com.jingdong.app.mall"
    private val local = "com.sankuai.meituan"
    private val takeout = "com.sankuai.meituan.takeoutnew"
    private val videos = "com.ss.android.ugc.aweme"
    private val all = listOf(mall, local, takeout, videos)

    private fun page(pkg: String, vararg rows: String) = ScreenSnapshot(
        packageName = pkg, capturedAtEpochMs = 1000L,
        nodes = rows.map { UiNodeSnapshot(text = it) },
    )

    @ParameterizedTest
    @CsvSource(
        "com.jingdong.app.mall,订单支付成功,京东支付,JD_ACCESSIBILITY",
        "com.jingdong.app.mall,付款成功,京东白条,JD_ACCESSIBILITY",
        "com.sankuai.meituan,付款成功,美团月付,MEITUAN_ACCESSIBILITY",
        "com.sankuai.meituan.takeoutnew,下单成功,美团支付,MEITUAN_ACCESSIBILITY",
        "com.ss.android.ugc.aweme,支付成功,抖音支付,DOUYIN_ACCESSIBILITY",
        "com.ss.android.ugc.aweme,付款成功,抖音月付,DOUYIN_ACCESSIBILITY",
    )
    fun paymentFieldsSurvivePromotions(pkg: String, status: String, method: String, source: String) {
        val snapshot = page(
            pkg, status, "原价", "¥699", "店铺名称：晴空小铺", "商品名称", "纯色桌垫",
            "已优惠 ¥10", "订单实付金额", "￥28.50", "支付方式：$method", "限时领券", "¥99.00", "查看订单",
        )
        val draft = requireNotNull(parser.parse(snapshot))
        assertEquals(SourceType.valueOf(source), draft.sourceType)
        assertEquals(EntryType.EXPENSE, draft.type)
        assertEquals(CurrencyCode.CNY, draft.currency)
        assertEquals(2850L, draft.originalAmountMinor)
        assertEquals(2850L, draft.explicitCnyFen)
        assertEquals("晴空小铺", draft.merchant)
        assertEquals("纯色桌垫", draft.note)
        assertEquals(method, draft.paymentChannel)
        assertFalse("领券" in draft.rawSnippet)
        assertEquals(draft, parser.parse(snapshot))
    }

    @Test fun directCardWinsOverGenericRetailerMethod() {
        val draft = requireNotNull(JdAccessibilityParser().parse(page(
            mall, "支付成功", "实付款 1,028.20 元", "商品名称：无线键盘", "支付方式", "京东支付",
            "中国银行", "信用卡", "尾号 0099", "继续购物",
        )))
        assertEquals("无线键盘", draft.merchant)
        assertEquals("中国银行信用卡(0099)", draft.paymentChannel)
        assertEquals(102820L, draft.originalAmountMinor)
    }

    @Test fun cardIsMaskedAndPersonalFieldsAreNotStored() {
        val draft = requireNotNull(MeituanAccessibilityParser().parse(page(
            takeout, "下单成功", "支付金额", "18.90", "商家", "纸鹤饭馆", "配送地址：示例楼",
            "收货电话 13911112222", "付款方式：美团支付-招商银行借记卡6200000000002005", "查看配送进度",
        )))
        assertEquals("招商银行借记卡(2005)", draft.paymentChannel)
        assertFalse("62000000" in draft.toString())
        assertFalse("1391111" in draft.toString())
        assertFalse("示例楼" in draft.toString())
    }

    @Test fun combinedContentDescriptionSupportsGroupBuy() {
        val frame = page(videos).copy(nodes = listOf(
            UiNodeSnapshot(contentDescription = "付款成功，实付：￥85.68，门店：曙光餐厅，套餐名：双人饭，付款方式：银行卡"),
        ))
        val draft = requireNotNull(DouyinAccessibilityParser().parse(frame))
        assertEquals(8568L, draft.originalAmountMinor)
        assertEquals("曙光餐厅", draft.merchant)
        assertEquals("双人饭", draft.note)
        assertEquals("银行卡", draft.paymentChannel)
    }

    @Test fun receiptMayHaveNoFinalButtonOnReturnFromWallet() {
        for (pkg in all) {
            val draft = requireNotNull(parser.parse(page(pkg, "支付成功 ¥28.50", "商户：星河商店")))
            assertEquals(2850L, draft.originalAmountMinor)
            assertNull(draft.paymentChannel)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "我的订单", "订单详情", "历史订单", "购物车", "商品详情", "直播间", "直播价", "直播中",
        "待支付", "去付款", "支付超时", "货到付款", "下单失败", "退款成功", "验证码",
    ])
    fun vetoMarkerOverridesPaymentTitle(marker: String) {
        for (pkg in all) {
            val frame = page(pkg, "支付成功", "商户：茶馆", "实付29.90", "支付方式：银行卡")
            val description = UiNodeSnapshot(text = "下一页", contentDescription = marker)
            assertNull(parser.parse(frame.copy(nodes = frame.nodes + description)), "$pkg $marker")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "微信支付", "支付宝", "支付宝（花呗）", "微信 支 付(零钱)", "WeChat Pay", "Alipay",
        "京东支付-微信支付", "第三方支付（支付宝）", "美团支付 · WeChat Pay", "抖音支付/支付宝",
    ])
    fun explicitlyRoutedPaymentBelongsToWalletOnly(channel: String) {
        for (pkg in all) {
            assertNull(parser.parse(page(pkg, "付款成功", "商家：小山", "实付¥23.01", "支付方式", channel)))
            assertNull(parser.parse(page(pkg, "付款成功", "商家：小山", "实付¥23.01", "付款方式：$channel")))
            assertNull(parser.parse(page(pkg, "付款成功", "商家：小山", "实付¥23.01", channel)))
        }
    }

    @Test fun wrongPackageOrHistoricalWindowCannotSupplyCapture() {
        val example = page(mall, "支付成功", "商家：果园", "实付¥23.01", "银行卡")
        assertNull(parser.parse(example.copy(packageName = "$mall.fake")))
        assertNull(parser.parse(example.copy(windowClassName = "com.example.OrderDetailActivity")))
        assertNull(parser.parse(example.copy(packageName = videos, windowClassName = "example.LiveRoomActivity")))
        assertNull(MeituanAccessibilityParser().parse(example))
        assertNull(DouyinAccessibilityParser().parse(example))
        assertNull(JdAccessibilityParser().parse(example.copy(packageName = takeout)))
    }

    @Test fun orderWithoutActualPaymentAndMarketingOnlyAreNotPurchases() {
        assertNull(parser.parse(page(local, "下单成功", "¥29.99", "店铺：便利店", "查看订单")))
        assertNull(parser.parse(page(mall, "下单成功", "实付23元", "店铺：便利店", "完成")))
        for (pkg in all) {
            assertNull(parser.parse(page(pkg, "支付成功后领红包", "实付29元", "商家：星星店", "完成")))
            assertNull(parser.parse(page(pkg, "支付成功", "店铺：星星店", "已优惠", "¥89.00", "银行卡", "完成")))
            assertNull(parser.parse(page(pkg, "支付成功", "门店：茶馆", "猜你喜欢", "¥199", "完成")))
            assertNull(parser.parse(page(pkg, "支付成功", "实付28元", "商家：甲店", "商家：乙店", "完成")))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["猜你喜欢", "为你推荐", "推荐商品"])
    fun recommendedItemCannotChangePriceOrProduct(section: String) {
        val receipt = page(
            mall, "支付成功", "¥28.50", "店铺：茶馆", section,
            "商品名称：钥匙扣", "实付：¥9.90", "查看订单",
        )
        val draft = requireNotNull(parser.parse(receipt))
        assertEquals(2850L, draft.originalAmountMinor)
        assertEquals("茶馆", draft.merchant)
        assertTrue(draft.note.isEmpty())
        assertNull(parser.parse(page(mall, "支付成功", "店铺：茶馆", section, "实付：¥9.90")))
        for (veto in listOf("订单详情", "支付方式：微信支付")) {
            val marker = UiNodeSnapshot(text = veto)
            assertNull(parser.parse(receipt.copy(nodes = listOf(marker) + receipt.nodes)))
            assertEquals(draft, parser.parse(receipt.copy(nodes = receipt.nodes + marker)))
        }
    }

    @Test fun sameReceiptPreservesProductFromEitherFrame() {
        val brief = page(local, "付款成功", "实付28元", "店铺：茶馆")
        val detailed = brief.copy(nodes = brief.nodes + UiNodeSnapshot(text = "商品名称：双人茶"))
        for ((first, second) in listOf(brief to detailed, detailed to brief)) {
            val session = AccessibilitySessionDebouncer()
            assertNull(session.offer(first))
            val draft = requireNotNull(session.offer(second.copy(capturedAtEpochMs = 1090)))
            assertEquals("双人茶", draft.note)
            assertEquals(first.capturedAtEpochMs, draft.occurredAtEpochMs)
            assertNull(session.flush(1700))
        }
    }

    @Test fun zeroReceiptsAreSilentlyBlockedEvenIfTheyShowListPrices() {
        for (pkg in all + listOf("com.tencent.mm", "com.eg.android.AlipayGphone")) {
            val receipt = page(pkg, "支付成功", "¥20.00", "实付：0.00元", "商家：示例食堂", "完成")
            assertNull(parser.parse(receipt))
            val session = AccessibilitySessionDebouncer()
            assertNull(session.offer(receipt))
            assertNull(session.flush(1500L))
        }
    }

    @Test fun laterWalletMarkerCancelsPendingStorefrontReceipt() {
        val session = AccessibilitySessionDebouncer()
        val frame = page(mall, "支付成功", "实付33.30元", "商品名称：漫画书")
        assertNull(session.offer(frame))
        assertNull(session.offer(frame.copy(
            capturedAtEpochMs = 1080, nodes = frame.nodes + UiNodeSnapshot(text = "付款方式：微信支付"),
        )))
        assertNull(session.flush(1600))
    }
}
