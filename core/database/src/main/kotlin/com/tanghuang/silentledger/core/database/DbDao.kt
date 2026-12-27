package com.tanghuang.silentledger.core.database

import androidx.room.*
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import kotlinx.coroutines.flow.Flow

@Dao
internal interface LedgerDao {
    @Query("SELECT * FROM entries WHERE deletedAtEpochMs IS NULL AND type!='IGNORED' ORDER BY occurredAtEpochMs DESC, id")
    fun active(): Flow<List<EntryRow>>
    @Query("SELECT * FROM entries WHERE deletedAtEpochMs IS NULL AND type='IGNORED' ORDER BY occurredAtEpochMs DESC, id")
    fun ignored(): Flow<List<EntryRow>>
    @Query("SELECT * FROM ignore_rules WHERE deletedAtEpochMs IS NULL ORDER BY id")
    fun watchIgnoreRules(): Flow<List<IgnoreRow>>
    @Query("SELECT * FROM ignore_rules ORDER BY id") suspend fun ignoreRules(): List<IgnoreRow>
    @Query("SELECT * FROM ignore_rules WHERE id=:id") suspend fun ignoreRule(id: String): IgnoreRow?
    @Upsert suspend fun saveIgnoreRule(row: IgnoreRow)
    @Query("DELETE FROM ignore_rules") suspend fun clearIgnoreRules()
    @Query("SELECT * FROM reviews WHERE status='PENDING' AND deletedAtEpochMs IS NULL ORDER BY updatedAtEpochMs, id")
    fun pending(): Flow<List<ReviewRow>>
    @Query("SELECT * FROM rules WHERE deletedAtEpochMs IS NULL ORDER BY priority DESC, id")
    fun watchRules(): Flow<List<RuleRow>>
    @Query("SELECT * FROM fixed_items WHERE deletedAtEpochMs IS NULL ORDER BY dueDayOfMonth, id")
    fun watchFixed(): Flow<List<FixedRow>>
    @Query("SELECT * FROM sources WHERE entryId=:id AND deletedAtEpochMs IS NULL ORDER BY createdAtEpochMs, id")
    fun watchSources(id: String): Flow<List<SourceRow>>
    @Query("SELECT amountCnyFen FROM budgets WHERE id=:id AND deletedAtEpochMs IS NULL")
    fun watchBudget(id: String): Flow<Long?>

    @Query("SELECT * FROM entries WHERE id=:id AND deletedAtEpochMs IS NULL")
    suspend fun entry(id: String): EntryRow?
    @Query("SELECT * FROM reviews WHERE id=:id AND status='PENDING' AND deletedAtEpochMs IS NULL")
    suspend fun pendingById(id: String): ReviewRow?
    @Query("SELECT * FROM reviews WHERE existingEntryId=:id AND status='PENDING' AND deletedAtEpochMs IS NULL")
    suspend fun pendingFor(id: String): List<ReviewRow>
    @Query("SELECT * FROM sources WHERE entryId=:id AND deletedAtEpochMs IS NULL ORDER BY createdAtEpochMs, id")
    suspend fun sourcesFor(id: String): List<SourceRow>
    @Query("SELECT * FROM entries WHERE linkedEntryId=:id AND deletedAtEpochMs IS NULL")
    suspend fun refundsFor(id: String): List<EntryRow>
    @Query("""SELECT * FROM entries WHERE deletedAtEpochMs IS NULL AND occurredAtEpochMs BETWEEN :lo AND :hi
        AND originalAmountMinor=:amount AND currency=:currency AND type=:type""")
    suspend fun nearby(lo: Long, hi: Long, amount: Long, currency: CurrencyCode, type: EntryType): List<EntryRow>
    @Query("SELECT * FROM sources WHERE entryId IN (:ids) AND deletedAtEpochMs IS NULL")
    suspend fun sourcesFor(ids: List<String>): List<SourceRow>
    @Query("SELECT * FROM sources WHERE fingerprint=:key OR tradeKey=:trade LIMIT 1")
    suspend fun known(key: String, trade: String?): SourceRow?
    @Query("SELECT * FROM reviews WHERE (draftKey=:key OR tradeKey=:trade) AND status='PENDING' AND deletedAtEpochMs IS NULL LIMIT 1")
    suspend fun waiting(key: String, trade: String?): ReviewRow?
    @Query("""SELECT DISTINCT e.* FROM entries e JOIN sources s ON e.id=s.entryId
        WHERE e.type='EXPENSE' AND e.deletedAtEpochMs IS NULL AND s.deletedAtEpochMs IS NULL
        AND (s.tradeKey=:trade OR s.merchantOrderNo=:merchantOrder)""")
    suspend fun purchases(trade: String?, merchantOrder: String?): List<EntryRow>
    @Query("""SELECT DISTINCT e.* FROM entries e JOIN sources s ON e.id=s.entryId
        WHERE e.type='REFUND' AND e.linkedEntryId IS NULL AND e.deletedAtEpochMs IS NULL
        AND s.deletedAtEpochMs IS NULL AND (s.relatedExternalTradeNo=:tradeNo OR s.externalTradeNo=:tradeNo OR s.merchantOrderNo=:orderNo)""")
    suspend fun unresolved(tradeNo: String?, orderNo: String?): List<EntryRow>

    @Query("SELECT * FROM entries ORDER BY id") suspend fun entries(): List<EntryRow>
    @Query("SELECT * FROM sources ORDER BY id") suspend fun sources(): List<SourceRow>
    @Query("SELECT * FROM rules ORDER BY id") suspend fun rules(): List<RuleRow>
    @Query("SELECT * FROM fixed_items ORDER BY id") suspend fun fixed(): List<FixedRow>
    @Query("SELECT * FROM kept_pairs ORDER BY pairFingerprint") suspend fun pairs(): List<KeptPairRow>
    @Query("SELECT * FROM reviews ORDER BY id") suspend fun reviews(): List<ReviewRow>
    @Query("SELECT * FROM budgets ORDER BY id") suspend fun budgets(): List<BudgetRow>
    @Query("SELECT * FROM budgets WHERE id=:id") suspend fun budget(id: String): BudgetRow?
    @Query("SELECT * FROM fixed_items WHERE id=:id") suspend fun fixed(id: String): FixedRow?
    @Query("SELECT * FROM rules WHERE id=:id") suspend fun rule(id: String): RuleRow?
    @Query("SELECT pairFingerprint FROM kept_pairs WHERE pairFingerprint IN (:pairs)")
    suspend fun kept(pairs: List<String>): List<String>

    @Insert suspend fun insertEntry(row: EntryRow)
    @Update suspend fun updateEntry(row: EntryRow)
    @Query("""UPDATE entries SET categoryId=:category, needsCategoryReview=0, updatedAtEpochMs=:now
        WHERE linkedEntryId=:purchase AND type='REFUND' AND deletedAtEpochMs IS NULL AND categoryId!=:category""")
    suspend fun categorizeRefunds(purchase: String, category: String, now: Long)
    @Insert suspend fun insertSource(row: SourceRow)
    @Insert suspend fun insertReview(row: ReviewRow)
    @Update suspend fun updateReview(row: ReviewRow)
    @Upsert suspend fun saveRule(row: RuleRow)
    @Upsert suspend fun saveFixed(row: FixedRow)
    @Upsert suspend fun saveBudget(row: BudgetRow)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun remember(row: KeptPairRow)

    @Query("DELETE FROM reviews") suspend fun clearReviews()
    @Query("DELETE FROM sources") suspend fun clearSources()
    @Query("DELETE FROM entries") suspend fun clearEntries()
    @Query("DELETE FROM rules") suspend fun clearRules()
    @Query("DELETE FROM fixed_items") suspend fun clearFixed()
    @Query("DELETE FROM budgets") suspend fun clearBudgets()
    @Query("DELETE FROM kept_pairs") suspend fun clearPairs()
}
