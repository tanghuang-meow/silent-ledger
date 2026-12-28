package com.tanghuang.silentledger.service

import android.content.Context
import com.tanghuang.silentledger.core.database.IngestOutcome
import com.tanghuang.silentledger.core.database.LedgerRepository
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable, application-scoped ingestion queue decoupling capture timers and broadcast
 * receivers from Room SQLite transactions.
 *
 * Stores ONLY already-parsed minimal [ParsedTransactionDraft] entries (max 256) inside
 * `noBackupFilesDir`. Never stores raw SMS bodies or accessibility node trees.
 */
class DraftIngestionQueue(
    context: Context,
    private val repository: LedgerRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val spoolFile = File(context.applicationContext.noBackupFilesDir, SPOOL_FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true }
    private val spoolLock = Any()

    private val pendingOrder = LinkedHashMap<String, ParsedTransactionDraft>()
    private val resultCallbacks = ConcurrentHashMap<String, (String) -> Unit>()
    private val wakeSignal = Channel<Unit>(capacity = Channel.CONFLATED)

    init {
        scope.launch {
            loadSpoolFromDisk()
            wakeSignal.trySend(Unit)
            drainLoop()
        }
    }

    /**
     * Thread-safe, fast enqueue. Writes draft to the durable spool and wakes the consumer.
     * Safe to invoke from AccessibilityService or BroadcastReceiver background threads.
     */
    fun enqueue(
        draft: ParsedTransactionDraft,
        onResult: ((String) -> Unit)? = null,
    ) {
        if (onResult != null) {
            resultCallbacks[draft.fingerprint] = onResult
        }
        val accepted = synchronized(spoolLock) {
            if (draft.fingerprint in pendingOrder) {
                false
            } else {
                while (pendingOrder.size >= MAX_PENDING_DRAFTS) {
                    val oldestKey = pendingOrder.entries.firstOrNull()?.key ?: break
                    pendingOrder.remove(oldestKey)
                    resultCallbacks.remove(oldestKey)
                }
                pendingOrder[draft.fingerprint] = draft
                persistSpoolLocked()
                true
            }
        }
        if (accepted) {
            wakeSignal.trySend(Unit)
        } else {
            onResult?.invoke("队列中已存在")
        }
    }

    fun triggerDrain() {
        wakeSignal.trySend(Unit)
    }

    private suspend fun drainLoop() {
        for (unused in wakeSignal) {
            while (true) {
                val next = synchronized(spoolLock) {
                    pendingOrder.entries.firstOrNull()?.let { it.key to it.value }
                } ?: break

                val (fp, draft) = next
                val label = ingestWithRetry(draft)

                synchronized(spoolLock) {
                    pendingOrder.remove(fp)
                    persistSpoolLocked()
                }
                resultCallbacks.remove(fp)?.invoke(label)
            }
        }
    }

    private suspend fun ingestWithRetry(draft: ParsedTransactionDraft): String {
        val backoffsMs = longArrayOf(250L, 750L, 1_500L)
        for (attempt in 0..backoffsMs.size) {
            try {
                return when (val outcome = repository.ingestDraft(draft)) {
                    is IngestOutcome.Inserted -> if (outcome.ignored) "已隔离入账" else "已入账"
                    is IngestOutcome.AttachedToExisting -> "已合并来源"
                    is IngestOutcome.QueuedDuplicate -> "进入待核对"
                    is IngestOutcome.Skipped -> "重复跳过"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IllegalArgumentException) {
                // Non-retryable validation failure
                return "写入被拒绝"
            } catch (_: Throwable) {
                if (attempt == backoffsMs.size) {
                    return "写入失败"
                }
                delay(backoffsMs[attempt])
            }
        }
        return "写入失败"
    }

    private fun loadSpoolFromDisk() {
        synchronized(spoolLock) {
            if (!spoolFile.exists()) return
            val restored = runCatching {
                val raw = spoolFile.readText(Charsets.UTF_8)
                json.decodeFromString<List<ParsedTransactionDraft>>(raw)
            }.getOrDefault(emptyList())
            restored.take(MAX_PENDING_DRAFTS).forEach { draft ->
                pendingOrder[draft.fingerprint] = draft
            }
        }
    }

    private fun persistSpoolLocked() {
        runCatching {
            if (pendingOrder.isEmpty()) {
                if (spoolFile.exists()) spoolFile.delete()
                return
            }
            val tmp = File(spoolFile.parentFile, "$SPOOL_FILE_NAME.tmp")
            val encoded = json.encodeToString(pendingOrder.values.toList())
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(spoolFile)) {
                spoolFile.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        private const val SPOOL_FILE_NAME = "pending_drafts.json"
        private const val MAX_PENDING_DRAFTS = 256
    }
}
