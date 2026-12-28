package com.tanghuang.silentledger.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.IgnoreRule
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.UiCategories
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.components.formatEntryTime
import com.tanghuang.silentledger.ui.components.formatOriginalMoney
import com.tanghuang.silentledger.ui.components.sourceBadgeLabel
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReviewScreen(
    state: SilentLedgerUiState,
    onMergeDuplicate: (String) -> Unit,
    onKeepBothDuplicate: (String) -> Unit,
    onDeferDuplicate: (String) -> Unit,
    onToggleRule: (CategoryRule) -> Unit,
    onApplyRuleToHistory: (CategoryRule) -> Unit,
    onDeleteRule: (String) -> Unit,
    onToggleIgnoreRule: (IgnoreRule) -> Unit,
    onAddIgnoreRule: (merchantKeyword: String, paymentChannelContains: String?, onlyZeroAmount: Boolean) -> Unit,
    onDeleteIgnoreRule: (String) -> Unit,
    onRestoreIgnoredEntry: (LedgerEntry) -> Unit,
    onImportStatementUri: (Uri) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    var showAddIgnoreDialog by remember { mutableStateOf(false) }
    var expandIgnoredList by remember { mutableStateOf(false) }
    var ignoredSearch by remember { mutableStateOf("") }
    var ignoredLimit by remember(ignoredSearch) { mutableIntStateOf(50) }

    // A04: Hand URI directly to ViewModel — zero synchronous I/O on main thread!
    val statementPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            onImportStatementUri(uri)
        }
    }

    val filteredIgnored = remember(state.ignoredEntries, ignoredSearch) {
        val q = ignoredSearch.trim()
        if (q.isEmpty()) {
            state.ignoredEntries
        } else {
            state.ignoredEntries.filter {
                it.merchant.contains(q, ignoreCase = true) ||
                    it.accountName.contains(q, ignoreCase = true) ||
                    it.ignoreReason.orEmpty().contains(q, ignoreCase = true)
            }
        }
    }
    val visibleIgnored = remember(filteredIgnored, ignoredLimit) {
        filteredIgnored.take(ignoredLimit)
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
        item(key = "review_header") {
            Column {
                Text(
                    text = "对账、导入与隔离区",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Text(
                    text = "微信/支付宝 .xlsx & .csv 导入 · 疑似重复复核 · 0 元噪音自动隔离",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
            }
        }

        // 1. Official Bill Statement Import Card
        item(key = "import_card") {
            AdaptiveSurfaceCard {
                Text(
                    text = "导入微信 / 支付宝官方账单（.xlsx / .csv）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "原生支持微信与支付宝原始导出的 .xlsx 和 .csv（UTF-8 / GB18030，限 8 MiB），自动去重合并、关联退款并隔离 0.00 元流水。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = {
                        statementPickerLauncher.launch(
                            arrayOf(
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                "text/csv",
                                "text/comma-separated-values",
                                "text/plain",
                                "application/octet-stream",
                                "*/*",
                            ),
                        )
                    },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isBusy) "正在读取并去重入库..." else "选择官方导出 .xlsx 或 .csv 账单")
                }

                val report = state.lastStatementImport
                if (report != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.cardSecondaryFill)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (report.rejectedWholeFile) "导入被拒绝：${report.fileName}" else "最近导入：${report.fileName}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (report.rejectedWholeFile) palette.warning else palette.textPrimary,
                        )
                        if (!report.rejectedWholeFile) {
                            Text(
                                text = "新增有效 ${report.insertedActiveCount} · 自动隔离 ${report.insertedIgnoredCount} · 合并来源 ${report.attachedCount} · 待核对 ${report.queuedDuplicateCount} · 跳过重复 ${report.skippedDuplicateCount} · 跳过行 ${report.skippedRows}",
                                fontSize = 11.sp,
                                color = palette.textSecondary,
                            )
                        }
                        report.warnings.take(5).forEach { w ->
                            Text(text = "⚠ $w", fontSize = 11.sp, color = palette.warning)
                        }
                    }
                }
            }
        }

        // 2. Duplicate Review Queue
        item(key = "dup_header") {
            Text(
                text = "疑似重复复核 (${state.pendingDuplicates.size})",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        if (state.pendingDuplicates.isEmpty()) {
            item(key = "dup_empty") {
                AdaptiveSurfaceCard(secondary = true) {
                    Text(
                        text = "当前没有待复核的疑似重复记录",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.positive,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "实时抓到的消费与后续导入的官方账单高度一致时会自动合并来源；京东/美团/抖音 90 秒内跨 App 跳转也会自动配对，不会记两遍。",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                }
            }
        } else {
            items(items = state.pendingDuplicates, key = { "dup_${it.id}" }) { candidate ->
                // O(1) lookup via entriesById (A14)
                val existing = state.entriesById[candidate.existingEntryId]
                DuplicateCandidateCard(
                    candidate = candidate,
                    existing = existing,
                    onMerge = { onMergeDuplicate(candidate.id) },
                    onKeepBoth = { onKeepBothDuplicate(candidate.id) },
                    onDefer = { onDeferDuplicate(candidate.id) },
                )
            }
        }

        // 3. Zero-Amount & Merchant Quarantine Rules (virtualized items)
        item(key = "ignore_header") {
            Text(
                text = "静默隔离规则与已隔离记录",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        items(items = state.ignoreRules, key = { "igrule_${it.id}" }) { rule ->
            val isBuiltInZero = rule.id == IgnoreRule.ZERO_ID
            AdaptiveSurfaceCard(secondary = true, cornerRadius = 16.dp, contentPadding = 12.dp) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isBuiltInZero) {
                                "自动隔离全部 0.00 元零元交易（默认）"
                            } else {
                                "隔离商户含「${rule.merchantKeyword}」"
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = if (isBuiltInZero) {
                                "企鹅共享/通用小票、一卡通余额等 0 元流水自动隔离，不污染首页和统计"
                            } else {
                                buildString {
                                    if (!rule.paymentChannelContains.isNullOrBlank()) {
                                        append("渠道含「${rule.paymentChannelContains}」 · ")
                                    }
                                    append(if (rule.onlyZeroAmount) "仅隔离 0.00 元" else "正金额与 0 元均隔离")
                                }
                            },
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    }
                    Switch(checked = rule.enabled, onCheckedChange = { onToggleIgnoreRule(rule) })
                    if (!isBuiltInZero) {
                        IconButton(onClick = { onDeleteIgnoreRule(rule.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "删除隔离规则", tint = palette.textMuted)
                        }
                    }
                }
            }
        }

        item(key = "ignore_actions") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showAddIgnoreDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("+ 添加商户 / 渠道隔离规则（如企鹅科技）", fontSize = 12.sp)
                }
                AdaptiveSurfaceCard(
                    secondary = true,
                    cornerRadius = 16.dp,
                    contentPadding = 12.dp,
                    onClick = { expandIgnoredList = !expandIgnoredList },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已隔离记录 (${state.ignoredEntries.size} 笔)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = if (expandIgnoredList) "收起 ▲" else "展开搜索 / 恢复 ▼",
                            fontSize = 12.sp,
                            color = palette.accent,
                        )
                    }
                }
            }
        }

        if (expandIgnoredList) {
            item(key = "ignored_search") {
                OutlinedTextField(
                    value = ignoredSearch,
                    onValueChange = { ignoredSearch = it },
                    placeholder = { Text("搜索已隔离商户 / 渠道 / 原因", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                )
            }
            if (filteredIgnored.isEmpty()) {
                item(key = "ignored_empty") {
                    Text(
                        text = if (state.ignoredEntries.isEmpty()) "暂无已隔离记录。" else "未找到匹配的隔离记录。",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                }
            } else {
                // Paginated, virtualized ignored entries with stable keys (A12, A14)
                items(items = visibleIgnored, key = { "ign_${it.id}" }) { entry ->
                    AdaptiveSurfaceCard(secondary = true, cornerRadius = 14.dp, contentPadding = 10.dp) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${entry.merchant} · ${formatCnyFen(entry.amountCnyFen)}",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${entry.ignoreReason ?: "已隔离"} · ${entry.accountName} · ${formatEntryTime(entry.occurredAtEpochMs)}",
                                    fontSize = 11.sp,
                                    color = palette.textMuted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { onRestoreIgnoredEntry(entry) }) {
                                Text("恢复", fontSize = 12.sp)
                            }
                        }
                    }
                }
                if (filteredIgnored.size > visibleIgnored.size) {
                    item(key = "ignored_load_more") {
                        OutlinedButton(
                            onClick = { ignoredLimit += 50 },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("加载更多已隔离记录（剩余 ${filteredIgnored.size - visibleIgnored.size} 笔）", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // 4. Auto-Categorization Rules (virtualized items)
        item(key = "rules_header") {
            Text(
                text = "「以后也这样记」自动归类规则 (${state.rules.size})",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        if (state.rules.isEmpty()) {
            item(key = "rules_empty") {
                AdaptiveSurfaceCard(secondary = true, contentPadding = 12.dp) {
                    Text(
                        text = "在首页点击任意账单改分类并勾选「以后也这样记」，规则就会自动出现在这里。",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                }
            }
        } else {
            items(items = state.rules, key = { "crule_${it.id}" }) { rule ->
                val cat = UiCategories.byId(rule.targetCategoryId)
                AdaptiveSurfaceCard(secondary = true, cornerRadius = 16.dp, contentPadding = 12.dp) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "「${rule.merchantPattern}」 → ${UiCategories.emojiFor(cat)} ${cat.name}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = palette.textPrimary,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "${rule.matchMode.name} · 优先级 ${rule.priority}",
                                    fontSize = 11.sp,
                                    color = palette.textMuted,
                                )
                                TextButton(
                                    onClick = { onApplyRuleToHistory(rule) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Text("回溯历史", fontSize = 11.sp)
                                }
                            }
                        }
                        Switch(checked = rule.enabled, onCheckedChange = { onToggleRule(rule) })
                        IconButton(onClick = { onDeleteRule(rule.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "删除规则", tint = palette.textMuted)
                        }
                    }
                }
            }
        }
    }

    if (showAddIgnoreDialog) {
        var merchantKeyword by remember { mutableStateOf("") }
        var channelContains by remember { mutableStateOf("") }
        var onlyZeroAmount by remember { mutableStateOf(true) }

        AlertDialog(
            onDismissRequest = { showAddIgnoreDialog = false },
            title = { Text("添加静默隔离规则") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(text = "快捷模板（点选填入）", fontSize = 12.sp, color = LocalSilentPalette.current.textMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        FilterChip(
                            selected = merchantKeyword == "企鹅科技",
                            onClick = {
                                merchantKeyword = "企鹅科技"
                                channelContains = "通用小票"
                                onlyZeroAmount = true
                            },
                            label = { Text("企鹅科技 · 通用小票", fontSize = 11.sp) },
                        )
                        FilterChip(
                            selected = channelContains == "一卡通余额",
                            onClick = {
                                merchantKeyword = "食堂"
                                channelContains = "一卡通余额"
                                onlyZeroAmount = true
                            },
                            label = { Text("校园一卡通 0 元", fontSize = 11.sp) },
                        )
                    }
                    OutlinedTextField(
                        value = merchantKeyword,
                        onValueChange = { merchantKeyword = it },
                        label = { Text("商户关键词（必填，如 企鹅科技）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = channelContains,
                        onValueChange = { channelContains = it },
                        label = { Text("付款渠道关键词（可选，如 通用小票）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onlyZeroAmount = !onlyZeroAmount },
                    ) {
                        Checkbox(checked = onlyZeroAmount, onCheckedChange = { onlyZeroAmount = it })
                        Text(text = "仅隔离 0.00 元交易（保留充值等实付记录）", fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (merchantKeyword.isNotBlank()) {
                            onAddIgnoreRule(merchantKeyword, channelContains, onlyZeroAmount)
                            showAddIgnoreDialog = false
                        }
                    },
                ) { Text("保存规则") }
            },
            dismissButton = {
                TextButton(onClick = { showAddIgnoreDialog = false }) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DuplicateCandidateCard(
    candidate: DuplicateCandidate,
    existing: LedgerEntry?,
    onMerge: () -> Unit,
    onKeepBoth: () -> Unit,
    onDefer: () -> Unit,
) {
    val palette = LocalSilentPalette.current
    val draft = candidate.incomingDraft
    val cnyAmount = candidate.pendingFx?.amountCnyFen ?: draft.explicitCnyFen ?: draft.originalAmountMinor
    val isEstimated = draft.currency != CurrencyCode.CNY && candidate.pendingFx?.rateSource == "builtin-estimate"

    AdaptiveSurfaceCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "疑似同一笔消费 · 匹配度 ${candidate.score}%",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.warning,
            )
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatCnyFen(cnyAmount),
                    style = TextStyle(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = palette.textPrimary,
                    ),
                )
                if (draft.currency != CurrencyCode.CNY) {
                    Text(
                        text = formatOriginalMoney(draft.originalAmountMinor, draft.currency) + if (isEstimated) " 估算" else "",
                        fontSize = 10.sp,
                        color = palette.accent,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.cardSecondaryFill)
                    .padding(10.dp),
            ) {
                Text(text = "已有记录", fontSize = 11.sp, color = palette.textMuted)
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = existing?.merchant ?: "已入账消费",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                )
                Text(
                    text = existing?.let { "${it.accountName}\n${formatEntryTime(it.occurredAtEpochMs)}" } ?: "",
                    fontSize = 11.sp,
                    color = palette.textMuted,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.cardSecondaryFill)
                    .padding(10.dp),
            ) {
                Text(text = "新进入 · ${sourceBadgeLabel(draft.sourceType)}", fontSize = 11.sp, color = palette.accentSecondary)
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = draft.merchant,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                )
                Text(
                    text = "${draft.paymentChannel ?: "支付渠道"}\n${formatEntryTime(draft.occurredAtEpochMs)}",
                    fontSize = 11.sp,
                    color = palette.textMuted,
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            candidate.reasons.forEach { reason ->
                Text(
                    text = reason,
                    fontSize = 11.sp,
                    color = palette.textSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.divider)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onDefer) { Text("稍后", fontSize = 12.sp) }
            OutlinedButton(onClick = onKeepBoth, modifier = Modifier.weight(1f)) {
                Text("两笔都保留", fontSize = 12.sp)
            }
            Button(onClick = onMerge, modifier = Modifier.weight(1.2f)) {
                Text("合并为一笔", fontSize = 12.sp)
            }
        }
    }
}
