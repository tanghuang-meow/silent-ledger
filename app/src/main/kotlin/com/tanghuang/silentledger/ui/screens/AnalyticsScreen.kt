package com.tanghuang.silentledger.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.CategoryDonutChart
import com.tanghuang.silentledger.ui.components.CategoryDot
import com.tanghuang.silentledger.ui.components.MonthlyHeatmapGrid
import com.tanghuang.silentledger.ui.components.UiCategories
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.components.safePercentage
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette

@Composable
fun AnalyticsScreen(
    state: SilentLedgerUiState,
    onShiftMonth: (Int) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val m = state.metrics
    val breakdowns = m.categoryBreakdowns
    var selectedCategoryId by remember(breakdowns) {
        mutableStateOf(breakdowns.firstOrNull()?.categoryId)
    }
    var selectedHeatmapDay by remember(state.selectedYear, state.selectedMonth) {
        mutableStateOf<Int?>(null)
    }
    var expandAllCategories by remember { mutableStateOf(false) }

    val dailyMap = remember(m.dailyPoints) {
        m.dailyPoints.associate { it.dayOfMonth to it.netExpenseCnyFen }
    }
    val totalNet = breakdowns.sumOf { it.netExpenseCnyFen.coerceAtLeast(0L) }.coerceAtLeast(1L)
    val selectedBreakdown = breakdowns.firstOrNull { it.categoryId == selectedCategoryId }
    val legendItems = if (expandAllCategories) breakdowns else breakdowns.take(6)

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
        item(key = "analytics_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "${state.selectedYear} 年 ${state.selectedMonth} 月 · 消费洞察",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                    )
                    Text(
                        text = "按消费日扣除关联退款（含跨月退款）",
                        fontSize = 12.sp,
                        color = palette.textMuted,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(palette.cardFill),
                ) {
                    IconButton(onClick = { onShiftMonth(-1) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "上个月", tint = palette.textPrimary)
                    }
                    IconButton(onClick = { onShiftMonth(1) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "下个月", tint = palette.textPrimary)
                    }
                }
            }
        }

        item(key = "analytics_summary") {
            AdaptiveSurfaceCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricColumn(label = "月净支出", value = formatCnyFen(m.netExpenseCnyFen), highlight = palette.textPrimary)
                    MetricColumn(label = "已冲减退款", value = formatCnyFen(m.appliedRefundCnyFen), highlight = palette.positive)
                    MetricColumn(label = "日均花销", value = formatCnyFen(m.dailyAverageExpenseCnyFen), highlight = palette.accent)
                }
                if (m.refundedCnyFen != m.appliedRefundCnyFen || m.unlinkedRefundCount > 0 || m.uncategorizedCount > 0) {
                    Spacer(modifier = Modifier.height(10.dp))
                    val hints = buildList {
                        if (m.refundedCnyFen != m.appliedRefundCnyFen) {
                            add("本月实际回款退款 ${formatCnyFen(m.refundedCnyFen)}")
                        }
                        if (m.unlinkedRefundCount > 0) add("未关联退款 ${m.unlinkedRefundCount} 笔")
                        if (m.uncategorizedCount > 0) add("待分类 ${m.uncategorizedCount} 笔")
                    }.joinToString(" · ")
                    Text(text = hints, fontSize = 11.sp, color = palette.textMuted)
                }
            }
        }

        item(key = "analytics_donut") {
            AdaptiveSurfaceCard {
                Text(
                    text = "分类占比（点击分类查看商户排行）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(14.dp))

                if (breakdowns.isEmpty()) {
                    Text(text = "本月暂无支出数据", fontSize = 13.sp, color = palette.textMuted)
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        CategoryDonutChart(
                            breakdowns = breakdowns,
                            selectedCategoryId = selectedCategoryId,
                            sizeDp = 116.dp,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            legendItems.forEach { item ->
                                val cat = UiCategories.byId(item.categoryId)
                                val isSel = selectedCategoryId == item.categoryId
                                val pct = safePercentage(item.netExpenseCnyFen, totalNet)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (isSel) palette.navActivePill else Color.Transparent)
                                        .clickable { selectedCategoryId = item.categoryId }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CategoryDot(cat.colorHex, size = 8.dp)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = cat.name,
                                            fontSize = 13.sp,
                                            color = palette.textPrimary,
                                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    }
                                    Text(
                                        text = "${formatCnyFen(item.netExpenseCnyFen)} · $pct%",
                                        style = TextStyle(
                                            fontSize = 12.sp,
                                            fontFeatureSettings = "tnum",
                                            color = if (isSel) palette.accent else palette.textSecondary,
                                        ),
                                    )
                                }
                            }
                            if (breakdowns.size > 6) {
                                TextButton(
                                    onClick = { expandAllCategories = !expandAllCategories },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Text(
                                        text = if (expandAllCategories) "收起部分分类" else "展开全部 ${breakdowns.size} 个分类",
                                        fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (selectedBreakdown != null) {
            item(key = "analytics_merchants") {
                val cat = UiCategories.byId(selectedBreakdown.categoryId)
                val maxMerchant = (selectedBreakdown.topMerchants.maxOfOrNull { it.netExpenseCnyFen } ?: 1L).coerceAtLeast(1L)

                AdaptiveSurfaceCard(secondary = true) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${UiCategories.emojiFor(cat)} ${cat.name} · 商户消费排行",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(text = "${selectedBreakdown.transactionCount} 笔", fontSize = 12.sp, color = palette.textMuted)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        selectedBreakdown.topMerchants.take(6).forEach { merchant ->
                            val frac = (merchant.netExpenseCnyFen.toDouble() / maxMerchant.toDouble()).toFloat().coerceIn(0.08f, 1f)
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(
                                        text = "${merchant.merchant} (${merchant.transactionCount}笔)",
                                        fontSize = 13.sp,
                                        color = palette.textPrimary,
                                    )
                                    Text(
                                        text = formatCnyFen(merchant.netExpenseCnyFen),
                                        style = TextStyle(
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFeatureSettings = "tnum",
                                            color = palette.textPrimary,
                                        ),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(palette.divider),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(frac)
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(99.dp))
                                            .background(Color(cat.colorHex)),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "analytics_heatmap") {
            val pickedSpend = selectedHeatmapDay?.let { dailyMap[it] ?: 0L }
            AdaptiveSurfaceCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${state.selectedMonth} 月消费热力日历",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.textPrimary,
                    )
                    Text(
                        text = if (selectedHeatmapDay != null) {
                            "${selectedHeatmapDay}日净支出 ${formatCnyFen(pickedSpend ?: 0L)}"
                        } else {
                            "亮色代表高消费日"
                        },
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontFeatureSettings = "tnum",
                            color = if (selectedHeatmapDay != null) palette.accent else palette.textMuted,
                        ),
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                MonthlyHeatmapGrid(
                    daysInMonth = m.dailyPoints.size.coerceAtLeast(28),
                    dailyExpenses = dailyMap,
                    selectedDay = selectedHeatmapDay,
                    onSelectDay = { day -> selectedHeatmapDay = if (selectedHeatmapDay == day) null else day },
                )
            }
        }
    }
}

@Composable
private fun MetricColumn(label: String, value: String, highlight: Color) {
    val palette = LocalSilentPalette.current
    Column {
        Text(text = label, fontSize = 12.sp, color = palette.textMuted)
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            style = TextStyle(
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
                color = highlight,
            ),
        )
    }
}
