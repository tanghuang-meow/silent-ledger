package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class CategoryRulesTest {
    private val engine = DefaultCategoryRuleEngine()
    private val draft = ParsedTransactionDraft(
        type = EntryType.EXPENSE, originalAmountMinor = 2_400L, currency = CurrencyCode.CNY,
        merchant = "青禾面馆", paymentChannel = "招商银行储蓄卡(1234)",
        occurredAtEpochMs = Instant.parse("2026-09-01T04:15:00Z").toEpochMilli(),
        sourceType = SourceType.WECHAT_ACCESSIBILITY, fingerprint = "noodles",
    )
    private val rule = CategoryRule(
        id = "lunch", name = "午餐", merchantPattern = "青禾", targetCategoryId = "lunch",
    )

    @ParameterizedTest
    @CsvSource(
        "淘宝闪购-夜宵, food",
        "ＬＵＣＫＩＮ Coffee, drinks",
        "深圳地铁乘车码, transport",
        "7-Eleven, daily",
        "京东商城, shopping",
        "南方电网, home",
        "京东健康, health",
        "Apple.com/bill, entertainment",
        "携程酒店, travel",
    )
    fun builtinsCoverCommonMerchantsWithoutGenericBrandOverridingSpecificServices(merchant: String, id: String) {
        val result = engine.categorize(draft.copy(merchant = merchant), emptyList())
        assertEquals(CategoryMatchResult(id, null), result)
        assertTrue(DefaultCategories.all.any { it.id == id })
    }

    @Test
    fun onlyUnknownExpensesNeedManualClassification() {
        val unknown = draft.copy(merchant = "未命名商家")
        assertEquals(
            CategoryMatchResult(DefaultCategories.UNCATEGORIZED, null, needsReview = true),
            engine.categorize(unknown, emptyList()),
        )
        assertEquals("travel", engine.categorize(unknown.copy(currency = CurrencyCode.JPY), emptyList()).categoryId)
        for (type in listOf(EntryType.INCOME, EntryType.TRANSFER, EntryType.REFUND, EntryType.IGNORED)) {
            assertEquals(
                CategoryMatchResult(DefaultCategories.UNCATEGORIZED, null),
                engine.categorize(draft.copy(type = type), emptyList()),
            )
        }
    }

    @Test
    fun highestEnabledPriorityWinsAndTiesAreStableAcrossBackupOrder() {
        val winner = rule.copy(id = "a", targetNote = "工作午餐", priority = 150)
        val rules = listOf(
            rule.copy(id = "disabled", priority = 999, enabled = false),
            rule.copy(id = "deleted", priority = 500, deletedAtEpochMs = 100L),
            rule.copy(id = "b", priority = 150, targetCategoryId = "fallback"),
            rule, winner,
        )
        val expected = CategoryMatchResult("lunch", "a", "工作午餐")
        assertEquals(expected, engine.categorize(draft, rules))
        assertEquals(expected, engine.categorize(draft, rules.reversed()))
    }

    @ParameterizedTest
    @CsvSource(
        "2026-09-01T13:59:59Z, false",
        "2026-09-01T14:00:00Z, true",
        "2026-09-01T15:59:59Z, true",
        "2026-09-01T16:00:00Z, true",
        "2026-09-01T18:00:59Z, true",
        "2026-09-01T18:01:00Z, false",
    )
    fun overnightWindowIncludesBothEndpointMinutesInLocalTime(utc: String, expected: Boolean) {
        val overnight = rule.copy(timeWindowStartMinute = 22 * 60, timeWindowEndMinute = 2 * 60)
        val at = draft.copy(occurredAtEpochMs = Instant.parse(utc).toEpochMilli())
        assertEquals(expected, engine.matches(overnight, at))
    }

    @Test
    fun signedOffsetsWrapTheLocalDayInsteadOfUsingSystemTime() {
        val late = rule.copy(timeWindowStartMinute = 23 * 60, timeWindowEndMinute = 23 * 60 + 30)
        assertTrue(engine.matches(late, draft, timezoneOffsetMinutes = -300))
        assertFalse(engine.matches(late, draft, timezoneOffsetMinutes = 480))
    }

    @Test
    fun previewAppliesEveryFilterAndIncludesBothAmountBoundaries() {
        val restricted = rule.copy(
            sourceFilter = SourceType.WECHAT_ACCESSIBILITY, paymentChannelContains = "储蓄卡",
            timeWindowStartMinute = 660, timeWindowEndMinute = 840, minAmountCnyFen = 2_400L, maxAmountCnyFen = 2_500L,
        )
        val samples = listOf(
            draft,
            draft.copy(originalAmountMinor = 2_500L),
            draft.copy(originalAmountMinor = 2_399L),
            draft.copy(originalAmountMinor = 2_501L),
            draft.copy(sourceType = SourceType.WECHAT_BILL_IMPORT),
            draft.copy(paymentChannel = null),
            draft.copy(paymentChannel = "信用卡"),
            draft.copy(merchant = "绿地面馆"),
            draft.copy(occurredAtEpochMs = draft.occurredAtEpochMs + 2 * 3_600_000L),
        )
        assertEquals(2, engine.previewCount(restricted, samples))
        assertEquals(0, engine.previewCount(restricted.copy(enabled = false), samples))
        assertEquals(0, engine.previewCount(restricted, samples, timezoneOffsetMinutes = 0))
    }

    @Test
    fun amountRangeUsesBankSettlementOrConvertedFenRatherThanOriginalMinorUnits() {
        val restricted = rule.copy(minAmountCnyFen = 710, maxAmountCnyFen = 715)
        val usd = draft.copy(currency = CurrencyCode.USD, originalAmountMinor = 100)
        assertTrue(engine.matches(restricted, usd.copy(explicitCnyFen = 712)))
        assertFalse(engine.matches(restricted, usd))
        val estimate = usd.resolveFx().amountCnyFen
        assertTrue(engine.matches(rule.copy(minAmountCnyFen = estimate, maxAmountCnyFen = estimate), usd))
    }

    @Test
    fun laterMatchingCanBeLimitedToOneBranchOrBroadenedToAChain() {
        val updated = LedgerEntry(
            id = "edited", type = draft.type, originalAmountMinor = 2_400L, amountCnyFen = 2_400L,
            merchant = "青禾面馆", categoryId = "work_food", accountName = "零钱",
            occurredAtEpochMs = draft.occurredAtEpochMs, createdAtEpochMs = 1L, updatedAtEpochMs = 2L,
        )
        val exact = engine.fromEntry(updated, nowEpochMs = 3L)
        val chain = engine.fromEntry(updated, " 青禾 ", nowEpochMs = 4L)
        val branch = draft.copy(merchant = "青禾面馆(北区)")
        assertEquals(MatchMode.EXACT, exact.matchMode)
        assertEquals("work_food", exact.targetCategoryId)
        assertEquals(3L, exact.createdAtEpochMs)
        assertNotEquals(exact.id, chain.id)
        assertTrue(engine.matches(exact, draft))
        assertFalse(engine.matches(exact, branch))
        assertTrue(engine.matches(chain, branch))
        assertThrows(IllegalArgumentException::class.java) { engine.fromEntry(updated, " ") }
    }

    @Test
    fun regularExpressionRequiresTheExpectedBranchNumber() {
        val numbered = rule.copy(matchMode = MatchMode.REGEX, merchantPattern = """^cafe-\d{2}店$""")
        assertTrue(engine.matches(numbered, draft.copy(merchant = "CAFE-12店")))
        assertFalse(engine.matches(numbered, draft.copy(merchant = "CAFE-123店")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["[", "(abc", "(?<=店)青禾"])
    fun invalidOrUnsupportedRegexIsRejectedOnSaveAndSkippedDuringReplay(pattern: String) {
        val bad = rule.copy(id = "bad", priority = 200, matchMode = MatchMode.REGEX, merchantPattern = pattern)
        assertThrows(IllegalArgumentException::class.java) { engine.validate(bad) }
        assertEquals(rule.id, engine.categorize(draft, listOf(bad, rule)).matchedRuleId)
    }

    @Test
    fun malformedConstraintsNeverBroadenTheRule() {
        for (bad in listOf(
            rule.copy(merchantPattern = " "),
            rule.copy(merchantPattern = "餐".repeat(257)),
            rule.copy(timeWindowStartMinute = 0),
            rule.copy(timeWindowStartMinute = -1, timeWindowEndMinute = 0),
            rule.copy(timeWindowStartMinute = 0, timeWindowEndMinute = 1440),
            rule.copy(minAmountCnyFen = -1),
            rule.copy(minAmountCnyFen = 3_000L, maxAmountCnyFen = 2_000L),
            rule.copy(targetCategoryId = ""),
        )) {
            assertThrows(IllegalArgumentException::class.java) { engine.validate(bad) }
            assertFalse(engine.matches(bad, draft))
        }
    }

    @Test
    fun cnyAndExplicitBankSettlementDoNotQueryFallbackProvider() {
        val never = object : FxRateProvider {
            override fun rateToCnyMicros(currency: CurrencyCode): Long = error("unexpected rate lookup")
            override fun rateSourceName(): String = error("unexpected source lookup")
        }
        assertEquals(FxConversionResult(2_400, 1_000_000, "native-cny"), draft.resolveFx(never))
        val settled = draft.copy(currency = CurrencyCode.USD, originalAmountMinor = 1299, explicitCnyFen = 9412)
        assertEquals(FxConversionResult(9_412, 7_245_574, "explicit-cny"), settled.resolveFx(never))
        val yen = draft.copy(currency = CurrencyCode.JPY, originalAmountMinor = 12800, explicitCnyFen = 61440)
        assertEquals(FxConversionResult(61_440, 48_000, "explicit-cny"), yen.resolveFx(never))
    }

    @Test
    fun providerChangesDoNotMutateTheFrozenQuote() {
        val usd = draft.copy(currency = CurrencyCode.USD, originalAmountMinor = 1L)
        val provider = object : FxRateProvider {
            var micros = 7_500_000L
            override fun rateToCnyMicros(currency: CurrencyCode): Long {
                assertEquals(CurrencyCode.USD, currency)
                return micros
            }
            override fun rateSourceName() = "local"
        }
        val quote = usd.resolveFx(provider)
        provider.micros = 7_499_999L
        assertEquals(FxConversionResult(8, 7_500_000, "local"), quote)
        assertEquals(7L, usd.resolveFx(provider).amountCnyFen)
    }

    @Test
    fun contradictoryOrInvalidSettlementsAreNotBooked() {
        for (invalid in listOf(
            draft.copy(explicitCnyFen = 2_401L),
            draft.copy(originalAmountMinor = 0L),
            draft.copy(currency = CurrencyCode.USD, explicitCnyFen = 0L),
            draft.copy(currency = CurrencyCode.USD, explicitCnyFen = -1L),
        )) {
            assertThrows(IllegalArgumentException::class.java) { invalid.resolveFx() }
        }
    }

    @Test fun repeatedQuickRuleEditsUpdateOneStableRuleWithoutOverwritingBroaderRules() {
        val entry = LedgerEntry("id", EntryType.EXPENSE, 2400, amountCnyFen = 2400, merchant = "青禾面馆",
            categoryId = "food", accountName = "示例卡", occurredAtEpochMs = 0, createdAtEpochMs = 0, updatedAtEpochMs = 1)
        val a = engine.fromEntry(entry, nowEpochMs = 1)
        val b = engine.fromEntry(entry.copy(categoryId = "daily"), nowEpochMs = 2)
        assertEquals(a.id, b.id)
        assertNotEquals(a.id, engine.fromEntry(entry, "青禾").id)
        assertFalse(a.id.contains(entry.merchant))
    }

    @Test fun zeroReceiptsWithoutAQuoteDoNotThrowDuringRulePreview() {
        val zero = draft.copy(originalAmountMinor = 0, explicitCnyFen = null)
        assertEquals(1, engine.previewCount(rule.copy(maxAmountCnyFen = 0L), listOf(zero, draft)))
        assertFalse(engine.matches(rule, zero.copy(type = EntryType.IGNORED, originalType = EntryType.EXPENSE)))
    }

    @Test fun exactPlaceholderCannotBecomeAQuickRuleForEveryUnknownWalletPayment() {
        val entry = LedgerEntry("id", EntryType.EXPENSE, 2400, amountCnyFen = 2400, merchant = "支付宝消费",
            categoryId = "food", accountName = "示例卡", occurredAtEpochMs = 0, createdAtEpochMs = 0, updatedAtEpochMs = 1)
        assertThrows(IllegalArgumentException::class.java) { engine.fromEntry(entry) }
    }
}
