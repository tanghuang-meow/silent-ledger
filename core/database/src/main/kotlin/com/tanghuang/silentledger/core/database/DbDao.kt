package com.tanghuang.silentledger.core.database

import androidx.room.*
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.SourceType
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

internal data class MonthlyAmounts(val spent: Long, val received: Long)
internal data class IdentityRow(val fingerprint: String, val tradeKey: String?)
internal data class RuleObservation(
    val entryId: String,
    val type: EntryType,
    val originalAmountMinor: Long,
    val currency: CurrencyCode,
    val amountCnyFen: Long,
    val note: String,
    val rawMerchant: String,
    val paymentChannel: String?,
    val rawTimestampEpochMs: Long,
    val sourceType: SourceType,
    val fingerprint: String,
)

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
    @Query("SELECT fingerprint, tradeKey FROM sources WHERE fingerprint IN (:keys) OR tradeKey IN (:trades)")
    suspend fun knownKeys(keys: List<String>, trades: List<String>): List<IdentityRow>
    @Query("""SELECT draftKey AS fingerprint, tradeKey FROM reviews
        WHERE (draftKey IN (:keys) OR tradeKey IN (:trades)) AND status='PENDING' AND deletedAtEpochMs IS NULL""")
    suspend fun waitingKeys(keys: List<String>, trades: List<String>): List<IdentityRow>
    @Query("""SELECT EXISTS(SELECT 1 FROM entries WHERE type='REFUND' AND linkedEntryId IS NULL
        AND deletedAtEpochMs IS NULL)""")
    suspend fun hasUnresolvedRefunds(): Boolean
    @Query("""SELECT s.fingerprint FROM sources s JOIN entries e ON e.id=s.entryId
        WHERE s.sourceType=:source AND s.rawTimestampEpochMs=:time AND e.currency=:currency
        AND e.originalAmountMinor=:amount AND COALESCE(e.originalType, e.type)='REFUND'
        AND (s.tradeKey=:trade OR (s.externalTradeNo IS NULL AND s.relatedExternalTradeNo=:reference))
        LIMIT 1""")
    suspend fun matchingRefund(source: SourceType, time: Long, currency: CurrencyCode, amount: Long,
        trade: String?, reference: String): String?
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

    // Integer SUM rejects overflow. Never use SQLite total() (double) for money.
    @Query("""SELECT SUM(CASE WHEN type='EXPENSE' THEN amountCnyFen ELSE 0 END) AS spent,
        SUM(CASE WHEN type IN ('INCOME','REFUND') THEN amountCnyFen ELSE 0 END) AS received
        FROM entries WHERE deletedAtEpochMs IS NULL AND occurredAtEpochMs BETWEEN :start AND :end
        AND type IN ('EXPENSE','INCOME','REFUND')
        GROUP BY strftime('%Y-%m', occurredAtEpochMs/1000, 'unixepoch', '+8 hours')""")
    suspend fun dashboardAmounts(start: Long, end: Long): List<MonthlyAmounts>

    @Query("""SELECT s.entryId, e.type, e.originalAmountMinor, e.currency, e.amountCnyFen, e.note,
        s.rawMerchant, s.paymentChannel, s.rawTimestampEpochMs, s.sourceType, s.fingerprint
        FROM sources s JOIN entries e ON e.id=s.entryId
        WHERE e.deletedAtEpochMs IS NULL AND s.deletedAtEpochMs IS NULL AND e.type NOT IN ('IGNORED','REFUND')""")
    suspend fun ruleObservations(): List<RuleObservation>

    @Query("""UPDATE entries SET categoryId=:category, needsCategoryReview=0, updatedAtEpochMs=:now,
        note=COALESCE(:note,note) WHERE id IN (:ids)""")
    suspend fun applyCategory(ids: List<String>, category: String, note: String?, now: Long)
    @Query("""UPDATE entries SET categoryId=:category, needsCategoryReview=0, updatedAtEpochMs=:now
        WHERE linkedEntryId IN (:ids) AND type='REFUND' AND deletedAtEpochMs IS NULL AND categoryId!=:category""")
    suspend fun categorizeRefunds(ids: List<String>, category: String, now: Long)

    @Insert suspend fun insertEntries(rows: List<EntryRow>)
    @Insert suspend fun insertSources(rows: List<SourceRow>)
    @Insert suspend fun insertEntry(row: EntryRow)
    @Update suspend fun updateEntry(row: EntryRow)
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

/** Check in the same transaction, before Room emits data to the UTC+8 dashboard.
 * Reserve headroom for every enabled item, even if a later refund makes it unpaid. */
internal suspend fun LedgerDao.checkDashboardRange(first: Long = 0, last: Long = 253402300799999L) {
    val zone = ZoneOffset.ofHours(8)
    fun month(ms: Long) = YearMonth.from(Instant.ofEpochMilli(ms).atOffset(zone))
    val start = month(first).atDay(1).atStartOfDay().toInstant(zone).toEpochMilli()
    val end = month(last).plusMonths(1).atDay(1).atStartOfDay().toInstant(zone).toEpochMilli() - 1
    var available = Long.MAX_VALUE
    for ((item) in fixed()) {
        if (!item.enabled || item.deletedAtEpochMs != null) continue
        require(item.amountCnyFen <= available) { "固定开销合计超出金额范围" }
        available -= item.amountCnyFen
    }
    val totals = try {
        dashboardAmounts(start, end)
    } catch (e: android.database.sqlite.SQLiteException) {
        if (!e.message.orEmpty().contains("overflow", ignoreCase = true)) throw e
        throw IllegalArgumentException("月度合计超出金额范围", e)
    }
    require(totals.all { it.spent in 0..available && it.received >= 0 }) { "月度合计与预留超出金额范围" }
}
