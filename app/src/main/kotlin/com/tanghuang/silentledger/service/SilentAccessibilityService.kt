package com.tanghuang.silentledger.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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
 * Lifecycle guarantees per core/README.md:
 * - Single AccessibilitySessionDebouncer reused across service lifetime (never reset per frame,
 *   preserving the 45s cooldown table).
 * - Two consistent frames emit immediately; a single frame flushes after settleMs (500ms).
 * - New frames cancel prior flush timers; leaving supported payment apps cancels pending timers.
 * - Never persists or logs raw screen trees.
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
        val pkg = event?.packageName?.toString()
        if (pkg == null || pkg !in SUPPORTED_PACKAGES) {
            cancelPendingFlush()
            return
        }

        val root = rootInActiveWindow ?: return
        val capturedAt = System.currentTimeMillis()
        val windowClass = event.className?.toString()
        val nodes = ArrayList<UiNodeSnapshot>(64)
        collectNodes(root, nodes, maxNodes = 256)
        if (nodes.isEmpty()) return

        val snapshot = ScreenSnapshot(
            packageName = pkg,
            windowClassName = windowClass,
            capturedAtEpochMs = capturedAt,
            nodes = nodes,
        )

        serviceScope.launch {
            pendingFlushJob?.cancel()
            pendingFlushJob = null

            val emitted = debouncer.offer(snapshot)
            if (emitted != null) {
                runCatching { repository.ingestDraft(emitted) }
                return@launch
            }

            pendingFlushJob = serviceScope.launch {
                delay(debouncer.settleMs)
                val flushed = debouncer.flush(System.currentTimeMillis())
                if (flushed != null) {
                    runCatching { repository.ingestDraft(flushed) }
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
