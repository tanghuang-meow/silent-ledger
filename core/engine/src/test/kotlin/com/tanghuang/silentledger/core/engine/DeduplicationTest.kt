package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ReviewStatus
import com.tanghuang.silentledger.core.model.SourceType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

class DeduplicationTest {
    private val engine = DefaultDeduplicationEngine()
    private val time = 1_748_000_000_000L
    private val entry = LedgerEntry(
        id = "tea", type = EntryType.EXPENSE, originalAmountMinor = 2400, amountCnyFen = 2400,
        merchant = "茉莉小馆", categoryId = "food", accountName = "招行",
        occurredAtEpochMs = time, createdAtEpochMs = time, updatedAtEpochMs = time,
    )
    private val payment = EntrySource(
        id = "capture", entryId = entry.id, sourceType = SourceType.WECHAT_ACCESSIBILITY,
        rawMerchant = entry.merchant, paymentChannel = "招商银行储蓄卡(9580)",
        rawTimestampEpochMs = time, fingerprint = "ui-fp",
    )
    private val bill = ParsedTransactionDraft(
        type = EntryType.EXPENSE, originalAmountMinor = 2400, currency = CurrencyCode.CNY,
        merchant = "微信支付 · 茉莉小馆", paymentChannel = "招行尾号9580", occurredAtEpochMs = time + 42_000,
        sourceType = SourceType.WECHAT_BILL_IMPORT, externalTradeNo = "00088100", fingerprint = "bill-fp",
    )

    private fun decide(
        draft: ParsedTransactionDraft = bill,
        entries: List<LedgerEntry> = listOf(entry),
        sources: List<EntrySource> = listOf(payment),
        kept: Set<String> = emptySet(),
        now: Long = time + 900_000,
    ) = engine.evaluate(draft, entries, sources, kept, now)

    private fun review(decision: DedupDecision) =
        assertInstanceOf(DedupDecision.QueueForReview::class.java, decision).candidate

    private fun attached(decision: DedupDecision) =
        assertInstanceOf(DedupDecision.AutoAttachSource::class.java, decision).matchedEntryId

    private val store = bill.copy(
        merchant = "星河文具店", paymentChannel = null, externalTradeNo = null,
        sourceType = SourceType.JD_ACCESSIBILITY, fingerprint = "store",
    )

    @ParameterizedTest
    @EnumSource(SourceType::class, names = ["JD_ACCESSIBILITY", "MEITUAN_ACCESSIBILITY", "DOUYIN_ACCESSIBILITY"])
    fun eitherWalletAndMerchantPairInBothDirectionsThroughNinetySeconds(shop: SourceType) {
        for (wallet in listOf(SourceType.WECHAT_ACCESSIBILITY, SourceType.ALIPAY_ACCESSIBILITY)) {
            for ((first, second) in listOf(wallet to shop, shop to wallet)) {
                val sources = listOf(payment.copy(sourceType = first))
                for (offset in listOf(-90_000L, -2000L, 0L, 3000L, 90_000L)) {
                    val draft = store.copy(sourceType = second, occurredAtEpochMs = time + offset)
                    assertEquals(entry.id, attached(decide(draft, sources = sources)))
                }
                for (offset in listOf(-90_001L, 90_001L)) {
                    val draft = store.copy(sourceType = second, occurredAtEpochMs = time + offset)
                    assertEquals(entry.id, review(decide(draft, sources = sources)).existingEntryId)
                }
            }
        }
    }

    @Test fun handoffRequiresSameAmountCurrencyAndExpenseDirection() {
        for (draft in listOf(
            store.copy(originalAmountMinor = 2401),
            store.copy(currency = CurrencyCode.USD),
            store.copy(type = EntryType.REFUND),
            store.copy(type = EntryType.IGNORED, originalType = EntryType.EXPENSE),
        )) assertEquals(DedupDecision.InsertAsNew, decide(draft))
        review(decide(store.copy(type = EntryType.INCOME), listOf(entry.copy(type = EntryType.INCOME))))
        review(decide(store.copy(sourceType = SourceType.ALIPAY_ACCESSIBILITY)))
        review(decide(store, sources = listOf(payment.copy(sourceType = SourceType.MEITUAN_ACCESSIBILITY))))
        review(decide(store, sources = listOf(payment.copy(sourceType = SourceType.WECHAT_BILL_IMPORT))))
    }

    @Test fun handoffNeverOverridesKeptBothOrReusesAnAlreadyPairedSide() {
        val pair = DefaultDeduplicationEngine.pairFingerprint(store.fingerprint, payment.fingerprint)
        assertEquals(DedupDecision.InsertAsNew, decide(store, kept = setOf(pair)))
        val existingShop = payment.copy(id = "shop", sourceType = SourceType.MEITUAN_ACCESSIBILITY, fingerprint = "old")
        review(decide(store, sources = listOf(payment, existingShop)))
        review(decide(store.copy(sourceType = SourceType.ALIPAY_ACCESSIBILITY), sources = listOf(payment, existingShop)))
    }

    @Test fun closestUnpairedCaptureWinsByObservationTimeEvenIfDatabaseWritesWereDelayed() {
        val latest = entry.copy(id = "other", occurredAtEpochMs = time - 100_000)
        val recent = payment.copy(
            id = "other-source", fingerprint = "newer", entryId = latest.id, rawTimestampEpochMs = time + 41_900,
        )
        val rows = listOf(entry, latest)
        assertEquals(latest.id, attached(decide(store, rows, listOf(payment, recent))))
        assertEquals(latest.id, attached(decide(store, rows.reversed(), listOf(recent, payment))))
    }

    @Test
    fun firstObservationHasNoPhantomMatch() {
        assertEquals(DedupDecision.InsertAsNew, decide(entries = emptyList(), sources = emptyList()))
    }

    @Test
    fun sameTradeSurvivesFormattingDifferencesAndLaterImports() {
        val old = payment.copy(externalTradeNo = " 00088100\t")
        val updated = bill.copy(merchant = "更正店名", occurredAtEpochMs = time + 86_400_000)
        val decision = decide(updated, sources = listOf(old))
        assertEquals(entry.id, assertInstanceOf(DedupDecision.AutoSkipDuplicate::class.java, decision).matchedEntryId)
    }

    @Test
    fun sameSourceFingerprintDoesNotResurrectADeletedTransaction() {
        val gone = entry.copy(deletedAtEpochMs = time + 5_000)
        val origin = payment.copy(deletedAtEpochMs = gone.deletedAtEpochMs)
        val draft = bill.copy(
            fingerprint = origin.fingerprint, sourceType = origin.sourceType,
            externalTradeNo = null, occurredAtEpochMs = time + 1_000_000,
        )
        val decision = decide(draft, listOf(gone), listOf(origin))
        assertInstanceOf(DedupDecision.AutoSkipDuplicate::class.java, decision)
    }

    @Test
    fun differentOrderNumbersFromSameWalletOverrideOtherwiseIdenticalEvidence() {
        val other = payment.copy(sourceType = SourceType.WECHAT_BILL_IMPORT, externalTradeNo = "00088101")
        assertEquals(DedupDecision.InsertAsNew, decide(sources = listOf(other)))
    }

    @Test
    fun identicalOrderNumbersFromDifferentWalletsAreOnlyASoftMatch() {
        val other = payment.copy(sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = bill.externalTradeNo)
        assertNotEquals(other.sourceType.tradeKey(other.externalTradeNo), bill.sourceType.tradeKey(bill.externalTradeNo))
        assertEquals(entry.id, review(decide(sources = listOf(other))).existingEntryId)
    }

    @ParameterizedTest
    @ValueSource(longs = [-120_000, -42_000, 0, 120_000])
    fun sameWalletPaymentAndCsvAttachInEitherTimeDirectionThroughTwoMinutes(offset: Long) {
        assertEquals(entry.id, attached(decide(bill.copy(occurredAtEpochMs = time + offset))))
    }

    @Test
    fun alipayCaptureArrivingAfterImportConsultsOriginalMerchantAfterRename() {
        val saved = payment.copy(sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = "pay-33")
        val incoming = bill.copy(
            sourceType = SourceType.ALIPAY_ACCESSIBILITY,
            merchant = "支付宝 - 茉莉小馆有限公司", externalTradeNo = null,
        )
        val renamed = entry.copy(merchant = "周末午餐")
        assertEquals(renamed.id, attached(decide(incoming, listOf(renamed), listOf(saved))))
    }

    @ParameterizedTest
    @ValueSource(longs = [-600_000, -120_001, 120_001, 600_000])
    fun driftOutsideAutomaticWindowQueuesReviewThroughTenMinutes(offset: Long) {
        val draft = bill.copy(occurredAtEpochMs = time + offset)
        val candidate = review(decide(draft))
        assertEquals(ReviewStatus.PENDING, candidate.status)
        assertEquals(draft, candidate.incomingDraft)
        assertEquals(entry.id, candidate.existingEntryId)
        assertTrue(candidate.reasons.any { "¥24.00" in it })
        assertTrue(candidate.reasons.any { (kotlin.math.abs(offset) / 1000).toString() in it && "秒" in it })
        assertTrue(candidate.reasons.any { "商户" in it })
    }

    @ParameterizedTest
    @ValueSource(longs = [-600_001, 600_001])
    fun pastTenMinutesSimilarDetailsAloneNoLongerTriggerReview(offset: Long) {
        assertEquals(DedupDecision.InsertAsNew, decide(bill.copy(occurredAtEpochMs = time + offset)))
    }

    @Test
    fun oneCentDifferenceIsMaterialEvenAtTheSameInstant() {
        assertEquals(DedupDecision.InsertAsNew, decide(bill.copy(originalAmountMinor = 2399, occurredAtEpochMs = time)))
    }

    @Test
    fun equalNumbersInDifferentCurrenciesAreUnrelated() {
        assertEquals(DedupDecision.InsertAsNew, decide(bill.copy(currency = CurrencyCode.HKD)))
    }

    @Test
    fun refundCannotMergeIntoTheExpenseItReverses() {
        val reversal = bill.copy(type = EntryType.REFUND, relatedExternalTradeNo = "origin")
        assertEquals(DedupDecision.InsertAsNew, decide(reversal))
    }

    @Test
    fun differentBranchesOfAChainRequireReview() {
        val draft = bill.copy(merchant = "茉莉小馆海淀分店")
        val candidate = review(decide(draft))
        assertEquals(draft, candidate.incomingDraft)
        assertTrue(candidate.reasons.any { "商户" in it })
    }

    @Test
    fun placeholderMerchantNamesDoNotJustifyAnAutomaticMerge() {
        val unknown = entry.copy(merchant = "未知商户")
        val source = payment.copy(rawMerchant = unknown.merchant)
        review(decide(bill.copy(merchant = unknown.merchant), listOf(unknown), listOf(source)))
    }

    @ParameterizedTest
    @CsvSource(
        "WECHAT_ACCESSIBILITY,WECHAT_BILL_IMPORT,微信消费",
        "ALIPAY_ACCESSIBILITY,ALIPAY_BILL_IMPORT,支付宝消费",
    )
    fun walletWithoutMerchantPairsWithOneNamedStatementInEitherOrder(
        wallet: SourceType, statement: SourceType, label: String,
    ) {
        val capture = payment.copy(sourceType = wallet, rawMerchant = label)
        val imported = payment.copy(sourceType = statement, externalTradeNo = "A1")
        for (offset in listOf(-120_000L, 0L, 120_000L)) {
            val incoming = bill.copy(sourceType = statement, occurredAtEpochMs = time + offset, merchant = "真实店名")
            val screen = incoming.copy(sourceType = wallet, merchant = label, externalTradeNo = null)
            assertEquals(entry.id, attached(decide(incoming, listOf(entry.copy(merchant = label)), listOf(capture))))
            assertEquals(entry.id, attached(decide(screen, listOf(entry), listOf(imported))))
        }
    }

    @Test fun fallbackCannotBypassPlatformTimeCardOrKeptBothChecks() {
        val saved = entry.copy(merchant = "微信消费")
        val captured = payment.copy(rawMerchant = saved.merchant)
        for (incoming in listOf(
            bill.copy(sourceType = SourceType.ALIPAY_BILL_IMPORT),
            bill.copy(occurredAtEpochMs = time + 120_001),
            bill.copy(paymentChannel = "银行卡(0001)"),
            bill.copy(merchant = "未知商户"),
            bill.copy(merchant = "微信消费"),
        )) review(decide(incoming, listOf(saved), listOf(captured)))
        val pair = DefaultDeduplicationEngine.pairFingerprint(bill.fingerprint, captured.fingerprint)
        assertEquals(DedupDecision.InsertAsNew, decide(bill, listOf(saved), listOf(captured), setOf(pair)))
        review(decide(bill, listOf(saved), listOf(captured.copy(rawMerchant = "支付宝消费"))))
        review(decide(bill, listOf(saved), listOf(captured.copy(sourceType = SourceType.MEITUAN_ACCESSIBILITY))))
        review(decide(bill.copy(type = EntryType.REFUND), listOf(saved.copy(type = EntryType.REFUND)), listOf(captured)))
        review(decide(bill.copy(currency = CurrencyCode.USD), listOf(saved.copy(currency = CurrencyCode.USD)), listOf(captured)))
    }

    @Test fun fallbackRequiresOneEligibleWalletCaptureRegardlessOfRowOrder() {
        val saved = entry.copy(merchant = "微信消费")
        val captured = payment.copy(rawMerchant = saved.merchant)
        val other = entry.copy(id = "other", merchant = "另一家店")
        val second = payment.copy(id = "second", entryId = other.id, rawMerchant = other.merchant, fingerprint = "second")
        for (rows in listOf(listOf(saved, other), listOf(other, saved))) {
            val candidate = review(decide(bill, rows, listOf(captured, second)))
            assertTrue(candidate.reasons.any { "多笔" in it })
            val bothUnknown = second.copy(rawMerchant = "微信消费")
            review(decide(bill, rows, listOf(captured, bothUnknown)))
        }
    }

    @Test
    fun cardSuffixConflictOverridesStrongMerchantMatch() {
        review(decide(bill.copy(paymentChannel = "招商银行储蓄卡（9581）")))
    }

    @Test
    fun officialStatementCanSupplyMissingPaymentChannel() {
        assertEquals(entry.id, attached(decide(sources = listOf(payment.copy(paymentChannel = null)))))
    }

    @Test
    fun twoManualPurchasesAreNotCollapsed() {
        val manual = payment.copy(sourceType = SourceType.MANUAL)
        val draft = bill.copy(sourceType = SourceType.MANUAL, externalTradeNo = null)
        assertEquals(DedupDecision.InsertAsNew, decide(draft, sources = listOf(manual)))
    }

    @Test
    fun existingSourceOfIncomingTypePreventsSecondAutomaticAttachment() {
        val previousImport = payment.copy(
            id = "first-import", sourceType = bill.sourceType, fingerprint = "first-import-fp",
        )
        review(decide(sources = listOf(payment, previousImport)))
    }

    @Test
    fun ambiguousCandidatesQueueNearestMatchRegardlessOfRowOrder() {
        val second = entry.copy(id = "second", occurredAtEpochMs = time + 40_000)
        val secondSource = payment.copy(
            id = "other", entryId = second.id, fingerprint = "other-fp", rawTimestampEpochMs = second.occurredAtEpochMs,
        )
        val rows = listOf(entry, second)
        val sources = listOf(payment, secondSource)
        val candidate = review(decide(entries = rows, sources = sources))
        val reordered = review(decide(entries = rows.reversed(), sources = sources.reversed()))
        assertEquals(candidate, reordered)
        assertEquals(second.id, candidate.existingEntryId)
        assertTrue(candidate.reasons.any { "多笔" in it })
    }

    @Test
    fun pairIdentityIsSymmetricAndStableAcrossRetries() {
        val draft = bill.copy(merchant = "新店")
        val first = review(decide(draft))
        val retry = review(decide(draft, now = time + 999_999))
        assertEquals(first.id, retry.id)
        assertEquals(first.pairFingerprint, retry.pairFingerprint)
        val reverse = DefaultDeduplicationEngine.pairFingerprint(draft.fingerprint, payment.fingerprint)
        assertEquals(first.pairFingerprint, reverse)
        assertNotEquals(reverse, DefaultDeduplicationEngine.pairFingerprint(draft.fingerprint + "x", payment.fingerprint))
    }

    @Test
    fun keptBothMemorySurvivesMerchantChangesAndNewSources() {
        val different = bill.copy(merchant = "店名有出入")
        val pair = review(decide(different)).pairFingerprint
        val combined = listOf(payment, payment.copy(id = "extra", sourceType = SourceType.MANUAL, fingerprint = "extra"))
        assertEquals(DedupDecision.InsertAsNew, decide(sources = combined, kept = setOf(pair)))
        val next = different.copy(fingerprint = "separate", externalTradeNo = "00088102")
        review(decide(next, sources = combined, kept = setOf(pair)))
    }

    @Test
    fun deletedRowsCannotSupplyWeakMatchingEvidence() {
        val deleted = entry.copy(deletedAtEpochMs = time + 250)
        assertEquals(DedupDecision.InsertAsNew, decide(entries = listOf(deleted)))
    }

    @Test
    fun rejectsUnspecifiedSourceIdentity() {
        assertThrows(IllegalArgumentException::class.java) { decide(bill.copy(fingerprint = " ")) }
    }

    @ParameterizedTest
    @EnumSource(SourceType::class, names = ["JD_ACCESSIBILITY", "MEITUAN_ACCESSIBILITY", "DOUYIN_ACCESSIBILITY"])
    fun explicitCardConflictBeatsCrossAppTiming(shop: SourceType) {
        for (wallet in listOf(SourceType.WECHAT_ACCESSIBILITY, SourceType.ALIPAY_ACCESSIBILITY)) {
            for ((first, second) in listOf(wallet to shop, shop to wallet)) {
                val existing = payment.copy(sourceType = first)
                val draft = store.copy(sourceType = second, paymentChannel = "信用卡(8462)")
                val candidate = review(decide(draft, sources = listOf(existing)))
                assertTrue(candidate.reasons.any { "尾号" in it })
                assertEquals(entry.id, attached(decide(draft.copy(paymentChannel = "尾号9580"), sources = listOf(existing))))
            }
        }
    }

    @Test fun handoffCannotPickAnArbitraryIdWhenBothObservationsAreEquallyClose() {
        val other = entry.copy(id = "other")
        val anotherCapture = payment.copy(id = "other-ui", entryId = other.id, fingerprint = "other-fp")
        val candidate = review(decide(store, listOf(entry, other), listOf(payment, anotherCapture)))
        assertTrue(candidate.reasons.any { "多笔" in it })
    }

    @Test fun competingNumberedBillsAlsoProtectANamedCaptureInEitherFileOrder() {
        val second = bill.copy(fingerprint = "second", externalTradeNo = "another",
            occurredAtEpochMs = time - 30_000)
        for (batch in listOf(listOf(bill, second), listOf(second, bill))) {
            val batchEngine = DefaultDeduplicationEngine(batch)
            for (draft in batch) {
                val candidate = review(batchEngine.evaluate(draft, listOf(entry), listOf(payment), emptySet(), time))
                assertTrue(candidate.reasons.any { "多笔" in it })
            }
        }
    }
}
