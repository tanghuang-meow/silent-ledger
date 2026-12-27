package com.tanghuang.silentledger.core.database

import androidx.room.Room
import com.tanghuang.silentledger.core.engine.CompositeBillStatementParser
import com.tanghuang.silentledger.core.engine.LedgerAnalyticsEngine
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.SourceType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbTaobaoOrderTest {
    private val header = "交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注"
    private val pending = "2026-03-31\t23:58:01,日用百货,示例淘宝店,/,文具套装,支出,39.90,银行卡,等待确认收货,000123,M01,/"
    private val parser = CompositeBillStatementParser()
    private val analytics = LedgerAnalyticsEngine()

    private fun exercise(body: suspend LedgerRepository.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SilentLedgerDatabase::class.java).build()
        try {
            withTimeout(30_000) { RoomLedgerRepository(db).body() }
        } finally {
            db.close()
        }
    }

    /** Inline text preserves the synthetic order's leading zeroes across file formats. */
    private fun pendingWorkbook(): ByteArray {
        val rows = listOf(header, pending).joinToString("") { row ->
            row.split(',').joinToString("", "<row>", "</row>") { """<c t="inlineStr"><is><t>$it</t></is></c>""" }
        }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write("<worksheet><sheetData>$rows</sheetData></worksheet>".toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    @Test fun pendingWorkbookThenConfirmedCsvAndPartialRefundAcrossMonths() = exercise {
        val initial = parser.parse(pendingWorkbook())
        assertTrue(initial.warnings.isEmpty())
        val paid = ingestDrafts(initial.drafts).single() as IngestOutcome.Inserted
        assertFalse(paid.ignored)
        val original = observeActiveEntries().first().single()
        assertEquals(EntryType.EXPENSE, original.type)
        assertEquals(3990L, analytics.monthly(listOf(original), 2026, 3).netExpenseCnyFen)

        val confirmed = pending.replace("等待确认收货", "交易成功").replace("000123", "000123\t")
        val secondExport = parser.parse("$header\n$confirmed".toByteArray())
        assertTrue(ingestDrafts(secondExport.drafts).single() is IngestOutcome.Skipped)
        assertEquals(original, observeActiveEntries().first().single())
        val source = observeSourcesForEntry(paid.entryId).first().single()
        assertEquals(SourceType.ALIPAY_BILL_IMPORT, source.sourceType)
        assertEquals("000123", source.externalTradeNo)

        // An independent refund file has no merchant order number or matching seller name.
        val refund = "2026-04-03 12:09:00,退款,示例退款平台,/,退款-文具套装,不计收支,9.90,银行卡,退款成功,R02,/,/,000123"
        val credit = parser.parse("$header,原交易订单号\n$refund".toByteArray())
        assertTrue(ingestDrafts(credit.drafts).single() is IngestOutcome.Inserted)
        assertTrue(ingestDrafts(credit.drafts).single() is IngestOutcome.Skipped)
        val entries = observeActiveEntries().first()
        assertEquals(2, entries.size)
        assertEquals(paid.entryId, entries.single { it.type == EntryType.REFUND }.linkedEntryId)
        assertTrue(observePendingDuplicates().first().isEmpty())

        val march = analytics.monthly(entries, 2026, 3)
        assertEquals(3990L, march.cashOutflowCnyFen)
        assertEquals(990L, march.appliedRefundCnyFen)
        assertEquals(3000L, march.netExpenseCnyFen)
        assertEquals(3000L, march.dailyPoints.last().netExpenseCnyFen)
        assertEquals(3000L, march.categoryBreakdowns.single().topMerchants.single().netExpenseCnyFen)
        val april = analytics.monthly(entries, 2026, 4)
        assertEquals(990L, april.cashInflowCnyFen)
        assertEquals(0L, april.totalIncomeCnyFen)
        assertEquals(0L, april.netExpenseCnyFen)
        assertEquals(0, april.unlinkedRefundCount)
    }

    @Test fun unpaidOrderDoesNotReserveTradeNumberBeforePayment() = exercise {
        val waiting = pending.replace("等待确认收货", "等待买家付款")
        val unpaid = parser.parse("$header\n$waiting".toByteArray())
        assertEquals(1, unpaid.skippedRows)
        assertTrue(ingestDrafts(unpaid.drafts).isEmpty())
        assertTrue(observeActiveEntries().first().isEmpty())
        val paid = pending.replace("等待确认收货", "等待卖家发货")
        val shippedLater = parser.parse("$header\n$paid".toByteArray())
        assertTrue(ingestDrafts(shippedLater.drafts).single() is IngestOutcome.Inserted)
        assertTrue(ingestDrafts(parser.parse(pendingWorkbook()).drafts).single() is IngestOutcome.Skipped)
        assertEquals(3990L, observeActiveEntries().first().single().amountCnyFen)
    }
}
