package com.tanghuang.silentledger.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.engine.CategoryBreakdown
import com.tanghuang.silentledger.core.engine.DailySpendPoint
import com.tanghuang.silentledger.core.model.CategoryDefinition
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.SourceType
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DefaultCategories {
    val all: List<CategoryDefinition> = listOf(
        CategoryDefinition("food", "餐饮美食", "🍜", 0xFF38BDF8, 1),
        CategoryDefinition("drink", "咖啡饮品", "☕", 0xFFF59E0B, 2),
        CategoryDefinition("shopping", "网购日用", "🛍", 0xFF818CF8, 3),
        CategoryDefinition("transport", "交通出行", "🚇", 0xFF34D399, 4),
        CategoryDefinition("overseas", "境外订阅", "🌐", 0xFFFBBF24, 5),
        CategoryDefinition("housing", "居家固定", "🏠", 0xFFFB7185, 6),
        CategoryDefinition("health", "医疗健康", "🩺", 0xFF2DD4BF, 7),
        CategoryDefinition("entertainment", "娱乐休闲", "🎮", 0xFFC084FC, 8),
        CategoryDefinition("other", "其他未分类", "✦", 0xFF94A3B8, 99),
    )

    fun byId(id: String): CategoryDefinition =
        all.firstOrNull { it.id == id } ?: all.last()
}

private val MONEY_FORMAT = DecimalFormat("#,##0.00")
private val SHORT_TIME_FORMAT = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)

fun formatCnyFen(fen: Long, showPlus: Boolean = false): String {
    val sign = when {
        fen < 0 -> "-"
        showPlus && fen > 0 -> "+"
        else -> ""
    }
    val absVal = BigDecimal(kotlin.math.abs(fen)).divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
    return "${sign}¥${MONEY_FORMAT.format(absVal)}"
}

fun formatOriginalMoney(amountMinor: Long, currency: CurrencyCode): String =
    Money(amountMinor = kotlin.math.abs(amountMinor), currency = currency).toDisplayString()

fun formatEntryTime(epochMs: Long): String = SHORT_TIME_FORMAT.format(Date(epochMs))

fun sourceBadgeLabel(type: SourceType): String = when (type) {
    SourceType.WECHAT_ACCESSIBILITY -> "微信无障碍"
    SourceType.ALIPAY_ACCESSIBILITY -> "支付宝无障碍"
    SourceType.BANK_SMS_OVERSEAS -> "境外短信"
    SourceType.WECHAT_BILL_IMPORT -> "微信账单"
    SourceType.ALIPAY_BILL_IMPORT -> "支付宝账单"
    SourceType.MANUAL -> "手动"
    SourceType.RECURRING -> "周期"
}

@Composable
fun WeeklySpendBarChart(
    points: List<DailySpendPoint>,
    selectedDay: Int?,
    onSelectDay: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSilentPalette.current
    val maxExpense = (points.maxOfOrNull { it.netExpenseCnyFen } ?: 1L).coerceAtLeast(1L)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(92.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        points.forEach { pt ->
            val ratio = (pt.netExpenseCnyFen.toFloat() / maxExpense.toFloat()).coerceIn(0.08f, 1f)
            val isSelected = selectedDay == pt.dayOfMonth
            val isPeak = pt.netExpenseCnyFen == maxExpense && pt.netExpenseCnyFen > 0L
            val barColor = when {
                isSelected -> palette.accent
                isPeak -> palette.accentSecondary
                else -> palette.barIdle
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onSelectDay(pt.dayOfMonth) }
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Bottom,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.72f)
                        .height((60f * ratio).dp.coerceAtLeast(6.dp))
                        .clip(RoundedCornerShape(99.dp))
                        .background(barColor),
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "${pt.dayOfMonth}日",
                    fontSize = 11.sp,
                    color = if (isSelected) palette.textPrimary else palette.textMuted,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
fun CategoryDonutChart(
    breakdowns: List<CategoryBreakdown>,
    selectedCategoryId: String?,
    sizeDp: Dp = 116.dp,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSilentPalette.current
    val total = breakdowns.sumOf { it.netExpenseCnyFen }.coerceAtLeast(1L)
    val selected = breakdowns.firstOrNull { it.categoryId == selectedCategoryId }

    Box(
        modifier = modifier.size(sizeDp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(sizeDp)) {
            val strokePx = 11.dp.toPx()
            val inset = strokePx / 2f + 2.dp.toPx()
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)

            // Track ring
            drawArc(
                color = palette.divider,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx),
            )

            var startAngle = -90f
            breakdowns.forEach { item ->
                if (item.netExpenseCnyFen > 0L) {
                    val sweep = (item.netExpenseCnyFen.toFloat() / total.toFloat()) * 360f
                    val gap = if (breakdowns.size > 1) 4f else 0f
                    val cat = DefaultCategories.byId(item.categoryId)
                    val isDimmed = selectedCategoryId != null && selectedCategoryId != item.categoryId
                    drawArc(
                        color = Color(cat.colorHex).copy(alpha = if (isDimmed) 0.30f else 1f),
                        startAngle = startAngle + gap / 2f,
                        sweepAngle = (sweep - gap).coerceAtLeast(2f),
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = if (selectedCategoryId == item.categoryId) strokePx + 3f else strokePx, cap = StrokeCap.Round),
                    )
                    startAngle += sweep
                }
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (selected != null) DefaultCategories.byId(selected.categoryId).name else "净支出",
                fontSize = 11.sp,
                color = palette.textMuted,
            )
            Text(
                text = if (selected != null) {
                    "${((selected.netExpenseCnyFen * 100) / total)}%"
                } else {
                    "${breakdowns.size} 分类"
                },
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.textPrimary,
            )
        }
    }
}

@Composable
fun MonthlyHeatmapGrid(
    daysInMonth: Int,
    dailyExpenses: Map<Int, Long>,
    selectedDay: Int?,
    onSelectDay: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSilentPalette.current
    val maxDay = (dailyExpenses.values.maxOrNull() ?: 1L).coerceAtLeast(1L)
    val rows = (1..daysInMonth).chunked(7)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { week ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                week.forEach { day ->
                    val spend = dailyExpenses[day] ?: 0L
                    val level = when {
                        spend <= 0L -> 0
                        spend < maxDay * 0.25f -> 1
                        spend < maxDay * 0.55f -> 2
                        spend < maxDay * 0.80f -> 3
                        else -> 4
                    }
                    val tileBg = when (level) {
                        0 -> palette.divider
                        1 -> palette.positive.copy(alpha = 0.24f)
                        2 -> palette.positive.copy(alpha = 0.48f)
                        3 -> palette.accentSecondary.copy(alpha = 0.72f)
                        else -> palette.warning.copy(alpha = 0.88f)
                    }
                    val isSelected = selectedDay == day
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (isSelected) palette.accent else tileBg)
                            .clickable { onSelectDay(day) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = day.toString(),
                            fontSize = 11.sp,
                            fontWeight = if (isSelected || level >= 3) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) Color(0xFF0A121C) else palette.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                repeat(7 - week.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun CategoryDot(colorHex: Long, size: Dp = 8.dp) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(colorHex)),
    )
}
