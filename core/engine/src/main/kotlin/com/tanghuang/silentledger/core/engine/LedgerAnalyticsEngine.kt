package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.*
import java.math.BigDecimal
import java.math.RoundingMode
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
        val inMonth = ArrayList<LedgerEntry>()
        val validPurchaseIds = HashSet<String>()
        val refunds = HashMap<String, MutableList<LedgerEntry>>()
        for (entry in entries) {
            if (entry.deletedAtEpochMs != null || entry.originalAmountMinor <= 0) continue
            when (entry.type) {
                EntryType.EXPENSE -> validPurchaseIds.add(entry.id)
                EntryType.REFUND -> entry.linkedEntryId?.let { refunds.getOrPut(it) { ArrayList() }.add(entry) }
                EntryType.INCOME -> Unit
                EntryType.TRANSFER, EntryType.IGNORED -> continue
            }
            if (entry.occurredAtEpochMs in start until end) inMonth.add(entry)
        }
        val expenses = inMonth.filter { it.type == EntryType.EXPENSE }
        val gross = expenses.total { it.amountCnyFen }
        val netById = expenses.associate { e ->
            e.id to (e.amountCnyFen - appliedRefund(e, refunds[e.id].orEmpty()))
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

    /** Reverse the original cost, not the refund day's FX quote. Round just once per purchase. */
    private fun appliedRefund(purchase: LedgerEntry, refunds: List<LedgerEntry>): Long {
        var remaining = purchase.originalAmountMinor
        for (refund in refunds) {
            if (refund.currency != purchase.currency) continue
            if (refund.originalAmountMinor >= remaining) return purchase.amountCnyFen
            remaining -= refund.originalAmountMinor
        }
        val returned = purchase.originalAmountMinor - remaining
        if (returned == 0L || purchase.currency == CurrencyCode.CNY) return returned
        return BigDecimal.valueOf(purchase.amountCnyFen).multiply(BigDecimal.valueOf(returned))
            .divide(BigDecimal.valueOf(purchase.originalAmountMinor), 0, RoundingMode.HALF_UP).longValueExact()
    }

    /** Maximum one-to-one matching. A more specific reservation can move to another
     * eligible payment but can never lose coverage to a later generic reservation. */
    private fun unpaidItems(fixed: List<FixedExpenseItem>, paid: List<LedgerEntry>): List<FixedExpenseItem> {
        if (fixed.isEmpty()) return emptyList()
        val byAmount = paid.groupBy { it.amountCnyFen }
        val owner = HashMap<String, FixedExpenseItem>()
        val assigned = HashMap<String, LedgerEntry>()

        fun cover(first: FixedExpenseItem): Boolean {
            val payments = byAmount[first.amountCnyFen] ?: return false
            val queue = ArrayDeque<FixedExpenseItem>()
            val via = HashMap<String, FixedExpenseItem>()
            queue.addLast(first)
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                val key = item.matchMerchantKeyword.orEmpty().trim()
                for (payment in payments) {
                    if (payment.id in via) continue
                    val matches = if (key.isEmpty()) payment.categoryId == item.categoryId
                        else payment.merchant.contains(key, ignoreCase = true)
                    if (!matches) continue
                    via[payment.id] = item
                    val prior = owner[payment.id]
                    if (prior != null) {
                        queue.addLast(prior)
                        continue
                    }
                    // An unused payment completes a path. Only now change the assignments.
                    var free = payment
                    while (true) {
                        val next = via.getValue(free.id)
                        owner[free.id] = next
                        free = assigned.put(next.id, free) ?: return true
                    }
                }
            }
            return false
        }

        return fixed.filter { it.enabled && it.deletedAtEpochMs == null }
            .sortedWith(compareByDescending<FixedExpenseItem> { it.matchMerchantKeyword.orEmpty().trim().length }
                .thenBy { it.dueDayOfMonth }.thenBy { it.id })
            .filterNot(::cover)
            .sortedWith(compareBy<FixedExpenseItem> { it.dueDayOfMonth }.thenBy { it.id })
    }
}
