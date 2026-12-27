package com.tanghuang.silentledger.core.database

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.tanghuang.silentledger.core.engine.tradeKey
import com.tanghuang.silentledger.core.model.*
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(
    tableName = "entries", primaryKeys = ["id"],
    indices = [Index("occurredAtEpochMs"), Index("linkedEntryId"), Index("deletedAtEpochMs", "occurredAtEpochMs")],
    foreignKeys = [ForeignKey(
        entity = EntryRow::class, parentColumns = ["id"], childColumns = ["linkedEntryId"], deferred = true,
    )],
)
internal data class EntryRow(@Embedded val entry: LedgerEntry)

@Entity(
    tableName = "sources", primaryKeys = ["id"],
    foreignKeys = [ForeignKey(entity = EntryRow::class, parentColumns = ["id"], childColumns = ["entryId"])],
    indices = [
        Index("entryId"), Index("fingerprint", unique = true), Index("tradeKey", unique = true),
        Index("merchantOrderNo"), Index("externalTradeNo"), Index("relatedExternalTradeNo"), Index("rawTimestampEpochMs"),
    ],
)
internal data class SourceRow(
    @Embedded val source: EntrySource,
    val tradeKey: String?,
) {
    companion object {
        fun forEntry(source: EntrySource, type: EntryType) =
            SourceRow(source, source.sourceType.tradeKey(source.externalTradeNo, type))
    }
}

@Entity(
    tableName = "reviews", primaryKeys = ["id"],
    foreignKeys = [ForeignKey(entity = EntryRow::class, parentColumns = ["id"], childColumns = ["existingEntryId"])],
    indices = [
        Index("existingEntryId"), Index("status", "createdAtEpochMs"), Index("pairFingerprint", unique = true),
        Index("draftKey"), Index("tradeKey"),
    ],
)
internal data class ReviewRow(
    @Embedded val review: DuplicateCandidate,
    val draftKey: String = review.incomingDraft.fingerprint,
    val tradeKey: String? = review.incomingDraft.let { it.sourceType.tradeKey(it.externalTradeNo, it.type) },
)

@Entity(tableName = "rules", primaryKeys = ["id"], indices = [Index("priority")])
internal data class RuleRow(@Embedded val rule: CategoryRule)

@Entity(tableName = "fixed_items", primaryKeys = ["id"])
internal data class FixedRow(@Embedded val item: FixedExpenseItem)

@Entity(tableName = "ignore_rules", primaryKeys = ["id"])
internal data class IgnoreRow(@Embedded val rule: IgnoreRule)

@Serializable
@Entity(tableName = "budgets")
internal data class BudgetRow(
    @PrimaryKey val id: String,
    val amountCnyFen: Long,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    @Required val deletedAtEpochMs: Long? = null,
)

@Serializable
@Entity(tableName = "kept_pairs")
internal data class KeptPairRow(@PrimaryKey val pairFingerprint: String, val createdAtEpochMs: Long)

internal class Converters {
    @TypeConverter fun strings(value: List<String>): String = Json.encodeToString(value)
    @TypeConverter fun strings(value: String): List<String> = Json.decodeFromString(value)
    @TypeConverter fun draft(value: ParsedTransactionDraft): String = Json.encodeToString(value)
    @TypeConverter fun draft(value: String): ParsedTransactionDraft = Json.decodeFromString(value)
    @TypeConverter fun fx(value: FxConversionResult?): String? = value?.let { Json.encodeToString(it) }
    @TypeConverter fun fx(value: String?): FxConversionResult? = value?.let { Json.decodeFromString<FxConversionResult>(it) }
}

@Database(
    entities = [EntryRow::class, SourceRow::class, ReviewRow::class, RuleRow::class, FixedRow::class,
        BudgetRow::class, KeptPairRow::class, IgnoreRow::class],
    version = 2, exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class SilentLedgerDatabase : RoomDatabase() {
    internal abstract fun ledgerDao(): LedgerDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE entries ADD COLUMN originalType TEXT")
                db.execSQL("ALTER TABLE entries ADD COLUMN ignoreReason TEXT")
                db.execSQL(
                    """CREATE TABLE ignore_rules (
                        id TEXT NOT NULL PRIMARY KEY, merchantKeyword TEXT NOT NULL,
                        paymentChannelContains TEXT, onlyZeroAmount INTEGER NOT NULL,
                        enabled INTEGER NOT NULL, createdAtEpochMs INTEGER NOT NULL,
                        updatedAtEpochMs INTEGER NOT NULL, deletedAtEpochMs INTEGER
                    )""",
                )
            }
        }

        @Volatile private var instance: SilentLedgerDatabase? = null

        fun getInstance(context: Context): SilentLedgerDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, SilentLedgerDatabase::class.java, "silent-ledger.db",
            ).addMigrations(MIGRATION_1_2).build().also { instance = it }
        }
    }
}
