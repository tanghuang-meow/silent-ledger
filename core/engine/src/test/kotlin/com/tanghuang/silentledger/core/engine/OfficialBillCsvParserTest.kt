package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.SourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.charset.Charset
import java.time.Instant

/** Only fictional records; keep the order and punctuation of personal statement exports. */
class OfficialBillCsvParserTest {
    private val parser = CompositeBillCsvParser()
    private val wechat = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注"
    private val alipay = "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注,"
    private val legacy = "交易号,商家订单号,交易创建时间,付款时间 ,最近修改时间,交易来源地,类型,交易对方," +
        "商品名称 ,金额（元）,收/支,交易状态 ,服务费（元）,成功退款（元）,备注,资金状态"
    private val time = "2026-03-01 00:10:23"
    private val epoch = Instant.parse("2026-02-28T16:10:23Z").toEpochMilli()
    private val purchase = "$time,商户消费,花店,鲜花,支出,￥100.00,零钱,支付成功,0001,M01,/"
    private val refund = "2026-04-02 19:31:15,商户消费-退款,花店,鲜花,收入,¥30.00,零钱,退款成功,0002,M01,/"
    private val aliPurchase = "$time,餐饮美食,咖啡店,test@example.com,摩卡,支出,12.34,花呗,交易成功,A01,M01,,"
    private val aliRefund = "2026-03-03 21:00:00,退款,咖啡店,/,退款-摩卡,不计收支,1.23,花呗,退款成功,R01,M01,,"

    private fun parse(text: String) = parser.parse(text.toByteArray())
    private fun assertRejected(bytes: ByteArray) {
        val result = parser.parse(bytes, "private@example.org")
        assertTrue(result.drafts.isEmpty())
        assertTrue(result.warnings.isNotEmpty())
        assertFalse(result.warnings.any { it.contains("private") })
    }

    @Test
    fun wechatBomAndMetadata() {
        val raw = "\uFEFF微信支付账单明细\r\n昵称：[\"测试]\r\n" +
            "支出：1笔,合计100元\r\n\r\n$wechat\r\n$purchase\r\n"
        val result = WeChatBillCsvParser().parse(raw.toByteArray(), "支付宝.csv")
        val item = result.drafts.single()
        assertEquals(SourceType.WECHAT_BILL_IMPORT, item.sourceType)
        assertEquals(EntryType.EXPENSE, item.type)
        assertEquals(CurrencyCode.CNY, item.currency)
        assertEquals(10000L, item.originalAmountMinor)
        assertEquals(10000L, item.explicitCnyFen)
        assertEquals(epoch, item.occurredAtEpochMs)
        assertEquals("零钱", item.paymentChannel)
        assertEquals("花店", item.merchant)
        assertEquals("", item.note)
        assertTrue(result.warnings.isEmpty())
        assertEquals(0, result.skippedRows)
    }

    @Test
    fun escapedQuotesCommasMultilineAndTrailingTabs() {
        val row = "$time,商户消费,\"花店,\"\"东门\"\"\",\"鲜花,\r\n\r\n十枝\",支出,\"¥1,234.56\"," +
            "招商银行储蓄卡(1234),支付成功,000000001234567890123456789\t,00102\t,\"发票,已收\""
        val result = parse("$wechat\r\n$row\r\n$purchase")
        assertEquals(2, result.drafts.size)
        val item = result.drafts.first()
        assertEquals("花店,\"东门\"", item.merchant)
        assertEquals(123456L, item.originalAmountMinor)
        assertEquals("000000001234567890123456789", item.externalTradeNo)
        assertEquals("00102", item.merchantOrderNo)
        assertEquals("发票,已收", item.note)
        assertEquals("招商银行储蓄卡(1234)", item.paymentChannel)
        assertFalse(item.rawSnippet.contains("123456789"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["GBK", "GB18030", "UTF-8"])
    fun alipayEncodingsAndTrailingComma(charset: String) {
        val peer = if (charset == "GB18030") "咖啡店☕" else "咖啡店"
        val raw = "支付宝电子客户回单\n$alipay\n" + aliPurchase.replace("咖啡店", peer)
        val item = AlipayBillCsvParser().parse(raw.toByteArray(Charset.forName(charset))).drafts.single()
        assertEquals(SourceType.ALIPAY_BILL_IMPORT, item.sourceType)
        assertEquals(1234L, item.originalAmountMinor)
        assertEquals("花呗", item.paymentChannel)
        assertEquals("A01", item.externalTradeNo)
        assertEquals("M01", item.merchantOrderNo)
        assertEquals(peer, item.merchant)
        assertFalse(item.rawSnippet.contains("example"))
    }

    @Test
    fun alipayMobileReorderedPaddedFieldsAndNoRemark() {
        val header = "收/支  ,交易对方 ,对方账号 ,商品说明,收/付款方式,金额,交易状态 ,交易分类,交易订单号,商家订单号,交易时间,"
        val row = "收入,测试公司,/,工资,余额,2000.00,交易成功,工资理财,000012\t,/,2026/3/1 0:10:23,"
        val result = parser.parse("\uFEFF$header\r$row\r".toByteArray(), "微信.csv")
        val item = result.drafts.single()
        assertEquals(SourceType.ALIPAY_BILL_IMPORT, item.sourceType)
        assertEquals(EntryType.INCOME, item.type)
        assertEquals(200000L, item.originalAmountMinor)
        assertEquals(epoch, item.occurredAtEpochMs)
        assertNull(item.merchantOrderNo)
    }

    @Test
    fun alipayDesktopPrefersPaymentTimeAndKeepsGrossDespiteRefundTotal() {
        val row = "0007,AA,2026-02-28 23:59:58,$time,,网页,购物,书店,书,90.00,支出,交易成功,0,28.00,,已支出"
        val result = parse("$legacy\n$row\n--------------------\n共1笔记录")
        val item = result.drafts.single()
        assertEquals(9000L, item.originalAmountMinor)
        assertEquals(epoch, item.occurredAtEpochMs)
        assertEquals("0007", item.externalTradeNo)
        assertNull(item.paymentChannel)
        assertEquals(0, result.skippedRows)
        assertTrue(result.warnings.single().contains("退款明细"))
    }

    @Test
    fun legacyMissingPaymentTimeFallsBackToCreation() {
        val row = "0007,AA,$time, ,,,购物,书店,书,90.00,支出,交易成功,0,0.00,,已支出"
        val result = parse("$legacy\n$row")
        assertEquals(epoch, result.drafts.single().occurredAtEpochMs)
        assertTrue(result.warnings.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["零钱提现", "零钱通转入", "零钱通转出", "信用卡还款", "其他"])
    fun wechatNeutralFlowsAreTransfers(kind: String) {
        val row = "$time,$kind,零钱通,/,/,20,/,交易成功,/,/,/"
        val item = parse("$wechat\n$row").drafts.single()
        assertEquals(EntryType.TRANSFER, item.type)
        assertNull(item.externalTradeNo)
        assertNull(item.paymentChannel)
    }

    @Test
    fun repaymentsAreNotExpenses() {
        val row = aliPurchase.replace("餐饮美食", "花呗还款")
        assertEquals(EntryType.TRANSFER, parse("$alipay\n$row").drafts.single().type)
    }

    @ParameterizedTest
    @ValueSource(strings = ["已全额退款", "已退款(￥30.00)", "对方已退还", "已部分退款", "已退款（¥30.00）"])
    fun refundStatusAloneCannotCreateCashflow(state: String) {
        val result = parse("$wechat\n" + purchase.replace("支付成功", state))
        assertTrue(result.warnings.single().contains("已保留原支出"))
        assertEquals(EntryType.EXPENSE, result.drafts.single().type)
        assertEquals(10000L, result.drafts.single().originalAmountMinor)
    }

    @Test
    fun explicitRefundBeforeExpensePreventsDoubleCounting() {
        val original = purchase.replace("支付成功", "已退款(￥30.00)")
        val result = parse("$wechat\n$refund\n$original")
        assertTrue(result.warnings.isEmpty())
        assertEquals(listOf(EntryType.REFUND, EntryType.EXPENSE), result.drafts.map { it.type })
        val (credit, debit) = result.drafts
        assertEquals(debit.externalTradeNo, credit.relatedExternalTradeNo)
        assertEquals("0002", credit.externalTradeNo)
        assertEquals(7000L, debit.originalAmountMinor - credit.originalAmountMinor)
        assertTrue(credit.occurredAtEpochMs > debit.occurredAtEpochMs)
    }

    @Test
    fun explicitOriginalNumberWorksAcrossUnrelatedBatches() {
        val row = aliRefund + "00000000123\t"
        val result = parse(alipay + "原交易订单号\n$row")
        val item = result.drafts.single()
        assertEquals(EntryType.REFUND, item.type)
        assertEquals("00000000123", item.relatedExternalTradeNo)
        assertEquals("R01", item.externalTradeNo)
    }

    @Test
    fun distinctRefundTradeNumberColumn() {
        val row = refund.replace("0002", "0001")
        val item = parse("$wechat,退款单号\n$row,R02").drafts.single()
        assertEquals("R02", item.externalTradeNo)
        assertEquals("0001", item.relatedExternalTradeNo)
    }

    @Test
    fun refundOriginalNumberInNote() {
        val row = aliRefund.trimEnd(',') + ",原交易订单号：A0012,"
        assertEquals("A0012", parse("$alipay\n$row").drafts.single().relatedExternalTradeNo)
    }

    @Test
    fun aliNeutralRefundUsesUniqueMerchantOrder() {
        val result = parse("$alipay\n$aliPurchase\n$aliRefund")
        val item = result.drafts.last()
        assertEquals(EntryType.REFUND, item.type)
        assertEquals("R01", item.externalTradeNo)
        assertEquals("A01", item.relatedExternalTradeNo)
    }

    @Test
    fun refundRepeatingTradeNumberDoesNotCollideWithPurchase() {
        val row = refund.replace("0002", "0001")
        val (credit, debit) = parse("$wechat\n$row\n$purchase").drafts
        assertEquals("0001", credit.relatedExternalTradeNo)
        assertNull(credit.externalTradeNo)
        assertNotEquals(credit.fingerprint, debit.fingerprint)
    }

    @Test
    fun ambiguousMerchantOrderIsNotLinked() {
        val second = purchase.replace("0001", "0003")
        val result = parse("$wechat\n$purchase\n$second\n$refund")
        assertNull(result.drafts.last().relatedExternalTradeNo)
    }

    @Test
    fun doesNotInferRefundLinkFromAmountOrMerchantAlone() {
        val result = parse("$wechat\n$purchase\n" + refund.replace("M01", "/"))
        assertEquals(EntryType.REFUND, result.drafts.last().type)
        assertNull(result.drafts.last().relatedExternalTradeNo)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "等待确认收货", "待确认收货", "等待收货", "待收货", "等待买家确认收货", "等待发货", "待发货",
        "等待卖家发货", "等待商家发货", "等待对方发货", "卖家已发货", "商家已发货", "等待\t确认 收货",
        "等待卖家发货（买家已付款）", "卖家已发货，等待买家确认收货",
    ])
    fun alipayPaidOrderKeepsItsIdentityAfterDelivery(state: String) {
        val order = "$time,日用百货,示例淘宝店,/,笔记本,支出,19.90,银行卡,交易成功,000123,M02,,"
        val before = parse("$alipay\n" + order.replace("交易成功", state))
        assertEquals(0, before.skippedRows)
        assertTrue(before.warnings.isEmpty())
        val expense = before.drafts.single()
        assertEquals(EntryType.EXPENSE, expense.type)
        assertEquals(1990L, expense.originalAmountMinor)
        assertEquals("000123", expense.externalTradeNo)
        val confirmed = parse("$alipay\n$order").drafts.single()
        assertEquals(confirmed.fingerprint, expense.fingerprint)
    }

    @Test
    fun refundCanReferenceAnOrderBeforeDelivery() {
        val order = aliPurchase.replace("交易成功", "等待确认收货")
        val (credit, debit) = parse("$alipay\n$aliRefund\n$order").drafts
        assertEquals(EntryType.REFUND, credit.type)
        assertEquals("A01", credit.relatedExternalTradeNo)
        assertEquals(debit.externalTradeNo, credit.relatedExternalTradeNo)
        assertNotEquals(debit.fingerprint, credit.fingerprint)
    }

    @Test
    fun awaitingDeliveryAloneCannotCreateSellerIncomeOrOtherPlatformPayments() {
        val order = aliPurchase.replace("交易成功", "等待确认收货")
        for (direction in listOf("收入", "不计收支", "/")) {
            assertRejected(("$alipay\n" + order.replace("支出", direction)).toByteArray())
        }
        assertRejected(("$wechat\n" + purchase.replace("支付成功", "待发货")).toByteArray())
        assertRejected(("$alipay\n" + order.replace("等待确认收货", "待发货状态待核实")).toByteArray())
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "交易关闭", "待付款", "等待买家付款", "等待付款", "交易失败", "支付失败", "未支付", "已取消", "退款中",
        "待支付", "失败", "等待买家支付", "已下单待付款", "待发货（交易关闭）", "等待确认收货-扣款失败",
        "卖家已发货（货到付款）", "商家已发货-等待买家支付", "下单成功等待买家付款", "支付未成功", "付款未完成",
    ])
    fun unsettledRecordsAreSkipped(state: String) {
        val result = parse("$alipay\n" + aliPurchase.replace("交易成功", state))
        assertEquals(1, result.skippedRows)
        assertTrue(result.drafts.isEmpty())
        assertTrue(result.warnings.isEmpty())
    }

    @Test
    fun zeroAmountReceiptIsQuarantinedWithAStableSource() {
        val result = parse("$wechat\n" + purchase.replace("￥100.00", "0.00"))
        val receipt = result.drafts.single()
        assertEquals(0, result.skippedRows)
        assertTrue(result.warnings.isEmpty())
        assertEquals(EntryType.IGNORED, receipt.type)
        assertEquals(EntryType.EXPENSE, receipt.originalType)
        assertEquals("零元预付/小票记录", receipt.ignoreReason)
        assertEquals(0L, receipt.originalAmountMinor)
        assertEquals(0L, receipt.explicitCnyFen)
        assertEquals("0001", receipt.externalTradeNo)
        val replay = parse("$wechat\n" + purchase.replace("￥100.00", "¥0")).drafts.single()
        assertEquals(receipt.fingerprint, replay.fingerprint)
    }

    @ParameterizedTest
    @ValueSource(strings = ["\t", "   ", "\t  \t", "\u3000", "\u00a0\t"])
    fun dateAndTimeMayBeSeparatedByTabsAndWideSpaces(separator: String) {
        val raw = aliPurchase.replace(time, "2026-03-01" + separator + "00:10:23")
        val item = parse("$alipay\n$raw").drafts.single()
        assertEquals(epoch, item.occurredAtEpochMs)
        assertEquals(EntryType.EXPENSE, item.type)
        assertNull(item.ignoreReason)
        assertNull(item.originalType)
    }

    @ParameterizedTest
    @ValueSource(strings = ["GB18030", "UTF-8"])
    fun mixedPrepaidStatementKeepsRealTopUpSeparateFromZeroReceipts(charset: String) {
        // Fictional merchants, locations and identifiers. Preserve the source layout, including
        // the padded order numbers, sparse fields, tabs and incomplete public transit rows.
        val sample = listOf(
            alipay,
            "2026-03-01\t16:01:52,交通出行,测试公交,abc***@example.org,西桥",
            "2026-03-01\t12:44:17,生活服务,示例供水,foo***@example.org,共享饮水,支出,0.00,通用小票,交易成功,000001 ,00101 ,,",
            "2026-03-01\t12:44:13,生活服务,示例供水,foo***@example.org,共享饮水,支出,0.00,通用小票,交易成功,000002 ,00102 ,,",
            "2026-03-01\t11:48:04,餐饮美食,示例学校,uni***@example.org,食堂窗口,支出,0.00,一卡通余额,交易成功,000003 ,A03 ,,",
            "2026-03-01\t05:13:22,投资理财,余额宝,/,余额宝-收益发放,不计收支,0.12,余额宝,交易成功,000004 , ,,",
            "2026-03-01\t03:30:00,生活服务,示例供水,/,宿舍饮水充值,支出,30.00,花呗,交易成功,000005 ,A05 ,,",
            "2026-02-28\t18:59:26,教育培训,测试公交,abc***@example.org,示例学校",
        ).joinToString("\r\n")
        val result = AlipayBillCsvParser().parse(sample.toByteArray(Charset.forName(charset)))
        assertEquals(2, result.skippedRows)
        assertEquals(listOf("第 2 行", "第 8 行"), result.warnings.map { it.take(5) })
        assertTrue(result.warnings.none { it.contains("example.org") || it.contains("公交") })
        val receipts = result.drafts.filter { it.type == EntryType.IGNORED }
        assertEquals(listOf("000001", "000002", "000003"), receipts.map { it.externalTradeNo })
        assertEquals(listOf("00101", "00102", "A03"), receipts.map { it.merchantOrderNo })
        assertEquals(listOf("通用小票", "通用小票", "一卡通余额"), receipts.map { it.paymentChannel })
        assertEquals(3, receipts.map { it.fingerprint }.distinct().size)
        assertTrue(receipts.all { it.originalType == EntryType.EXPENSE && it.originalAmountMinor == 0L })
        assertEquals(12L, result.drafts.single { it.type == EntryType.TRANSFER }.originalAmountMinor)
        assertEquals(3000L, result.drafts.single { it.type == EntryType.EXPENSE }.originalAmountMinor)
        assertTrue(result.drafts.none { it.type == EntryType.INCOME })
    }

    @Test
    fun failedZeroReceiptsDoNotEnterQuarantine() {
        val result = parse("$alipay\n" + aliPurchase.replace("12.34", "0.00").replace("交易成功", "交易关闭"))
        assertEquals(1, result.skippedRows)
        assertTrue(result.drafts.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["\n", "\r\n", "\r"])
    fun embeddedNewlinesInTransitDescriptionPreserveCellBoundaries(newline: String) {
        val description = "\"西桥,北站" + newline + "\"\"换乘\"\"" + newline + "校门\""
        val row = aliPurchase.replace("咖啡店", "示例公交").replace("摩卡", description)
        val result = parse("$alipay\r\n$row\r\n$aliRefund")
        assertEquals(2, result.drafts.size)
        assertTrue(result.warnings.isEmpty())
        val first = result.drafts.first()
        assertEquals("示例公交", first.merchant)
        assertEquals(1234L, first.originalAmountMinor)
        assertEquals("A01", first.externalTradeNo)
        assertEquals("花呗", first.paymentChannel)
    }

    @Test
    fun splitUnquotedDescriptionCannotBorrowFieldsFromNextPayment() {
        val split = aliPurchase.replace("摩卡", "西桥\n北站")
        val result = parse("$alipay\n$split\n$aliPurchase")
        assertEquals(2, result.skippedRows)
        assertEquals(2, result.warnings.size)
        assertEquals("A01", result.drafts.single().externalTradeNo)
    }

    @Test
    fun openQuoteAtEofSkipsOnlyUnfinishedRecordWithExplicitWarning() {
        val truncated = "2026-03-01\t10:10:30,交通出行,示例公交,/,\"北站\r\n更长的内容"
        val result = parse("$alipay\r\n$aliPurchase\r\n$truncated")
        assertEquals("A01", result.drafts.single().externalTradeNo)
        assertEquals(1, result.skippedRows)
        val warning = result.warnings.single()
        assertTrue(warning.startsWith("第 3 行"))
        assertTrue("引号未闭合" in warning)
        assertFalse("北站" in warning)
    }

    @Test
    fun fingerprintStableAcrossFilenamesMetadataAndUpdatedRefundStatus() {
        val first = parser.parse("$wechat\n$purchase".toByteArray(), "one").drafts.single()
        val updated = purchase.replace("支付成功", "已全额退款").replace("0001", "0001\t")
        val next = parser.parse("前言\n$wechat\n$updated\n".toByteArray(), "two").drafts.single()
        assertEquals(first.fingerprint, next.fingerprint)
        val distinct = parse("$wechat\n" + purchase.replace("0001", "0002")).drafts.single()
        assertNotEquals(first.fingerprint, distinct.fingerprint)
    }

    @Test
    fun unnumberedRowsUseSemanticFingerprint() {
        val row = purchase.replace("0001", "/")
        val diff = row.replace("100.00", "100.01")
        val result = parse("$wechat\n$row\n$diff\n$row")
        assertEquals(3, result.drafts.size)
        assertEquals(result.drafts.first().fingerprint, result.drafts.last().fingerprint)
        assertNotEquals(result.drafts.first().fingerprint, result.drafts[1].fingerprint)
    }

    @Test
    fun platformSpecificParsersCheckHeader() {
        assertTrue(WeChatBillCsvParser().parse("$alipay\n$aliPurchase".toByteArray()).drafts.isEmpty())
        assertTrue(AlipayBillCsvParser().parse("$wechat\n$purchase".toByteArray()).drafts.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["1e3", "-12", "￥-1.00", "USD2", "\"1,00.00\"", "90.123", "92233720368547758.08", "1,234.56"])
    fun corruptAmountDoesNotShiftColumnsOrThrow(amount: String) {
        val bad = purchase.replace("￥100.00", amount).replace("花店", "private@example.org")
        val result = parse("$wechat\n$bad\n$purchase")
        assertEquals(1, result.skippedRows)
        assertEquals("花店", result.drafts.single().merchant)
        assertFalse(result.warnings.single().contains("private"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["2026-02-29 00:01:01", "2025-10-02 24:00:00", "bad timestamp", "1969-12-31 10:20:40"])
    fun timestampsAreStrict(timestamp: String) {
        val result = parse("$wechat\n" + purchase.replace(time, timestamp))
        assertEquals(1, result.skippedRows)
        assertTrue(result.drafts.isEmpty())
    }

    @Test
    fun warningsUsePhysicalLineNumbersAndKeepSensitiveFieldsOut() {
        val row = purchase.replace("鲜花", "\"鲜花\r\n两支\"").replace(",/", ",13800000000")
        val bad = purchase.replace("支出", "private@example.org")
        val result = parse("$wechat\r\n$row\r\n$bad")
        assertTrue(result.warnings.single().startsWith("第 4 行"))
        assertFalse(result.warnings.single().contains("private"))
        assertFalse(result.drafts.single().note.contains("13800000000"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["商\"户", "\"花店\"字符"])
    fun brokenQuotesRejectTheWholeFile(value: String) {
        val bad = purchase.replace("花店", value)
        assertRejected("$wechat\n$purchase\n$bad".toByteArray())
    }

    @Test
    fun wrongOrAmbiguousHeaders() {
        assertRejected("交易时间,交易对方,金额,收/支\n2026-01-01,商店,1,支出".toByteArray())
        assertRejected("$wechat,交易单号\n$purchase,NO".toByteArray())
        assertRejected("文件说明\n无表头\n$purchase".toByteArray())
    }

    @Test
    fun emptyBinaryOversizedAndDamagedBomFiles() {
        assertRejected(byteArrayOf())
        assertRejected(byteArrayOf(0x50, 0x4B, 0, 0))
        assertRejected(ByteArray(8 * 1024 * 1024 + 1))
        assertRejected("\uFEFF$wechat\n$purchase".toByteArray() + byteArrayOf(0x81.toByte()))
    }

    @Test
    fun limitsFieldLengthColumnCountAndNumberOfDiagnostics() {
        assertRejected(("$wechat\n$purchase\n" + "a".repeat(8193)).toByteArray())
        assertRejected(("$wechat\n$purchase\n" + ",".repeat(68)).toByteArray())
        val result = parse("$wechat\n" + "malformed\n".repeat(500))
        assertEquals(500, result.skippedRows)
        assertEquals(20, result.warnings.size)
    }

    @Test
    fun excessivelyLongIdentifiersCannotInvalidateOtherRowsDuringIngestion() {
        val overlong = purchase.replace("0001", "a".repeat(1025))
        val longMerchant = purchase.replace("花店", "花".repeat(4097))
        val result = parse("$wechat\n$overlong\n$longMerchant\n$purchase")
        assertEquals(2, result.skippedRows)
        assertEquals("0001", result.drafts.single().externalTradeNo)
    }

    @Test
    fun rejectsExcessiveRowsWithoutPartiallyImportingTheFile() {
        val file = "$wechat\n$purchase\n" + "a\n".repeat(50_000)
        assertRejected(file.toByteArray())
    }

    @ParameterizedTest
    @ValueSource(strings = ["支付不成功", "交易尚未完成", "未交易成功", "预授权成功", "冻结成功", "订单创建成功",
        "下单成功", "取消支付成功", "授权完成", "支付已拒付", "已发货，待用户支付", "未发货，未付款"])
    fun unrelatedOrNegatedSuccessDoesNotConsumeTheOrderIdentity(status: String) {
        val invalid = aliPurchase.replace("交易成功", status)
        val result = parse("$alipay\n$invalid\n$aliPurchase")
        assertEquals(1, result.skippedRows)
        assertEquals(1234L, result.drafts.single().originalAmountMinor)
    }

    @ParameterizedTest
    @ValueSource(strings = ["交易成功（退款中）", "已付款，退款失败", "支付成功-退款已取消"])
    fun failedRefundDoesNotUndoAnExplicitlySettledDebit(status: String) {
        val result = parse("$alipay\n" + aliPurchase.replace("交易成功", status))
        assertEquals(EntryType.EXPENSE, result.drafts.single().type)
        assertTrue(parse("$alipay\n" + aliRefund.replace("退款成功", status)).drafts.isEmpty())
    }

    @Test fun preambleMentionsColumnsBeforeAWhitespacePaddedHeader() {
        val header = wechat.replace("交易对方", "交易 对方").replace("收/支", "收 ／ 支")
        val csv = "说明：请核对交易对方,金额及交易单号\n$header\n$purchase"
        assertEquals("0001", parse(csv).drafts.single().externalTradeNo)
    }

    @ParameterizedTest
    @ValueSource(strings = ["金额", "交易金额（元）", "收支类型", "交易状态", "微信支付单号"])
    fun conflictingHeaderAliasesCannotSilentlyPickOneColumn(alias: String) {
        assertRejected("$wechat,$alias\n$purchase,999".toByteArray())
    }

    @Test fun explicitRefundDirectionAndBankPostedStatusAreSupported() {
        val r = aliRefund.replace("不计收支", "退款")
        assertEquals(EntryType.REFUND, parse("$alipay\n$r").drafts.single().type)
        assertEquals(EntryType.EXPENSE, parse("$alipay\n" + aliPurchase.replace("交易成功", "已扣款")).drafts.single().type)
    }

    @ParameterizedTest
    @ValueSource(strings = ["+999999999-12-31 23:59:59", "+999999999-12-31T23:59:59Z", "2026-02-30T12:00:00Z"])
    fun dateOutsideEpochDoesNotAbortOtherRecords(stamp: String) {
        val broken = purchase.replace(time, stamp)
        val parsed = parse("$wechat\n$broken\n$purchase")
        assertEquals(1, parsed.skippedRows)
        assertEquals(epoch, parsed.drafts.single().occurredAtEpochMs)
        assertTrue(parsed.warnings.single().contains("第 2 行"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["支付成功后扣款已撤销", "未付款成功", "未扣款成功", "交易成功后已冲正",
        "交易成功后已作废", "交易成功后已冲销", "支付成功（已取消）"])
    fun reversedDebitsDoNotClaimTheTradeId(status: String) {
        val parsed = parse("$alipay\n" + aliPurchase.replace("交易成功", status))
        assertTrue(parsed.drafts.isEmpty())
    }
}
