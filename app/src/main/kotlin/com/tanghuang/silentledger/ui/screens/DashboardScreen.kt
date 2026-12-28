package com.tanghuang.silentledger.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.data.LedgerViewModel
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.UiCategories
import com.tanghuang.silentledger.ui.components.WeeklySpendBarChart
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.components.formatEntryTime
import com.tanghuang.silentledger.ui.components.formatOriginalMoney
import com.tanghuang.silentledger.ui.components.sourceBadgeLabel
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import kotlinx.coroutines.flow.Flow

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun DashboardScreen(
    state: SilentLedgerUiState,
    observeSourcesForEntry: (String) -> Flow<List<EntrySource>>,
    previewRuleForEntry: suspend (LedgerEntry, String) -> Int,
    onShiftMonth: (Int) -> Unit,
    onOpenReview: () -> Unit,
    onOpenSettings: () -> Unit,
    onSeedSampleData: () -> Unit,
    onUpdateEntryCategory: (entry: LedgerEntry, categoryId: String, rememberRule: Boolean) -> Unit,
    onLinkRefundToExpense: (refundId: String, expenseId: String) -> Unit,
    onDeleteEntry: (entryId: String) -> Unit,
    onAddManualEntry: (
        merchant: String,
        amount: String,
        currency: CurrencyCode,
        categoryId: String,
        type: EntryType,
        account: String,
        note: String,
        onResult: (Boolean) -> Unit,
    ) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    var selectedBarDay by remember(state.selectedYear, state.selectedMonth) { mutableStateOf<Int?>(null) }
    var editingEntry by remember { mutableStateOf<LedgerEntry?>(null) }
    var showManualAddSheet by remember { mutableStateOf(false) }
    var showSeedConfirm by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var visibleLimit by remember(state.selectedYear, state.selectedMonth, searchQuery) { mutableIntStateOf(40) }

    val filteredMonthEntries = remember(state.monthActiveEntries, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            state.monthActiveEntries
        } else {
            state.monthActiveEntries.filter {
                it.merchant.contains(q, ignoreCase = true) ||
                    it.accountName.contains(q, ignoreCase = true) ||
                    it.note.contains(q, ignoreCase = true)
            }
        }
    }
    val visibleEntries = remember(filteredMonthEntries, visibleLimit) {
        filteredMonthEntries.take(visibleLimit)
    }

    val recent7Points = remember(state.metrics.dailyPoints, state.today, state.selectedYear, state.selectedMonth) {
        val pts = state.metrics.dailyPoints
        if (pts.isEmpty()) return@remember emptyList()
        val isCurrentMonth = state.selectedYear == state.today.year && state.selectedMonth == state.today.monthValue
        val endDay = if (isCurrentMonth) state.today.dayOfMonth else pts.last().dayOfMonth
        val endIdx = pts.indexOfFirst { it.dayOfMonth == endDay }.let { if (it == -1) pts.lastIndex else it }
        val startIdx = (endIdx - 6).coerceAtLeast(0)
        pts.subList(startIdx, endIdx + 1)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 18.dp,
            end = 18.dp,
            top = 12.dp,
            bottom = bottomPadding.calculateBottomPadding() + 92.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Ambient weather + silent engine header
        item(key = "header_status") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(palette.cardFill)
                        .clickable { onOpenSettings() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    val running = state.vivoHealth.isAccessibilityEnabled && state.vivoHealth.isAccessibilityConnected
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (running) palette.positive else palette.warning),
                    )
                    Text(
                        text = "${state.weather.cityName} · ${state.effectiveWeatherCondition.labelZh} ${state.weather.temperatureC}°",
                        fontSize = 12.sp,
                        color = palette.textPrimary,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = when {
                            running -> "静默运行中"
                            state.vivoHealth.isAccessibilityEnabled -> "已开待连接"
                            else -> "待开无障碍"
                        },
                        fontSize = 11.sp,
                        color = if (running) palette.positive else palette.warning,
                    )
                }

                IconButton(
                    onClick = { showManualAddSheet = true },
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(palette.cardFill),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "手动记一笔",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // Hero Net Expense + Month Switcher (A12)
        item(key = "hero_expense") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val appliedRefund = state.metrics.appliedRefundCnyFen
                    Text(
                        text = "${state.selectedYear}年${state.selectedMonth}月净支出" +
                            if (appliedRefund > 0L) " · 冲减 ${formatCnyFen(appliedRefund)}" else "",
                        fontSize = 13.sp,
                        color = palette.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(palette.cardFill),
                    ) {
                        IconButton(onClick = { onShiftMonth(-1) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "上个月", tint = palette.textPrimary)
                        }
                        IconButton(onClick = { onShiftMonth(1) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "下个月", tint = palette.textPrimary)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = formatCnyFen(state.metrics.netExpenseCnyFen),
                        style = TextStyle(
                            fontSize = 38.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-1.0).sp,
                            fontFeatureSettings = "tnum",
                            color = palette.textPrimary,
                        ),
                    )
                    if (state.pendingDuplicates.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(palette.warning.copy(alpha = 0.22f))
                                .clickable { onOpenReview() }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "待核对 ${state.pendingDuplicates.size} →",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.warning,
                            )
                        }
                    }
                }
            }
        }

        // Safe-to-Spend Daily Budget Card
        item(key = "safe_budget") {
            val safe = state.metrics.safeBudget
            if (safe != null) {
                val usedRatio = if (safe.monthlyBudgetCnyFen > 0L) {
                    ((safe.monthNetExpenseCnyFen.toDouble() + safe.unpaidFixedExpensesCnyFen.toDouble()) /
                        safe.monthlyBudgetCnyFen.toDouble())
                        .toFloat()
                        .coerceIn(0f, 1f)
                } else {
                    0f
                }

                AdaptiveSurfaceCard(onClick = onOpenSettings) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column {
                            Text(text = "扣固定开销后 · 日均可花", fontSize = 12.sp, color = palette.textSecondary)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "${formatCnyFen(safe.dailyAvailableCnyFen)} / 天",
                                style = TextStyle(
                                    fontSize = 22.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFeatureSettings = "tnum",
                                    color = if (safe.dailyAvailableCnyFen >= 0L) palette.accent else palette.warning,
                                ),
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = if (safe.remainingDaysInclusive > 0) "本月剩 ${safe.remainingDaysInclusive} 天" else "已结束月份",
                                fontSize = 12.sp,
                                color = palette.textPrimary,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(text = "预算 ${formatCnyFen(safe.monthlyBudgetCnyFen)}", fontSize = 11.sp, color = palette.textMuted)
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(99.dp))
                            .background(palette.divider),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(usedRatio)
                                .height(7.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(Brush.horizontalGradient(listOf(palette.accent, palette.accentSecondary))),
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            text = if (safe.unpaidFixedExpensesCnyFen > 0L) {
                                "已预留未付固定项 ${formatCnyFen(safe.unpaidFixedExpensesCnyFen)}（${safe.unpaidFixedItems.size} 笔）"
                            } else {
                                "本月固定开销已全部结清"
                            },
                            fontSize = 12.sp,
                            color = palette.textMuted,
                        )
                        Text(
                            text = "${(usedRatio * 100).toInt()}%",
                            fontSize = 12.sp,
                            color = palette.textSecondary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            } else {
                AdaptiveSurfaceCard(onClick = onOpenSettings) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = "未设置本月预算", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            Text(
                                text = "点此设置月预算与固定开销，自动计算每日安全可花额度",
                                fontSize = 12.sp,
                                color = palette.textMuted,
                            )
                        }
                        Text(text = "去设置 →", fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        // Recent 7-Day Spend Rhythm
        item(key = "weekly_chart") {
            val inspectedPoint = recent7Points.firstOrNull { it.dayOfMonth == selectedBarDay }
            AdaptiveSurfaceCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "近 7 日消费节奏", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                    Text(
                        text = if (inspectedPoint != null) {
                            "${inspectedPoint.dayOfMonth}日 · ${formatCnyFen(inspectedPoint.netExpenseCnyFen)}"
                        } else {
                            "月日均 ${formatCnyFen(state.metrics.dailyAverageExpenseCnyFen)}"
                        },
                        style = TextStyle(fontSize = 12.sp, fontFeatureSettings = "tnum", color = palette.textSecondary),
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                WeeklySpendBarChart(
                    points = recent7Points,
                    selectedDay = selectedBarDay,
                    onSelectDay = { day -> selectedBarDay = if (selectedBarDay == day) null else day },
                )
            }
        }

        // Stream header + inline search
        item(key = "stream_header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${state.selectedMonth}月流水 (${filteredMonthEntries.size})",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                    )
                    Text(text = "点击任意项编辑或记忆规则", fontSize = 11.sp, color = palette.textMuted)
                }
                if (state.monthActiveEntries.size > 6 || searchQuery.isNotEmpty()) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("搜索本月商户 / 账户 / 备注", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    )
                }
            }
        }

        if (filteredMonthEntries.isEmpty()) {
            item(key = "empty_stream") {
                AdaptiveSurfaceCard(secondary = true) {
                    Text(
                        text = if (state.monthActiveEntries.isEmpty()) "${state.selectedMonth}月暂无消费记录" else "没有匹配的搜索结果",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (state.entries.isEmpty()) {
                            "在「设置」开启无障碍与境外短信权限后，付款会自动静默记录到这里；也可导入历史 .xlsx / .csv 账单。"
                        } else {
                            "可点右上角箭头切换月份，或调整搜索关键词。"
                        },
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                    if (state.canSeedSampleData) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onOpenSettings, modifier = Modifier.weight(1f)) {
                                Text("vivo 保活向导", fontSize = 12.sp)
                            }
                            OutlinedButton(onClick = { showSeedConfirm = true }, modifier = Modifier.weight(1f)) {
                                Text("写入体验样例", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        } else {
            // Virtualized LazyColumn items with stable keys (A14)
            itemsIndexed(
                items = visibleEntries,
                key = { _, entry -> entry.id },
            ) { _, entry ->
                AdaptiveSurfaceCard(
                    secondary = true,
                    cornerRadius = 16.dp,
                    contentPadding = 12.dp,
                    onClick = { editingEntry = entry },
                ) {
                    EntryRowItem(entry = entry)
                }
            }

            if (filteredMonthEntries.size > visibleEntries.size) {
                item(key = "load_more") {
                    OutlinedButton(
                        onClick = { visibleLimit += 50 },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("加载更多（剩余 ${filteredMonthEntries.size - visibleEntries.size} 笔）", fontSize = 12.sp)
                    }
                }
            }
        }
    }

    val target = editingEntry
    if (target != null) {
        val sources by remember(target.id) { observeSourcesForEntry(target.id) }.collectAsState(initial = emptyList())
        val refundedByExpense = remember(state.entries) {
            state.entries
                .filter { it.type == EntryType.REFUND && it.linkedEntryId != null }
                .groupBy { it.linkedEntryId!! }
                .mapValues { (_, list) -> list.sumOf { it.originalAmountMinor } }
        }
        val linkableExpenses = remember(state.entries, refundedByExpense, target.id) {
            if (target.type == EntryType.REFUND && target.linkedEntryId == null) {
                state.entries
                    .filter { exp ->
                        exp.type == EntryType.EXPENSE &&
                            exp.currency == target.currency &&
                            exp.occurredAtEpochMs <= target.occurredAtEpochMs &&
                            (exp.originalAmountMinor - (refundedByExpense[exp.id] ?: 0L)) >= target.originalAmountMinor
                    }
                    .sortedByDescending { it.occurredAtEpochMs }
            } else {
                emptyList()
            }
        }
        EditEntryBottomSheet(
            entry = target,
            sources = sources,
            linkableExpenses = linkableExpenses,
            previewRule = { catId -> previewRuleForEntry(target, catId) },
            onDismiss = { editingEntry = null },
            onSave = { catId, rememberRule ->
                onUpdateEntryCategory(target, catId, rememberRule)
                editingEntry = null
            },
            onLinkRefund = { expenseId ->
                onLinkRefundToExpense(target.id, expenseId)
                editingEntry = null
            },
            onDelete = {
                onDeleteEntry(target.id)
                editingEntry = null
            },
        )
    }

    if (showManualAddSheet) {
        ManualEntryBottomSheet(
            onDismiss = { showManualAddSheet = false },
            onSubmit = { merchant, amount, currency, catId, type, account, note ->
                onAddManualEntry(merchant, amount, currency, catId, type, account, note) { ok ->
                    if (ok) showManualAddSheet = false
                }
            },
        )
    }

    if (showSeedConfirm) {
        AlertDialog(
            onDismissRequest = { showSeedConfirm = false },
            title = { Text("写入体验样例？") },
            text = { Text("当前账本为空，确认写入几笔演示记录、预算与固定开销用于体验图表和隔离区？") },
            confirmButton = {
                TextButton(onClick = {
                    onSeedSampleData()
                    showSeedConfirm = false
                }) { Text("确认写入") }
            },
            dismissButton = {
                TextButton(onClick = { showSeedConfirm = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun EntryRowItem(entry: LedgerEntry) {
    val palette = LocalSilentPalette.current
    val category = UiCategories.byId(entry.categoryId)
    val isRefund = entry.type == EntryType.REFUND
    val isIncome = entry.type == EntryType.INCOME
    val isEstimatedFx = entry.currency != CurrencyCode.CNY && entry.fxRateSource == "builtin-estimate"

    val amountText = when (entry.type) {
        EntryType.EXPENSE -> "-${formatCnyFen(entry.amountCnyFen)}"
        EntryType.REFUND, EntryType.INCOME -> "+${formatCnyFen(entry.amountCnyFen)}"
        else -> formatCnyFen(entry.amountCnyFen)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(Color(category.colorHex).copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = UiCategories.emojiFor(category), fontSize = 18.sp)
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = entry.merchant,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isRefund) {
                    Text(
                        text = if (entry.linkedEntryId != null) "已冲减" else "待关联退款",
                        fontSize = 10.sp,
                        color = if (entry.linkedEntryId != null) palette.positive else palette.warning,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background((if (entry.linkedEntryId != null) palette.positive else palette.warning).copy(alpha = 0.16f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                if (isEstimatedFx) {
                    Text(
                        text = "估算汇率",
                        fontSize = 10.sp,
                        color = palette.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(palette.accent.copy(alpha = 0.16f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${category.name} · ${entry.accountName} · ${formatEntryTime(entry.occurredAtEpochMs)}",
                fontSize = 11.sp,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = amountText,
                style = TextStyle(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                    color = if (isRefund || isIncome) palette.positive else palette.textPrimary,
                ),
            )
            if (entry.currency != CurrencyCode.CNY) {
                Text(
                    text = formatOriginalMoney(entry.originalAmountMinor, entry.currency),
                    style = TextStyle(fontSize = 11.sp, fontFeatureSettings = "tnum", color = palette.accent),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun EditEntryBottomSheet(
    entry: LedgerEntry,
    sources: List<EntrySource>,
    linkableExpenses: List<LedgerEntry>,
    previewRule: suspend (String) -> Int,
    onDismiss: () -> Unit,
    onSave: (categoryId: String, rememberRule: Boolean) -> Unit,
    onLinkRefund: (expenseId: String) -> Unit,
    onDelete: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedCategoryId by remember(entry.id) { mutableStateOf(entry.categoryId) }
    var rememberRule by remember(entry.id) { mutableStateOf(false) }
    var ruleHitCount by remember(entry.id) { mutableIntStateOf(-1) }
    var refundSearch by remember(entry.id) { mutableStateOf("") }

    val isLinkedRefund = entry.type == EntryType.REFUND && entry.linkedEntryId != null
    val isFallbackMerchant = LedgerViewModel.isPlatformFallbackMerchant(entry.merchant)

    // Lazy rule preview only when user opts in (A14)
    LaunchedEffect(rememberRule, selectedCategoryId) {
        if (rememberRule && !isFallbackMerchant) {
            ruleHitCount = previewRule(selectedCategoryId)
        }
    }

    val filteredLinkable = remember(linkableExpenses, refundSearch) {
        val q = refundSearch.trim()
        val list = if (q.isEmpty()) linkableExpenses else linkableExpenses.filter { it.merchant.contains(q, ignoreCase = true) }
        list.take(12)
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = entry.merchant, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    val fxNote = if (entry.currency != CurrencyCode.CNY && entry.fxRateSource == "builtin-estimate") {
                        " · 内置估算汇率"
                    } else {
                        ""
                    }
                    Text(
                        text = "${formatCnyFen(entry.amountCnyFen)} · ${entry.accountName}$fxNote",
                        fontSize = 13.sp,
                        color = LocalSilentPalette.current.textMuted,
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Rounded.Delete, contentDescription = "软删除")
                }
            }

            if (sources.isNotEmpty()) {
                Text(
                    text = "已记录来源 (${sources.size})：" + sources.joinToString(" + ") {
                        buildString {
                            append(sourceBadgeLabel(it.sourceType))
                            if (!it.externalTradeNo.isNullOrBlank()) append(" #${it.externalTradeNo!!.takeLast(6)}")
                        }
                    },
                    fontSize = 12.sp,
                    color = LocalSilentPalette.current.textMuted,
                )
            }

            if (linkableExpenses.isNotEmpty()) {
                Text(text = "将此笔退款关联到原消费（冲减净支出）", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                if (linkableExpenses.size > 6) {
                    OutlinedTextField(
                        value = refundSearch,
                        onValueChange = { refundSearch = it },
                        placeholder = { Text("搜索历史消费商户", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    filteredLinkable.forEach { exp ->
                        FilterChip(
                            selected = false,
                            onClick = { onLinkRefund(exp.id) },
                            label = { Text("${exp.merchant} ${formatCnyFen(exp.amountCnyFen)} · ${formatEntryTime(exp.occurredAtEpochMs).take(5)}", fontSize = 11.sp) },
                        )
                    }
                }
            }

            if (isLinkedRefund) {
                Text(
                    text = "此笔退款已关联原消费，分类会自动跟随原单（如需修改请编辑对应的原消费记录）。",
                    fontSize = 12.sp,
                    color = LocalSilentPalette.current.warning,
                )
            } else {
                Text(text = "选择分类", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    UiCategories.all.forEach { cat ->
                        FilterChip(
                            selected = selectedCategoryId == cat.id,
                            onClick = { selectedCategoryId = cat.id },
                            label = { Text("${UiCategories.emojiFor(cat)} ${cat.name}", fontSize = 12.sp) },
                        )
                    }
                }

                if (isFallbackMerchant) {
                    Text(
                        text = "当前为平台默认商户名，为避免误伤整个平台，仅支持修改此笔分类（后续导入账单补全真名后可建规则）。",
                        fontSize = 11.sp,
                        color = LocalSilentPalette.current.textMuted,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { rememberRule = !rememberRule },
                    ) {
                        Checkbox(checked = rememberRule, onCheckedChange = { rememberRule = it })
                        Column {
                            Text(
                                text = "以后也这样记" + if (rememberRule && ruleHitCount >= 0) "（历史命中 $ruleHitCount 笔）" else "",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "以后遇到「${entry.merchant}」自动归类到「${UiCategories.byId(selectedCategoryId).name}」（可在核对页回溯历史）",
                                fontSize = 12.sp,
                                color = LocalSilentPalette.current.textMuted,
                            )
                        }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text("取消")
                }
                if (!isLinkedRefund) {
                    Button(
                        onClick = { onSave(selectedCategoryId, rememberRule && !isFallbackMerchant) },
                        modifier = Modifier.weight(1.4f),
                    ) {
                        Text("保存修改")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ManualEntryBottomSheet(
    onDismiss: () -> Unit,
    onSubmit: (merchant: String, amount: String, currency: CurrencyCode, categoryId: String, type: EntryType, account: String, note: String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var merchant by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var currency by remember { mutableStateOf(CurrencyCode.CNY) }
    var categoryId by remember { mutableStateOf("food") }
    var entryType by remember { mutableStateOf(EntryType.EXPENSE) }
    var account by remember { mutableStateOf("微信零钱") }
    var note by remember { mutableStateOf("") }

    val parsedValidMoney = LedgerViewModel.parseMoneyStrict(amount, currency)
    val isAmountValid = parsedValidMoney != null && parsedValidMoney.amountMinor > 0L

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = "快速补记一笔", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = entryType == EntryType.EXPENSE, onClick = { entryType = EntryType.EXPENSE }, label = { Text("支出") })
                FilterChip(selected = entryType == EntryType.REFUND, onClick = { entryType = EntryType.REFUND }, label = { Text("退款") })
                FilterChip(selected = entryType == EntryType.INCOME, onClick = { entryType = EntryType.INCOME }, label = { Text("收入") })
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it },
                    label = { Text("金额 (${currency.code})") },
                    isError = amount.isNotBlank() && !isAmountValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.weight(1.2f),
                )
                OutlinedTextField(
                    value = merchant,
                    onValueChange = { merchant = it },
                    label = { Text("商户/用途") },
                    singleLine = true,
                    modifier = Modifier.weight(1.4f),
                )
            }

            if (amount.isNotBlank() && !isAmountValid) {
                Text(
                    text = "请输入有效正数（${currency.code} 最多 ${currency.minorUnitDigits} 位小数）",
                    fontSize = 11.sp,
                    color = LocalSilentPalette.current.warning,
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(CurrencyCode.CNY, CurrencyCode.USD, CurrencyCode.JPY, CurrencyCode.HKD, CurrencyCode.EUR).forEach { c ->
                    FilterChip(selected = currency == c, onClick = { currency = c }, label = { Text(c.code, fontSize = 11.sp) })
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                UiCategories.all.forEach { cat ->
                    FilterChip(
                        selected = categoryId == cat.id,
                        onClick = { categoryId = cat.id },
                        label = { Text("${UiCategories.emojiFor(cat)} ${cat.name}", fontSize = 11.sp) },
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = account,
                    onValueChange = { account = it },
                    label = { Text("账户/卡") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }

            Button(
                onClick = { onSubmit(merchant, amount, currency, categoryId, entryType, account, note) },
                enabled = isAmountValid,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存到本地账本")
            }
        }
    }
}
