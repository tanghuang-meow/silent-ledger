package com.tanghuang.silentledger.core.database

import androidx.room.Room
import com.tanghuang.silentledger.core.engine.*
import com.tanghuang.silentledger.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbRepositoryTest {
    private lateinit var db: SilentLedgerDatabase
    private lateinit var repository: RoomLedgerRepository
    private var rate = 7_100_000L
    private val fx = object : FxRateProvider {
        override fun rateToCnyMicros(currency: CurrencyCode) = rate
        override fun rateSourceName() = "fixture"
    }
    private val capture = ParsedTransactionDraft(
        type = EntryType.EXPENSE, originalAmountMinor = 2400L, currency = CurrencyCode.CNY,
        merchant = "幸福面馆", paymentChannel = "银行卡", occurredAtEpochMs = 1_756_110_000_000L,
        sourceType = SourceType.WECHAT_ACCESSIBILITY, fingerprint = "capture", note = "朋友聚会",
    )
    private val bill = capture.copy(
        sourceType = SourceType.WECHAT_BILL_IMPORT, fingerprint = "csv", externalTradeNo = "order",
        occurredAtEpochMs = capture.occurredAtEpochMs + 42_000, paymentChannel = "招商银行信用卡(2468)",
        note = "",
    )
    private val ambiguous = bill.copy(merchant = "聚合支付商家")
    private val refund = bill.copy(
        type = EntryType.REFUND, originalAmountMinor = 500, externalTradeNo = "refund",
        relatedExternalTradeNo = "order", fingerprint = "refund1", occurredAtEpochMs = bill.occurredAtEpochMs + 100_000,
    )

    @Before fun start() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), SilentLedgerDatabase::class.java).build()
        repository = RoomLedgerRepository(db, fx)
    }
    @After fun close() { db.close() }

    private fun exercise(body: suspend RoomLedgerRepository.() -> Unit) = runBlocking {
        withTimeout(30_000) { repository.body() }
    }

    @Test fun onePurchaseTwoSourcesNoDoubleCount() = exercise {
        val id = (ingestDraft(capture) as IngestOutcome.Inserted).entryId
        assertEquals(IngestOutcome.AttachedToExisting(id), ingestDraft(bill))
        assertTrue(ingestDraft(bill.copy(fingerprint = "re-export")) is IngestOutcome.Skipped)
        val e = observeActiveEntries().first().single()
        assertEquals(2400L, e.amountCnyFen)
        assertEquals(capture.note, e.note)
        assertEquals(bill.paymentChannel, e.accountName)
        assertEquals(2, observeSourcesForEntry(id).first().size)
    }

    @Test fun concurrentReplaysAreAtomic() = exercise {
        val outcomes = coroutineScope { List(10) { async(Dispatchers.Default) { ingestDraft(capture) } }.awaitAll() }
        assertEquals(1, outcomes.count { it is IngestOutcome.Inserted })
        assertEquals(9, outcomes.count { it is IngestOutcome.Skipped })
        assertEquals(1, observeActiveEntries().first().size)
    }

    @Test fun reviewDoesNotCountUntilResolvedAndMergeIsIdempotent() = exercise {
        ingestDraft(capture)
        val review = ingestDraft(ambiguous) as IngestOutcome.QueuedDuplicate
        assertTrue(ingestDraft(ambiguous) is IngestOutcome.Skipped)
        deferDuplicate(review.candidateId)
        assertEquals(1, observePendingDuplicates().first().size)
        assertEquals(1, observeActiveEntries().first().size)
        mergeDuplicate(review.candidateId)
        keepBothDuplicate(review.candidateId)
        assertTrue(observePendingDuplicates().first().isEmpty())
        assertEquals(2, observeSourcesForEntry(observeActiveEntries().first().single().id).first().size)
    }

    @Test fun keepBothRemembersPairAcrossRestore() = exercise {
        ingestDraft(capture)
        val id = (ingestDraft(ambiguous) as IngestOutcome.QueuedDuplicate).candidateId
        val pair = observePendingDuplicates().first().single().pairFingerprint
        keepBothDuplicate(id)
        val snapshot = exportBackupJson()
        assertEquals(2, importBackupJson(snapshot))
        assertTrue(ingestDraft(ambiguous) is IngestOutcome.Skipped)
        assertEquals(pair, db.ledgerDao().pairs().single().pairFingerprint)
        assertTrue(observePendingDuplicates().first().isEmpty())
    }

    @Test fun receiveRefundBeforeOriginalAndRejectOverRefund() = exercise {
        ingestDrafts(listOf(refund, bill))
        val expenses = observeActiveEntries().first()
        val original = expenses.single { it.type == EntryType.EXPENSE }
        assertEquals(original.id, expenses.single { it.type == EntryType.REFUND }.linkedEntryId)
        val excess = ingestDraft(refund.copy(
            originalAmountMinor = 2000, fingerprint = "too-much", externalTradeNo = "r2",
        )) as IngestOutcome.Inserted
        assertNull(observeActiveEntries().first().single { it.id == excess.entryId }.linkedEntryId)
        assertTrue(runCatching { linkRefundToExpense(excess.entryId, original.id) }.isFailure)
        val backup = exportBackupJson()
        importBackupJson(backup)
        assertEquals(backup, exportBackupJson())
        softDeleteEntry(original.id)
        assertTrue(observeActiveEntries().first().all { it.linkedEntryId == null })
        assertTrue(ingestDraft(bill) is IngestOutcome.Skipped)
    }

    @Test fun separateExportsCanReusePurchaseNumberOnRefund() = exercise {
        ingestDraft(refund.copy(externalTradeNo = "order", relatedExternalTradeNo = null))
        val purchase = ingestDraft(bill) as IngestOutcome.Inserted
        val returned = observeActiveEntries().first().single { it.type == EntryType.REFUND }
        assertEquals(purchase.entryId, returned.linkedEntryId)
    }

    @Test fun rulePreviewDoesNotRewriteHistory() = exercise {
        val id = (ingestDraft(capture) as IngestOutcome.Inserted).entryId
        ingestDraft(bill)
        val rule = CategoryRule("rule", "常去餐厅", "面馆", targetCategoryId = "friends")
        assertEquals(1, previewRule(rule))
        saveCategoryRule(rule)
        assertEquals("food", observeActiveEntries().first().single().categoryId)
        assertEquals(1, applyRuleToHistory(rule))
        assertEquals("friends", observeActiveEntries().first().single().categoryId)
        assertEquals(1, previewRule(rule.copy(sourceFilter = SourceType.WECHAT_BILL_IMPORT)))
        updateEntryCategory(id, "lunch", "幸福面馆")
        assertEquals(2, observeCategoryRules().first().size)
    }

    @Test fun pendingFxQuoteIsFrozenAcrossRestore() = exercise {
        val foreign = capture.copy(currency = CurrencyCode.USD, sourceType = SourceType.BANK_SMS_OVERSEAS)
        ingestDraft(foreign)
        val id = (ingestDraft(foreign.copy(fingerprint = "new")) as IngestOutcome.QueuedDuplicate).candidateId
        val backup = exportBackupJson()
        rate = 9_000_000L
        importBackupJson(backup)
        keepBothDuplicate(id)
        assertEquals(listOf(17040L, 17040L), observeActiveEntries().first().map { it.amountCnyFen })
    }

    @Test fun completeRestoreIsDeterministicAndReplacesAllTables() = exercise {
        val empty = exportBackupJson()
        ingestDrafts(listOf(capture, ambiguous))
        saveFixedExpense(FixedExpenseItem("rent", "房租", 145000L, 31, "home", "公寓"))
        saveCategoryRule(CategoryRule("r1", "面馆", "面馆", targetCategoryId = "food"))
        setMonthlyBudget(2026, 12, 250000)
        val snapshot = exportBackupJson()
        assertEquals(0, importBackupJson(empty))
        assertNull(observeMonthlyBudget(2026, 12).first())
        assertEquals(1, importBackupJson(snapshot))
        assertEquals(250000L, observeMonthlyBudget(2026, 12).first())
        assertEquals("rent", observeFixedExpenses().first().single().id)
        assertEquals("r1", observeCategoryRules().first().single().id)
        assertEquals(1, observePendingDuplicates().first().size)
        assertEquals(snapshot, exportBackupJson())
        deleteCategoryRule("r1")
        deleteFixedExpense("rent")
        setMonthlyBudget(2026, 12, null)
        assertTrue(observeCategoryRules().first().isEmpty())
        assertTrue(observeFixedExpenses().first().isEmpty())
        assertNull(observeMonthlyBudget(2026, 12).first())
    }

    @Test fun invalidRestoreLeavesLedgerUnchanged() = exercise {
        ingestDraft(capture)
        val baseline = exportBackupJson()
        listOf("{", "{}", baseline.dropLast(1), baseline.replace("\"version\":2", "\"version\":7"),
            baseline.replace("\"entryId\":\"", "\"entryId\":\"missing-"),
            baseline.replace("\"amountCnyFen\":2400", "\"amountCnyFen\":0"),
        ).forEach {
            assertNotEquals(baseline, it)
            assertTrue(runCatching { importBackupJson(it) }.isFailure)
            assertEquals(baseline, exportBackupJson())
        }
    }

    @Test fun failingBatchRollsBackPriorRows() = exercise {
        val bad = bill.copy(originalAmountMinor = -1)
        assertTrue(runCatching { ingestDrafts(listOf(capture, bad)) }.isFailure)
        assertTrue(observeActiveEntries().first().isEmpty())
        assertTrue(ingestDraft(capture) is IngestOutcome.Inserted)
    }

    @Test fun screenThenNewestFirstCsvAndPartialRefundAcrossMonths() = exercise {
        val session = AccessibilitySessionDebouncer()
        val timestamp = Instant.parse("2026-02-28T15:58:00Z").toEpochMilli()
        val snapshot = ScreenSnapshot(
            packageName = "com.tencent.mm", capturedAtEpochMs = timestamp,
            nodes = listOf("支付成功", "实付金额", "¥24.00", "已优惠 ¥5.00", "商户：幸福面馆", "完成")
                .map { UiNodeSnapshot(text = it) },
        )
        assertNull(session.offer(snapshot))
        val draft = requireNotNull(session.offer(snapshot.copy(capturedAtEpochMs = timestamp + 300)))
        val id = (ingestDraft(draft) as IngestOutcome.Inserted).entryId
        val csv = """
            微信支付账单明细
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-03-03 18:01:05,商户消费-退款,幸福面馆,退款,收入,5.00,银行卡,退款成功,R01,M01,/
            2026-02-28 23:58:42,商户消费,幸福面馆,晚餐,支出,24.00,招商银行信用卡(2468),已部分退款,P01,M01,/
        """.trimIndent()
        val parsed = CompositeBillCsvParser().parse(csv.toByteArray())
        assertTrue(parsed.warnings.isEmpty())
        val results = ingestDrafts(parsed.drafts)
        assertEquals(IngestOutcome.AttachedToExisting(id), results.last())
        assertTrue(ingestDrafts(parsed.drafts).all { it is IngestOutcome.Skipped })
        val all = observeActiveEntries().first()
        assertEquals(2, all.size)
        assertEquals(2, observeSourcesForEntry(id).first().size)
        val engine = LedgerAnalyticsEngine()
        val feb = engine.monthly(all, 2026, 2, 5000L, today = LocalDate.of(2026, 2, 28))
        val mar = engine.monthly(all, 2026, 3)
        assertEquals(1900L, feb.netExpenseCnyFen)
        assertEquals(2400L, feb.cashOutflowCnyFen)
        assertEquals(3100L, feb.safeBudget!!.dailyAvailableCnyFen)
        assertEquals(500L, mar.cashInflowCnyFen)
        assertEquals(0L, mar.totalIncomeCnyFen)
        assertEquals(0, mar.unlinkedRefundCount)
    }

    @Test fun smsSettlementSurvivesBackupEvenAfterProviderChange() = exercise {
        val body = "您在日本消费¥12,800，折合人民币613.29元。"
        val sms = requireNotNull(DefaultOverseasSmsParser().parse("95566", body, capture.occurredAtEpochMs))
        ingestDraft(sms)
        val json = exportBackupJson()
        assertFalse(json.contains(body))
        rate = 40000L
        importBackupJson(json)
        val e = observeActiveEntries().first().single()
        assertEquals(61329L, e.amountCnyFen)
        assertEquals(12800L, e.originalAmountMinor)
        assertEquals("explicit-cny", e.fxRateSource)
        assertTrue(ingestDraft(sms) is IngestOutcome.Skipped)
    }

    @Test fun snapshotWithDeletedEntryAndPendingPairRestoresReviewActions() = exercise {
        val deleted = (ingestDraft(capture.copy(originalAmountMinor = 1234, fingerprint = "old")) as IngestOutcome.Inserted)
        softDeleteEntry(deleted.entryId)
        ingestDrafts(listOf(capture, ambiguous))
        val pending = observePendingDuplicates().first().single()
        assertTrue(runCatching { softDeleteEntry(pending.existingEntryId) }.isFailure)
        val json = exportBackupJson()
        assertEquals(1, importBackupJson(json))
        assertTrue(ingestDraft(capture.copy(originalAmountMinor = 1234, fingerprint = "old")) is IngestOutcome.Skipped)
        keepBothDuplicate(pending.id)
        assertEquals(2, observeActiveEntries().first().size)
    }

    @Test fun linkedRefundTracksItsPurchaseAfterBothCategoryEditsAndRuleReplay() = exercise {
        val purchase = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        ingestDraft(refund)
        updateEntryCategory(purchase, "daily")
        assertTrue(observeActiveEntries().first().all { it.categoryId == "daily" })
        assertEquals(1, applyRuleToHistory(CategoryRule("r", "面馆", "面馆", targetCategoryId = "food")))
        assertEquals(2, importBackupJson(exportBackupJson()))
        assertTrue(observeActiveEntries().first().all { it.categoryId == "food" })
    }

    @Test fun racingTwoReviewMergesCommitAtMostOneNumberedOrder() = exercise {
        ingestDraft(capture.copy(merchant = "微信消费"))
        ingestDrafts(listOf(bill, bill.copy(fingerprint = "second", externalTradeNo = "different")))
        val reviews = observePendingDuplicates().first()
        assertEquals(2, reviews.size)
        val results = coroutineScope {
            reviews.map { async(Dispatchers.Default) { runCatching { mergeDuplicate(it.id) } } }.awaitAll()
        }
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, observePendingDuplicates().first().size)
        val entry = observeActiveEntries().first().single()
        assertEquals(2, observeSourcesForEntry(entry.id).first().size)
    }

    private suspend fun RoomLedgerRepository.expectAtomicFailure(action: suspend () -> Unit) {
        val original = exportBackupJson()
        assertTrue(runCatching { action() }.isFailure)
        assertEquals(original, exportBackupJson())
    }

    @Test fun removingDeletionMarkerCannotResurrectATombstone() = exercise {
        val id = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        softDeleteEntry(id)
        val json = exportBackupJson()
        val broken = json.replaceFirst(Regex(""","deletedAtEpochMs":[0-9]+"""), "")
        assertNotEquals(json, broken)
        expectAtomicFailure { importBackupJson(broken) }
        assertTrue(ingestDraft(bill.copy(fingerprint = "other-export")) is IngestOutcome.Skipped)
    }

    @Test fun corruptedForeignAmountAndQuoteNeverReplaceLedger() = exercise {
        ingestDraft(capture.copy(currency = CurrencyCode.USD, sourceType = SourceType.BANK_SMS_OVERSEAS))
        val json = exportBackupJson()
        for (broken in listOf(
            json.replace("\"amountCnyFen\":17040", "\"amountCnyFen\":1"),
            json.replace("\"fxRateToCnyMicros\":7100000", "\"fxRateToCnyMicros\":7200000"),
        )) {
            assertNotEquals(json, broken)
            expectAtomicFailure { importBackupJson(broken) }
        }
    }

    @Test fun pendingForeignSettlementIsValidatedBeforeReplacement() = exercise {
        val fxDraft = capture.copy(currency = CurrencyCode.USD, sourceType = SourceType.BANK_SMS_OVERSEAS,
            explicitCnyFen = 17777)
        ingestDraft(fxDraft)
        ingestDraft(fxDraft.copy(fingerprint = "newer"))
        val json = exportBackupJson()
        val broken = json.replace("\"pendingFx\":{\"amountCnyFen\":17777", "\"pendingFx\":{\"amountCnyFen\":1")
        assertNotEquals(json, broken)
        expectAtomicFailure { importBackupJson(broken) }
        assertEquals(1, importBackupJson(json))
    }

    @Test fun impossibleRefundChronologyCannotBeRestored() = exercise {
        ingestDrafts(listOf(bill, refund))
        val json = exportBackupJson()
        val broken = json.replace("\"occurredAtEpochMs\":${refund.occurredAtEpochMs}", "\"occurredAtEpochMs\":1")
        assertNotEquals(json, broken)
        expectAtomicFailure { importBackupJson(broken) }
    }

    @Test fun overflowDoesNotPoisonTheNextDashboardEmission() = exercise {
        ingestDraft(bill)
        val huge = capture.copy(originalAmountMinor = Long.MAX_VALUE, fingerprint = "huge")
        expectAtomicFailure { ingestDraft(huge) }
        expectAtomicFailure { ingestDrafts(listOf(refund, huge)) }
        expectAtomicFailure { saveFixedExpense(FixedExpenseItem("x", "房租", Long.MAX_VALUE, 1, "home")) }
        val nextYear = huge.copy(occurredAtEpochMs = Instant.parse("2026-09-01T00:00:00Z").toEpochMilli())
        assertTrue(ingestDraft(nextYear) is IngestOutcome.Inserted)
        val old = exportBackupJson()
        val broken = old.replace("\"occurredAtEpochMs\":${nextYear.occurredAtEpochMs}",
            "\"occurredAtEpochMs\":${bill.occurredAtEpochMs}")
        assertNotEquals(old, broken)
        expectAtomicFailure { importBackupJson(broken) }
    }

    @Test fun incomeAndRefundShareOneCheckedCashInflowLimit() = exercise {
        ingestDraft(capture.copy(type = EntryType.INCOME, originalAmountMinor = Long.MAX_VALUE))
        expectAtomicFailure { ingestDraft(refund) }
    }

    @Test fun overflowWhenReleasingAnIgnoredRowRollsBack() = exercise {
        ingestDraft(bill)
        val hidden = capture.copy(type = EntryType.IGNORED, originalType = EntryType.EXPENSE,
            originalAmountMinor = Long.MAX_VALUE)
        val id = (ingestDraft(hidden) as IngestOutcome.Inserted).entryId
        expectAtomicFailure { restoreIgnoredEntry(id) }
    }

    @Test fun backupCanRestoreNonReversibleExplicitFxAndPendingDraft() = exercise {
        val foreign = capture.copy(currency = CurrencyCode.KRW, originalAmountMinor = 1_000_000,
            sourceType = SourceType.BANK_SMS_OVERSEAS, explicitCnyFen = 533_329)
        ingestDraft(foreign)
        val pending = ingestDraft(foreign.copy(fingerprint = "second")) as IngestOutcome.QueuedDuplicate
        val snapshot = exportBackupJson()
        assertEquals(1, importBackupJson(snapshot))
        keepBothDuplicate(pending.candidateId)
        assertEquals(listOf(533_329L, 533_329L), observeActiveEntries().first().map { it.amountCnyFen })
    }

    @Test fun backupCannotSilentlyEnableRuleOrDiscardTradeIdentity() = exercise {
        ingestDraft(bill)
        saveIgnoreRule(IgnoreRule("mute", "测试", enabled = false))
        val json = exportBackupJson()
        for (field in listOf("\"enabled\":false,", "\"externalTradeNo\":\"order\",", "\"linkedEntryId\":null,")) {
            val damaged = json.replace(field, "")
            assertNotEquals(json, damaged)
            expectAtomicFailure { importBackupJson(damaged) }
        }
    }

    @Test fun keepBothRejectsAggregateOverflowWithoutDismissingTheReview() = exercise {
        val huge = capture.copy(originalAmountMinor = Long.MAX_VALUE)
        ingestDraft(huge)
        val pending = ingestDraft(huge.copy(fingerprint = "other")) as IngestOutcome.QueuedDuplicate
        expectAtomicFailure { keepBothDuplicate(pending.candidateId) }
        assertEquals(pending.candidateId, observePendingDuplicates().first().single().id)
    }

    @Test fun pagedIdentityChecksIncludeTombstonesWaitingReviewsAndWithinBatchDuplicates() = exercise {
        val removed = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        softDeleteEntry(removed)
        ingestDraft(capture.copy(fingerprint = "another"))
        val waiting = ambiguous.copy(externalTradeNo = "pending", fingerprint = "pending")
        assertTrue(ingestDraft(waiting) is IngestOutcome.QueuedDuplicate)
        val rows = List(1001) { i ->
            bill.copy(fingerprint = "new-$i", externalTradeNo = "order-$i",
                occurredAtEpochMs = bill.occurredAtEpochMs + 1_000_000L * (i + 1),
                note = if (i % 2 == 0) "原备注" else "")
        }
        val incoming = rows + listOf(bill.copy(fingerprint = "removed"), waiting.copy(fingerprint = "reexport"),
            rows[0], rows[450].copy(fingerprint = "changed"), rows[900].copy(externalTradeNo = null))
        val outcomes = ingestDrafts(incoming)
        assertTrue(outcomes.take(rows.size).all { it is IngestOutcome.Inserted })
        assertTrue(outcomes.drop(rows.size).all { it is IngestOutcome.Skipped })
        assertTrue(ingestDrafts(incoming.reversed()).all { it is IngestOutcome.Skipped })
        val rule = CategoryRule("r", "面馆", "面馆", sourceFilter = SourceType.WECHAT_BILL_IMPORT,
            targetCategoryId = "daily", targetNote = "规则备注")
        assertEquals(rows.size, previewRule(rule))
        assertEquals(rows.size, applyRuleToHistory(rule))
        assertEquals(rows.size + 1, importBackupJson(exportBackupJson()))
        val edited = observeActiveEntries().first().filter { it.categoryId == "daily" }
        assertEquals(501, edited.count { it.note == "原备注" })
        assertEquals(500, edited.count { it.note == "规则备注" })
        assertEquals(1, observePendingDuplicates().first().size)
    }

    @Test fun batchWithoutTradeNumbersKeepsFingerprintIdentityAcrossChunks() = exercise {
        val batch = List(901) { i ->
            capture.copy(fingerprint = "zero-$i", originalAmountMinor = 0)
        }
        assertTrue(ingestDrafts(batch).all { it is IngestOutcome.Inserted && it.ignored })
        assertTrue(ingestDrafts(batch.reversed()).all { it is IngestOutcome.Skipped })
        assertEquals(901, observeIgnoredEntries().first().size)
        assertTrue(ingestDrafts(emptyList()).isEmpty())
    }

    @Test fun separateMonthsOfPartialRefundsReusingTheOriginalNumberAreNotLost() = exercise {
        val id = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        val first = refund.copy(externalTradeNo = "order", relatedExternalTradeNo = null)
        val second = first.copy(fingerprint = "refund2", originalAmountMinor = 700,
            occurredAtEpochMs = first.occurredAtEpochMs + 31L * 86_400_000)
        assertTrue(ingestDraft(first) is IngestOutcome.Inserted)
        assertTrue(ingestDrafts(listOf(second)).single() is IngestOutcome.Inserted)
        val refunds = observeActiveEntries().first().filter { it.linkedEntryId == id }
        assertEquals(1200, refunds.sumOf { it.amountCnyFen })
        assertEquals(3, importBackupJson(exportBackupJson()))
        assertTrue(ingestDrafts(listOf(first, second)).all { it is IngestOutcome.Skipped })
    }

    @Test fun sharedPurchaseNumberMatchesOldRefundAndTombstoneAfterFormatChange() = exercise {
        val credit = refund.copy(externalTradeNo = "order", relatedExternalTradeNo = null)
        val creditId = (ingestDraft(credit) as IngestOutcome.Inserted).entryId
        ingestDraft(bill)
        val combined = credit.copy(fingerprint = "combined", externalTradeNo = null, relatedExternalTradeNo = "order")
        assertTrue(ingestDraft(combined) is IngestOutcome.Skipped)
        softDeleteEntry(creditId)
        assertTrue(ingestDrafts(listOf(combined)).single() is IngestOutcome.Skipped)
        val next = credit.copy(fingerprint = "later", occurredAtEpochMs = credit.occurredAtEpochMs + 1_000_000)
        assertTrue(ingestDraft(next) is IngestOutcome.Inserted)
        assertEquals(2, observeActiveEntries().first().size)
    }

    @Test fun newestFirstAmbiguousMerchantOrderCannotTakeTheFirstPurchaseItSees() = exercise {
        val a = bill.copy(merchantOrderNo = "common")
        val b = a.copy(fingerprint = "2", externalTradeNo = "other")
        val credit = refund.copy(merchantOrderNo = "common", relatedExternalTradeNo = null)
        val empty = exportBackupJson()
        for (batch in listOf(listOf(credit, a, b), listOf(b, credit, a), listOf(b, a, credit))) {
            importBackupJson(empty)
            assertTrue(ingestDrafts(batch).all { it is IngestOutcome.Inserted })
            val rows = observeActiveEntries().first()
            assertNull(rows.single { it.type == EntryType.REFUND }.linkedEntryId)
        }
    }

    @Test fun explicitReferenceCanDisambiguateSharedMerchantOrderAfterPriorRefundImport() = exercise {
        val a = bill.copy(merchantOrderNo = "common")
        val b = a.copy(fingerprint = "2", externalTradeNo = "other")
        val credit = refund.copy(merchantOrderNo = "common")
        ingestDraft(credit)
        val purchases = ingestDrafts(listOf(b, a))
        val original = (purchases.last() as IngestOutcome.Inserted).entryId
        assertEquals(original, observeActiveEntries().first().single { it.type == EntryType.REFUND }.linkedEntryId)
    }

    @Test fun updatingQuickCategoryTwiceKeepsOnlyTheNewChoiceForSubsequentPayments() = exercise {
        val purchase = (ingestDraft(capture) as IngestOutcome.Inserted).entryId
        updateEntryCategory(purchase, "daily", capture.merchant)
        updateEntryCategory(purchase, "home", capture.merchant)
        assertEquals("home", observeCategoryRules().first().single().targetCategoryId)
        importBackupJson(exportBackupJson())
        ingestDraft(capture.copy(fingerprint = "another", occurredAtEpochMs = capture.occurredAtEpochMs + 3_600_000))
        assertTrue(observeActiveEntries().first().all { it.categoryId == "home" })
    }

    @Test fun reclassifyingALinkedRefundCannotChangeOnlyItsDisplayCategory() = exercise {
        val expense = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        val credit = (ingestDraft(refund) as IngestOutcome.Inserted).entryId
        expectAtomicFailure { updateEntryCategory(credit, "travel") }
        updateEntryCategory(expense, "travel")
        assertTrue(observeActiveEntries().first().all { it.categoryId == "travel" })
    }

    @Test fun missingSourceOfDeletedPaymentCannotDropItsTombstoneDuringRestore() = exercise {
        val id = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        softDeleteEntry(id)
        val original = LedgerBackup.decode(exportBackupJson())
        expectAtomicFailure { importBackupJson(original.copy(sources = emptyList()).encode()) }
        assertTrue(ingestDraft(bill) is IngestOutcome.Skipped)
    }

    @Test fun statusChangeWithoutAMergedSourceCannotErasePendingPayment() = exercise {
        ingestDraft(capture)
        ingestDraft(ambiguous)
        val original = LedgerBackup.decode(exportBackupJson())
        val damaged = original.copy(reviews = listOf(original.reviews.single().copy(status = ReviewStatus.MERGED)))
        expectAtomicFailure { importBackupJson(damaged.encode()) }
        mergeDuplicate(original.reviews.single().id)
        assertEquals(1, importBackupJson(exportBackupJson()))
    }

    @Test fun corruptedRowCannotExceedTheSameStoredFieldLimitsAsNewData() = exercise {
        ingestDraft(bill)
        val original = LedgerBackup.decode(exportBackupJson())
        val hugeMerchant = original.entries.single().copy(merchant = "甲".repeat(4097))
        val hugeSource = original.sources.single().copy(rawSnippet = "甲".repeat(1025))
        val invalid = listOf(original.copy(entries = listOf(hugeMerchant)), original.copy(sources = listOf(hugeSource)))
        for (backup in invalid) expectAtomicFailure { importBackupJson(backup.encode()) }
    }

    @Test fun pendingFingerprintMustActuallyBelongToTheReviewedPair() = exercise {
        ingestDraft(capture)
        ingestDraft(ambiguous)
        val original = LedgerBackup.decode(exportBackupJson())
        val rekeyed = original.reviews.single().copy(pairFingerprint = "0".repeat(64))
        expectAtomicFailure { importBackupJson(original.copy(reviews = listOf(rekeyed)).encode()) }
        assertEquals(1, observePendingDuplicates().first().size)
    }

    @Test fun missingTradeNumberOfPendingDraftCannotDisableReimportProtection() = exercise {
        ingestDraft(capture)
        ingestDraft(ambiguous)
        val json = exportBackupJson()
        val withoutOrder = json.replace("\"externalTradeNo\":\"order\",", "")
        assertNotEquals(json, withoutOrder)
        expectAtomicFailure { importBackupJson(withoutOrder) }
        assertTrue(ingestDraft(ambiguous.copy(fingerprint = "changed")) is IngestOutcome.Skipped)
    }

    @Test fun unsupportedReviewDecisionDoesNotSilentlyDiscardThePayment() = exercise {
        ingestDraft(capture)
        ingestDraft(ambiguous)
        val json = exportBackupJson()
        val broken = json.replace("\"status\":\"PENDING\"", "\"status\":\"DISMISSED\"")
        assertNotEquals(json, broken)
        expectAtomicFailure { importBackupJson(broken) }
        assertEquals(1, observePendingDuplicates().first().size)
    }

    @Test fun oversizedBackupNotesAndListsCannotReplaceReadableLedgerRows() = exercise {
        ingestDraft(bill)
        val backup = LedgerBackup.decode(exportBackupJson())
        val original = backup.entries.single()
        val text = "注".repeat(65_537)
        for (oversized in listOf(original.copy(note = text), original.copy(tags = listOf(text)),
            original.copy(tags = List(65_537) { "" }), original.copy(categoryId = text))) {
            expectAtomicFailure { importBackupJson(backup.copy(entries = listOf(oversized)).encode()) }
        }
    }

    @Test fun oversizedRuleCannotWriteLargeNotesToEveryMatchedRow() = exercise {
        ingestDraft(capture)
        val rule = CategoryRule("rule", "餐饮", "面馆", targetCategoryId = "food",
            targetNote = "注".repeat(65_537))
        expectAtomicFailure { saveCategoryRule(rule) }
        expectAtomicFailure { applyRuleToHistory(rule) }
    }

    @Test fun oversizedFixedAndCategoryValuesAreCheckedBeforeSaving() = exercise {
        val id = (ingestDraft(bill) as IngestOutcome.Inserted).entryId
        val title = "注".repeat(65_537)
        expectAtomicFailure { saveFixedExpense(FixedExpenseItem("rent", title, 120000, 14, "home")) }
        expectAtomicFailure { updateEntryCategory(id, title) }
    }

    @Test fun mergedNotesCanRetainBothFullLengthOriginalsAcrossRestore() = exercise {
        val first = "甲".repeat(16_384)
        val second = "乙".repeat(16_384)
        ingestDraft(capture.copy(note = first))
        val store = capture.copy(sourceType = SourceType.MEITUAN_ACCESSIBILITY, note = second, fingerprint = "shop")
        assertTrue(ingestDraft(store) is IngestOutcome.AttachedToExisting)
        val json = exportBackupJson()
        assertEquals(1, importBackupJson(json))
        assertEquals("$first · $second", observeActiveEntries().first().single().note)
    }
}
