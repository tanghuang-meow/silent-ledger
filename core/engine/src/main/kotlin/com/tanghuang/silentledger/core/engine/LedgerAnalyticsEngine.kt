package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.lang.Math.addExact
import java.lang.Math.subtractExact

private inline fun <T> Iterable<T>.total(value: (T) -> Long): Long =
    fold(0L) { sum, entry -> addExact(sum, value(entry)) }

/**
 * Pass the complete ledger, including refunds received after the selected month.
 * Net spend follows purchase date; income and refund receipts follow settlement date.
 * Transfers, ignored items, unresolved duplicate drafts and deleted entries do not count.
 */
class LedgerAnalyticsEngine {
    fun monthly(
        entries: List<LedgerEntry>,
        year: Int,
        month: Int,
        monthlyBudgetCnyFen: Long? = null,
        fixedExpenses: List<FixedExpenseItem> = emptyList(),
        today: LocalDate? = null,
        pendingDuplicateCount: Int = 0,
        timezoneOffsetMinutes: Int = 480,
    ): MonthlyDashboardMetrics {
        val period = YearMonth.of(year, month)
        val zone = ZoneOffset.ofTotalSeconds(Math.multiplyExact(timezoneOffsetMinutes, 60))
        val start = period.atDay(1).atStartOfDay().toInstant(zone).toEpochMilli()
        val end = period.plusMonths(1).atDay(1).atStartOfDay().toInstant(zone).toEpochMilli()
        val active = entries.filter {
            it.deletedAtEpochMs == null && it.type != EntryType.IGNORED && it.originalAmountMinor > 0
        }
        val inMonth = active.filter { it.occurredAtEpochMs in start until end }
        val expenses = inMonth.filter { it.type == EntryType.EXPENSE }
        val refunds = active.filter { it.type == EntryType.REFUND && it.linkedEntryId != null }
            .groupBy { it.linkedEntryId }
        val gross = expenses.total { it.amountCnyFen }
        val netById = expenses.associate { e ->
            val returned = refunds[e.id].orEmpty().total { it.amountCnyFen }
            // A foreign-currency refund can settle at a different rate. Never make a purchase negative.
            e.id to (e.amountCnyFen - returned.coerceAtMost(e.amountCnyFen))
        }
        fun net(entry: LedgerEntry) = netById.getValue(entry.id)
        val netTotal = expenses.total(::net)
        val byDay = inMonth.groupBy { Instant.ofEpochMilli(it.occurredAtEpochMs).atOffset(zone).dayOfMonth }
        val days = (1..period.lengthOfMonth()).map { day ->
            val records = byDay[day].orEmpty()
            val spent = records.filter { it.type == EntryType.EXPENSE }
            DailySpendPoint(
                day, spent.total(::net),
                records.total { if (it.type == EntryType.INCOME) it.amountCnyFen else 0 },
                spent.total { it.amountCnyFen },
                records.total { if (it.type == EntryType.REFUND) it.amountCnyFen else 0 },
            )
        }
        val received = days.total { it.refundReceivedCnyFen }
        val income = days.total { it.incomeCnyFen }
        val breakdowns = expenses.groupBy { it.categoryId }.map { (category, items) ->
            val merchants = items.groupBy { it.merchant.trim() }.map { (merchant, list) ->
                MerchantSpend(merchant, list.total(::net), list.size)
            }.sortedWith(compareByDescending<MerchantSpend> { it.netExpenseCnyFen }.thenBy { it.merchant })
            CategoryBreakdown(category, items.total(::net), items.size, merchants)
        }.sortedWith(compareByDescending<CategoryBreakdown> { it.netExpenseCnyFen }.thenBy { it.categoryId })
        val asOf = today ?: LocalDate.now(zone)
        val elapsed = asOf.dayOfMonth.coerceIn(1, period.lengthOfMonth())
        val current = YearMonth.from(asOf)
        val validPurchaseIds = active.filter { it.type == EntryType.EXPENSE }.mapTo(hashSetOf()) { it.id }
        val daysLeft = when {
            period < current -> 0
            period > current -> period.lengthOfMonth()
            else -> period.lengthOfMonth() - elapsed + 1
        }
        val safe = monthlyBudgetCnyFen?.let { budget ->
            require(budget >= 0)
            val unpaid = unpaidItems(fixedExpenses, expenses.filter { net(it) > 0 })
            val reserved = unpaid.total { it.amountCnyFen }
            val balance = subtractExact(subtractExact(budget, netTotal), reserved)
            SafeBudgetSummary(
                budget, netTotal, reserved, balance, daysLeft,
                if (daysLeft > 0) Math.floorDiv(balance, daysLeft.toLong()) else 0, unpaid,
            )
        }
        val averageDays = if (current == period) elapsed else period.lengthOfMonth()
        return MonthlyDashboardMetrics(
            year, month, netTotal, income, received, netTotal / averageDays, safe, days, breakdowns,
            cashOutflowCnyFen = gross, cashInflowCnyFen = addExact(income, received),
            appliedRefundCnyFen = gross - netTotal,
            uncategorizedCount = expenses.count { it.needsCategoryReview || it.categoryId == DefaultCategories.UNCATEGORIZED },
            pendingDuplicateCount = pendingDuplicateCount,
            unlinkedRefundCount = inMonth.count { it.type == EntryType.REFUND && it.linkedEntryId !in validPurchaseIds },
        )
    }

    /** One debit releases at most one reservation. Named items take precedence over generic ones. */
    private fun unpaidItems(fixed: List<FixedExpenseItem>, paid: List<LedgerEntry>): List<FixedExpenseItem> {
        val available = paid.sortedWith(compareBy<LedgerEntry> { it.occurredAtEpochMs }.thenBy { it.id }).toMutableList()
        return fixed.filter { it.enabled && it.deletedAtEpochMs == null }
            .sortedWith(compareByDescending<FixedExpenseItem> { it.matchMerchantKeyword.orEmpty().trim().length }
                .thenBy { it.dueDayOfMonth }.thenBy { it.id })
            .filter { item ->
                val key = item.matchMerchantKeyword?.trim().orEmpty()
                val index = available.indexOfFirst {
                    it.amountCnyFen == item.amountCnyFen &&
                        if (key.isNotEmpty()) it.merchant.contains(key, ignoreCase = true)
                        else it.categoryId == item.categoryId
                }
                if (index >= 0) available.removeAt(index)
                index < 0
            }.sortedWith(compareBy<FixedExpenseItem> { it.dueDayOfMonth }.thenBy { it.id })
    }
}
