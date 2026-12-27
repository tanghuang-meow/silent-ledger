package com.tanghuang.silentledger.core.database

import androidx.room.Room
import com.tanghuang.silentledger.core.engine.CompositeBillStatementParser
import com.tanghuang.silentledger.core.engine.LedgerAnalyticsEngine
import com.tanghuang.silentledger.core.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbQuarantineTest {
    private val purchase = ParsedTransactionDraft(
        type = EntryType.EXPENSE, originalAmountMinor = 2850, currency = CurrencyCode.CNY,
        merchant = "示例水站", paymentChannel = "通用小票",
        occurredAtEpochMs = Instant.parse("2026-12-27T03:00:00Z").toEpochMilli(),
        sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = "P1", fingerprint = "paid",
    )
    private val custom = IgnoreRule("receipt", "水站", "小票", onlyZeroAmount = false)
    private val receipt = purchase.copy(originalAmountMinor = 0L, externalTradeNo = "Z1", fingerprint = "zero")
    private val refund = purchase.copy(
        type = EntryType.REFUND, originalAmountMinor = 350L, relatedExternalTradeNo = "P1",
        externalTradeNo = "R1", fingerprint = "refunded", occurredAtEpochMs = purchase.occurredAtEpochMs + 5000,
    )

    private fun exercise(body: suspend LedgerRepository.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SilentLedgerDatabase::class.java).build()
        try {
            withTimeout(30_000) { RoomLedgerRepository(db).body() }
        } finally {
            db.close()
        }
    }

    @Test fun zeroSwipesStayDistinctAndDoNotCountAsTopUpsOrIncome() = exercise {
        val text = """
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
            2026-12-27 13:08:40,生活服务,示例水站,/,饮水,支出,0.00,通用小票,交易成功,Z1 ,A1 ,,
            2026-12-27 13:08:40,生活服务,示例水站,/,饮水,支出,0.00,通用小票,交易成功,Z2 ,A2 ,,
            2026-12-27 13:07:30,生活服务,示例水站,/,充值,支出,10.00,银行卡,交易成功,P1 ,A3 ,,
            2026-12-27 03:06:14,投资理财,余额宝,/,余额宝-收益发放,不计收支,0.12,余额宝,交易成功,T1 , ,,
        """.trimIndent()
        val result = CompositeBillStatementParser().parse(text.toByteArray())
        assertTrue(result.warnings.isEmpty())
        val outcomes = ingestDrafts(result.drafts)
        assertEquals(listOf(true, true, false, false), outcomes.map { (it as IngestOutcome.Inserted).ignored })
        val ignored = observeIgnoredEntries().first()
        assertEquals(2, ignored.size)
        assertTrue(ignored.all { it.type == EntryType.IGNORED && it.originalType == EntryType.EXPENSE })
        assertTrue(ignored.all { it.ignoreReason.orEmpty().contains("零元") && !it.needsCategoryReview })
        assertEquals(setOf("Z1", "Z2"), ignored.map { observeSourcesForEntry(it.id).first().single().externalTradeNo }.toSet())
        val active = observeActiveEntries().first()
        assertEquals(setOf(EntryType.EXPENSE, EntryType.TRANSFER), active.map { it.type }.toSet())
        assertTrue(observePendingDuplicates().first().isEmpty())
        assertTrue(ingestDrafts(result.drafts).all { it is IngestOutcome.Skipped })
        val metrics = LedgerAnalyticsEngine().monthly(active + ignored, 2026, 12)
        assertEquals(1000L, metrics.netExpenseCnyFen)
        assertEquals(0L, metrics.totalIncomeCnyFen)
        assertEquals(0L, metrics.cashInflowCnyFen)
    }

    @Test fun restorePreservesIdAndSourceAcrossReplayAndBackup() = exercise {
        val id = (ingestDraft(receipt) as IngestOutcome.Inserted).entryId
        val source = observeSourcesForEntry(id).first().single()
        assertTrue(runCatching { restoreIgnoredEntry(id, EntryType.IGNORED) }.isFailure)
        restoreIgnoredEntry(id)
        restoreIgnoredEntry(id, EntryType.INCOME)
        assertTrue(observeIgnoredEntries().first().isEmpty())
        val restored = observeActiveEntries().first().single()
        assertEquals(id, restored.id)
        assertEquals(EntryType.EXPENSE, restored.type)
        assertNull(restored.ignoreReason)
        assertEquals(0L, restored.amountCnyFen)
        assertEquals(1, importBackupJson(exportBackupJson()))
        assertEquals(source, observeSourcesForEntry(id).first().single())
        assertTrue(ingestDraft(receipt.copy(fingerprint = "other-export")) is IngestOutcome.Skipped)
        val metrics = LedgerAnalyticsEngine().monthly(observeActiveEntries().first(), 2026, 12)
        assertTrue(metrics.categoryBreakdowns.isEmpty())
        assertEquals(0, metrics.uncategorizedCount)
    }

    @Test fun switchingOffBuiltinKeepsUserRulesAndOriginalDirection() = exercise {
        assertEquals(listOf(IgnoreRule.zero), observeIgnoreRules().first())
        saveIgnoreRule(IgnoreRule.zero.copy(enabled = false))
        saveIgnoreRule(custom.copy(onlyZeroAmount = true))
        val flagged = receipt.copy(type = EntryType.IGNORED, originalType = EntryType.TRANSFER, ignoreReason = "零元")
        assertTrue((ingestDraft(flagged) as IngestOutcome.Inserted).ignored)
        val other = flagged.copy(merchant = "示例食堂", fingerprint = "other", externalTradeNo = "Z2")
        assertFalse((ingestDraft(other) as IngestOutcome.Inserted).ignored)
        assertEquals(EntryType.TRANSFER, observeActiveEntries().first().single().type)
        saveIgnoreRule(IgnoreRule.zero)
        assertTrue(ingestDraft(other) is IngestOutcome.Skipped)
        assertEquals(1, observeIgnoredEntries().first().size)
    }

    @Test fun channelRuleProtectsTopUpsAndOnlyAffectsNewRows() = exercise {
        assertTrue(runCatching { saveIgnoreRule(custom.copy(merchantKeyword = " ")) }.isFailure)
        saveIgnoreRule(custom.copy(merchantKeyword = " 水站 ", paymentChannelContains = " 小票 "))
        assertEquals("小票", observeIgnoreRules().first().last().paymentChannelContains)
        assertTrue((ingestDraft(purchase) as IngestOutcome.Inserted).ignored)
        val topUp = purchase.copy(paymentChannel = "银行卡", externalTradeNo = "P2", fingerprint = "top-up")
        assertFalse((ingestDraft(topUp) as IngestOutcome.Inserted).ignored)
        assertEquals(1, observeActiveEntries().first().size)
        assertTrue(observePendingDuplicates().first().isEmpty())
        deleteIgnoreRule(custom.id)
        assertEquals(listOf(IgnoreRule.zero), observeIgnoreRules().first())
        assertTrue(ingestDraft(purchase) is IngestOutcome.Skipped)
        assertEquals(1, observeIgnoredEntries().first().size)
        assertFalse((ingestDraft(purchase.copy(externalTradeNo = "P3", fingerprint = "after")) as IngestOutcome.Inserted).ignored)
    }

    @Test fun ignoredRefundRelinksWhenRestored() = exercise {
        val expense = (ingestDraft(purchase) as IngestOutcome.Inserted).entryId
        saveIgnoreRule(custom)
        val id = (ingestDraft(refund) as IngestOutcome.Inserted).entryId
        val ignored = observeIgnoredEntries().first().single()
        assertEquals(EntryType.REFUND, ignored.originalType)
        assertNull(ignored.linkedEntryId)
        restoreIgnoredEntry(id, EntryType.REFUND)
        val entries = observeActiveEntries().first()
        assertEquals(expense, entries.single { it.type == EntryType.REFUND }.linkedEntryId)
        assertEquals(2500L, LedgerAnalyticsEngine().monthly(entries, 2026, 12).netExpenseCnyFen)
    }

    @Test fun restoredExpenseReconsidersUnlinkedRefund() = exercise {
        saveIgnoreRule(custom)
        val id = (ingestDraft(purchase) as IngestOutcome.Inserted).entryId
        deleteIgnoreRule(custom.id)
        ingestDraft(refund)
        assertNull(observeActiveEntries().first().single().linkedEntryId)
        restoreIgnoredEntry(id)
        assertEquals(id, observeActiveEntries().first().single { it.type == EntryType.REFUND }.linkedEntryId)
    }

    @Test fun restoringDifferentDirectionPreservesRefundNamespace() = exercise {
        ingestDraft(purchase)
        saveIgnoreRule(custom)
        val sameNumber = refund.copy(externalTradeNo = "P1", relatedExternalTradeNo = null)
        val id = (ingestDraft(sameNumber) as IngestOutcome.Inserted).entryId
        restoreIgnoredEntry(id, EntryType.TRANSFER)
        assertEquals(2, importBackupJson(exportBackupJson()))
        assertTrue(ingestDraft(sameNumber.copy(fingerprint = "again")) is IngestOutcome.Skipped)
        assertTrue(ingestDraft(purchase.copy(fingerprint = "new")) is IngestOutcome.Skipped)
    }

    @Test fun v2RestoresDisabledBuiltinDeletedRulesAndIgnoredRows() = exercise {
        val empty = exportBackupJson()
        ingestDraft(receipt)
        deleteIgnoreRule(IgnoreRule.ZERO_ID)
        saveIgnoreRule(custom)
        saveIgnoreRule(custom.copy(id = "old"))
        deleteIgnoreRule("old")
        ingestDraft(purchase)
        val snapshot = exportBackupJson()
        assertEquals(0, importBackupJson(empty))
        assertEquals(0, importBackupJson(snapshot))
        assertEquals(snapshot, exportBackupJson())
        assertEquals(2, observeIgnoredEntries().first().size)
        val rules = observeIgnoreRules().first()
        assertFalse(rules.first().enabled)
        assertEquals(listOf(IgnoreRule.ZERO_ID, custom.id), rules.map { it.id })
        assertTrue(ingestDraft(receipt) is IngestOutcome.Skipped)
        assertTrue(ingestDraft(purchase) is IngestOutcome.Skipped)
    }

    @Test fun missingV2FieldsCannotWipeLedgerButLegacyV1StillLoads() = exercise {
        ingestDraft(purchase)
        val current = Json.parseToJsonElement(exportBackupJson()).jsonObject
        val removed = JsonObject(current - "ignoreRules")
        val original = current.getValue("entries").jsonArray.single().jsonObject
        val legacy = JsonObject(removed + mapOf(
            "entries" to JsonArray(listOf(JsonObject(original - "originalType" - "ignoreReason"))),
            "version" to JsonPrimitive(1),
        ))
        saveIgnoreRule(custom)
        ingestDraft(receipt)
        val before = exportBackupJson()
        assertTrue(runCatching { importBackupJson(removed.toString()) }.isFailure)
        assertEquals(before, exportBackupJson())
        assertEquals(1, importBackupJson(legacy.toString()))
        assertEquals(listOf(IgnoreRule.zero), observeIgnoreRules().first())
        assertTrue(observeIgnoredEntries().first().isEmpty())
        assertTrue(ingestDraft(purchase) is IngestOutcome.Skipped)
        assertTrue((ingestDraft(receipt) as IngestOutcome.Inserted).ignored)
    }

    @Test fun merchantThenWalletThenOfficialBill() = exercise { handoff(merchantFirst = true) }
    @Test fun walletThenMerchantThenOfficialBill() = exercise { handoff(merchantFirst = false) }

    private suspend fun LedgerRepository.handoff(merchantFirst: Boolean) {
        val wallet = purchase.copy(
            sourceType = SourceType.ALIPAY_ACCESSIBILITY, merchant = "聚合收款平台", externalTradeNo = null,
            fingerprint = "wallet", paymentChannel = "示例银行信用卡(1234)",
        )
        val merchant = wallet.copy(
            sourceType = SourceType.MEITUAN_ACCESSIBILITY, merchant = "示例面馆", note = "牛肉面套餐",
            fingerprint = "store", paymentChannel = "美团支付", occurredAtEpochMs = wallet.occurredAtEpochMs + 90_000,
        )
        val bill = wallet.copy(sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = "P1", fingerprint = "csv")
        val first = if (merchantFirst) merchant else wallet
        val second = if (merchantFirst) wallet else merchant
        val id = (ingestDraft(first) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(second))
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(bill))
        assertTrue(observePendingDuplicates().first().isEmpty())
        val entry = observeActiveEntries().first().single()
        assertEquals(merchant.merchant, entry.merchant)
        assertEquals(merchant.note, entry.note)
        assertEquals(wallet.paymentChannel, entry.accountName)
        assertEquals(2850L, entry.amountCnyFen)
        assertEquals(3, observeSourcesForEntry(id).first().size)
        assertEquals(1, importBackupJson(exportBackupJson()))
        assertTrue(ingestDrafts(listOf(merchant, wallet, bill)).all { it is IngestOutcome.Skipped })
    }
}
