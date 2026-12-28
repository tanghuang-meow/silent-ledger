package com.tanghuang.silentledger.core.database

import android.content.Context
import androidx.room.withTransaction
import com.tanghuang.silentledger.core.engine.*
import com.tanghuang.silentledger.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.time.YearMonth

class RoomLedgerRepository(
    private val db: SilentLedgerDatabase,
    private val rates: FxRateProvider = BuiltinFxRateProvider,
    private val clock: () -> Long = System::currentTimeMillis,
) : LedgerRepository {
    private val dao = db.ledgerDao()
    private val categories = DefaultCategoryRuleEngine()
    private val dedup = DefaultDeduplicationEngine()

    companion object {
        fun create(context: Context, rates: FxRateProvider = BuiltinFxRateProvider) =
            RoomLedgerRepository(SilentLedgerDatabase.getInstance(context), rates)
    }

    override fun observeActiveEntries() = dao.active().map { it.map(EntryRow::entry) }
    override fun observeIgnoredEntries() = dao.ignored().map { it.map(EntryRow::entry) }
    override fun observeIgnoreRules() = dao.watchIgnoreRules().map { rows ->
        IgnoreRuleEngine(rows.map { it.rule }).effectiveRules
    }

    override suspend fun saveIgnoreRule(rule: IgnoreRule) {
        IgnoreRuleEngine.validate(rule)
        db.withTransaction {
            val now = clock()
            dao.saveIgnoreRule(IgnoreRow(rule.copy(
                merchantKeyword = rule.merchantKeyword.trim(),
                paymentChannelContains = rule.paymentChannelContains?.trim()?.ifEmpty { null },
                createdAtEpochMs = dao.ignoreRule(rule.id)?.rule?.createdAtEpochMs ?: now,
                updatedAtEpochMs = now, deletedAtEpochMs = null,
            )))
        }
    }

    override suspend fun deleteIgnoreRule(id: String) {
        // Disabling the built-in switch persists across restart, migration and backup restore.
        if (id == IgnoreRule.ZERO_ID) return saveIgnoreRule(IgnoreRule.zero.copy(enabled = false))
        db.withTransaction {
            val rule = dao.ignoreRule(id)?.rule ?: return@withTransaction
            val now = clock()
            dao.saveIgnoreRule(IgnoreRow(rule.copy(deletedAtEpochMs = now, updatedAtEpochMs = now)))
        }
    }

    override suspend fun restoreIgnoredEntry(entryId: String, targetType: EntryType) {
        require(targetType != EntryType.IGNORED)
        db.withTransaction {
            val entry = requireNotNull(dao.entry(entryId)).entry
            if (entry.type == EntryType.IGNORED) {
                pipeline(clock()).restore(entry, targetType)
                dao.checkDashboardRange(entry.occurredAtEpochMs, entry.occurredAtEpochMs)
            }
        }
    }
    override fun observePendingDuplicates() = dao.pending().map { it.map(ReviewRow::review) }
    override fun observeCategoryRules() = dao.watchRules().map { it.map(RuleRow::rule) }
    override fun observeFixedExpenses() = dao.watchFixed().map { it.map(FixedRow::item) }
    override fun observeSourcesForEntry(entryId: String) = dao.watchSources(entryId).map { it.map(SourceRow::source) }
    override fun observeMonthlyBudget(year: Int, month: Int) = dao.watchBudget(YearMonth.of(year, month).toString())

    private suspend fun pipeline(now: Long) = Ingestion(
        dao, dao.rules().map { it.rule }, categories, dedup, rates, now,
        IgnoreRuleEngine(dao.ignoreRules().map { it.rule }),
    )

    override suspend fun ingestDraft(draft: ParsedTransactionDraft): IngestOutcome =
        db.withTransaction {
            val result = pipeline(clock()).ingest(draft)
            if (result is IngestOutcome.Inserted && !result.ignored) {
                dao.checkDashboardRange(draft.occurredAtEpochMs, draft.occurredAtEpochMs)
            }
            result
        }

    override suspend fun ingestDrafts(drafts: List<ParsedTransactionDraft>): List<IngestOutcome> =
        db.withTransaction {
            val results = pipeline(clock()).ingestAll(drafts)
            if (results.any { it is IngestOutcome.Inserted && !it.ignored }) {
                dao.checkDashboardRange(drafts.minOf { it.occurredAtEpochMs }, drafts.maxOf { it.occurredAtEpochMs })
            }
            results
        }

    override suspend fun mergeDuplicate(candidateId: String) = resolve(candidateId, ReviewStatus.MERGED)
    override suspend fun keepBothDuplicate(candidateId: String) = resolve(candidateId, ReviewStatus.KEPT_BOTH)
    override suspend fun deferDuplicate(candidateId: String) = resolve(candidateId, ReviewStatus.PENDING)

    private suspend fun resolve(id: String, status: ReviewStatus) {
        db.withTransaction {
            val item = dao.pendingById(id)?.review ?: return@withTransaction
            val now = clock()
            val draft = item.incomingDraft
            when (status) {
                ReviewStatus.KEPT_BOTH -> {
                    pipeline(now).insert(draft, item.pendingFx ?: draft.resolveFx(rates))
                    dao.checkDashboardRange(draft.occurredAtEpochMs, draft.occurredAtEpochMs)
                    dao.remember(KeptPairRow(item.pairFingerprint, now))
                }
                ReviewStatus.MERGED -> pipeline(now).attach(item.existingEntryId, draft)
                ReviewStatus.PENDING -> Unit // move to the back of the queue
                ReviewStatus.DISMISSED -> error("Resolve or defer a draft explicitly")
            }
            dao.updateReview(ReviewRow(item.copy(status = status, updatedAtEpochMs = now)))
        }
    }

    override suspend fun updateEntryCategory(entryId: String, categoryId: String, createRulePattern: String?) {
        require(categoryId.isNotBlank() && categoryId.length <= 4096)
        db.withTransaction {
            val now = clock()
            val updated = requireNotNull(dao.entry(entryId)).entry.copy(
                categoryId = categoryId, needsCategoryReview = false, updatedAtEpochMs = now,
            )
            val original = updated.linkedEntryId
            require(original == null || dao.entry(original)?.entry?.categoryId == categoryId) {
                "已关联的退款跟随原消费分类，请修改原消费"
            }
            dao.updateEntry(EntryRow(updated))
            if (updated.type == EntryType.EXPENSE) dao.categorizeRefunds(listOf(entryId), categoryId, now)
            if (createRulePattern != null) {
                val rule = categories.fromEntry(updated, createRulePattern, now)
                dao.saveRule(RuleRow(rule.copy(
                    createdAtEpochMs = dao.rule(rule.id)?.rule?.createdAtEpochMs ?: now,
                    updatedAtEpochMs = now,
                )))
            }
        }
    }

    override suspend fun linkRefundToExpense(refundEntryId: String, originalExpenseId: String) {
        db.withTransaction {
            val refund = requireNotNull(dao.entry(refundEntryId)).entry
            val original = requireNotNull(dao.entry(originalExpenseId)).entry
            val engine = pipeline(clock())
            require(engine.canLink(refund, original)) { "Invalid or excessive refund" }
            engine.link(refund, original)
        }
    }

    override suspend fun softDeleteEntry(entryId: String) {
        db.withTransaction {
            val entry = dao.entry(entryId)?.entry ?: return@withTransaction
            require(dao.pendingFor(entryId).isEmpty()) { "请先处理该账单的待核对记录" }
            val now = clock()
            dao.refundsFor(entry.id).forEach {
                dao.updateEntry(EntryRow(it.entry.copy(linkedEntryId = null, updatedAtEpochMs = now)))
            }
            dao.updateEntry(EntryRow(entry.copy(deletedAtEpochMs = now, updatedAtEpochMs = now)))
            // Keep source identifiers as tombstones: reimport must not resurrect a deliberate deletion.
        }
    }

    override suspend fun saveCategoryRule(rule: CategoryRule) {
        categories.validate(rule)
        db.withTransaction {
            val now = clock()
            dao.saveRule(RuleRow(rule.copy(
                createdAtEpochMs = dao.rule(rule.id)?.rule?.createdAtEpochMs ?: now,
                updatedAtEpochMs = now, deletedAtEpochMs = null,
            )))
        }
    }

    override suspend fun deleteCategoryRule(id: String) {
        db.withTransaction {
            val prior = dao.rule(id)?.rule ?: return@withTransaction
            val now = clock()
            dao.saveRule(RuleRow(prior.copy(deletedAtEpochMs = now, updatedAtEpochMs = now)))
        }
    }

    override suspend fun previewRule(rule: CategoryRule) = withContext(Dispatchers.Default) {
        matchingEntries(rule).size
    }

    override suspend fun applyRuleToHistory(rule: CategoryRule) = db.withTransaction {
        val matches = matchingEntries(rule)
        val now = clock()
        for ((note, items) in matches.entries.groupBy { it.value }) {
            items.chunked(500).forEach { batch ->
                val ids = batch.map { it.key }
                dao.applyCategory(ids, rule.targetCategoryId, note, now)
                dao.categorizeRefunds(ids, rule.targetCategoryId, now)
            }
        }
        matches.size
    }

    /** One consistent projection, even for read-only previews outside the writer transaction.
     * Rule filters must match the same observation. Null means leave the existing note intact. */
    private suspend fun matchingEntries(rule: CategoryRule): Map<String, String?> {
        categories.validate(rule)
        val matches = HashMap<String, String?>()
        for (s in dao.ruleObservations()) {
            if (s.entryId in matches) continue
            val draft = ParsedTransactionDraft(
                s.type, s.originalAmountMinor, s.currency, s.amountCnyFen,
                s.rawMerchant, s.paymentChannel, s.rawTimestampEpochMs, s.sourceType, fingerprint = s.fingerprint,
            )
            if (categories.matches(rule, draft)) {
                matches[s.entryId] = if (s.note.isBlank()) rule.targetNote else null
            }
        }
        return matches
    }

    override suspend fun saveFixedExpense(item: FixedExpenseItem) {
        item.validate()
        db.withTransaction {
            val now = clock()
            dao.saveFixed(FixedRow(item.copy(
                createdAtEpochMs = dao.fixed(item.id)?.item?.createdAtEpochMs ?: now,
                updatedAtEpochMs = now, deletedAtEpochMs = null,
            )))
            dao.checkDashboardRange()
        }
    }

    override suspend fun deleteFixedExpense(id: String) {
        db.withTransaction {
            val prior = dao.fixed(id)?.item ?: return@withTransaction
            val now = clock()
            dao.saveFixed(FixedRow(prior.copy(deletedAtEpochMs = now, updatedAtEpochMs = now)))
        }
    }

    override suspend fun setMonthlyBudget(year: Int, month: Int, amountCnyFen: Long?) {
        require(amountCnyFen == null || amountCnyFen >= 0)
        val id = YearMonth.of(year, month).toString()
        db.withTransaction {
            val now = clock()
            val prior = dao.budget(id)
            dao.saveBudget(BudgetRow(
                id, amountCnyFen ?: prior?.amountCnyFen ?: 0,
                prior?.createdAtEpochMs ?: now, now, if (amountCnyFen == null) now else null,
            ))
        }
    }

    override suspend fun exportBackupJson(): String = withContext(Dispatchers.Default) {
        val snapshot = db.withTransaction { LedgerBackup.snapshot(dao) }
        snapshot.encode()
    }

    override suspend fun importBackupJson(json: String): Int = withContext(Dispatchers.Default) {
        val backup = LedgerBackup.decode(json)
        db.withTransaction { backup.restore(dao) }
    }
}
