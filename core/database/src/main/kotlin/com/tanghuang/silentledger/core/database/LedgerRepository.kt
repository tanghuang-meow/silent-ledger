package com.tanghuang.silentledger.core.database

import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import kotlinx.coroutines.flow.Flow

/**
 * Persistence contract backed by Room SQLite in :core:database.
 */
interface LedgerRepository {
    fun observeActiveEntries(): Flow<List<LedgerEntry>>
    fun observePendingDuplicates(): Flow<List<DuplicateCandidate>>
    fun observeCategoryRules(): Flow<List<CategoryRule>>
    fun observeFixedExpenses(): Flow<List<FixedExpenseItem>>
    fun observeSourcesForEntry(entryId: String): Flow<List<EntrySource>>

    suspend fun ingestDraft(draft: ParsedTransactionDraft): IngestOutcome
    suspend fun mergeDuplicate(candidateId: String)
    suspend fun keepBothDuplicate(candidateId: String)
    suspend fun updateEntryCategory(entryId: String, categoryId: String, createRulePattern: String? = null)
    suspend fun linkRefundToExpense(refundEntryId: String, originalExpenseId: String)
    suspend fun softDeleteEntry(entryId: String)
    suspend fun exportBackupJson(): String
    suspend fun importBackupJson(json: String): Int
}

sealed interface IngestOutcome {
    data class Inserted(val entryId: String) : IngestOutcome
    data class AttachedToExisting(val entryId: String) : IngestOutcome
    data class QueuedDuplicate(val candidateId: String) : IngestOutcome
    data class Skipped(val reason: String) : IngestOutcome
}
