package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.IgnoreRule
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import kotlinx.coroutines.flow.Flow

/**
 * Persistence contract backed by Room SQLite in :core:database.
 */
interface LedgerRepository {
    fun observeActiveEntries(): Flow<List<LedgerEntry>>
    fun observeIgnoredEntries(): Flow<List<LedgerEntry>>
    fun observeIgnoreRules(): Flow<List<IgnoreRule>>
    suspend fun saveIgnoreRule(rule: IgnoreRule)
    suspend fun deleteIgnoreRule(id: String)
    suspend fun restoreIgnoredEntry(entryId: String, targetType: EntryType = EntryType.EXPENSE)
    fun observePendingDuplicates(): Flow<List<DuplicateCandidate>>
    fun observeCategoryRules(): Flow<List<CategoryRule>>
    fun observeFixedExpenses(): Flow<List<FixedExpenseItem>>
    fun observeSourcesForEntry(entryId: String): Flow<List<EntrySource>>
    fun observeMonthlyBudget(year: Int, month: Int): Flow<Long?>

    suspend fun ingestDraft(draft: ParsedTransactionDraft): IngestOutcome
    suspend fun ingestDrafts(drafts: List<ParsedTransactionDraft>): List<IngestOutcome>
    suspend fun mergeDuplicate(candidateId: String)
    suspend fun keepBothDuplicate(candidateId: String)
    /** Defer without resolving it. Remains visible in the pending queue. */
    suspend fun deferDuplicate(candidateId: String)
    suspend fun updateEntryCategory(entryId: String, categoryId: String, createRulePattern: String? = null)
    suspend fun linkRefundToExpense(refundEntryId: String, originalExpenseId: String)
    suspend fun softDeleteEntry(entryId: String)
    suspend fun saveCategoryRule(rule: CategoryRule)
    suspend fun deleteCategoryRule(id: String)
    suspend fun previewRule(rule: CategoryRule): Int
    suspend fun applyRuleToHistory(rule: CategoryRule): Int
    suspend fun saveFixedExpense(item: FixedExpenseItem)
    suspend fun deleteFixedExpense(id: String)
    suspend fun setMonthlyBudget(year: Int, month: Int, amountCnyFen: Long?)
    suspend fun exportBackupJson(): String
    /** Replace local state atomically. Returns the number of active entries restored. */
    suspend fun importBackupJson(json: String): Int
}

sealed interface IngestOutcome {
    data class Inserted(val entryId: String, val ignored: Boolean = false) : IngestOutcome
    data class AttachedToExisting(val entryId: String) : IngestOutcome
    data class QueuedDuplicate(val candidateId: String) : IngestOutcome
    data class Skipped(val reason: String) : IngestOutcome
}
