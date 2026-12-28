package com.tanghuang.silentledger.core.engine

import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ScreenSnapshot

/**
 * Pure-Kotlin contracts between :core:engine (domain algorithms) and :app / :core:database.
 * Implementations are expected to be deterministic, side-effect free (except explicit stateful
 * debouncers), and thoroughly unit-tested with real-world fixtures.
 */
interface AccessibilityScreenParser {
    fun parse(snapshot: ScreenSnapshot): ParsedTransactionDraft?
}

/**
 * A single frame, before session debounce or storage. Only [reason], [extractedHeading] and
 * [nodeCount] are suitable for copying to a diagnostic report. Never log a draft or a screen.
 */
data class ParseDiagnostic(
    val draft: ParsedTransactionDraft?,
    val reason: String,
    val extractedHeading: String?,
    val extractedAmountFen: Long?,
    val extractedMerchant: String?,
    val nodeCount: Int,
) {
    // copy() and public construction may receive arbitrary text from a bridge. Keep
    // even those strings out of incidental logs. For opt-in UI use diagnose() directly.
    override fun toString(): String = "ParseDiagnostic(matched=${draft != null}, nodes=$nodeCount)"
}

/** Runs the same stateless parsing path used by [CompositeAccessibilityParser]. */
object AccessibilityParseDiagnostics {
    fun diagnose(snapshot: ScreenSnapshot): ParseDiagnostic = snapshot.diagnoseReceipt()
}

interface OverseasSmsParser {
    fun parse(sender: String, body: String, receivedAtEpochMs: Long): ParsedTransactionDraft?
}

data class BillImportParseResult(
    val drafts: List<ParsedTransactionDraft>,
    val skippedRows: Int,
    val warnings: List<String> = emptyList(),
)

interface OfficialBillParser {
    fun parse(rawBytes: ByteArray, fileName: String = ""): BillImportParseResult
}

sealed interface DedupDecision {
    data class AutoSkipDuplicate(val matchedEntryId: String, val reason: String) : DedupDecision
    data class AutoAttachSource(val matchedEntryId: String, val reason: String) : DedupDecision
    data class QueueForReview(val candidate: DuplicateCandidate) : DedupDecision
    data object InsertAsNew : DedupDecision
}

interface DeduplicationEngine {
    fun evaluate(
        incoming: ParsedTransactionDraft,
        existingEntries: List<LedgerEntry>,
        existingSources: List<EntrySource>,
        keptBothPairFingerprints: Set<String>,
        nowEpochMs: Long,
    ): DedupDecision
}

data class CategoryMatchResult(
    val categoryId: String,
    val matchedRuleId: String?,
    val suggestedNote: String? = null,
    val needsReview: Boolean = false,
)

interface CategoryRuleEngine {
    fun categorize(
        draft: ParsedTransactionDraft,
        userRules: List<CategoryRule>,
        timezoneOffsetMinutes: Int = 480, // Asia/Shanghai default UTC+8
    ): CategoryMatchResult
}

data class SafeBudgetSummary(
    val monthlyBudgetCnyFen: Long,
    val monthNetExpenseCnyFen: Long,
    val unpaidFixedExpensesCnyFen: Long,
    val remainingSafeBudgetCnyFen: Long,
    val remainingDaysInclusive: Int,
    val dailyAvailableCnyFen: Long,
    val unpaidFixedItems: List<FixedExpenseItem>,
)

data class CategoryBreakdown(
    val categoryId: String,
    val netExpenseCnyFen: Long,
    val transactionCount: Int,
    val topMerchants: List<MerchantSpend>,
)

data class MerchantSpend(
    val merchant: String,
    val netExpenseCnyFen: Long,
    val transactionCount: Int,
)

data class DailySpendPoint(
    val dayOfMonth: Int,
    val netExpenseCnyFen: Long,
    val incomeCnyFen: Long,
    val cashOutflowCnyFen: Long = 0,
    val refundReceivedCnyFen: Long = 0,
)

data class MonthlyDashboardMetrics(
    val year: Int,
    val month: Int,
    val netExpenseCnyFen: Long,
    val totalIncomeCnyFen: Long,
    val refundedCnyFen: Long,
    val dailyAverageExpenseCnyFen: Long,
    val safeBudget: SafeBudgetSummary?,
    val dailyPoints: List<DailySpendPoint>,
    val categoryBreakdowns: List<CategoryBreakdown>,
    val cashOutflowCnyFen: Long = 0,
    val cashInflowCnyFen: Long = 0,
    val appliedRefundCnyFen: Long = 0,
    val uncategorizedCount: Int = 0,
    val pendingDuplicateCount: Int = 0,
    val unlinkedRefundCount: Int = 0,
)

interface FxRateProvider {
    fun rateToCnyMicros(currency: CurrencyCode): Long
    fun rateSourceName(): String
}
