package com.tanghuang.silentledger.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CaptureDiagEntry(
    val timestampMs: Long,
    val appLabel: String,
    val windowClass: String,
    val nodeCount: Int,
    val reason: String,
    val heading: String,
    val stage: String,
)

/**
 * Strictly opt-in, RAM-only ring buffer for on-device capture troubleshooting.
 * Follows core/README.md privacy rules:
 * - Disabled by default; cleared immediately when turned off.
 * - Never stores or formats amounts, merchants, drafts, or raw screen texts.
 * - Never writes to disk or network.
 */
object CaptureDiagnostics {
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _entries = MutableStateFlow<List<CaptureDiagEntry>>(emptyList())
    val entries: StateFlow<List<CaptureDiagEntry>> = _entries.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        if (!on) _entries.value = emptyList()
    }

    fun clear() {
        _entries.value = emptyList()
    }

    fun record(
        packageName: String,
        windowClass: String?,
        nodeCount: Int,
        reason: String,
        heading: String?,
        stage: String,
    ) {
        if (!_enabled.value) return
        val appLabel = when (packageName) {
            SilentAccessibilityService.WECHAT_PACKAGE -> "微信"
            SilentAccessibilityService.ALIPAY_PACKAGE -> "支付宝"
            SilentAccessibilityService.JD_PACKAGE -> "京东"
            SilentAccessibilityService.MEITUAN_PACKAGE -> "美团"
            SilentAccessibilityService.MEITUAN_WAIMAI_PACKAGE -> "美团外卖"
            SilentAccessibilityService.DOUYIN_PACKAGE -> "抖音"
            else -> packageName
        }

        val entry = CaptureDiagEntry(
            timestampMs = System.currentTimeMillis(),
            appLabel = appLabel,
            windowClass = windowClass?.substringAfterLast('.').orEmpty().ifBlank { "-" },
            nodeCount = nodeCount,
            reason = reason.ifBlank { "-" },
            heading = heading.orEmpty().ifBlank { "-" },
            stage = stage,
        )
        _entries.value = (listOf(entry) + _entries.value).take(15)
    }

    fun formatShareableSummary(): String {
        val list = _entries.value
        if (list.isEmpty()) return "暂无诊断记录（请先开启诊断开关，再完成一次小额支付后返回查看）。"
        return list.joinToString("\n") { e ->
            "[${timeFmt.format(Date(e.timestampMs))}] ${e.appLabel} (${e.windowClass}) · ${e.nodeCount}节点 · 阶段:${e.stage} · 原因:${e.reason} · 标题:${e.heading}"
        }
    }
}
