package com.tanghuang.silentledger.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tanghuang.silentledger.SilentLedgerApplication
import com.tanghuang.silentledger.core.engine.AccessibilitySessionDebouncer
import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.UiNodeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Silent, zero-overlay AccessibilityService scoped strictly to WeChat, Alipay, JD, Meituan, and Douyin.
 *
 * Lifecycle guarantees per core/README.md + V0.3 real-device hardening:
 * - Single AccessibilitySessionDebouncer reused across service lifetime (never reset per frame,
 *   preserving the 45s cooldown table).
 * - Multi-window resolution checks rootInActiveWindow, interactive application windows (catches
 *   Alipay half-screen SDK payment sheets floating over Meituan/JD), and event.source ancestry.
 * - SystemUI / IME / keyboard events do NOT prematurely cancel the 500ms flush timer.
 * - Never persists or logs raw screen trees (CaptureDiagnostics is strictly opt-in and RAM-only).
 */
class SilentAccessibilityService : AccessibilityService() {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val serviceScope = CoroutineScope(SupervisorJob() + serialDispatcher)

    private val debouncer = AccessibilitySessionDebouncer()
    private var pendingFlushJob: Job? = null

    private val repository by lazy {
        (application as SilentLedgerApplication).repository
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return

        if (pkg !in SUPPORTED_PACKAGES) {
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isTransientSystemPackage(pkg)) {
                cancelPendingFlush()
            }
            return
        }

        val root = resolveRootForPackage(pkg, event) ?: return
        val capturedAt = System.currentTimeMillis()
        val windowClass = event.className?.toString()
        val nodes = ArrayList<UiNodeSnapshot>(96)
        collectNodes(root, nodes, maxNodes = MAX_COLLECTED_NODES)
        if (nodes.isEmpty()) return

        val snapshot = ScreenSnapshot(
            packageName = pkg,
            windowClassName = windowClass,
            capturedAtEpochMs = capturedAt,
            nodes = nodes,
        )

        val rawTextsForDiag = if (CaptureDiagnostics.enabled.value) {
            nodes.mapNotNull { it.text ?: it.contentDescription }
        } else {
            emptyList()
        }

        serviceScope.launch {
            pendingFlushJob?.cancel()
            pendingFlushJob = null

            val emitted = debouncer.offer(snapshot)
            if (emitted != null) {
                runCatching { repository.ingestDraft(emitted) }
                if (CaptureDiagnostics.enabled.value) {
                    CaptureDiagnostics.record(
                        packageName = pkg,
                        windowClass = windowClass,
                        nodeCount = nodes.size,
                        outcome = "已入账:${emitted.merchant} ¥${emitted.originalAmountMinor / 100.0}",
                        rawTexts = rawTextsForDiag,
                    )
                }
                return@launch
            }

            if (CaptureDiagnostics.enabled.value) {
                CaptureDiagnostics.record(
                    packageName = pkg,
                    windowClass = windowClass,
                    nodeCount = nodes.size,
                    outcome = "待稳定或已忽略",
                    rawTexts = rawTextsForDiag,
                )
            }

            pendingFlushJob = serviceScope.launch {
                delay(debouncer.settleMs)
                val flushed = debouncer.flush(System.currentTimeMillis())
                if (flushed != null) {
                    runCatching { repository.ingestDraft(flushed) }
                    if (CaptureDiagnostics.enabled.value) {
                        CaptureDiagnostics.record(
                            packageName = pkg,
                            windowClass = windowClass,
                            nodeCount = nodes.size,
                            outcome = "稳态入账:${flushed.merchant} ¥${flushed.originalAmountMinor / 100.0}",
                            rawTexts = rawTextsForDiag,
                        )
                    }
                }
            }
        }
    }

    override fun onInterrupt() {
        cancelPendingFlush()
    }

    override fun onDestroy() {
        cancelPendingFlush()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun cancelPendingFlush() {
        serviceScope.launch {
            pendingFlushJob?.cancel()
            pendingFlushJob = null
        }
    }

    private fun isTransientSystemPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower == "com.android.systemui" ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("secime") ||
            lower.contains("vivo.ime") ||
            lower.contains("sogou") ||
            lower.contains("baidu.input") ||
            lower.contains("iflytek")
    }

    private fun resolveRootForPackage(pkg: String, event: AccessibilityEvent): AccessibilityNodeInfo? {
        // 1. Direct active window if it belongs to the target package
        val active = rootInActiveWindow
        if (active != null && active.packageName?.toString() == pkg) {
            return active
        }

        // 2. Scan interactive windows (highest layer first) to catch half-screen payment sheets (e.g., Alipay over Meituan)
        val appWindows = runCatching { windows }.getOrNull()
        if (!appWindows.isNullOrEmpty()) {
            val matchingRoot = appWindows
                .asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .mapNotNull { it.root }
                .firstOrNull { it.packageName?.toString() == pkg }
            if (matchingRoot != null) return matchingRoot
        }

        // 3. Fallback: walk up from event.source to its window root
        var node = event.source
        var steps = 0
        while (node != null && steps < 24) {
            val parent = node.parent ?: break
            node = parent
            steps++
        }
        return node?.takeIf { it.packageName?.toString() == pkg } ?: active
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiNodeSnapshot>,
        maxNodes: Int,
    ) {
        if (node == null || out.size >= maxNodes) return
        val text = node.text?.toString()?.takeIf { it.isNotBlank() }
        val desc = node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        if (text != null || desc != null) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.add(
                UiNodeSnapshot(
                    text = text,
                    contentDescription = desc,
                    viewIdResourceName = node.viewIdResourceName,
                    className = node.className?.toString(),
                    boundsLeft = rect.left,
                    boundsTop = rect.top,
                    boundsRight = rect.right,
                    boundsBottom = rect.bottom,
                    isClickable = node.isClickable,
                ),
            )
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= maxNodes) break
            collectNodes(node.getChild(i), out, maxNodes)
        }
    }

    companion object {
        private const val MAX_COLLECTED_NODES = 480

        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val ALIPAY_PACKAGE = "com.eg.android.AlipayGphone"
        const val JD_PACKAGE = "com.jingdong.app.mall"
        const val MEITUAN_PACKAGE = "com.sankuai.meituan"
        const val MEITUAN_WAIMAI_PACKAGE = "com.sankuai.meituan.takeoutnew"
        const val DOUYIN_PACKAGE = "com.ss.android.ugc.aweme"

        val SUPPORTED_PACKAGES: Set<String> = setOf(
            WECHAT_PACKAGE,
            ALIPAY_PACKAGE,
            JD_PACKAGE,
            MEITUAN_PACKAGE,
            MEITUAN_WAIMAI_PACKAGE,
            DOUYIN_PACKAGE,
        )
    }
}
