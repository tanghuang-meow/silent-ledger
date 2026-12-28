package com.tanghuang.silentledger.core.database

import androidx.room.Room
import com.tanghuang.silentledger.core.engine.CompositeAccessibilityParser
import com.tanghuang.silentledger.core.engine.CompositeBillStatementParser
import com.tanghuang.silentledger.core.engine.LedgerAnalyticsEngine
import com.tanghuang.silentledger.core.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbMerchantRecoveryTest {
    private val time = Instant.parse("2026-03-12T04:00:00Z").toEpochMilli()
    private val wallet = ParsedTransactionDraft(
        type = EntryType.EXPENSE, originalAmountMinor = 1990, currency = CurrencyCode.CNY,
        merchant = "支付宝消费", paymentChannel = "银行卡", occurredAtEpochMs = time,
        sourceType = SourceType.ALIPAY_ACCESSIBILITY, fingerprint = "wallet",
    )
    private val statement = wallet.copy(
        merchant = "示例面馆", paymentChannel = "示例银行信用卡(1234)", occurredAtEpochMs = time + 45_000,
        sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = "A1", fingerprint = "bill",
    )
    private val shop = wallet.copy(
        merchant = "示例餐厅", paymentChannel = "美团极速支付", note = "双人套餐", occurredAtEpochMs = time + 1800,
        sourceType = SourceType.MEITUAN_ACCESSIBILITY, fingerprint = "shop",
    )

    private fun exercise(body: suspend LedgerRepository.() -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SilentLedgerDatabase::class.java).build()
        try {
            withTimeout(30_000) { RoomLedgerRepository(db).body() }
        } finally {
            db.close()
        }
    }

    @Test fun quickCheckoutThenOfficialStatementRecoversMerchantAndCategory() = exercise {
        val snapshot = ScreenSnapshot(
            packageName = "com.eg.android.AlipayGphone", capturedAtEpochMs = time,
            nodes = listOf("支付成功", "¥19.90", "付款方式：银行卡").map { UiNodeSnapshot(text = it) },
        )
        val draft = requireNotNull(CompositeAccessibilityParser().parse(snapshot))
        val id = (ingestDraft(draft) as IngestOutcome.Inserted).entryId
        val initial = observeActiveEntries().first().single()
        assertEquals(wallet.merchant, initial.merchant)
        assertTrue(initial.needsCategoryReview)

        val csv = """
            交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
            2026-03-12 12:00:45,餐饮美食,示例面馆,/,套餐,支出,19.90,示例银行信用卡(1234),交易成功,A1,M1,/
        """.trimIndent()
        val imported = CompositeBillStatementParser().parse(csv.toByteArray()).drafts.single()
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(imported))
        val entry = observeActiveEntries().first().single()
        assertEquals(id, entry.id)
        assertEquals(statement.merchant, entry.merchant)
        assertEquals(statement.paymentChannel, entry.accountName)
        assertEquals("food", entry.categoryId)
        assertFalse(entry.needsCategoryReview)
        assertEquals(1990L, LedgerAnalyticsEngine().monthly(listOf(entry), 2026, 3).netExpenseCnyFen)
        assertTrue(observePendingDuplicates().first().isEmpty())
        assertEquals(1, importBackupJson(exportBackupJson()))
        val sources = observeSourcesForEntry(id).first()
        assertEquals(setOf(wallet.merchant, statement.merchant), sources.map { it.rawMerchant }.toSet())
        assertEquals(listOf("A1"), sources.mapNotNull { it.externalTradeNo })
        assertTrue(ingestDraft(imported.copy(fingerprint = "re-export")) is IngestOutcome.Skipped)
    }

    @Test fun wechatStatementFirstKeepsItsMerchantChannelAndNote() = exercise {
        val bill = statement.copy(sourceType = SourceType.WECHAT_BILL_IMPORT, note = "午餐")
        val capture = wallet.copy(sourceType = SourceType.WECHAT_ACCESSIBILITY, merchant = "微信消费")
        val id = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(capture))
        val entry = observeActiveEntries().first().single()
        assertEquals(bill.merchant, entry.merchant)
        assertEquals(bill.paymentChannel, entry.accountName)
        assertEquals(bill.note, entry.note)
        assertEquals(2, observeSourcesForEntry(id).first().size)
    }

    @Test fun merchantRecoveryPreservesManualCategoryAndExistingNote() = exercise {
        val id = (ingestDraft(wallet.copy(note = "我的备注")) as IngestOutcome.Inserted).entryId
        updateEntryCategory(id, "friends")
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(statement.copy(note = "新备注")))
        val entry = observeActiveEntries().first().single()
        assertEquals(statement.merchant, entry.merchant)
        assertEquals("friends", entry.categoryId)
        assertEquals("我的备注", entry.note)
    }

    @Test fun conflictingCardsKeepTheCaptureUnchangedUntilReview() = exercise {
        val capture = wallet.copy(paymentChannel = "示例银行信用卡(9876)")
        val id = (ingestDraft(capture) as IngestOutcome.Inserted).entryId
        val review = ingestDraft(statement) as IngestOutcome.QueuedDuplicate
        assertTrue(observePendingDuplicates().first().single().reasons.any { "尾号" in it })
        assertEquals(capture.merchant, observeActiveEntries().first().single().merchant)
        assertEquals(1, observeSourcesForEntry(id).first().size)
        keepBothDuplicate(review.candidateId)
        assertTrue(ingestDraft(statement) is IngestOutcome.Skipped)
        assertEquals(2, observeActiveEntries().first().size)
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun twoNumberedPaymentsNeverAutoAttachAnUnidentifiedCapture() = exercise {
        val other = statement.copy(externalTradeNo = "A2", fingerprint = "other", merchant = "另一家店")
        assertTrue(ingestDrafts(listOf(statement, other)).all { it is IngestOutcome.Inserted })
        assertTrue(ingestDraft(wallet) is IngestOutcome.QueuedDuplicate)
        assertTrue(observePendingDuplicates().first().single().reasons.any { "多笔" in it })
        assertTrue(observeActiveEntries().first().all { observeSourcesForEntry(it.id).first().size == 1 })
    }

    @Test fun oldestFirstBatchDoesNotAssignTheFirstBillToTheFallback() = exercise { ambiguousBatch(false) }
    @Test fun newestFirstBatchDoesNotAssignTheFirstBillToTheFallback() = exercise { ambiguousBatch(true) }

    private suspend fun LedgerRepository.ambiguousBatch(reverse: Boolean) {
        val id = (ingestDraft(wallet) as IngestOutcome.Inserted).entryId
        val a = statement.copy(occurredAtEpochMs = time - 120_000)
        val b = statement.copy(
            occurredAtEpochMs = time + 120_000, fingerprint = "second", externalTradeNo = "A2", merchant = "另一家店",
        )
        val rows = if (reverse) listOf(b, a) else listOf(a, b)
        val outcomes = ingestDrafts(rows)
        assertTrue(outcomes.all { it is IngestOutcome.QueuedDuplicate })
        val reviews = observePendingDuplicates().first()
        assertEquals(setOf("A1", "A2"), reviews.map { it.incomingDraft.externalTradeNo }.toSet())
        assertTrue(reviews.all { it.existingEntryId == id && it.reasons.any { reason -> "多笔" in reason } })
        assertEquals(wallet.merchant, observeActiveEntries().first().single().merchant)
        assertEquals(1, observeSourcesForEntry(id).first().size)
        assertTrue(ingestDrafts(rows.reversed()).all { it is IngestOutcome.Skipped })

        mergeDuplicate(reviews.single { it.incomingDraft.externalTradeNo == "A1" }.id)
        keepBothDuplicate(reviews.single { it.incomingDraft.externalTradeNo == "A2" }.id)
        assertEquals(setOf(a.merchant, b.merchant), observeActiveEntries().first().map { it.merchant }.toSet())
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun duplicateRowsAndOutOfWindowOrdersDoNotCreateFalseAmbiguity() = exercise {
        val id = (ingestDraft(wallet) as IngestOutcome.Inserted).entryId
        val results = ingestDrafts(listOf(
            statement, statement.copy(fingerprint = "new-export"), statement.copy(externalTradeNo = "A2"),
            statement.copy(fingerprint = "outside", externalTradeNo = "A2", occurredAtEpochMs = time + 120_001),
        ))
        assertEquals(IngestOutcome.AttachedToExisting(id), results[0])
        assertTrue(results[1] is IngestOutcome.Skipped)
        assertTrue(results[2] is IngestOutcome.Skipped)
        assertTrue(results[3] is IngestOutcome.Inserted)
        assertEquals(2, observeActiveEntries().first().size)
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun batchOnlyCountsCardsCompatibleWithTheWallet() = exercise {
        val id = (ingestDraft(wallet.copy(paymentChannel = statement.paymentChannel)) as IngestOutcome.Inserted).entryId
        val conflict = statement.copy(fingerprint = "other", externalTradeNo = "A2", paymentChannel = "银行卡(6789)")
        val results = ingestDrafts(listOf(statement, conflict))
        assertEquals(IngestOutcome.AttachedToExisting(id), results.first())
        assertTrue(results.last() is IngestOutcome.Inserted)
    }

    @Test fun knownMerchantStillMatchesWhenTwoBillsFallInTheSameTimeWindow() = exercise {
        val id = (ingestDraft(wallet.copy(merchant = statement.merchant)) as IngestOutcome.Inserted).entryId
        val other = statement.copy(externalTradeNo = "A2", fingerprint = "other", merchant = "另一家店")
        val results = ingestDrafts(listOf(statement, other))
        assertEquals(IngestOutcome.AttachedToExisting(id), results.first())
        assertTrue(results.last() is IngestOutcome.Inserted)
        assertEquals(2, observeActiveEntries().first().size)
    }

    @Test fun walletThenNamedShopThenBillPreservesShop() = exercise { assertShopSurvives(wallet, shop) }
    @Test fun namedShopThenWalletThenBillPreservesShop() = exercise { assertShopSurvives(shop, wallet) }

    private suspend fun LedgerRepository.assertShopSurvives(first: ParsedTransactionDraft, second: ParsedTransactionDraft) {
        val id = (ingestDraft(first) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(second))
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(statement))
        val entry = observeActiveEntries().first().single()
        assertEquals(shop.merchant, entry.merchant)
        assertEquals(shop.note, entry.note)
        assertEquals(statement.paymentChannel, entry.accountName)
        assertEquals(3, observeSourcesForEntry(id).first().size)
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun missingMerchantOnBothScreensCanStillBeRepairedByBill() = exercise {
        val id = (ingestDraft(shop.copy(merchant = "美团消费")) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(wallet))
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(statement))
        val entry = observeActiveEntries().first().single()
        assertEquals(statement.merchant, entry.merchant)
        assertEquals(shop.note, entry.note)
    }

    @Test fun returningShopFallbackCannotOverwriteNamedWallet() = exercise {
        val id = (ingestDraft(wallet.copy(merchant = statement.merchant)) as IngestOutcome.Inserted).entryId
        val unknownShop = shop.copy(merchant = "美团消费")
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(unknownShop))
        assertEquals(statement.merchant, observeActiveEntries().first().single().merchant)
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(statement))
        assertEquals(statement.merchant, observeActiveEntries().first().single().merchant)
    }

    @Test fun resolvingOneReviewCannotSilentlyMergeTwoDifferentOrdersIntoOnePurchase() = exercise {
        val id = (ingestDraft(wallet) as IngestOutcome.Inserted).entryId
        ingestDrafts(listOf(statement, statement.copy(externalTradeNo = "A2", fingerprint = "another")))
        val (first, second) = observePendingDuplicates().first()
        mergeDuplicate(first.id)
        val before = exportBackupJson()
        val error = runCatching { mergeDuplicate(second.id) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals(before, exportBackupJson())
        assertEquals(2, observeSourcesForEntry(id).first().size)
        keepBothDuplicate(second.id)
        assertEquals(2, observeActiveEntries().first().size)
    }

    @Test fun walletWithGenericChannelDoesNotEraseCapturedBankSuffix() = exercise {
        ingestDraft(shop.copy(paymentChannel = "示例银行信用卡(1234)"))
        assertTrue(ingestDraft(wallet) is IngestOutcome.AttachedToExisting)
        assertEquals("示例银行信用卡(1234)", observeActiveEntries().first().single().accountName)
    }

    @Test fun conflictingWalletAndShopStaySeparateAfterReviewAndReimport() = exercise {
        val store = shop.copy(paymentChannel = "示例银行信用卡(1234)")
        val other = wallet.copy(paymentChannel = "示例银行储蓄卡(5678)")
        ingestDraft(store)
        val review = ingestDraft(other) as IngestOutcome.QueuedDuplicate
        keepBothDuplicate(review.candidateId)
        assertEquals(2, importBackupJson(exportBackupJson()))
        assertTrue(ingestDrafts(listOf(other, store)).all { it is IngestOutcome.Skipped })
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun statementMustNotIgnoreTheOnlyKnownCardWhenItCameFromTheShoppingApp() = exercise {
        val id = (ingestDraft(shop.copy(paymentChannel = "示例银行(9999)")) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(wallet))
        val bill = statement.copy(merchant = shop.merchant, paymentChannel = "示例银行(1234)")
        assertTrue(ingestDraft(bill) is IngestOutcome.QueuedDuplicate)
        assertEquals(2, observeSourcesForEntry(id).first().size)
        assertTrue(observePendingDuplicates().first().single().reasons.any { "尾号" in it })
    }
}
