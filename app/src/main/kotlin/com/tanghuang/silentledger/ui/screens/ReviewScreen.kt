package com.tanghuang.silentledger.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.data.LedgerUiController
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.UiCategories
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.components.formatEntryTime
import com.tanghuang.silentledger.ui.components.formatOriginalMoney
import com.tanghuang.silentledger.ui.components.sourceBadgeLabel
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import java.io.ByteArrayOutputStream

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
    onImportCsv: (fileName: String, rawBytes: ByteArray) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val context = LocalContext.current

    val csvPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            var displayName = "官方账单.csv"
            var declaredSize = -1L
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (c.moveToFirst()) {
                        if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                        if (sizeIdx >= 0) declaredSize = c.getLong(sizeIdx)
                    }
                }
            }
            if (declaredSize > LedgerUiController.MAX_CSV_BYTES) {
                onImportCsv(displayName, ByteArray(LedgerUiController.MAX_CSV_BYTES + 1))
                return@rememberLauncherForActivityResult
            }
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16_384)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > LedgerUiController.MAX_CSV_BYTES) {
                            return@use ByteArray(LedgerUiController.MAX_CSV_BYTES + 1)
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }.getOrNull() ?: ByteArray(0)
            onImportCsv(displayName, bytes)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 18.dp,
            end = 18.dp,
            top = 12.dp,
            bottom = bottomPadding.calculateBottomPadding() + 92.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Column {
                Text(
                    text = "对账核对与导入",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Text(
                    text = "多来源疑似重复并排复核 · 微信/支付宝官方账单补漏",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
            }
        }

        // Official Bill CSV Import Card
        item {
            AdaptiveSurfaceCard {
                Text(
                    text = "导入微信 / 支付宝官方账单 (CSV)",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "自动识别微信 UTF-8 与支付宝 GB18030/UTF-8 表头（限 8 MiB），自动去重合并并关联退款。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { csvPickerLauncher.launch(arrayOf("text/*", "text/csv", "application/octet-stream", "*/*")) },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (state.isBusy) "正在解析并去重入库..." else "选择官方导出 CSV 文件")
                }

                val report = state.lastCsvImport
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
                            text = "最近导入：${report.fileName}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "新增 ${report.insertedCount} · 合并来源 ${report.attachedCount} · 待核对 ${report.queuedDuplicateCount} · 跳过重复 ${report.skippedDuplicateCount} · 跳过行 ${report.skippedRows}",
                            fontSize = 11.sp,
                            color = palette.textSecondary,
                        )
                        report.warnings.take(5).forEach { w ->
                            Text(text = "⚠ $w", fontSize = 11.sp, color = palette.warning)
                        }
                    }
                }
            }
        }

        // Duplicate Review Queue
        item {
            Text(
                text = "疑似重复复核 (${state.pendingDuplicates.size})",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        if (state.pendingDuplicates.isEmpty()) {
            item {
                AdaptiveSurfaceCard(secondary = true) {
                    Text(
                        text = "当前没有待复核的疑似重复记录",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.positive,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "实时抓到的消费与后续导入的官方账单若高度一致，会自动静默合并来源；只有拿不准的记录才会出现在这里等你拍板。",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                }
            }
        } else {
            state.pendingDuplicates.forEach { candidate ->
                item(key = candidate.id) {
                    val existing = state.entries.firstOrNull { it.id == candidate.existingEntryId }
                    DuplicateCandidateCard(
                        candidate = candidate,
                        existing = existing,
                        onMerge = { onMergeDuplicate(candidate.id) },
                        onKeepBoth = { onKeepBothDuplicate(candidate.id) },
                        onDefer = { onDeferDuplicate(candidate.id) },
                    )
                }
            }
        }

        // Auto-Categorization Rules
        item {
            Text(
                text = "「以后也这样记」自动归类规则 (${state.rules.size})",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }

        item {
            AdaptiveSurfaceCard(secondary = true, contentPadding = 12.dp) {
                if (state.rules.isEmpty()) {
                    Text(
                        text = "在首页点击任意账单改分类并勾选「以后也这样记」，规则就会自动出现在这里。",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                } else {
                    state.rules.forEachIndexed { idx, rule ->
                        if (idx > 0) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.divider)
                        }
                        val cat = UiCategories.byId(rule.targetCategoryId)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onDefer) {
                Text("稍后", fontSize = 12.sp)
            }
            OutlinedButton(onClick = onKeepBoth, modifier = Modifier.weight(1f)) {
                Text("两笔都保留", fontSize = 12.sp)
            }
            Button(onClick = onMerge, modifier = Modifier.weight(1.2f)) {
                Text("合并为一笔", fontSize = 12.sp)
            }
        }
    }
}
