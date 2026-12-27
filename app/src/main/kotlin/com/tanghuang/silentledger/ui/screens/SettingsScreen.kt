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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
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
import com.tanghuang.silentledger.core.model.FixedExpenseItem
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: SilentLedgerUiState,
    onSelectThemeMode: (VisualThemeMode) -> Unit,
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
    onExportJson: suspend () -> String,
    onImportJson: (String) -> Unit,
    bottomPadding: PaddingValues,
) {
    val palette = LocalSilentPalette.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var showCityDialog by remember { mutableStateOf(false) }
    var showBudgetDialog by remember { mutableStateOf(false) }
    var showAddFixedDialog by remember { mutableStateOf(false) }
    var pendingRestoreJson by remember { mutableStateOf<String?>(null) }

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

    val diagEnabled by CaptureDiagnostics.enabled.collectAsState()
    val diagEntries by CaptureDiagnostics.entries.collectAsState()
    var activeIcon by remember { mutableStateOf(AppIconManager.currentIcon(context)) }

    val backupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                runCatching {
                    val jsonText = onExportJson()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(jsonText.toByteArray(Charsets.UTF_8))
                        }
                    }
                }
            }
        }
    }

    val backupImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            coroutineScope.launch {
                val content = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    }.getOrNull()
                }
                if (!content.isNullOrBlank()) {
                    pendingRestoreJson = content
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
                                    state.weather.fromDeviceLocation && state.weather.isLiveFromNetwork -> "（定位实况）"
                                    state.weather.isLiveFromNetwork -> "（手动城市实况）"
                                    else -> "（离线兜底）"
                                },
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
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    WeatherLocationMode.entries.forEach { locMode ->
                        FilterChip(
                            selected = state.weatherLocationMode == locMode,
                            onClick = { onSelectWeatherLocationMode(locMode) },
                            label = { Text(locMode.labelZh, fontSize = 11.sp) },
                        )
                    }
                }

                if (state.weatherLocationMode == WeatherLocationMode.DEVICE_LOCATION && !state.hasLocationPermission) {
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

        // 1.5 Switchable OC Launcher Icon Picker (3 options via activity-alias)
        item {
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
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
                                    border = if (isSelected) {
                                        BorderStroke(2.dp, palette.accent)
                                    } else {
                                        BorderStroke(0.8.dp, palette.cardBorder)
                                    },
                                    shape = shape,
                                )
                                .background(
                                    if (isSelected) palette.accent.copy(alpha = 0.12f) else palette.cardSecondaryFill,
                                )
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
                    title = "1. 无障碍服务（抓微信/支付宝/京东/美团/抖音支付页）",
                    subtitle = "仅监听上述 5 类 App 的实时支付成功页，严格拦截历史账单页，绝不读聊天内容",
                    granted = h.isAccessibilityEnabled,
                    actionLabel = if (h.isAccessibilityEnabled) "已开启" else "去开启",
                    onAction = { VivoSystemHelper.openAccessibilitySettings(context) },
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = palette.divider)
                PermissionCheckRow(
                    title = "2. 短信读取权限（仅解析境外银行动账）",
                    subtitle = "验证码/广告/国内营销短信会被引擎立即丢弃，不留原短信",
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
                    TextButton(onClick = { showBudgetDialog = true }) {
                        Text("设置")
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
                        Switch(checked = item.enabled, onCheckedChange = { onToggleFixedExpense(item) })
                        IconButton(onClick = { onDeleteFixedExpense(item.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = palette.textMuted)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = { showAddFixedDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("+ 添加固定月付项（房租 / 宽带 / 话费）", fontSize = 12.sp)
                }
            }
        }

        // 4. Local Data Sovereignty & Full Backup/Restore
        item {
            AdaptiveSurfaceCard(secondary = true) {
                Text(
                    text = "纯本地全量备份与恢复",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "备份为本地明文 JSON，含账单、多来源凭证、规则、预算与复核记忆；记账数据永不上传云端。",
                    fontSize = 12.sp,
                    color = palette.textMuted,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { backupExportLauncher.launch("silent-ledger-backup.json") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("导出备份", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = { backupImportLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("从备份恢复", fontSize = 12.sp)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = onSeedSampleData, modifier = Modifier.fillMaxWidth()) {
                    Text("写入体验测试样例（测试图表 / 双来源合并 / 外币 / 退款冲减）", fontSize = 11.sp)
                }
            }
        }

        // 5. Opt-in RAM-only Capture Diagnostics (default OFF)
        item {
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
                            text = "开启后临时记录最近 15 次解析原因与白名单标题（不含金额、商户或任何屏幕原文），不落盘不联网；关闭即清空。",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    }
                    Switch(
                        checked = diagEnabled,
                        onCheckedChange = { CaptureDiagnostics.setEnabled(it) },
                    )
                }

                if (diagEnabled) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("SilentLedger诊断", CaptureDiagnostics.formatShareableSummary()))
                                Toast.makeText(context, "已复制脱敏诊断摘要", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("复制脱敏诊断", fontSize = 12.sp)
                        }
                        OutlinedButton(onClick = { CaptureDiagnostics.clear() }) {
                            Text("清空", fontSize = 12.sp)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    if (diagEntries.isEmpty()) {
                        Text(
                            text = "暂无诊断记录。请保持开关开启，去微信/支付宝/美团完成一次小额支付后回来查看。",
                            fontSize = 11.sp,
                            color = palette.textMuted,
                        )
                    } else {
                        diagEntries.take(8).forEachIndexed { idx, entry ->
                            if (idx > 0) HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = palette.divider)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "${entry.appLabel} (${entry.windowClass}) · ${entry.nodeCount}节点 · ${entry.stage}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "原因：${entry.reason} · 标题：${entry.heading}",
                                    fontSize = 10.sp,
                                    color = palette.textMuted,
                                    maxLines = 2,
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

    if (showBudgetDialog) {
        var budgetYuan by remember { mutableStateOf(((state.monthlyBudgetCnyFen ?: 450_000L) / 100L).toString()) }
        AlertDialog(
            onDismissRequest = { showBudgetDialog = false },
            title = { Text("设置 ${state.selectedMonth} 月总预算（元）") },
            text = {
                OutlinedTextField(
                    value = budgetYuan,
                    onValueChange = { budgetYuan = it.filter { ch -> ch.isDigit() } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    label = { Text("留空则清除预算，例如 4500") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val yuan = budgetYuan.toLongOrNull()
                    onUpdateBudget(yuan?.let { it * 100L })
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

    val restoreCandidate = pendingRestoreJson
    if (restoreCandidate != null) {
        AlertDialog(
            onDismissRequest = { pendingRestoreJson = null },
            title = { Text("确认从备份恢复？") },
            text = { Text("恢复备份将在单个事务中原子替换当前全部本地账本、规则与预算数据。建议先导出当前备份再继续。") },
            confirmButton = {
                TextButton(onClick = {
                    onImportJson(restoreCandidate)
                    pendingRestoreJson = null
                }) { Text("确认替换恢复") }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreJson = null }) { Text("取消") }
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
