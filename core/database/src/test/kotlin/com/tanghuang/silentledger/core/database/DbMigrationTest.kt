package com.tanghuang.silentledger.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.tanghuang.silentledger.core.engine.DefaultDeduplicationEngine
import com.tanghuang.silentledger.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DbMigrationTest {
    @Test fun migrateV1PreservesLedgerAndPersistsQuarantineAcrossReopen() = runBlocking(Dispatchers.IO) {
        val context: Context = RuntimeEnvironment.getApplication()
        val name = "migration-${UUID.randomUUID()}.db"
        suspend fun openAndCheck(check: suspend (SilentLedgerDatabase) -> Unit) {
            val db = Room.databaseBuilder(context, SilentLedgerDatabase::class.java, name)
                .addMigrations(SilentLedgerDatabase.MIGRATION_1_2).build()
            try {
                withTimeout(30_000) { check(db) }
            } finally {
                db.close()
            }
        }

        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { installV1(it) }
            openAndCheck { db ->
                val repository = RoomLedgerRepository(db)
                verifyV1Data(db, repository)
                assertTrue(repository.observeIgnoredEntries().first().isEmpty())
                assertTrue(repository.observeIgnoreRules().first().any { it.id == IgnoreRule.ZERO_ID && it.enabled })
                repository.saveIgnoreRule(IgnoreRule("water", "示例供水", "小票", onlyZeroAmount = false))
                repository.ingestDraft(
                    ParsedTransactionDraft(
                        type = EntryType.EXPENSE, originalAmountMinor = 300, currency = CurrencyCode.CNY,
                        merchant = "示例供水站", paymentChannel = "通用小票", occurredAtEpochMs = 2_000_000,
                        sourceType = SourceType.ALIPAY_BILL_IMPORT, externalTradeNo = "A2", fingerprint = "new-fp",
                    ),
                )
            }
            openAndCheck { db ->
                val repository = RoomLedgerRepository(db)
                verifyV1Data(db, repository)
                val savedRule = repository.observeIgnoreRules().first().single { it.id == "water" }
                assertFalse(savedRule.onlyZeroAmount)
                assertEquals("小票", savedRule.paymentChannelContains)
                val isolated = repository.observeIgnoredEntries().first().single()
                assertEquals(EntryType.IGNORED, isolated.type)
                assertEquals(EntryType.EXPENSE, isolated.originalType)
                assertTrue(isolated.ignoreReason.orEmpty().contains("示例供水"))
                assertEquals(300L, isolated.amountCnyFen)
                assertEquals("A2", repository.observeSourcesForEntry(isolated.id).first().single().externalTradeNo)
                val backup = repository.exportBackupJson()
                assertEquals(1, repository.importBackupJson(backup))
                assertEquals(backup, repository.exportBackupJson())
                verifyV1Data(db, repository)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun verifyV1Data(db: SilentLedgerDatabase, repository: RoomLedgerRepository) {
        val sql = db.openHelper.readableDatabase
        assertEquals(2, sql.version)
        sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        val uniqueIndices = mutableSetOf<String>()
        sql.query("PRAGMA index_list('sources')").use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getInt(cursor.getColumnIndexOrThrow("unique")) == 1) {
                    uniqueIndices.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
            }
        }
        assertTrue("index_sources_fingerprint" in uniqueIndices)
        assertTrue("index_sources_tradeKey" in uniqueIndices)

        val purchase = repository.observeActiveEntries().first().single()
        assertEquals("p1", purchase.id)
        assertEquals(EntryType.EXPENSE, purchase.type)
        assertEquals(2450L, purchase.amountCnyFen)
        assertEquals(listOf("午餐"), purchase.tags)
        assertNull(purchase.originalType)
        assertNull(purchase.ignoreReason)
        val source = repository.observeSourcesForEntry(purchase.id).first().single()
        assertEquals("WX1", source.externalTradeNo)
        assertEquals("old-fp", source.fingerprint)
        val pending = repository.observePendingDuplicates().first().single()
        assertEquals(purchase.id, pending.existingEntryId)
        assertEquals("d1", pending.incomingDraft.fingerprint)
        assertNull(pending.incomingDraft.originalType)
        assertEquals(2450L, pending.pendingFx?.amountCnyFen)
        assertEquals("面馆", repository.observeCategoryRules().first().single().merchantPattern)
        assertEquals(9900L, repository.observeFixedExpenses().first().single().amountCnyFen)
        assertEquals(120000L, repository.observeMonthlyBudget(2026, 3).first())
        assertEquals("kept1", db.ledgerDao().pairs().single().pairFingerprint)
    }

    /** Use the released schema, including its Room identity hash and original column order. */
    private fun installV1(db: SQLiteDatabase) {
        val path = "${SilentLedgerDatabase::class.java.name}/1.json"
        val resource = requireNotNull(javaClass.classLoader?.getResourceAsStream(path)) { "Missing $path" }
        val schema = resource.bufferedReader().use { Json.parseToJsonElement(it.readText()) }
            .jsonObject.getValue("database").jsonObject
        assertEquals(1, schema.getValue("version").jsonPrimitive.int)
        for (element in schema.getValue("entities").jsonArray) {
            val entity = element.jsonObject
            val table = entity.getValue("tableName").jsonPrimitive.content
            fun create(definition: JsonObject) {
                val sql = definition.getValue("createSql").jsonPrimitive.content
                db.execSQL(sql.replace("\${TABLE_NAME}", table))
            }
            create(entity)
            entity["indices"]?.jsonArray?.forEach { create(it.jsonObject) }
        }
        schema.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }

        db.execSQL(
            """INSERT INTO entries VALUES ('p1','EXPENSE',2450,'CNY',2450,1000000,'native-cny',
               '示例面馆','food','零钱','旧备注',1000,NULL,0,0,0,'["午餐"]',1000,1000,NULL)""",
        )
        db.execSQL(
            """INSERT INTO sources VALUES ('wechat:WX1','s1','p1','WECHAT_BILL_IMPORT','WX1','零钱',
               '示例面馆',1000,'old-fp','',1.0,NULL,NULL,1000,1000,NULL)""",
        )
        // v1 used the same pair-v1 algorithm. Use an actual key so the fixture
        // also exercises backup validation after a migration and reopen.
        val pair = DefaultDeduplicationEngine.pairFingerprint("old-fp", "d1")
        db.execSQL(
            """INSERT INTO reviews VALUES ('d1',NULL,'rev1','p1',
               '{"type":"EXPENSE","originalAmountMinor":2450,"currency":"CNY","merchant":"待核对",
                 "occurredAtEpochMs":1100,"sourceType":"ALIPAY_BILL_IMPORT","fingerprint":"d1"}',
               50,'["金额相同"]','$pair','PENDING',1100,1100,NULL,
               '{"amountCnyFen":2450,"rateToCnyMicros":1000000,"rateSource":"native-cny"}')""",
        )
        db.execSQL(
            """INSERT INTO rules VALUES ('r1','餐饮','面馆','CONTAINS',NULL,NULL,NULL,NULL,NULL,NULL,
               'food',NULL,10,1,1000,1000,NULL)""",
        )
        db.execSQL("INSERT INTO fixed_items VALUES ('f1','宽带',9900,1,'home','宽带',1,1000,1000,NULL)")
        db.execSQL("INSERT INTO budgets VALUES ('2026-03',120000,1000,1000,NULL)")
        db.execSQL("INSERT INTO kept_pairs VALUES ('kept1',1200)")
        db.version = 1
    }
}
