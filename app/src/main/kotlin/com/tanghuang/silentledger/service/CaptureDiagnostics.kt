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
    val outcome: String,
    val sampleTexts: String,
)

/**
 * Strictly opt-in, RAM-only ring buffer for on-device capture troubleshooting.
 * Disabled by default; never writes to disk or network; redacts long digits/IDs.
 */
object CaptureDiagnostics {
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _entries = MutableStateFlow<List<CaptureDiagEntry>>(emptyList())
    val entries: StateFlow<List<CaptureDiagEntry>> = _entries.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)
    private val sensitiveDigits = Regex("""\d{6,}""")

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
        outcome: String,
        rawTexts: List<String>,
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
        val redactedSample = rawTexts
            .asSequence()
            .map { it.trim().replace("\n", " ") }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(18)
            .map { sensitiveDigits.replace(it, "******") }
            .joinToString(" | ")
            .take(360)

        val entry = CaptureDiagEntry(
            timestampMs = System.currentTimeMillis(),
            appLabel = appLabel,
            windowClass = windowClass?.substringAfterLast('.').orEmpty().ifBlank { "-" },
            nodeCount = nodeCount,
            outcome = outcome,
            sampleTexts = redactedSample,
        )
        _entries.value = (listOf(entry) + _entries.value).take(15)
    }

    fun formatShareableSummary(): String {
        val list = _entries.value
        if (list.isEmpty()) return "暂无诊断记录（请先开启诊断开关，再完成一次小额支付后返回查看）。"
        return list.joinToString("\n\n") { e ->
            "[${timeFmt.format(Date(e.timestampMs))}] ${e.appLabel} (${e.windowClass}) · ${e.nodeCount}节点 · ${e.outcome}\n文本: ${e.sampleTexts}"
        }
    }
}
