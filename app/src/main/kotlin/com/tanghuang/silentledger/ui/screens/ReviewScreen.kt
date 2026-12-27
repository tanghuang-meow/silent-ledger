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
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.DefaultCategories
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.components.formatEntryTime
import com.tanghuang.silentledger.ui.components.sourceBadgeLabel
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReviewScreen(
    state: SilentLedgerUiState,
    onMergeDuplicate: (String) -> Unit,
    onKeepBothDuplicate: (String) -> Unit,
    onToggleRule: (String) -> Unit,
    onDeleteRule: (String) -> Unit,
    onBillFilePicked: (fileName: String, byteCount: Int) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val context = LocalContext.current

    val csvPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull() ?: ByteArray(0)
            var displayName = "账单文件.csv"
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) displayName = c.getString(idx)
                }
            }
            onBillFilePicked(displayName, bytes.size)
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "导入微信 / 支付宝官方账单 (CSV)",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "专门补漏乘车码延迟扣款、自动续费等无界面消费；自动与实时抓取记录去重合并。",
                            fontSize = 12.sp,
                            color = palette.textMuted,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { csvPickerLauncher.launch(arrayOf("text/*", "text/csv", "application/octet-stream", "*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null)
                    Spacer(modifier = Modifier.padding(horizontal = 4.dp))
                    Text("选择官方导出 CSV 文件")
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
                        val cat = DefaultCategories.byId(rule.targetCategoryId)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "含「${rule.merchantPattern}」 → ${cat.iconKey} ${cat.name}",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = rule.name,
                                    fontSize = 11.sp,
                                    color = palette.textMuted,
                                )
                            }
                            Switch(checked = rule.enabled, onCheckedChange = { onToggleRule(rule.id) })
                            IconButton(onClick = { onDeleteRule(rule.id) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除规则", tint = palette.textMuted)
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
) {
    val palette = LocalSilentPalette.current
    val draft = candidate.incomingDraft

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
            Text(
                text = formatCnyFen(draft.explicitCnyFen ?: draft.originalAmountMinor),
                style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum", color = palette.textPrimary),
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Side-by-side comparison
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
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(onClick = onKeepBoth, modifier = Modifier.weight(1f)) {
                Text("两笔都保留", fontSize = 12.sp)
            }
            Button(onClick = onMerge, modifier = Modifier.weight(1.2f)) {
                Text("合并为同一笔", fontSize = 12.sp)
            }
        }
    }
}
