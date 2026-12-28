package com.tanghuang.silentledger.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class CaptureDiagEntry(
    val id: Long,
    val timestampMs: Long,
    val appLabel: String,
    val nodeCount: Int,
    val stage: String,
    val reason: String,
    val heading: String,
    val writeResult: String? = null,
)

data class CaptureDiagState(
    val enabled: Boolean = false,
    val generation: Long = 0L,
    val entries: List<CaptureDiagEntry> = emptyList(),
)

/**
 * Strictly opt-in, RAM-only diagnostic ring buffer with atomic state & generation checks.
 * - Disabled by default; cleared immediately on toggle-off or clear().
 * - Never stores or formats dynamic window class names, unknown package names, amounts,
 *   merchants, drafts, or raw screen texts.
 * - Never writes to disk or network.
 */
object CaptureDiagnostics {
    private val _state = MutableStateFlow(CaptureDiagState())
    val state: StateFlow<CaptureDiagState> = _state.asStateFlow()

    private val ledgerZone = ZoneOffset.ofHours(8)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ledgerZone)
    private var nextEntryId = 1L

    fun currentGenerationIfEnabled(): Long? {
        val snap = _state.value
        return if (snap.enabled) snap.generation else null
    }

    fun setEnabled(on: Boolean) {
        _state.update { prior ->
            CaptureDiagState(
                enabled = on,
                generation = prior.generation + 1L,
                entries = emptyList(),
            )
        }
    }

    fun clear() {
        _state.update { prior ->
            prior.copy(
                generation = prior.generation + 1L,
                entries = emptyList(),
            )
        }
    }

    fun record(
        expectedGeneration: Long,
        packageName: String,
        nodeCount: Int,
        stage: String,
        reason: String,
        heading: String?,
        writeResult: String? = null,
    ): Long? {
        val appLabel = allowlistedAppLabel(packageName)
        var assignedId: Long? = null
        _state.update { prior ->
            if (!prior.enabled || prior.generation != expectedGeneration) return@update prior
            val id = nextEntryId++
            assignedId = id
            val entry = CaptureDiagEntry(
                id = id,
                timestampMs = System.currentTimeMillis(),
                appLabel = appLabel,
                nodeCount = nodeCount,
                stage = stage,
                reason = reason.ifBlank { "-" },
                heading = heading.orEmpty().ifBlank { "-" },
                writeResult = writeResult,
            )
            prior.copy(entries = (listOf(entry) + prior.entries).take(MAX_ENTRIES))
        }
        return assignedId
    }

    fun updateWriteResult(
        expectedGeneration: Long,
        entryId: Long,
        writeResult: String,
    ) {
        _state.update { prior ->
            if (!prior.enabled || prior.generation != expectedGeneration) return@update prior
            prior.copy(
                entries = prior.entries.map { entry ->
                    if (entry.id == entryId) entry.copy(writeResult = writeResult) else entry
                },
            )
        }
    }

    fun formatShareableSummary(): String {
        val list = _state.value.entries
        if (list.isEmpty()) return "暂无诊断记录（请先开启诊断开关，再完成一次小额支付后返回查看）。"
        return list.joinToString("\n") { e ->
            val writeSuffix = if (!e.writeResult.isNullOrBlank()) " · 写入:${e.writeResult}" else ""
            "[${timeFmt.format(Instant.ofEpochMilli(e.timestampMs))}] ${e.appLabel} · ${e.nodeCount}节点 · 阶段:${e.stage} · 原因:${e.reason} · 标题:${e.heading}$writeSuffix"
        }
    }

    private fun allowlistedAppLabel(packageName: String): String = when (packageName) {
        SilentAccessibilityService.WECHAT_PACKAGE -> "微信"
        SilentAccessibilityService.ALIPAY_PACKAGE -> "支付宝"
        SilentAccessibilityService.JD_PACKAGE -> "京东"
        SilentAccessibilityService.MEITUAN_PACKAGE -> "美团"
        SilentAccessibilityService.MEITUAN_WAIMAI_PACKAGE -> "美团外卖"
        SilentAccessibilityService.DOUYIN_PACKAGE -> "抖音"
        else -> "未知应用"
    }

    private const val MAX_ENTRIES = 15
}
