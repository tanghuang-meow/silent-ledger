package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.UiNodeSnapshot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FallbackDebouncerTest {
    private val session = AccessibilitySessionDebouncer()

    private fun page(
        time: Long, shop: String? = null, channel: String? = null, amount: String = "19.90",
        pkg: String = "com.sankuai.meituan",
    ) = ScreenSnapshot(
        packageName = pkg, capturedAtEpochMs = time,
        nodes = buildList {
            add(UiNodeSnapshot(text = "支付成功"))
            add(UiNodeSnapshot(text = "实付：¥$amount"))
            if (shop != null) add(UiNodeSnapshot(text = "商家：$shop"))
            if (channel != null) add(UiNodeSnapshot(text = "支付方式：$channel"))
            add(UiNodeSnapshot(text = "完成"))
        },
    )

    @Test fun placeholderCanFlushWithoutASecondFrame() {
        assertNull(session.offer(page(0)))
        assertNull(session.flush(499))
        val result = requireNotNull(session.flush(500))
        assertEquals("美团消费", result.merchant)
        assertEquals(1990L, result.originalAmountMinor)
        assertEquals(0L, result.occurredAtEpochMs)
        assertNull(session.flush(600))
    }

    @Test fun placeholderDoesNotEmitEarlyOrStarveWhenEventsKeepComing() {
        for (time in 0L until 500L step 10L) assertNull(session.offer(page(time)))
        assertEquals("美团消费", session.offer(page(500))?.merchant)
        assertNull(session.offer(page(501)))
        assertNull(session.flush(1001))
    }

    @Test fun namedFramesReplacePlaceholderButKeepEarlierChannel() {
        assertNull(session.offer(page(0, channel = "银行卡")))
        assertNull(session.offer(page(10)))
        assertNull(session.offer(page(100, "青山面馆")))
        val result = requireNotNull(session.offer(page(180, "青山面馆")))
        assertEquals("青山面馆", result.merchant)
        assertEquals("银行卡", result.paymentChannel)
        assertEquals(100L, result.occurredAtEpochMs)
        assertNull(session.flush(750))
    }

    @Test fun redrawCannotEraseTheKnownNameOrTriggerAnEarlyEmission() {
        assertNull(session.offer(page(0, "青山面馆")))
        assertNull(session.offer(page(150, channel = "银行卡")))
        assertNull(session.flush(499))
        val result = requireNotNull(session.flush(500))
        assertEquals("青山面馆", result.merchant)
        assertEquals("银行卡", result.paymentChannel)
        assertEquals(0L, result.occurredAtEpochMs)
        assertNull(session.offer(page(600)))
        assertNull(session.flush(1100))
    }

    @Test fun firstNameAfterFallbackIsTheSamePaymentButASecondKnownNameIsIndependent() {
        assertNull(session.offer(page(0)))
        assertEquals("美团消费", session.flush(500)?.merchant)
        assertNull(session.offer(page(600, "青山面馆")))
        assertNull(session.offer(page(610, "青山面馆")))
        assertNull(session.offer(page(620)))
        assertNull(session.offer(page(650, "晨光书店")))
        assertNull(session.offer(page(660)))
        assertEquals("晨光书店", session.offer(page(680, "晨光书店"))?.merchant)
        // The first name shares the original signature's cooldown, not a new 45 s window.
        assertNull(session.offer(page(44_000, "青山面馆")))
        assertNull(session.flush(44_500))
        assertNull(session.offer(page(45_000, "青山面馆")))
        assertEquals("青山面馆", session.offer(page(45_010, "青山面馆"))?.merchant)
    }

    @Test fun amountOnlyMatchingEndsAfterShortWindow() {
        assertNull(session.offer(page(0)))
        assertEquals("美团消费", session.flush(500)?.merchant)
        assertNull(session.offer(page(2501)))
        assertNull(session.offer(page(2510, "晨光书店")))
        assertEquals("晨光书店", session.offer(page(2550, "晨光书店"))?.merchant)
    }

    @Test fun differentPackageAndDifferentAmountCannotBeAbsorbedByPlaceholder() {
        assertNull(session.offer(page(0)))
        assertEquals("美团消费", session.flush(500)?.merchant)
        val ali = "com.eg.android.AlipayGphone"
        assertNull(session.offer(page(520, "青山面馆", pkg = ali)))
        assertEquals("青山面馆", session.offer(page(550, "青山面馆", pkg = ali))?.merchant)
        assertNull(session.offer(page(570, "晨光书店", amount = "19.91")))
        assertEquals(1991L, session.offer(page(600, "晨光书店", amount = "19.91"))?.originalAmountMinor)
    }

    @Test fun invalidPageCancelsPlaceholderAndResetClearsTransitionHistory() {
        assertNull(session.offer(page(0)))
        assertNull(session.offer(page(200).copy(nodes = listOf(UiNodeSnapshot(text = "订单详情")))))
        assertNull(session.flush(500))
        assertNull(session.offer(page(600)))
        assertEquals("美团消费", session.flush(1100)?.merchant)
        session.reset()
        assertNull(session.offer(page(1150, "青山面馆")))
        assertEquals("青山面馆", session.offer(page(1200, "青山面馆"))?.merchant)
    }

    @Test fun fastWalletDoesNotLoseItsSingleFrameWhenStoreReturns() {
        val wallet = page(0, "示例餐厅", "示例银行储蓄卡(1234)", pkg = "com.eg.android.AlipayGphone")
        assertNull(session.offer(wallet))
        // Store receipt explicitly routes back to the wallet, so the store itself is rejected.
        assertNull(session.offer(page(200, "示例餐厅", "支付宝")))
        assertEquals("示例银行储蓄卡(1234)", session.flush(700)?.paymentChannel)
        assertNull(session.flush(900))
    }

    @Test fun invalidFutureTimestampCannotPoisonSubsequentValidCaptures() {
        assertNull(session.offer(page(Long.MAX_VALUE, "示例茶店")))
        assertNull(session.offer(page(10, "示例茶店")))
        assertEquals("示例茶店", session.flush(510)?.merchant)
    }

    @Test fun differentKnownCardsAreIndependentEvenForTheSameShopAndAmount() {
        assertNull(session.offer(page(100, "示例茶店", "示例银行储蓄卡(1234)")))
        assertEquals("示例银行储蓄卡(1234)", session.flush(600)?.paymentChannel)
        assertNull(session.offer(page(6200, "示例茶店", "示例银行储蓄卡(5678)")))
        assertEquals("示例银行储蓄卡(5678)", session.flush(6700)?.paymentChannel)
        assertNull(session.offer(page(7000, "示例茶店", "示例银行储蓄卡(1234)")))
        assertNull(session.flush(7500))
    }

    @Test fun redrawWithGenericChannelCannotDiscardBankTail() {
        assertNull(session.offer(page(10, "示例茶店", "示例银行储蓄卡(1234)")))
        assertEquals("示例银行储蓄卡(1234)", session.offer(page(100, "示例茶店", "银行卡"))?.paymentChannel)
    }

    @Test fun multiplePackagesCanDrainInOrderWithoutReschedulingLaterThanTheFirstDeadline() {
        val wallet = page(0, "茶店", pkg = "com.eg.android.AlipayGphone")
        val store = page(70, "饭店")
        assertEquals(CaptureStage.WAITING, session.offerDiagnosed(wallet).stage)
        assertEquals(500L, session.nextFlushAtEpochMs)
        assertNull(session.offer(store))
        assertEquals(500L, session.nextFlushAtEpochMs)
        assertEquals(listOf("茶店", "饭店"), session.flushReady(570).map { it.merchant })
        assertNull(session.nextFlushAtEpochMs)
        assertEquals(emptyList<String>(), session.flushReady(1000).map { it.merchant })
    }

    @Test fun diagnosticsReportCooldownAndHistoricalVetoSeparatelyFromEmission() {
        val frame = page(50, "茶店")
        val diagnostic = session.offerDiagnosed(frame)
        assertEquals(AccessibilityParseDiagnostics.diagnose(frame), diagnostic.diagnostic)
        assertEquals(CaptureStage.WAITING, diagnostic.stage)
        val confirmed = session.offerDiagnosed(page(60, "茶店"))
        assertEquals(CaptureStage.EMITTED, confirmed.stage)
        assertEquals("茶店", confirmed.emitted?.merchant)
        assertEquals(false, "茶店" in confirmed.toString())
        assertEquals(CaptureStage.COOLDOWN, session.offerDiagnosed(page(70, "茶店")).stage)
        assertEquals(CaptureStage.REJECTED, session.offerDiagnosed(page(80).copy(nodes = emptyList())).stage)
        assertNull(session.nextFlushAtEpochMs)
    }
}
