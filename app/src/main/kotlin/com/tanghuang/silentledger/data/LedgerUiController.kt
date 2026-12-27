package com.tanghuang.silentledger.data

import android.content.Context
import com.tanghuang.silentledger.core.database.IngestOutcome
import com.tanghuang.silentledger.core.database.LedgerRepository
import com.tanghuang.silentledger.core.engine.CompositeBillStatementParser
import com.tanghuang.silentledger.core.engine.DefaultCategoryRuleEngine
import com.tanghuang.silentledger.core.engine.LedgerAnalyticsEngine
import com.tanghuang.silentledger.core.engine.MonthlyDashboardMetrics
import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.IgnoreRule
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.SourceType
import com.tanghuang.silentledger.util.VivoHealthStatus
import com.tanghuang.silentledger.util.VivoSystemHelper
import com.tanghuang.silentledger.weather.CityOption
import com.tanghuang.silentledger.weather.VisualThemeMode
import com.tanghuang.silentledger.weather.WeatherCondition
import com.tanghuang.silentledger.weather.WeatherLocationMode
import com.tanghuang.silentledger.weather.WeatherRepository
import com.tanghuang.silentledger.weather.WeatherSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.YearMonth
import java.util.Calendar
import java.util.UUID

data class StatementImportSummary(
    val fileName: String,
    val insertedActiveCount: Int,
    val insertedIgnoredCount: Int,
    val attachedCount: Int,
    val queuedDuplicateCount: Int,
    val skippedDuplicateCount: Int,
    val skippedRows: Int,
    val warnings: List<String>,
)

data class SilentLedgerUiState(
    val selectedYear: Int,
    val selectedMonth: Int,
    val monthlyBudgetCnyFen: Long? = null,
    val entries: List<LedgerEntry> = emptyList(),
    val ignoredEntries: List<LedgerEntry> = emptyList(),
    val ignoreRules: List<IgnoreRule> = listOf(IgnoreRule.zero),
    val pendingDuplicates: List<DuplicateCandidate> = emptyList(),
    val rules: List<CategoryRule> = emptyList(),
    val fixedExpenses: List<FixedExpenseItem> = emptyList(),
    val metrics: MonthlyDashboardMetrics,
    val weather: WeatherSnapshot,
    val weatherLocationMode: WeatherLocationMode,
    val hasLocationPermission: Boolean,
    val selectedCity: CityOption,
    val themeMode: VisualThemeMode,
    val previewWeatherOverride: WeatherCondition? = null,
    val isRefreshingWeather: Boolean = false,
    val vivoHealth: VivoHealthStatus,
    val lastStatementImport: StatementImportSummary? = null,
    val isBusy: Boolean = false,
    val statusBannerMessage: String? = null,
) {
    val effectiveWeatherCondition: WeatherCondition
        get() = previewWeatherOverride ?: weather.condition
}

private data class LocalPrefsState(
    val weather: WeatherSnapshot,
    val weatherLocationMode: WeatherLocationMode,
    val hasLocationPermission: Boolean,
    val selectedCity: CityOption,
    val themeMode: VisualThemeMode,
    val previewWeatherOverride: WeatherCondition? = null,
    val isRefreshingWeather: Boolean = false,
    val vivoHealth: VivoHealthStatus,
    val lastStatementImport: StatementImportSummary? = null,
    val isBusy: Boolean = false,
    val statusBannerMessage: String? = null,
)

private data class LedgerSnapshotBundle(
    val period: YearMonth,
    val entries: List<LedgerEntry>,
    val ignoredEntries: List<LedgerEntry>,
    val ignoreRules: List<IgnoreRule>,
    val pendingDuplicates: List<DuplicateCandidate>,
    val rules: List<CategoryRule>,
    val fixedExpenses: List<FixedExpenseItem>,
    val budget: Long?,
    val metrics: MonthlyDashboardMetrics,
)

@OptIn(ExperimentalCoroutinesApi::class)
class LedgerUiController(
    private val appContext: Context,
    private val repository: LedgerRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val weatherRepo = WeatherRepository(appContext)
    private val analyticsEngine = LedgerAnalyticsEngine()
    private val statementParser = CompositeBillStatementParser()
    private val ruleEngine = DefaultCategoryRuleEngine()

    private val initialPeriod: YearMonth = YearMonth.now()
    private val selectedPeriod = MutableStateFlow(initialPeriod)

    private val localPrefs = MutableStateFlow(
        LocalPrefsState(
            weather = weatherRepo.loadCachedSnapshot(),
            weatherLocationMode = weatherRepo.loadLocationMode(),
            hasLocationPermission = weatherRepo.hasLocationPermission(),
            selectedCity = weatherRepo.loadSelectedCity(),
            themeMode = weatherRepo.loadThemeMode(),
            vivoHealth = VivoSystemHelper.inspectStatus(appContext),
        ),
    )

    private val _uiState = MutableStateFlow(
        SilentLedgerUiState(
            selectedYear = initialPeriod.year,
            selectedMonth = initialPeriod.monthValue,
            metrics = analyticsEngine.monthly(emptyList(), initialPeriod.year, initialPeriod.monthValue),
            weather = localPrefs.value.weather,
            weatherLocationMode = localPrefs.value.weatherLocationMode,
            hasLocationPermission = localPrefs.value.hasLocationPermission,
            selectedCity = localPrefs.value.selectedCity,
            themeMode = localPrefs.value.themeMode,
            vivoHealth = localPrefs.value.vivoHealth,
        ),
    )
    val uiState: StateFlow<SilentLedgerUiState> = _uiState.asStateFlow()

    init {
        val budgetFlow: Flow<Long?> = selectedPeriod.flatMapLatest { period ->
            repository.observeMonthlyBudget(period.year, period.monthValue)
        }

        val primaryFlow = combine(
            selectedPeriod,
            repository.observeActiveEntries(),
            repository.observePendingDuplicates(),
            repository.observeCategoryRules(),
            repository.observeFixedExpenses(),
        ) { period, entries, pending, rules, fixed ->
            Quint(period, entries, pending, rules, fixed)
        }

        val quarantineFlow = combine(
            repository.observeIgnoredEntries(),
            repository.observeIgnoreRules(),
            budgetFlow,
        ) { ignoredEntries, ignoreRules, budget ->
            Triple(ignoredEntries, ignoreRules, budget)
        }

        val dbBundleFlow: Flow<LedgerSnapshotBundle> = combine(primaryFlow, quarantineFlow) { q, qr ->
            val metrics = analyticsEngine.monthly(
                entries = q.entries,
                year = q.period.year,
                month = q.period.monthValue,
                monthlyBudgetCnyFen = qr.third,
                fixedExpenses = q.fixed,
                pendingDuplicateCount = q.pending.size,
            )
            LedgerSnapshotBundle(
                period = q.period,
                entries = q.entries,
                ignoredEntries = qr.first,
                ignoreRules = qr.second,
                pendingDuplicates = q.pending,
                rules = q.rules,
                fixedExpenses = q.fixed,
                budget = qr.third,
                metrics = metrics,
            )
        }.flowOn(Dispatchers.Default)

        scope.launch {
            combine(dbBundleFlow, localPrefs) { db, prefs ->
                SilentLedgerUiState(
                    selectedYear = db.period.year,
                    selectedMonth = db.period.monthValue,
                    monthlyBudgetCnyFen = db.budget,
                    entries = db.entries,
                    ignoredEntries = db.ignoredEntries,
                    ignoreRules = db.ignoreRules,
                    pendingDuplicates = db.pendingDuplicates,
                    rules = db.rules,
                    fixedExpenses = db.fixedExpenses,
                    metrics = db.metrics,
                    weather = prefs.weather,
                    weatherLocationMode = prefs.weatherLocationMode,
                    hasLocationPermission = prefs.hasLocationPermission,
                    selectedCity = prefs.selectedCity,
                    themeMode = prefs.themeMode,
                    previewWeatherOverride = prefs.previewWeatherOverride,
                    isRefreshingWeather = prefs.isRefreshingWeather,
                    vivoHealth = prefs.vivoHealth,
                    lastStatementImport = prefs.lastStatementImport,
                    isBusy = prefs.isBusy,
                    statusBannerMessage = prefs.statusBannerMessage,
                )
            }.collect { combined ->
                _uiState.value = combined
            }
        }

        refreshWeather(force = false)
    }

    fun observeSourcesForEntry(entryId: String): Flow<List<EntrySource>> =
        repository.observeSourcesForEntry(entryId)

    fun refreshVivoHealth() {
        localPrefs.update {
            it.copy(
                vivoHealth = VivoSystemHelper.inspectStatus(appContext),
                hasLocationPermission = weatherRepo.hasLocationPermission(),
            )
        }
    }

    fun setWeatherLocationMode(mode: WeatherLocationMode) {
        weatherRepo.saveLocationMode(mode)
        localPrefs.update {
            it.copy(
                weatherLocationMode = mode,
                hasLocationPermission = weatherRepo.hasLocationPermission(),
                previewWeatherOverride = null,
            )
        }
        refreshWeather(force = true)
    }

    fun onLocationPermissionUpdated() {
        val granted = weatherRepo.hasLocationPermission()
        localPrefs.update { it.copy(hasLocationPermission = granted) }
        if (granted) {
            weatherRepo.saveLocationMode(WeatherLocationMode.DEVICE_LOCATION)
            localPrefs.update { it.copy(weatherLocationMode = WeatherLocationMode.DEVICE_LOCATION) }
            refreshWeather(force = true)
        }
    }

    fun refreshWeather(force: Boolean = true) {
        scope.launch {
            localPrefs.update { it.copy(isRefreshingWeather = true) }
            val updated = weatherRepo.refreshWeather(
                locationMode = localPrefs.value.weatherLocationMode,
                manualCity = localPrefs.value.selectedCity,
                force = force,
            )
            localPrefs.update {
                it.copy(
                    weather = updated,
                    hasLocationPermission = weatherRepo.hasLocationPermission(),
                    isRefreshingWeather = false,
                    previewWeatherOverride = null,
                    statusBannerMessage = if (force && updated.isLiveFromNetwork) {
                        val sourceLabel = if (updated.fromDeviceLocation) "定位实况" else "实况"
                        "已更新 ${updated.cityName} $sourceLabel：${updated.condition.labelZh} ${updated.temperatureC}°C"
                    } else {
                        it.statusBannerMessage
                    },
                )
            }
        }
    }

    fun selectCity(city: CityOption) {
        weatherRepo.saveSelectedCity(city)
        weatherRepo.saveLocationMode(WeatherLocationMode.MANUAL_CITY)
        localPrefs.update {
            it.copy(
                selectedCity = city,
                weatherLocationMode = WeatherLocationMode.MANUAL_CITY,
                previewWeatherOverride = null,
            )
        }
        refreshWeather(force = true)
    }

    suspend fun searchCities(query: String): List<CityOption> = weatherRepo.searchCity(query)

    fun setThemeMode(mode: VisualThemeMode) {
        weatherRepo.saveThemeMode(mode)
        localPrefs.update { it.copy(themeMode = mode) }
    }

    fun setPreviewWeather(condition: WeatherCondition?) {
        localPrefs.update { it.copy(previewWeatherOverride = condition) }
    }

    fun shiftMonth(delta: Int) {
        selectedPeriod.update { it.plusMonths(delta.toLong()) }
    }

    fun updateMonthlyBudget(newBudgetCnyFen: Long?) {
        val period = selectedPeriod.value
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.setMonthlyBudget(period.year, period.monthValue, newBudgetCnyFen)
                }
            }.onSuccess {
                showBanner(if (newBudgetCnyFen == null) "已清除本月预算" else "已更新 ${period.monthValue} 月预算")
            }.onFailure { e ->
                showBanner("保存预算失败：${e.message}")
            }
        }
    }

    fun addFixedExpense(title: String, amountCnyFen: Long, dueDay: Int, keyword: String?) {
        if (title.isBlank() || amountCnyFen <= 0L) return
        val item = FixedExpenseItem(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            amountCnyFen = amountCnyFen,
            dueDayOfMonth = dueDay.coerceIn(1, 28),
            categoryId = "home",
            matchMerchantKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.saveFixedExpense(item) }
            }.onSuccess {
                showBanner("已添加固定开销「${item.title}」")
            }.onFailure { e ->
                showBanner("保存固定项失败：${e.message}")
            }
        }
    }

    fun toggleFixedExpense(item: FixedExpenseItem) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.saveFixedExpense(item.copy(enabled = !item.enabled))
                }
            }
        }
    }

    fun deleteFixedExpense(id: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deleteFixedExpense(id) }
            }.onSuccess { showBanner("已删除固定开销项") }
        }
    }

    suspend fun previewRuleForEntry(entry: LedgerEntry, targetCategoryId: String): Int =
        withContext(Dispatchers.IO) {
            runCatching {
                val draftRule = ruleEngine.fromEntry(entry.copy(categoryId = targetCategoryId))
                repository.previewRule(draftRule)
            }.getOrDefault(0)
        }

    fun updateEntryCategory(
        entry: LedgerEntry,
        newCategoryId: String,
        rememberMerchantRule: Boolean,
        applyToHistory: Boolean = false,
    ) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.updateEntryCategory(entry.id, newCategoryId, createRulePattern = null)
                    if (rememberMerchantRule && entry.merchant.isNotBlank()) {
                        val rule = ruleEngine.fromEntry(entry.copy(categoryId = newCategoryId))
                        repository.saveCategoryRule(rule)
                        if (applyToHistory) {
                            repository.applyRuleToHistory(rule)
                        } else {
                            0
                        }
                    } else {
                        0
                    }
                }
            }.onSuccess { appliedHistoryCount ->
                val msg = when {
                    rememberMerchantRule && applyToHistory -> "已更新分类并生成规则，同步归类 $appliedHistoryCount 笔历史记录"
                    rememberMerchantRule -> "已更新分类，以后「${entry.merchant}」将自动归类"
                    else -> "已更新分类"
                }
                showBanner(msg)
            }.onFailure { e ->
                showBanner("更新分类失败：${e.message}")
            }
        }
    }

    fun linkRefundToExpense(refundId: String, originalExpenseId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.linkRefundToExpense(refundId, originalExpenseId)
                }
            }.onSuccess {
                showBanner("已关联原消费并自动冲减净支出")
            }.onFailure { e ->
                showBanner("退款关联失败：${e.message}")
            }
        }
    }

    fun addManualEntry(
        merchant: String,
        amountRaw: String,
        currency: CurrencyCode,
        categoryId: String,
        type: EntryType,
        accountName: String,
        note: String,
    ) {
        val money = runCatching { Money.fromDecimalString(amountRaw, currency) }.getOrNull()
        if (money == null || money.amountMinor <= 0L) {
            showBanner("请输入有效的正数金额")
            return
        }
        val now = System.currentTimeMillis()
        val fp = "manual:${UUID.randomUUID()}"
        val draft = ParsedTransactionDraft(
            type = type,
            originalAmountMinor = money.amountMinor,
            currency = currency,
            merchant = merchant.trim().ifBlank { "手动记账" },
            paymentChannel = accountName.trim().ifBlank { "微信零钱" },
            occurredAtEpochMs = now,
            sourceType = SourceType.MANUAL,
            fingerprint = fp,
            note = note.trim(),
        )
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val outcome = repository.ingestDraft(draft)
                    if (outcome is IngestOutcome.Inserted && !outcome.ignored) {
                        repository.updateEntryCategory(outcome.entryId, categoryId)
                    }
                    outcome
                }
            }.onSuccess { outcome ->
                val msg = if (outcome is IngestOutcome.Inserted && outcome.ignored) {
                    "该笔触发隔离规则，已放入隔离区"
                } else {
                    "已记录 ${draft.merchant}"
                }
                showBanner(msg)
            }.onFailure { e ->
                showBanner("保存失败：${e.message}")
            }
        }
    }

    fun softDeleteEntry(entryId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.softDeleteEntry(entryId) }
            }.onSuccess {
                showBanner("已软删除该账单")
            }.onFailure { e ->
                showBanner(e.message ?: "无法删除该账单")
            }
        }
    }

    fun mergeDuplicateCandidate(candidateId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.mergeDuplicate(candidateId) }
            }.onSuccess {
                showBanner("已合并为同一笔消费并保留双来源凭证")
            }.onFailure { e ->
                showBanner("合并失败：${e.message}")
            }
        }
    }

    fun keepBothDuplicateCandidate(candidateId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.keepBothDuplicate(candidateId) }
            }.onSuccess {
                showBanner("已保留两笔消费，并记住配对避免重复打扰")
            }.onFailure { e ->
                showBanner("操作失败：${e.message}")
            }
        }
    }

    fun deferDuplicateCandidate(candidateId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deferDuplicate(candidateId) }
            }.onSuccess {
                showBanner("已延后处理，保留在待核对列表")
            }
        }
    }

    fun toggleRule(rule: CategoryRule) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.saveCategoryRule(rule.copy(enabled = !rule.enabled)) }
            }.onFailure { e -> showBanner("更新规则失败：${e.message}") }
        }
    }

    fun applyRuleToHistory(rule: CategoryRule) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.applyRuleToHistory(rule) }
            }.onSuccess { count ->
                showBanner("已按规则回溯更新 $count 笔历史账单")
            }.onFailure { e ->
                showBanner("回溯失败：${e.message}")
            }
        }
    }

    fun deleteRule(ruleId: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deleteCategoryRule(ruleId) }
            }.onSuccess { showBanner("已删除规则") }
        }
    }

    fun toggleIgnoreRule(rule: IgnoreRule) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.saveIgnoreRule(rule.copy(enabled = !rule.enabled)) }
            }.onSuccess {
                val label = if (rule.id == IgnoreRule.ZERO_ID) "全局零元自动隔离" else "隔离规则「${rule.merchantKeyword}」"
                showBanner(if (!rule.enabled) "已开启 $label" else "已暂停 $label")
            }.onFailure { e ->
                showBanner("更新隔离规则失败：${e.message}")
            }
        }
    }

    fun addIgnoreRule(merchantKeyword: String, paymentChannelContains: String?, onlyZeroAmount: Boolean) {
        val trimmed = merchantKeyword.trim()
        if (trimmed.isEmpty()) {
            showBanner("请输入要隔离的商户关键词")
            return
        }
        val rule = IgnoreRule(
            id = UUID.randomUUID().toString(),
            merchantKeyword = trimmed,
            paymentChannelContains = paymentChannelContains?.trim()?.takeIf { it.isNotEmpty() },
            onlyZeroAmount = onlyZeroAmount,
            enabled = true,
        )
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.saveIgnoreRule(rule) }
            }.onSuccess {
                showBanner("已添加隔离规则「$trimmed」（对后续新消费生效）")
            }.onFailure { e ->
                showBanner("添加隔离规则失败：${e.message}")
            }
        }
    }

    fun deleteIgnoreRule(id: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deleteIgnoreRule(id) }
            }.onSuccess { showBanner("已删除隔离规则") }
        }
    }

    fun restoreIgnoredEntry(entry: LedgerEntry) {
        val targetType = entry.originalType?.takeIf { it != EntryType.IGNORED } ?: EntryType.EXPENSE
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.restoreIgnoredEntry(entry.id, targetType) }
            }.onSuccess {
                showBanner("已将「${entry.merchant}」恢复到主账本")
            }.onFailure { e ->
                showBanner("恢复失败：${e.message}")
            }
        }
    }

    fun importOfficialStatement(fileName: String, rawBytes: ByteArray) {
        if (rawBytes.size > MAX_STATEMENT_BYTES) {
            showBanner("账单文件超过 8 MiB，请分段导出后再导入")
            return
        }
        scope.launch {
            localPrefs.update { it.copy(isBusy = true) }
            runCatching {
                withContext(Dispatchers.IO) {
                    val parsed = statementParser.parse(rawBytes, fileName)
                    val outcomes = if (parsed.drafts.isNotEmpty()) {
                        repository.ingestDrafts(parsed.drafts)
                    } else {
                        emptyList()
                    }
                    StatementImportSummary(
                        fileName = fileName,
                        insertedActiveCount = outcomes.count { it is IngestOutcome.Inserted && !it.ignored },
                        insertedIgnoredCount = outcomes.count { it is IngestOutcome.Inserted && it.ignored },
                        attachedCount = outcomes.count { it is IngestOutcome.AttachedToExisting },
                        queuedDuplicateCount = outcomes.count { it is IngestOutcome.QueuedDuplicate },
                        skippedDuplicateCount = outcomes.count { it is IngestOutcome.Skipped },
                        skippedRows = parsed.skippedRows,
                        warnings = parsed.warnings,
                    )
                }
            }.onSuccess { summary ->
                localPrefs.update {
                    it.copy(
                        isBusy = false,
                        lastStatementImport = summary,
                        statusBannerMessage = "导入完成：新增 ${summary.insertedActiveCount} · 隔离 ${summary.insertedIgnoredCount} · 合并 ${summary.attachedCount} · 待核对 ${summary.queuedDuplicateCount}",
                    )
                }
            }.onFailure { e ->
                localPrefs.update {
                    it.copy(isBusy = false, statusBannerMessage = "账单导入失败：${e.message}")
                }
            }
        }
    }

    suspend fun exportBackupJson(): String = repository.exportBackupJson()

    fun importBackupJson(rawJson: String) {
        scope.launch {
            localPrefs.update { it.copy(isBusy = true) }
            runCatching {
                withContext(Dispatchers.IO) { repository.importBackupJson(rawJson) }
            }.onSuccess { restoredCount ->
                localPrefs.update {
                    it.copy(
                        isBusy = false,
                        statusBannerMessage = "备份恢复成功：共恢复 $restoredCount 笔有效账单",
                    )
                }
            }.onFailure { e ->
                localPrefs.update {
                    it.copy(isBusy = false, statusBannerMessage = "备份恢复失败：${e.message}")
                }
            }
        }
    }

    fun seedSampleDataForPreview() {
        val period = selectedPeriod.value
        val today = Calendar.getInstance().get(Calendar.DAY_OF_MONTH).coerceAtMost(period.lengthOfMonth())
        fun ts(day: Int, hour: Int, minute: Int): Long = Calendar.getInstance().apply {
            set(Calendar.YEAR, period.year)
            set(Calendar.MONTH, period.monthValue - 1)
            set(Calendar.DAY_OF_MONTH, day.coerceIn(1, period.lengthOfMonth()))
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val drafts = listOf(
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                merchant = "瑞幸咖啡",
                paymentChannel = "招商银行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 14),
                sourceType = SourceType.WECHAT_ACCESSIBILITY,
                fingerprint = "demo-coffee-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 2400L,
                currency = CurrencyCode.CNY,
                merchant = "楼下川味面馆",
                paymentChannel = "零钱",
                occurredAtEpochMs = ts(today, 12, 8),
                sourceType = SourceType.WECHAT_ACCESSIBILITY,
                fingerprint = "demo-noodle-a11y-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 2400L,
                currency = CurrencyCode.CNY,
                merchant = "楼下川味面馆",
                paymentChannel = "零钱",
                occurredAtEpochMs = ts(today, 12, 8) + 25_000L,
                sourceType = SourceType.WECHAT_BILL_IMPORT,
                externalTradeNo = "420000999888777",
                fingerprint = "demo-noodle-csv-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 0L,
                currency = CurrencyCode.CNY,
                merchant = "企鹅科技",
                paymentChannel = "通用小票",
                occurredAtEpochMs = ts(today, 13, 8),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = "2026122723001485409999",
                fingerprint = "demo-qie-zero-$period",
                note = "企鹅共享",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 499L,
                currency = CurrencyCode.USD,
                merchant = "APPLE.COM/BILL",
                paymentChannel = "招商银行(尾号5678)",
                occurredAtEpochMs = ts((today - 1).coerceAtLeast(1), 15, 42),
                sourceType = SourceType.BANK_SMS_OVERSEAS,
                fingerprint = "demo-apple-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 19800L,
                currency = CurrencyCode.CNY,
                merchant = "淘宝旗舰店",
                paymentChannel = "花呗",
                occurredAtEpochMs = ts((today - 2).coerceAtLeast(1), 21, 15),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = "2026122522001001",
                fingerprint = "demo-taobao-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.REFUND,
                originalAmountMinor = 6800L,
                currency = CurrencyCode.CNY,
                merchant = "淘宝旗舰店",
                paymentChannel = "花呗",
                occurredAtEpochMs = ts((today - 1).coerceAtLeast(1), 11, 20),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                relatedExternalTradeNo = "2026122522001001",
                fingerprint = "demo-taobao-refund-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 3500L,
                currency = CurrencyCode.JPY,
                merchant = "AMAZON JP",
                paymentChannel = "中国银行(尾号8812)",
                occurredAtEpochMs = ts((today - 3).coerceAtLeast(1), 18, 5),
                sourceType = SourceType.BANK_SMS_OVERSEAS,
                fingerprint = "demo-amazon-jp-$period",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                merchant = "luckin coffee 瑞幸门店",
                paymentChannel = "招商银行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 16),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = "2026122722008811",
                fingerprint = "demo-coffee-dup-$period",
            ),
        )

        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.setMonthlyBudget(period.year, period.monthValue, 450_000L)
                    repository.saveFixedExpense(
                        FixedExpenseItem(
                            id = "demo-fixed-telecom",
                            title = "宽带与话费套餐",
                            amountCnyFen = 12_900L,
                            dueDayOfMonth = 28,
                            categoryId = "home",
                            matchMerchantKeyword = "中国电信",
                        ),
                    )
                    repository.ingestDrafts(drafts)
                }
            }.onSuccess {
                showBanner("已写入体验样例（含 0 元企鹅科技自动隔离、双来源合并、外币与退款冲减）")
            }.onFailure { e ->
                showBanner("写入样例失败：${e.message}")
            }
        }
    }

    fun dismissBanner() {
        localPrefs.update { it.copy(statusBannerMessage = null) }
    }

    private fun showBanner(message: String) {
        localPrefs.update { it.copy(statusBannerMessage = message) }
    }

    private data class Quint<A, B, C, D, E>(
        val period: A,
        val entries: B,
        val pending: C,
        val rules: D,
        val fixed: E,
    )

    companion object {
        const val MAX_STATEMENT_BYTES = 8 * 1024 * 1024 // 8 MiB per core/README.md
    }
}
