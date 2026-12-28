package com.tanghuang.silentledger.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.tanghuang.silentledger.SilentLedgerApplication
import com.tanghuang.silentledger.core.engine.AccessibilitySessionDebouncer
import com.tanghuang.silentledger.core.engine.CaptureStage
import com.tanghuang.silentledger.core.model.ScreenSnapshot
import com.tanghuang.silentledger.core.model.UiNodeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Silent, zero-overlay AccessibilityService scoped strictly to WeChat, Alipay, JD, Meituan, and Douyin.
 *
 * V0.3.1 audit hardening (A01, A02, A03, A10, A11, A21):
 * - A01: Window lookup matches event.windowId + packageName first, then highest-layer same-package
 *        application window, then active window ONLY if its packageName matches; NEVER reads other apps.
 *        Excludes chat windows, password fields, and editable inputs.
 * - A02: Bounded iterative traversal (visited/depth/collected/chars/elapsed caps) with full exception
 *        isolation, cycle deduplication, and API 28–32 node recycling. Truncated frames are skipped.
 * - A03 + A10: Single-consumer command channel processes offerDiagnosed() and flushReady() serially.
 *        Timer job ONLY sends FlushTick with generation — never cancels Room writes in DraftIngestionQueue.
 * - A21: Exposes [isConnected] live connection heartbeat.
 */
class SilentAccessibilityService : AccessibilityService() {

    private sealed interface ServiceCmd {
        data class Offer(val snapshot: ScreenSnapshot, val diagGen: Long?) : ServiceCmd
        data class FlushTick(val timerGen: Long) : ServiceCmd
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cmdChannel = Channel<ServiceCmd>(capacity = 128, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val debouncer = AccessibilitySessionDebouncer()

    private var timerJob: Job? = null
    private var timerGeneration = 0L

    private val draftQueue by lazy {
        (application as SilentLedgerApplication).draftQueue
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        _isConnected.value = true
        serviceScope.launch { consumerLoop() }
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        _isConnected.value = false
        timerJob?.cancel()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _isConnected.value = false
        timerJob?.cancel()
        cmdChannel.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Silent observer; pending flush ticks remain safe in single consumer
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in SUPPORTED_PACKAGES) return

        val windowClass = event.className?.toString()
        if (isExcludedWindowClass(windowClass)) return

        val capturedAt = System.currentTimeMillis()
        val diagGen = CaptureDiagnostics.currentGenerationIfEnabled()

        val root = resolveRootStrictly(pkg, event.windowId) ?: return
        val extracted = try {
            collectNodesBounded(root, pkg)
        } finally {
            recycleIfLegacy(root)
        }

        if (extracted.truncated) {
            if (diagGen != null) {
                CaptureDiagnostics.record(
                    expectedGeneration = diagGen,
                    packageName = pkg,
                    nodeCount = extracted.nodes.size,
                    stage = "截断跳过",
                    reason = extracted.truncationReason ?: "节点超限",
                    heading = null,
                )
            }
            return
        }

        if (extracted.nodes.isEmpty()) return

        val snapshot = ScreenSnapshot(
            packageName = pkg,
            windowClassName = windowClass,
            capturedAtEpochMs = capturedAt,
            nodes = extracted.nodes,
        )
        cmdChannel.trySend(ServiceCmd.Offer(snapshot, diagGen))
    }

    private suspend fun consumerLoop() {
        for (cmd in cmdChannel) {
            when (cmd) {
                is ServiceCmd.Offer -> handleOffer(cmd)
                is ServiceCmd.FlushTick -> handleFlushTick(cmd)
            }
        }
    }

    private fun handleOffer(cmd: ServiceCmd.Offer) {
        val result = debouncer.offerDiagnosed(cmd.snapshot)
        val diagGen = cmd.diagGen

        val diagEntryId = if (diagGen != null) {
            CaptureDiagnostics.record(
                expectedGeneration = diagGen,
                packageName = cmd.snapshot.packageName,
                nodeCount = result.diagnostic.nodeCount,
                stage = result.stage.name,
                reason = result.diagnostic.reason,
                heading = result.diagnostic.extractedHeading,
                writeResult = if (result.emitted != null) "排队写入中" else null,
            )
        } else {
            null
        }

        val emitted = result.emitted
        if (emitted != null && result.stage == CaptureStage.EMITTED) {
            val callback: ((String) -> Unit)? = if (diagGen != null && diagEntryId != null) {
                { outcomeLabel -> CaptureDiagnostics.updateWriteResult(diagGen, diagEntryId, outcomeLabel) }
            } else {
                null
            }
            draftQueue.enqueue(emitted, callback)
        }

        rescheduleFlushTimer()
    }

    private fun handleFlushTick(cmd: ServiceCmd.FlushTick) {
        if (cmd.timerGen != timerGeneration) return
        val readyDrafts = debouncer.flushReady(System.currentTimeMillis())
        if (readyDrafts.isNotEmpty()) {
            val diagGen = CaptureDiagnostics.currentGenerationIfEnabled()
            readyDrafts.forEach { draft ->
                val diagEntryId = if (diagGen != null) {
                    val pkg = when (draft.sourceType.name) {
                        "WECHAT_ACCESSIBILITY" -> WECHAT_PACKAGE
                        "ALIPAY_ACCESSIBILITY" -> ALIPAY_PACKAGE
                        "JD_ACCESSIBILITY" -> JD_PACKAGE
                        "MEITUAN_ACCESSIBILITY" -> MEITUAN_PACKAGE
                        "DOUYIN_ACCESSIBILITY" -> DOUYIN_PACKAGE
                        else -> ""
                    }
                    CaptureDiagnostics.record(
                        expectedGeneration = diagGen,
                        packageName = pkg,
                        nodeCount = 0,
                        stage = CaptureStage.EMITTED.name,
                        reason = "稳态定时出单",
                        heading = null,
                        writeResult = "排队写入中",
                    )
                } else {
                    null
                }
                val callback: ((String) -> Unit)? = if (diagGen != null && diagEntryId != null) {
                    { outcomeLabel -> CaptureDiagnostics.updateWriteResult(diagGen, diagEntryId, outcomeLabel) }
                } else {
                    null
                }
                draftQueue.enqueue(draft, callback)
            }
        }
        rescheduleFlushTimer()
    }

    private fun rescheduleFlushTimer() {
        timerJob?.cancel()
        val nextAt = debouncer.nextFlushAtEpochMs ?: return
        val gen = ++timerGeneration
        val waitMs = (nextAt - System.currentTimeMillis()).coerceAtLeast(10L)
        timerJob = serviceScope.launch {
            delay(waitMs)
            cmdChannel.trySend(ServiceCmd.FlushTick(gen))
        }
    }

    private fun resolveRootStrictly(pkg: String, eventWindowId: Int): AccessibilityNodeInfo? {
        val appWindows = runCatching { windows }.getOrNull()
        if (!appWindows.isNullOrEmpty()) {
            // 1. Exact windowId + package match (safest for multi-window & half-screen SDK sheets)
            if (eventWindowId != -1) {
                for (win in appWindows) {
                    val isApp = runCatching { win.type == AccessibilityWindowInfo.TYPE_APPLICATION }.getOrDefault(false)
                    if (!isApp) continue
                    val idMatches = runCatching { win.id == eventWindowId }.getOrDefault(false)
                    if (!idMatches) continue
                    val root = runCatching { win.root }.getOrNull() ?: continue
                    val rootPkg = runCatching { root.packageName?.toString() }.getOrNull()
                    if (rootPkg == pkg) return root
                    recycleIfLegacy(root)
                }
            }

            // 2. Highest-layer application window strictly matching packageName
            val topMatching = appWindows
                .filter { runCatching { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.getOrDefault(false) }
                .sortedByDescending { runCatching { it.layer }.getOrDefault(0) }
            for (win in topMatching) {
                val root = runCatching { win.root }.getOrNull() ?: continue
                val rootPkg = runCatching { root.packageName?.toString() }.getOrNull()
                if (rootPkg == pkg) return root
                recycleIfLegacy(root)
            }
        }

        // 3. Active window ONLY if its packageName strictly matches target package
        val active = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val activePkg = runCatching { active.packageName?.toString() }.getOrNull()
        if (activePkg == pkg) return active
        recycleIfLegacy(active)
        return null
    }

    private data class TraversalResult(
        val nodes: List<UiNodeSnapshot>,
        val truncated: Boolean,
        val truncationReason: String? = null,
    )

    private fun collectNodesBounded(
        root: AccessibilityNodeInfo,
        expectedPkg: String,
    ): TraversalResult {
        val out = ArrayList<UiNodeSnapshot>(64)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val visited = HashSet<AccessibilityNodeInfo>(128)
        val startElapsed = SystemClock.elapsedRealtime()

        var visitedCount = 0
        var totalChars = 0
        var truncated = false
        var truncationReason: String? = null

        stack.addLast(root to 0)

        while (stack.isNotEmpty()) {
            if (SystemClock.elapsedRealtime() - startElapsed > MAX_TRAVERSAL_MS) {
                truncated = true
                truncationReason = "遍历超时"
                break
            }

            val (node, depth) = stack.removeLast()
            val shouldRecycleNode = node !== root

            try {
                if (!visited.add(node)) {
                    continue
                }
                visitedCount++
                if (visitedCount > MAX_VISITED_NODES) {
                    truncated = true
                    truncationReason = "访问节点超限"
                    break
                }
                if (depth > MAX_DEPTH) {
                    truncated = true
                    truncationReason = "层级深度超限"
                    break
                }

                val nodePkg = runCatching { node.packageName?.toString() }.getOrNull()
                if (nodePkg != null && nodePkg != expectedPkg) continue

                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                if (!visible) continue

                val isSensitive = runCatching { node.isPassword || node.isEditable }.getOrDefault(false)
                if (!isSensitive) {
                    val text = runCatching { node.text?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                    val desc = runCatching { node.contentDescription?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
                    if (text != null || desc != null) {
                        val addedLen = (text?.length ?: 0) + (desc?.length ?: 0)
                        totalChars += addedLen
                        if (totalChars > MAX_TOTAL_CHARS || out.size >= MAX_COLLECTED_NODES) {
                            truncated = true
                            truncationReason = if (totalChars > MAX_TOTAL_CHARS) "文本量超限" else "有效节点超限"
                            break
                        }
                        val rect = Rect()
                        runCatching { node.getBoundsInScreen(rect) }
                        out.add(
                            UiNodeSnapshot(
                                text = text,
                                contentDescription = desc,
                                viewIdResourceName = runCatching { node.viewIdResourceName }.getOrNull(),
                                className = runCatching { node.className?.toString() }.getOrNull(),
                                boundsLeft = rect.left,
                                boundsTop = rect.top,
                                boundsRight = rect.right,
                                boundsBottom = rect.bottom,
                                isClickable = runCatching { node.isClickable }.getOrDefault(false),
                            ),
                        )
                    }
                }

                val childCount = runCatching { node.childCount }.getOrDefault(0).coerceIn(0, MAX_CHILDREN_PER_NODE)
                for (i in childCount - 1 downTo 0) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    stack.addLast(child to (depth + 1))
                }
            } finally {
                if (shouldRecycleNode) {
                    recycleIfLegacy(node)
                }
            }
        }

        // Recycle any remaining unvisited children on legacy API 28-32
        while (stack.isNotEmpty()) {
            val (leftover, _) = stack.removeLast()
            if (leftover !== root) recycleIfLegacy(leftover)
        }

        return TraversalResult(out, truncated, truncationReason)
    }

    private fun isExcludedWindowClass(windowClass: String?): Boolean {
        if (windowClass.isNullOrBlank()) return false
        return windowClass.contains("ChattingUI", ignoreCase = true) ||
            windowClass.contains("ConversationActivity", ignoreCase = true)
    }

    @Suppress("DEPRECATION")
    private fun recycleIfLegacy(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { node.recycle() }
        }
    }

    companion object {
        private const val MAX_VISITED_NODES = 1_600
        private const val MAX_COLLECTED_NODES = 1_200
        private const val MAX_DEPTH = 40
        private const val MAX_CHILDREN_PER_NODE = 128
        private const val MAX_TOTAL_CHARS = 65_536
        private const val MAX_TRAVERSAL_MS = 60L

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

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
