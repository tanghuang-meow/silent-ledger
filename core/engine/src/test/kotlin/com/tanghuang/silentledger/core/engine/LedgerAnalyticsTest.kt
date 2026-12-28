package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.LedgerEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class LedgerAnalyticsTest {
    private val engine = LedgerAnalyticsEngine()
    private val today = LocalDate.of(2024, 2, 20)
    private val rent = FixedExpenseItem("rent", "房租", 80_000, 24, "home", "公寓")

    private fun entry(
        id: String,
        fen: Long,
        type: EntryType = EntryType.EXPENSE,
        date: String = "2024-02-01",
        merchant: String = "早餐店",
        category: String = "food",
        originalId: String? = null,
    ): LedgerEntry {
        val time = LocalDate.parse(date).atTime(12, 0).toInstant(ZoneOffset.ofHours(8)).toEpochMilli()
        return LedgerEntry(
            id = id, type = type, originalAmountMinor = fen, amountCnyFen = fen,
            categoryId = category, merchant = merchant, accountName = "零钱", linkedEntryId = originalId,
            occurredAtEpochMs = time, createdAtEpochMs = time, updatedAtEpochMs = time,
        )
    }

    private fun budget(
        entries: List<LedgerEntry>,
        fixed: List<FixedExpenseItem> = listOf(rent),
        limit: Long = 200_000L,
    ) = requireNotNull(engine.monthly(entries, 2024, 2, limit, fixed, today).safeBudget)

    @Test
    fun emptyLedgerSuppliesEveryCalendarDayAndNoImplicitBudget() {
        val leap = engine.monthly(emptyList(), 2024, 2, today = today)
        assertEquals((1..29).map { DailySpendPoint(it, 0, 0) }, leap.dailyPoints)
        assertNull(leap.safeBudget)
        assertTrue(leap.categoryBreakdowns.isEmpty())
        assertEquals(0L, leap.dailyAverageExpenseCnyFen)
        assertEquals(28, engine.monthly(emptyList(), 2023, 2, today = today).dailyPoints.size)
    }

    @Test
    fun monthIsHalfOpenInTheRequestedTimezoneAtMillisecondPrecision() {
        fun at(id: String, fen: Long, utc: String) =
            entry(id, fen).copy(occurredAtEpochMs = Instant.parse(utc).toEpochMilli())
        val entries = listOf(
            at("a", 1, "2024-01-31T15:59:59.999Z"),
            at("b", 2, "2024-01-31T16:00:00Z"),
            at("c", 4, "2024-02-29T15:59:59.999Z"),
            at("d", 8, "2024-02-29T16:00:00Z"),
        )
        val local = engine.monthly(entries, 2024, 2, today = today)
        assertEquals(6L, local.netExpenseCnyFen)
        assertEquals(2L, local.dailyPoints.first().netExpenseCnyFen)
        assertEquals(4L, local.dailyPoints.last().netExpenseCnyFen)
        val utc = engine.monthly(entries, 2024, 2, today = today, timezoneOffsetMinutes = 0)
        assertEquals(12L, utc.netExpenseCnyFen)
        assertEquals(12L, utc.dailyPoints.last().netExpenseCnyFen)
    }

    @Test
    fun crossYearRefundReducesPurchaseMonthButCashReturnsOnSettlementDay() {
        val entries = listOf(
            entry("buy", 10_000, date = "2023-12-31", category = "shopping"),
            entry("refund", 3_000, EntryType.REFUND, "2024-01-02", originalId = "buy"),
            entry("pay", 7_500, EntryType.INCOME, "2024-01-02"),
        )
        val purchase = engine.monthly(entries, 2023, 12, today = today)
        assertEquals(7_000L, purchase.netExpenseCnyFen)
        assertEquals(3_000L, purchase.appliedRefundCnyFen)
        assertEquals(0L, purchase.refundedCnyFen)
        assertEquals(10_000L, purchase.cashOutflowCnyFen)
        assertEquals(DailySpendPoint(31, 7_000, 0, 10_000, 0), purchase.dailyPoints.last())
        val category = purchase.categoryBreakdowns.single()
        assertEquals("shopping", category.categoryId)
        assertEquals(7_000L, category.netExpenseCnyFen)
        assertEquals(7_000L, category.topMerchants.single().netExpenseCnyFen)

        val settlement = engine.monthly(entries, 2024, 1, today = today)
        assertEquals(0L, settlement.netExpenseCnyFen)
        assertEquals(0L, settlement.appliedRefundCnyFen)
        assertEquals(3_000L, settlement.refundedCnyFen)
        assertEquals(7_500L, settlement.totalIncomeCnyFen)
        assertEquals(10_500L, settlement.cashInflowCnyFen)
        assertEquals(DailySpendPoint(2, 0, 7_500, 0, 3_000), settlement.dailyPoints[1])
        assertTrue(settlement.categoryBreakdowns.isEmpty())
    }

    @Test
    fun multiplePartialRefundsReduceOnlyTheLinkedPurchase() {
        val entries = listOf(
            entry("a", 2_000), entry("b", 2_000),
            entry("r1", 500, EntryType.REFUND, "2024-02-03", originalId = "a"),
            entry("r2", 300, EntryType.REFUND, "2024-02-05", originalId = "a"),
            entry("r3", 200, EntryType.REFUND, originalId = "b").copy(deletedAtEpochMs = 1L),
        )
        val result = engine.monthly(entries.reversed(), 2024, 2, today = today)
        assertEquals(3_200L, result.netExpenseCnyFen)
        assertEquals(800L, result.refundedCnyFen)
        assertEquals(0L, result.totalIncomeCnyFen)
        assertEquals(3_200L, result.dailyPoints.first().netExpenseCnyFen)
        assertEquals(500L, result.dailyPoints[2].refundReceivedCnyFen)
        assertEquals(300L, result.dailyPoints[4].refundReceivedCnyFen)
        assertEquals(MerchantSpend("早餐店", 3_200, 2), result.categoryBreakdowns.single().topMerchants.single())
    }

    @Test
    fun exchangeRateDifferenceCannotTurnPurchaseNegativeOrEraseOtherSpending() {
        val payment = entry("us", 7_200).copy(
            currency = CurrencyCode.USD, originalAmountMinor = 1_000, fxRateToCnyMicros = 7_200_000,
        )
        val refund = payment.copy(
            id = "back", type = EntryType.REFUND, linkedEntryId = "us",
            amountCnyFen = 7_350, fxRateToCnyMicros = 7_350_000,
        )
        val result = engine.monthly(listOf(payment, refund, entry("cny", 600)), 2024, 2, today = today)
        assertEquals(600L, result.netExpenseCnyFen)
        assertEquals(7_200L, result.appliedRefundCnyFen)
        assertEquals(7_350L, result.cashInflowCnyFen)
        assertEquals(7_800L, result.cashOutflowCnyFen)
    }

    @Test
    fun unmatchedRefundIsCashInflowAndReviewItemOnly() {
        val entries = listOf(entry("a", 800), entry("unmatched", 800, EntryType.REFUND))
        val result = engine.monthly(entries, 2024, 2, today = today)
        assertEquals(1, result.unlinkedRefundCount)
        assertEquals(800L, result.netExpenseCnyFen)
        assertEquals(800L, result.cashInflowCnyFen)
        assertEquals(0L, result.totalIncomeCnyFen)
        assertEquals(0L, result.appliedRefundCnyFen)
    }

    @Test
    fun transfersIgnoredRowsAndDeletedEntriesDoNotAffectMetrics() {
        val entries = listOf(
            entry("transfer", 4_500, EntryType.TRANSFER),
            entry("ignore", 1_200, EntryType.IGNORED),
            entry("gone", 900).copy(deletedAtEpochMs = 100L, needsCategoryReview = true),
            entry("salary", 10_000, EntryType.INCOME).copy(deletedAtEpochMs = 100L),
        )
        assertEquals(
            engine.monthly(emptyList(), 2024, 2, today = today),
            engine.monthly(entries, 2024, 2, today = today),
        )
    }

    @Test
    fun categoryAndMerchantRankingsUseNetSpendAndDeterministicTieBreaks() {
        val entries = listOf(
            entry("z", 900, merchant = "Z"),
            entry("b", 200, merchant = "B"),
            entry("a1", 90, merchant = " A"),
            entry("a2", 110, merchant = "A "),
            entry("back", 800, EntryType.REFUND, originalId = "z"),
            entry("book", 500, category = "books"),
            entry("bus", 650, category = "transport"),
        )
        val result = engine.monthly(entries, 2024, 2, today = today)
        assertEquals(listOf("transport", "books", "food"), result.categoryBreakdowns.map { it.categoryId })
        assertEquals(
            CategoryBreakdown(
                "food", 500, 4,
                listOf(MerchantSpend("A", 200, 2), MerchantSpend("B", 200, 1), MerchantSpend("Z", 100, 1)),
            ),
            result.categoryBreakdowns.last(),
        )
        assertEquals(result, engine.monthly(entries.reversed(), 2024, 2, today = today))
        assertEquals(result.netExpenseCnyFen, result.categoryBreakdowns.sumOf { it.netExpenseCnyFen })
        assertEquals(result.netExpenseCnyFen, result.dailyPoints.sumOf { it.netExpenseCnyFen })
    }

    @Test
    fun expenseReviewCountDeduplicatesFlagsAndKeepsDuplicateQueueSeparate() {
        val entries = listOf(
            entry("review", 111).copy(needsCategoryReview = true),
            entry("other", 222, category = DefaultCategories.UNCATEGORIZED).copy(needsCategoryReview = true),
            entry("credit", 333, EntryType.INCOME, category = DefaultCategories.UNCATEGORIZED),
            entry("previous", 444, date = "2024-01-31", category = DefaultCategories.UNCATEGORIZED),
        )
        val result = engine.monthly(entries, 2024, 2, today = today, pendingDuplicateCount = 7)
        assertEquals(2, result.uncategorizedCount)
        assertEquals(7, result.pendingDuplicateCount)
        assertEquals(333L, result.netExpenseCnyFen)
    }

    @Test
    fun rentPaymentReleasesReservationWithoutReducingDisposableBudgetTwice() {
        val food = entry("day", 20_000)
        val before = budget(listOf(food))
        assertEquals(10, before.remainingDaysInclusive)
        assertEquals(80_000L, before.unpaidFixedExpensesCnyFen)
        assertEquals(100_000L, before.remainingSafeBudgetCnyFen)
        assertEquals(10_000L, before.dailyAvailableCnyFen)
        val after = budget(listOf(food, entry("paid", 80_000, merchant = "星河公寓", category = "home")))
        assertEquals(100_000L, after.monthNetExpenseCnyFen)
        assertEquals(0L, after.unpaidFixedExpensesCnyFen)
        assertEquals(before.dailyAvailableCnyFen, after.dailyAvailableCnyFen)
        assertTrue(after.unpaidFixedItems.isEmpty())
    }

    @Test
    fun unrelatedOrOutOfMonthPaymentsCannotClearFixedReservations() {
        val entries = listOf(
            entry("wrongAmount", 79_999, merchant = "星河公寓", category = "home"),
            entry("wrongMerchant", 80_000, merchant = "家具店", category = "home"),
            entry("prior", 80_000, date = "2024-01-31", merchant = "星河公寓"),
            entry("income", 80_000, EntryType.INCOME, merchant = "星河公寓"),
        )
        assertEquals(listOf(rent), budget(entries).unpaidFixedItems)
    }

    @Test
    fun fullyRefundedFixedChargeRestoresReservation() {
        val entries = listOf(
            entry("paid", 80_000, merchant = "星河公寓"),
            entry("back", 80_000, EntryType.REFUND, originalId = "paid"),
        )
        assertEquals(budget(emptyList()), budget(entries))
    }

    @Test
    fun singleChargePaysMostSpecificReservationOnly() {
        val generic = FixedExpenseItem("any", "订阅", 1_500, 1, "entertainment")
        val music = generic.copy(id = "music", matchMerchantKeyword = " music ", dueDayOfMonth = 12)
        val named = generic.copy(id = "named", matchMerchantKeyword = "music plus", dueDayOfMonth = 20)
        val charge = entry("debit", 1_500, merchant = "Music PLUS", category = "entertainment")
        val fixed = listOf(music, generic, named)
        assertEquals(listOf(generic, music), budget(listOf(charge), fixed).unpaidFixedItems)
        val second = entry("second", 1_500, merchant = "Cinema", category = "entertainment")
        assertEquals(listOf(music), budget(listOf(second, charge), fixed.reversed()).unpaidFixedItems)
    }

    @Test
    fun disabledAndDeletedItemsAreExcludedAndRemainderOrderedByDueDate() {
        val items = listOf(
            rent,
            rent.copy(id = "gone", deletedAtEpochMs = 5),
            rent.copy(id = "disabled", enabled = false),
            rent.copy(id = "b", dueDayOfMonth = 2),
            rent.copy(id = "a", dueDayOfMonth = 2),
        )
        val safe = budget(emptyList(), items)
        assertEquals(listOf("a", "b", "rent"), safe.unpaidFixedItems.map { it.id })
        assertEquals(240_000L, safe.unpaidFixedExpensesCnyFen)
    }

    @Test
    fun dailyAverageUsesElapsedDaysAndLastDayStillHasOneDayAvailable() {
        val entries = listOf(entry("a", 5_800))
        val now = engine.monthly(entries, 2024, 2, today = today)
        assertEquals(290L, now.dailyAverageExpenseCnyFen)
        val last = engine.monthly(entries, 2024, 2, 6_000, today = LocalDate.of(2024, 2, 29))
        val safe = requireNotNull(last.safeBudget)
        assertEquals(200L, last.dailyAverageExpenseCnyFen)
        assertEquals(1, safe.remainingDaysInclusive)
        assertEquals(200L, safe.dailyAvailableCnyFen)
    }

    @Test
    fun pastMonthIsClosedAndFutureMonthUsesAllDays() {
        val prior = engine.monthly(listOf(entry("a", 3_100, date = "2024-01-06")), 2024, 1, 9_300, today = today)
        assertEquals(100L, prior.dailyAverageExpenseCnyFen)
        assertEquals(0, prior.safeBudget?.remainingDaysInclusive)
        assertEquals(0L, prior.safeBudget?.dailyAvailableCnyFen)
        val next = engine.monthly(emptyList(), 2024, 3, 9_300, today = today)
        assertEquals(31, next.safeBudget?.remainingDaysInclusive)
        assertEquals(300L, next.safeBudget?.dailyAvailableCnyFen)
    }

    @Test
    fun negativeRemainingBudgetRoundsDownInsteadOfHidingAnOverrun() {
        val safe = budget(listOf(entry("a", 101)), fixed = emptyList(), limit = 100)
        assertEquals(-1L, safe.remainingSafeBudgetCnyFen)
        assertEquals(-1L, safe.dailyAvailableCnyFen)
    }

    @Test
    fun invalidBudgetAndOverflowFailExplicitly() {
        assertThrows(IllegalArgumentException::class.java) { budget(emptyList(), limit = -1) }
        assertThrows(ArithmeticException::class.java) {
            engine.monthly(listOf(entry("a", Long.MAX_VALUE), entry("b", 1)), 2024, 2, today = today)
        }
    }

    @Test fun fullForeignRefundAtLowerRateRestoresReservationAndKeepsActualCash() {
        val purchase = entry("hotel", 7200, category = "home").copy(
            currency = CurrencyCode.USD, originalAmountMinor = 1000, fxRateToCnyMicros = 7_200_000,
        )
        val refund = purchase.copy(
            id = "return", type = EntryType.REFUND, linkedEntryId = purchase.id,
            amountCnyFen = 6990, fxRateToCnyMicros = 6_990_000,
            occurredAtEpochMs = entry("mar", 1, date = "2024-03-02").occurredAtEpochMs,
        )
        val entries = listOf(refund, purchase)
        val fixed = rent.copy(amountCnyFen = 7200, matchMerchantKeyword = null)
        val feb = engine.monthly(entries, 2024, 2, 9000, listOf(fixed), today)
        assertEquals(0, feb.netExpenseCnyFen)
        assertEquals(7200, feb.appliedRefundCnyFen)
        assertEquals(7200, feb.safeBudget!!.unpaidFixedExpensesCnyFen)
        assertEquals(6990, engine.monthly(entries, 2024, 3).cashInflowCnyFen)
    }

    @Test fun partialRefundsUseOneProportionalRoundingIndependentOfOrder() {
        val buy = entry("buy", 22).copy(currency = CurrencyCode.USD, originalAmountMinor = 3)
        fun refund(id: String) = buy.copy(id = id, type = EntryType.REFUND, linkedEntryId = buy.id,
            amountCnyFen = 7, originalAmountMinor = 1)
        val entries = listOf(buy, refund("a"), refund("b"))
        for (order in listOf(entries, entries.reversed())) {
            val month = engine.monthly(order, 2024, 2)
            assertEquals(15, month.appliedRefundCnyFen)
            assertEquals(7, month.netExpenseCnyFen)
            assertEquals(14, month.cashInflowCnyFen)
        }
    }

    @Test fun overlappingFixedMatchesCanUseBothPaymentsInsteadOfDoubleReserving() {
        val generic = rent.copy(id = "generic", matchMerchantKeyword = null)
        val named = rent.copy(id = "named")
        val common = entry("a", 80000, merchant = "示例公寓", category = "home")
        val dedicated = common.copy(id = "b", categoryId = "other")
        val actual = budget(listOf(common, dedicated), listOf(generic, named))
        assertTrue(actual.unpaidFixedItems.isEmpty())
        assertEquals(40_000, actual.remainingSafeBudgetCnyFen)
        assertEquals(listOf(generic), budget(listOf(common), listOf(generic, named)).unpaidFixedItems)
    }
}
