package com.tanghuang.silentledger.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.UiNodeSnapshot

/**
 * Silent, zero-overlay AccessibilityService scoped strictly to WeChat & Alipay.
 * Extracts a pure-Kotlin ScreenSnapshot and delegates all parsing/deduplication to :core:engine.
 */
class SilentAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg != WECHAT_PACKAGE && pkg != ALIPAY_PACKAGE) return
        val root = rootInActiveWindow ?: return

        val nodes = ArrayList<UiNodeSnapshot>(64)
        collectNodes(root, nodes, maxNodes = 256)
        @Suppress("UNUSED_VARIABLE")
        val snapshot = ScreenSnapshot(
            packageName = pkg,
            windowClassName = event.className?.toString(),
            capturedAtEpochMs = System.currentTimeMillis(),
            nodes = nodes,
        )
        // Core engine parser + Room repository ingestion wired in integration milestone.
    }

    override fun onInterrupt() {
        // No-op: pure silent observer.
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
    }
}
