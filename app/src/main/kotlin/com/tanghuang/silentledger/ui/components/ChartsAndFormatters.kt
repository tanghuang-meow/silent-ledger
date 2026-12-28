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
import com.tanghuang.silentledger.core.engine.DefaultCategories as CoreCategories
import com.tanghuang.silentledger.core.model.CategoryDefinition
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.SourceType
import com.tanghuang.silentledger.data.LedgerViewModel
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.time.Instant
import java.time.format.DateTimeFormatter

object UiCategories {
    val all: List<CategoryDefinition> = CoreCategories.all

    fun byId(id: String): CategoryDefinition =
        all.firstOrNull { it.id == id } ?: all.last()

    fun emojiFor(category: CategoryDefinition): String = when (category.iconKey) {
        "restaurant" -> "🍜"
        "coffee" -> "☕"
        "train" -> "🚇"
        "shopping_basket" -> "🧺"
        "devices" -> "🛍"
        "house" -> "🏠"
        "medical_services" -> "🩺"
        "movie" -> "🎬"
        "flight" -> "🌐"
        else -> "✦"
    }
}

private val MONEY_FORMAT_TL = ThreadLocal.withInitial { DecimalFormat("#,##0.00") }
private val SHORT_TIME_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(LedgerViewModel.LEDGER_ZONE)

fun formatCnyFen(fen: Long, showPlus: Boolean = false): String {
    val sign = when {
        fen < 0 -> "-"
        showPlus && fen > 0 -> "+"
        else -> ""
    }
    val absBig = BigDecimal.valueOf(fen).abs().divide(BigDecimal.valueOf(100L), 2, RoundingMode.HALF_UP)
    val formatted = MONEY_FORMAT_TL.get()?.format(absBig) ?: absBig.toPlainString()
    return "${sign}¥$formatted"
}

fun formatOriginalMoney(amountMinor: Long, currency: CurrencyCode): String {
    val safeMinor = if (amountMinor == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(amountMinor)
    return Money(amountMinor = safeMinor, currency = currency).toDisplayString()
}

fun formatEntryTime(epochMs: Long): String = SHORT_TIME_FMT.format(Instant.ofEpochMilli(epochMs))

/** Overflow-safe percentage in 0..100 without Long*100 overflow (A20). */
fun safePercentage(part: Long, total: Long): Int {
    if (part <= 0L || total <= 0L) return 0
    return ((part.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
}

fun sourceBadgeLabel(type: SourceType): String = when (type.name) {
    "WECHAT_ACCESSIBILITY" -> "微信无障碍"
    "ALIPAY_ACCESSIBILITY" -> "支付宝无障碍"
    "JD_ACCESSIBILITY" -> "京东无障碍"
    "MEITUAN_ACCESSIBILITY" -> "美团无障碍"
    "DOUYIN_ACCESSIBILITY" -> "抖音无障碍"
    "BANK_SMS_OVERSEAS" -> "境外短信"
    "WECHAT_BILL_IMPORT" -> "微信账单"
    "ALIPAY_BILL_IMPORT" -> "支付宝账单"
    "MANUAL" -> "手动"
    "RECURRING" -> "周期"
    else -> type.name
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
            val isZero = pt.netExpenseCnyFen <= 0L
            val heightDp = if (isZero) {
                2.dp
            } else {
                val ratio = (pt.netExpenseCnyFen.toDouble() / maxExpense.toDouble()).toFloat().coerceIn(0.08f, 1f)
                (60f * ratio).dp.coerceAtLeast(6.dp)
            }
            val isSelected = selectedDay == pt.dayOfMonth
            val isPeak = pt.netExpenseCnyFen == maxExpense && !isZero
            val barColor = when {
                isSelected -> palette.accent
                isZero -> palette.divider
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
                        .height(heightDp)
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
    val total = breakdowns.fold(0.0) { acc, it -> acc + it.netExpenseCnyFen.coerceAtLeast(0L).toDouble() }.coerceAtLeast(1.0)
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
                    val sweep = ((item.netExpenseCnyFen.toDouble() / total) * 360.0).toFloat()
                    val gap = if (breakdowns.size > 1) 4f else 0f
                    val cat = UiCategories.byId(item.categoryId)
                    val isDimmed = selectedCategoryId != null && selectedCategoryId != item.categoryId
                    drawArc(
                        color = Color(cat.colorHex).copy(alpha = if (isDimmed) 0.30f else 1f),
                        startAngle = startAngle + gap / 2f,
                        sweepAngle = (sweep - gap).coerceAtLeast(2f),
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(
                            width = if (selectedCategoryId == item.categoryId) strokePx + 3f else strokePx,
                            cap = StrokeCap.Round,
                        ),
                    )
                    startAngle += sweep
                }
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (selected != null) UiCategories.byId(selected.categoryId).name else "净支出",
                fontSize = 11.sp,
                color = palette.textMuted,
            )
            Text(
                text = if (selected != null) {
                    "${((selected.netExpenseCnyFen.toDouble() / total) * 100.0).toInt()}%"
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
