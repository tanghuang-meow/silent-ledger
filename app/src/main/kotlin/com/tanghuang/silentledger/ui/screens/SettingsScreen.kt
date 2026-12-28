package com.tanghuang.silentledger.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.data.BackupFilePreview
import com.tanghuang.silentledger.data.LedgerViewModel
import com.tanghuang.silentledger.data.SilentLedgerUiState
import com.tanghuang.silentledger.service.CaptureDiagnostics
import com.tanghuang.silentledger.ui.components.formatCnyFen
import com.tanghuang.silentledger.ui.theme.AdaptiveSurfaceCard
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import com.tanghuang.silentledger.util.AppIconManager
import com.tanghuang.silentledger.util.AppIconOption
import com.tanghuang.silentledger.util.VivoSystemHelper
import com.tanghuang.silentledger.weather.BuiltinCities
import com.tanghuang.silentledger.weather.CityOption
import com.tanghuang.silentledger.weather.VisualThemeMode
import com.tanghuang.silentledger.weather.WeatherCondition
import com.tanghuang.silentledger.weather.WeatherLocationMode
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: SilentLedgerUiState,
    onSelectThemeMode: (VisualThemeMode) -> Unit,
    onSetNetworkWeatherEnabled: (Boolean) -> Unit,
    onSelectWeatherLocationMode: (WeatherLocationMode) -> Unit,
    onLocationPermissionUpdated: () -> Unit,
    onSelectCity: (CityOption) -> Unit,
    onSearchCities: suspend (String) -> List<CityOption>,
    onRefreshWeather: () -> Unit,
    onPreviewWeather: (WeatherCondition?) -> Unit,
    onUpdateBudget: (Long?) -> Unit,
    onAddFixedExpense: (title: String, amountFen: Long, dueDay: Int, keyword: String?) -> Unit,
    onToggleFixedExpense: (FixedExpenseItem) -> Unit,
    onDeleteFixedExpense: (String) -> Unit,
    onRefreshVivoHealth: () -> Unit,
    onSeedSampleData: () -> Unit,
    onExportBackupUri: (Uri) -> Unit,
    onInspectBackupUri: suspend (Uri) -> BackupFilePreview?,
    onRestoreBackupUri: (Uri) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var showCityDialog by remember { mutableStateOf(false) }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var showAddFixedDialog by remember { mutableStateOf(false) }
    var showSeedConfirm by remember { mutableStateOf(false) }
    var pendingRestorePreview by remember { mutableStateOf<BackupFilePreview?>(null) }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshVivoHealth()
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        onLocationPermissionUpdated()
    }

    // A05: Pass URI directly to ViewModel (no main-thread or Compose-retained giant strings)
    val backupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri != null) {
            onExportBackupUri(uri)
        }
    }

    val backupImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val preview = onInspectBackupUri(uri)
                if (preview == null) {
                    Toast.makeText(context, "无法读取该备份文件信息", Toast.LENGTH_SHORT).show()
                } else {
                    pendingRestorePreview = preview
                }
            }
        }
    }

    val diagState by CaptureDiagnostics.state.collectAsState()
    var activeIcon by remember { mutableStateOf(AppIconManager.currentIcon(context)) }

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
        item(key = "settings_header") {
            Column {
                Text(
                    text = "外观、天气与 vivo 保活",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Text(
                    text = "浅色晴窗毛玻璃 (A) · 深色暗调微光 (C) · 零通知零浮窗",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
            }
        }

        // 1. A+C Theme & Live Weather Studio
        item(key = "settings_weather") {
            AdaptiveSurfaceCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "动态天气与 A+C 昼夜外观",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "当前：${state.weather.cityName} · ${state.weather.condition.labelZh} ${state.weather.temperatureC}°C" +
                                when {
                                    !state.networkWeatherEnabled -> "（已关闭联网）"
                                    state.weather.fromDeviceLocation && state.weather.isLiveFromNetwork -> "（定位实况）"
                                    state.weather.isLiveFromNetwork -> "（手动城市实况）"
                                    else -> "（离线状态）"
                                },
                            fontSize = 12.sp,
                            color = palette.textSecondary,
                        )
                    }
                    Row {
                        TextButton(onClick = { showCityDialog = true }) { Text("换城市") }
                        IconButton(
                            onClick = onRefreshWeather,
                            enabled = !state.isRefreshingWeather && state.networkWeatherEnabled,
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "刷新天气", tint = palette.textPrimary)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "允许联网拉取城市天气", fontSize = 13.sp, color = palette.textPrimary)
                        Text(
                            text = "仅向 Open-Meteo 发送约 1 公里精度坐标或搜索词；账本永不联网",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    }
                    Switch(checked = state.networkWeatherEnabled, onCheckedChange = onSetNetworkWeatherEnabled)
                }

                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    WeatherLocationMode.entries.forEach { locMode ->
                        FilterChip(
                            selected = state.weatherLocationMode == locMode,
                            onClick = { onSelectWeatherLocationMode(locMode) },
                            label = { Text(locMode.labelZh, fontSize = 11.sp) },
                        )
                    }
                }

                if (state.networkWeatherEnabled && state.weatherLocationMode == WeatherLocationMode.DEVICE_LOCATION && !state.hasLocationPermission) {
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("授权定位获取当前天气（仅粗略城市级）", fontSize = 12.sp)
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
                        RadioButton(selected = state.themeMode == mode, onClick = { onSelectThemeMode(mode) })
                        Column {
                            Text(text = mode.labelZh, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                            Text(text = mode.subtitleZh, fontSize = 11.sp, color = palette.textMuted)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(text = "一键试看实时天气背景动画", fontSize = 12.sp, color = palette.textSecondary)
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

        // 1.5 Switchable OC Launcher Icon Picker (3 options)
        item(key = "settings_icons") {
            AdaptiveSurfaceCard {
                Text(
                    text = "桌面图标切换（3 款 OC）",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "点选即可实时更换桌面图标，返回桌面稍候 1–2 秒生效。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppIconOption.entries.forEach { option ->
                        val isSelected = activeIcon == option
                        val shape = RoundedCornerShape(18.dp)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .clickable {
                                    if (activeIcon != option) {
                                        AppIconManager.switchIcon(context, option)
                                        activeIcon = option
                                        Toast.makeText(
                                            context,
                                            "已切换为「${option.labelZh}」图标，返回桌面稍候 1–2 秒刷新",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                                .border(
                                    border = if (isSelected) BorderStroke(2.dp, palette.accent) else BorderStroke(0.8.dp, palette.cardBorder),
                                    shape = shape,
                                )
                                .background(if (isSelected) palette.accent.copy(alpha = 0.12f) else palette.cardSecondaryFill)
                                .padding(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Image(
                                painter = painterResource(id = option.previewRes),
                                contentDescription = option.labelZh,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(14.dp)),
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = option.labelZh,
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) palette.accent else palette.textPrimary,
                            )
                            Text(
                                text = if (isSelected) "${option.subtitleZh} · 当前" else option.subtitleZh,
                                fontSize = 10.sp,
                                color = palette.textMuted,
                            )
                        }
                    }
                }
            }
        }

        // 2. vivo OriginOS Keep-Alive Wizard (honest live connection state + safe Intent launch, A21)
        item(key = "settings_vivo") {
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
                    text = "当前设备：${h.deviceManufacturer} · 无需开启任何 App 通知或悬浮窗权限。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )

                Spacer(modifier = Modifier.height(12.dp))
                val a11yLabel = when {
                    h.isAccessibilityEnabled && h.isAccessibilityConnected -> "运行中"
                    h.isAccessibilityEnabled -> "已开待连接"
                    else -> "去开启"
                }
                PermissionCheckRow(
                    title = "1. 无障碍服务（抓微信/支付宝/京东/美团/抖音）",
                    subtitle = if (h.isAccessibilityEnabled && !h.isAccessibilityConnected) {
                        "开关已启用但服务尚未连接，请在系统无障碍页关闭后重新打开"
                    } else {
                        "仅监听上述 5 类 App 的实时支付成功页，严格拦截历史账单页"
                    },
                    granted = h.isAccessibilityEnabled && h.isAccessibilityConnected,
                    actionLabel = a11yLabel,
                    onAction = {
                        if (!VivoSystemHelper.openAccessibilitySettings(context)) {
                            Toast.makeText(context, "请手动前往：系统设置 → 快捷与辅助 → 无障碍", Toast.LENGTH_LONG).show()
                        }
                    },
                )
                Spacer(modifier = Modifier.height(10.dp))
                PermissionCheckRow(
                    title = "2. 短信读取权限（仅解析境外银行动账）",
                    subtitle = "验证码/广告/国内营销短信会被引擎立即丢弃，不留原短信",
                    granted = h.isSmsGranted,
                    actionLabel = if (h.isSmsGranted) "已授权" else "授权",
                    onAction = { smsPermissionLauncher.launch(Manifest.permission.RECEIVE_SMS) },
                )
                Spacer(modifier = Modifier.height(10.dp))
                PermissionCheckRow(
                    title = "3. 系统电池优化白名单（Android 层）",
                    subtitle = "仅代表系统电池白名单；vivo 自启动与“允许后台高耗电”需在应用详情页手动开启",
                    granted = h.isIgnoringBatteryOpt,
                    actionLabel = if (h.isIgnoringBatteryOpt) "已加白" else "去设置",
                    onAction = {
                        if (!VivoSystemHelper.openAppDetailsSettings(context)) {
                            Toast.makeText(context, "请手动前往：系统设置 → 应用 → 静记 → 耗电管理", Toast.LENGTH_LONG).show()
                        }
                    },
                )

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = {
                        if (!VivoSystemHelper.openBatteryOptimizationSettings(context)) {
                            Toast.makeText(context, "请手动前往：系统设置 → 电池 → 后台耗电管理", Toast.LENGTH_LONG).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("打开系统电池优化白名单", fontSize = 12.sp)
                }
            }
        }

        // 3. Monthly Budget & Fixed Expenses (virtualized items)
        item(key = "settings_budget_header") {
            AdaptiveSurfaceCard(secondary = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${state.selectedMonth} 月预算与固定开销预留",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = state.monthlyBudgetCnyFen?.let {
                                "月总预算：${formatCnyFen(it)}（固定项实付后自动解除预留）"
                            } ?: "暂未设置本月预算",
                            fontSize = 12.sp,
                            color = palette.textMuted,
                        )
                    }
                    TextButton(onClick = { showBudgetDialog = true }) { Text("设置") }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = { showAddFixedDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("+ 添加固定月付项（房租 / 宽带 / 话费）", fontSize = 12.sp)
                }
            }
        }

        items(items = state.fixedExpenses, key = { "fixed_${it.id}" }) { item ->
            AdaptiveSurfaceCard(secondary = true, cornerRadius = 16.dp, contentPadding = 12.dp) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = item.title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.textPrimary)
                        Text(
                            text = "${formatCnyFen(item.amountCnyFen)} · 每月 ${item.dueDayOfMonth} 日",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    }
                    Switch(checked = item.enabled, onCheckedChange = { onToggleFixedExpense(item) })
                    IconButton(onClick = { onDeleteFixedExpense(item.id) }) {
                        Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = palette.textMuted)
                    }
                }
            }
        }

        // 4. Local Data Sovereignty & Backup/Restore (A05, A07, A17)
        item(key = "settings_backup") {
            AdaptiveSurfaceCard(secondary = true) {
                Text(
                    text = "纯本地全量备份与恢复",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "备份为本地明文 JSON（恢复上限 32 MiB，恢复前自动保存一份本地快照）。若保存到云盘目录，外部文档应用可能会同步该明文文件。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { backupExportLauncher.launch("silent-ledger-backup.json") },
                        enabled = !state.isBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (state.isBusy) "处理中..." else "导出备份", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { backupImportLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        enabled = !state.isBusy,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("从备份恢复", fontSize = 12.sp)
                    }
                }
                if (state.canSeedSampleData) {
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = { showSeedConfirm = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("仅空账本可用：写入体验测试样例", fontSize = 11.sp)
                    }
                }
            }
        }

        // 5. Privacy-Strict Opt-in RAM-only Capture Diagnostics (A11)
        item(key = "settings_diag") {
            AdaptiveSurfaceCard(secondary = true) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "真机抓单诊断（仅存内存，默认关闭）",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "仅临时记录最近 15 次允许列表应用、节点数、阶段、固定原因与白名单标题（绝不含窗口类名、金额、商户或任何屏幕原文），关闭即清空。",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    }
                    Switch(
                        checked = diagState.enabled,
                        onCheckedChange = { CaptureDiagnostics.setEnabled(it) },
                    )
                }

                if (diagState.enabled) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("SilentLedger诊断", CaptureDiagnostics.formatShareableSummary()))
                                Toast.makeText(context, "已复制脱敏诊断摘要", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("复制脱敏诊断", fontSize = 12.sp) }
                        OutlinedButton(onClick = { CaptureDiagnostics.clear() }) { Text("清空", fontSize = 12.sp) }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    if (diagState.entries.isEmpty()) {
                        Text(
                            text = "暂无诊断记录。请保持开关开启，去微信/支付宝/美团完成一次小额支付后回来查看。",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    } else {
                        diagState.entries.take(10).forEach { entry ->
                            val writeInfo = entry.writeResult?.let { " · 写入:$it" }.orEmpty()
                            Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                Text(
                                    text = "${entry.appLabel} · ${entry.nodeCount}节点 · ${entry.stage}$writeInfo",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "原因：${entry.reason} · 标题：${entry.heading}",
                                    fontSize = 10.sp,
                                    color = palette.textMuted,
                                )
                            }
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

    // A06: Exact Money parsing for monthly budget, preserving existing fen
    if (showBudgetDialog) {
        var budgetText by remember {
            mutableStateOf(state.monthlyBudgetCnyFen?.let { LedgerViewModel.formatFenPlain(it) }.orEmpty())
        }
        var budgetError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showBudgetDialog = false },
            title = { Text("设置 ${state.selectedMonth} 月总预算（元）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = budgetText,
                        onValueChange = {
                            budgetText = it
                            budgetError = null
                        },
                        isError = budgetError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        label = { Text("支持两位小数，留空则清除预算") },
                    )
                    if (budgetError != null) {
                        Text(text = budgetError.orEmpty(), fontSize = 11.sp, color = palette.warning)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = budgetText.trim()
                    if (trimmed.isEmpty()) {
                        onUpdateBudget(null)
                        showBudgetDialog = false
                    } else {
                        val money = LedgerViewModel.parseMoneyStrict(trimmed, CurrencyCode.CNY)
                        if (money == null) {
                            budgetError = "请输入有效的非负金额（最多 2 位小数）"
                        } else {
                            onUpdateBudget(money.amountMinor)
                            showBudgetDialog = false
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showBudgetDialog = false }) { Text("取消") }
            },
        )
    }

    // A06: Exact Money parsing for fixed expenses (never Double*100 truncation!) + dueDay 1..31
    if (showAddFixedDialog) {
        var title by remember { mutableStateOf("") }
        var amountText by remember { mutableStateOf("") }
        var dueDayText by remember { mutableStateOf("28") }
        var keyword by remember { mutableStateOf("") }
        var formError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showAddFixedDialog = false },
            title = { Text("添加固定开销预留") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it; formError = null }, label = { Text("名称（如房租/话费）") }, singleLine = true)
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { amountText = it; formError = null },
                        label = { Text("金额（元，如 19.99）") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = dueDayText,
                        onValueChange = { dueDayText = it.filter { ch -> ch.isDigit() }; formError = null },
                        label = { Text("每月扣款日 (1-31)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        label = { Text("实付匹配商户词（可选，付完自动解冻）") },
                        singleLine = true,
                    )
                    if (formError != null) {
                        Text(text = formError.orEmpty(), fontSize = 11.sp, color = palette.warning)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val money = LedgerViewModel.parseMoneyStrict(amountText, CurrencyCode.CNY)
                    val dueDay = dueDayText.toIntOrNull()
                    when {
                        title.isBlank() -> formError = "请输入固定项名称"
                        money == null || money.amountMinor <= 0L -> formError = "请输入有效正数金额（最多 2 位小数）"
                        dueDay == null || dueDay !in 1..31 -> formError = "扣款日请输入 1 至 31"
                        else -> {
                            onAddFixedExpense(title, money.amountMinor, dueDay, keyword)
                            showAddFixedDialog = false
                        }
                    }
                }) { Text("添加") }
            },
            dismissButton = {
                TextButton(onClick = { showAddFixedDialog = false }) { Text("取消") }
            },
        )
    }

    if (showSeedConfirm) {
        AlertDialog(
            onDismissRequest = { showSeedConfirm = false },
            title = { Text("写入体验样例？") },
            text = { Text("仅在空账本时允许写入演示数据，用于快速预览图表、外币折算与隔离区效果。") },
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

    val preview = pendingRestorePreview
    if (preview != null) {
        val sizeText = if (preview.sizeBytes > 0L) "（约 ${preview.sizeBytes / 1024} KB）" else ""
        AlertDialog(
            onDismissRequest = { pendingRestorePreview = null },
            title = { Text("确认从备份恢复？") },
            text = {
                Text("文件：${preview.fileName}$sizeText\n\n恢复将在单个事务中原子替换全部本地账本、规则与预算。恢复前系统会自动保留一份当前账本的本地安全快照。")
            },
            confirmButton = {
                TextButton(onClick = {
                    onRestoreBackupUri(preview.uri)
                    pendingRestorePreview = null
                }) { Text("确认替换恢复") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestorePreview = null }) { Text("取消") }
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
        title = { Text("选择天气城市（也可使用自动定位）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索城市名，如 南通 / 杭州 / 东京") },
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
