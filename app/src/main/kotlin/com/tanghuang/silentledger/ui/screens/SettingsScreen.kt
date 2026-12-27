package com.tanghuang.silentledger.ui.screens

import android.Manifest
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import com.tanghuang.silentledger.util.VivoSystemHelper
import com.tanghuang.silentledger.weather.BuiltinCities
import com.tanghuang.silentledger.weather.CityOption
import com.tanghuang.silentledger.weather.VisualThemeMode
import com.tanghuang.silentledger.weather.WeatherCondition

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: SilentLedgerUiState,
    onSelectThemeMode: (VisualThemeMode) -> Unit,
    onSelectCity: (CityOption) -> Unit,
    onSearchCities: suspend (String) -> List<CityOption>,
    onRefreshWeather: () -> Unit,
    onPreviewWeather: (WeatherCondition?) -> Unit,
    onUpdateBudget: (Long) -> Unit,
    onAddFixedExpense: (title: String, amountFen: Long, dueDay: Int, keyword: String?) -> Unit,
    onToggleFixedExpense: (String) -> Unit,
    onDeleteFixedExpense: (String) -> Unit,
    onRefreshVivoHealth: () -> Unit,
    onClearSampleData: () -> Unit,
    onExportJson: () -> String,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val context = LocalContext.current

    var showCityDialog by remember { mutableStateOf(false) }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var showAddFixedDialog by remember { mutableStateOf(false) }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshVivoHealth()
    }

    val backupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(onExportJson().toByteArray(Charsets.UTF_8))
                }
            }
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
                    text = "外观、天气与 vivo 保活",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Text(
                    text = "白天晴窗毛玻璃 (A) · 夜晚暗调微光 (C) · 零通知零浮窗",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
            }
        }

        // 1. A+C Theme & Live Weather Studio
        item {
            AdaptiveSurfaceCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "动态天气与 A+C 昼夜外观",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "当前城市：${state.selectedCity.name} · ${state.weather.condition.labelZh} ${state.weather.temperatureC}°C" +
                                if (state.weather.isLiveFromNetwork) "（实况）" else "（离线兜底）",
                            fontSize = 12.sp,
                            color = palette.textSecondary,
                        )
                    }
                    Row {
                        TextButton(onClick = { showCityDialog = true }) {
                            Text("换城市")
                        }
                        IconButton(onClick = onRefreshWeather, enabled = !state.isRefreshingWeather) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "刷新天气", tint = palette.textPrimary)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                VisualThemeMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelectThemeMode(mode) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.themeMode == mode,
                            onClick = { onSelectThemeMode(mode) },
                        )
                        Column {
                            Text(text = mode.labelZh, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            Text(text = mode.subtitleZh, fontSize = 11.sp, color = palette.textMuted)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "一键试看实时天气背景动画",
                    fontSize = 12.sp,
                    color = palette.textSecondary,
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FilterChip(
                        selected = state.previewWeatherOverride == null,
                        onClick = { onPreviewWeather(null) },
                        label = { Text("跟随实况", fontSize = 11.sp) },
                    )
                    WeatherCondition.entries.forEach { cond ->
                        FilterChip(
                            selected = state.previewWeatherOverride == cond,
                            onClick = { onPreviewWeather(cond) },
                            label = { Text(cond.labelZh, fontSize = 11.sp) },
                        )
                    }
                }
            }
        }

        // 2. vivo OriginOS One-Stop Permissions & Keep-Alive Wizard
        item {
            val h = state.vivoHealth
            AdaptiveSurfaceCard {
                Text(
                    text = "vivo OriginOS 静默保活向导（仅 3 步）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "当前设备：${h.deviceManufacturer} · 无需开启任何 App 通知，也无需悬浮窗权限。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )

                Spacer(modifier = Modifier.height(12.dp))
                PermissionCheckRow(
                    title = "1. 无障碍服务（抓微信/支付宝支付成功页）",
                    subtitle = "仅监听微信与支付宝，绝不读聊天内容",
                    granted = h.isAccessibilityEnabled,
                    actionLabel = if (h.isAccessibilityEnabled) "已开启" else "去开启",
                    onAction = { VivoSystemHelper.openAccessibilitySettings(context) },
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.divider)
                PermissionCheckRow(
                    title = "2. 短信读取权限（仅解析境外银行动账）",
                    subtitle = "验证码/广告/国内营销短信会被引擎立即丢弃",
                    granted = h.isSmsGranted,
                    actionLabel = if (h.isSmsGranted) "已授权" else "授权",
                    onAction = { smsPermissionLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.divider)
                PermissionCheckRow(
                    title = "3. 后台防杀保活（vivo 高耗电 + 自启动）",
                    subtitle = "OriginOS 建议开启“允许后台高耗电”、自启动，并在最近任务下滑加锁",
                    granted = h.isIgnoringBatteryOpt,
                    actionLabel = "去设置",
                    onAction = { VivoSystemHelper.openAppDetailsSettings(context) },
                )

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { VivoSystemHelper.openBatteryOptimizationSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("打开系统电池优化白名单", fontSize = 12.sp)
                }
            }
        }

        // 3. Monthly Budget & Fixed Expenses
        item {
            AdaptiveSurfaceCard(secondary = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "月预算与固定开销预留",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "月总预算：${formatCnyFen(state.monthlyBudgetCnyFen)}（固定项实付后自动解除预留）",
                            fontSize = 12.sp,
                            color = palette.textMuted,
                        )
                    }
                    TextButton(onClick = { showBudgetDialog = true }) {
                        Text("改预算")
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                state.fixedExpenses.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = palette.divider)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(text = item.title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            Text(
                                text = "${formatCnyFen(item.amountCnyFen)} · 每月 ${item.dueDayOfMonth} 日",
                                fontSize = 11.sp,
                                color = palette.textMuted,
                            )
                        }
                        Switch(checked = item.enabled, onCheckedChange = { onToggleFixedExpense(item.id) })
                        IconButton(onClick = { onDeleteFixedExpense(item.id) }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除", tint = palette.textMuted)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = { showAddFixedDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("+ 添加固定月付项（房租 / 宽带 / 话费）", fontSize = 12.sp)
                }
            }
        }

        // 4. Local Data Sovereignty & Backup
        item {
            AdaptiveSurfaceCard(secondary = true) {
                Text(
                    text = "纯本地数据备份",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "账本数据 100% 存储在手机本地，绝不上传云端。联网权限仅用于单向获取 Open-Meteo 城市天气。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { backupExportLauncher.launch("silent-ledger-backup.json") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("导出 JSON 备份", fontSize = 12.sp)
                    }
                    if (state.isSampleDataLoaded) {
                        OutlinedButton(onClick = onClearSampleData, modifier = Modifier.weight(1f)) {
                            Text("清空示例数据", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }

    if (showCityDialog) {
        CityPickerDialog(
            currentCity = state.selectedCity,
            onSearch = onSearchCities,
            onSelect = {
                onSelectCity(it)
                showCityDialog = false
            },
            onDismiss = { showCityDialog = false },
        )
    }

    if (showBudgetDialog) {
        var budgetYuan by remember { mutableStateOf((state.monthlyBudgetCnyFen / 100L).toString()) }
        AlertDialog(
            onDismissRequest = { showBudgetDialog = false },
            title = { Text("设置月总预算（元）") },
            text = {
                OutlinedTextField(
                    value = budgetYuan,
                    onValueChange = { budgetYuan = it.filter { ch -> ch.isDigit() } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    label = { Text("例如 4500") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val yuan = budgetYuan.toLongOrNull() ?: 0L
                    if (yuan > 0L) onUpdateBudget(yuan * 100L)
                    showBudgetDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showBudgetDialog = false }) { Text("取消") }
            },
        )
    }

    if (showAddFixedDialog) {
        var title by remember { mutableStateOf("") }
        var amountYuan by remember { mutableStateOf("") }
        var dueDay by remember { mutableStateOf("28") }
        var keyword by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddFixedDialog = false },
            title = { Text("添加固定开销预留") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("名称（如房租/话费）") }, singleLine = true)
                    OutlinedTextField(
                        value = amountYuan,
                        onValueChange = { amountYuan = it },
                        label = { Text("金额（元）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = dueDay,
                        onValueChange = { dueDay = it.filter { ch -> ch.isDigit() } },
                        label = { Text("每月扣款日 (1-28)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text("实付匹配商户词（可选，付完自动解冻）") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val fen = ((amountYuan.toDoubleOrNull() ?: 0.0) * 100).toLong()
                    if (title.isNotBlank() && fen > 0L) {
                        onAddFixedExpense(title, fen, dueDay.toIntOrNull() ?: 28, keyword)
                    }
                    showAddFixedDialog = false
                }) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddFixedDialog = false }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun PermissionCheckRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val palette = LocalSilentPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(if (granted) palette.positive else palette.warning),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
            Text(text = subtitle, fontSize = 11.sp, color = palette.textMuted)
        }
        OutlinedButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text(text = actionLabel, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CityPickerDialog(
    currentCity: CityOption,
    onSearch: suspend (String) -> List<CityOption>,
    onSelect: (CityOption) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(BuiltinCities.presets) }

    LaunchedEffect(query) {
        results = if (query.isBlank()) BuiltinCities.presets else onSearch(query)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择天气城市（无需定位）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索城市名，如 杭州 / 东京") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    results.take(12).forEach { city ->
                        FilterChip(
                            selected = city.name == currentCity.name,
                            onClick = { onSelect(city) },
                            label = { Text(city.name, fontSize = 12.sp) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}
