package com.tanghuang.silentledger.data

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tanghuang.silentledger.SilentLedgerApplication
import com.tanghuang.silentledger.core.database.IngestOutcome
import com.tanghuang.silentledger.core.database.LedgerRepository
import com.tanghuang.silentledger.core.engine.CompositeBillStatementParser
import com.tanghuang.silentledger.core.engine.DefaultCategoryRuleEngine
import com.tanghuang.silentledger.core.engine.LedgerAnalyticsEngine
import com.tanghuang.silentledger.core.engine.MonthlyDashboardMetrics
import com.tanghuang.silentledger.core.engine.fallbackMerchant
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class StatementImportSummary(
    val fileName: String,
    val insertedActiveCount: Int,
    val insertedIgnoredCount: Int,
    val attachedCount: Int,
    val queuedDuplicateCount: Int,
    val skippedDuplicateCount: Int,
    val skippedRows: Int,
    val warnings: List<String>,
    val rejectedWholeFile: Boolean = false,
)

data class BackupFilePreview(
    val uri: Uri,
    val fileName: String,
    val sizeBytes: Long,
)

data class SilentLedgerUiState(
    val selectedYear: Int,
    val selectedMonth: Int,
    val today: LocalDate,
    val monthlyBudgetCnyFen: Long? = null,
    val entries: List<LedgerEntry> = emptyList(),
    val monthActiveEntries: List<LedgerEntry> = emptyList(),
    val entriesById: Map<String, LedgerEntry> = emptyMap(),
    val ignoredEntries: List<LedgerEntry> = emptyList(),
    val ignoreRules: List<IgnoreRule> = listOf(IgnoreRule.zero),
    val pendingDuplicates: List<DuplicateCandidate> = emptyList(),
    val rules: List<CategoryRule> = emptyList(),
    val fixedExpenses: List<FixedExpenseItem> = emptyList(),
    val metrics: MonthlyDashboardMetrics,
    val weather: WeatherSnapshot,
    val weatherLocationMode: WeatherLocationMode,
    val networkWeatherEnabled: Boolean,
    val hasLocationPermission: Boolean,
    val selectedCity: CityOption,
    val themeMode: VisualThemeMode,
    val previewWeatherOverride: WeatherCondition? = null,
    val isRefreshingWeather: Boolean = false,
    val vivoHealth: VivoHealthStatus,
    val lastStatementImport: StatementImportSummary? = null,
    val isBusy: Boolean = false,
    val canSeedSampleData: Boolean = false,
    val statusBannerMessage: String? = null,
) {
    val effectiveWeatherCondition: WeatherCondition
        get() = previewWeatherOverride ?: weather.condition
}

private data class LocalPrefsState(
    val weather: WeatherSnapshot,
    val weatherLocationMode: WeatherLocationMode,
    val networkWeatherEnabled: Boolean,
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

private data class PeriodBudgetBundle(
    val period: YearMonth,
    val budget: Long?,
)

private data class AnalyticsInput(
    val period: YearMonth,
    val today: LocalDate,
    val budget: Long?,
    val entries: List<LedgerEntry>,
    val fixedExpenses: List<FixedExpenseItem>,
)

private data class ComputedAnalyticsBundle(
    val period: YearMonth,
    val today: LocalDate,
    val budget: Long?,
    val entries: List<LedgerEntry>,
    val monthActiveEntries: List<LedgerEntry>,
    val entriesById: Map<String, LedgerEntry>,
    val fixedExpenses: List<FixedExpenseItem>,
    val metrics: MonthlyDashboardMetrics,
)

private data class QuarantineBundle(
    val ignoredEntries: List<LedgerEntry>,
    val ignoreRules: List<IgnoreRule>,
    val pendingDuplicates: List<DuplicateCandidate>,
    val rules: List<CategoryRule>,
)

@OptIn(ExperimentalCoroutinesApi::class)
class LedgerViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository: LedgerRepository = (application as SilentLedgerApplication).repository
    private val weatherRepo = WeatherRepository(appContext)
    private val analyticsEngine = LedgerAnalyticsEngine()
    private val statementParser = CompositeBillStatementParser()
    private val ruleEngine = DefaultCategoryRuleEngine()

    private val ioMutex = Mutex()
    private val weatherRequestGen = AtomicLong(0L)

    private val initialToday: LocalDate = LocalDate.now(LEDGER_ZONE)
    private val currentToday = MutableStateFlow(initialToday)
    private val selectedPeriod = MutableStateFlow(YearMonth.from(initialToday))
    private var lastObservedSystemMonth: YearMonth = YearMonth.from(initialToday)

    private val localPrefs = MutableStateFlow(
        LocalPrefsState(
            weather = weatherRepo.loadCachedSnapshot(),
            weatherLocationMode = weatherRepo.loadLocationMode(),
            networkWeatherEnabled = weatherRepo.loadNetworkWeatherEnabled(),
            hasLocationPermission = weatherRepo.hasLocationPermission(),
            selectedCity = weatherRepo.loadSelectedCity(),
            themeMode = weatherRepo.loadThemeMode(),
            vivoHealth = VivoSystemHelper.inspectStatus(appContext),
        ),
    )

    private val _uiState = MutableStateFlow(
        SilentLedgerUiState(
            selectedYear = initialToday.year,
            selectedMonth = initialToday.monthValue,
            today = initialToday,
            metrics = analyticsEngine.monthly(emptyList(), initialToday.year, initialToday.monthValue, today = initialToday),
            weather = localPrefs.value.weather,
            weatherLocationMode = localPrefs.value.weatherLocationMode,
            networkWeatherEnabled = localPrefs.value.networkWeatherEnabled,
            hasLocationPermission = localPrefs.value.hasLocationPermission,
            selectedCity = localPrefs.value.selectedCity,
            themeMode = localPrefs.value.themeMode,
            vivoHealth = localPrefs.value.vivoHealth,
        ),
    )
    val uiState: StateFlow<SilentLedgerUiState> = _uiState.asStateFlow()

    init {
        // Atomic (period, budget) stream so switching months never pairs new month with old budget (A13)
        val periodAndBudgetFlow: Flow<PeriodBudgetBundle> = selectedPeriod.flatMapLatest { period ->
            repository.observeMonthlyBudget(period.year, period.monthValue).let { budgetFlow ->
                combine(MutableStateFlow(period), budgetFlow) { p, b -> PeriodBudgetBundle(p, b) }
            }
        }

        // Distinct analytics inputs prevent full monthly recompute on rule/ignore edits (A14)
        val analyticsFlow: Flow<ComputedAnalyticsBundle> = combine(
            periodAndBudgetFlow,
            currentToday,
            repository.observeActiveEntries(),
            repository.observeFixedExpenses(),
        ) { pb, today, entries, fixed ->
            AnalyticsInput(pb.period, today, pb.budget, entries, fixed)
        }.distinctUntilChanged().combine(MutableStateFlow(Unit)) { input, _ ->
            val monthStart = input.period.atDay(1).atStartOfDay().toInstant(LEDGER_ZONE).toEpochMilli()
            val monthEnd = input.period.plusMonths(1).atDay(1).atStartOfDay().toInstant(LEDGER_ZONE).toEpochMilli()
            val activeOnly = input.entries.filter { it.deletedAtEpochMs == null }
            val monthEntries = activeOnly
                .filter { it.occurredAtEpochMs in monthStart until monthEnd }
                .sortedByDescending { it.occurredAtEpochMs }
            val byId = activeOnly.associateBy { it.id }

            val metrics = runCatching {
                analyticsEngine.monthly(
                    entries = activeOnly,
                    year = input.period.year,
                    month = input.period.monthValue,
                    monthlyBudgetCnyFen = input.budget,
                    fixedExpenses = input.fixedExpenses,
                    today = input.today,
                    pendingDuplicateCount = 0,
                )
            }.getOrElse {
                showBanner("统计计算异常，请检查账本金额范围")
                analyticsEngine.monthly(emptyList(), input.period.year, input.period.monthValue, today = input.today)
            }

            ComputedAnalyticsBundle(
                period = input.period,
                today = input.today,
                budget = input.budget,
                entries = activeOnly,
                monthActiveEntries = monthEntries,
                entriesById = byId,
                fixedExpenses = input.fixedExpenses,
                metrics = metrics,
            )
        }.flowOn(Dispatchers.Default)

        val quarantineFlow: Flow<QuarantineBundle> = combine(
            repository.observeIgnoredEntries(),
            repository.observeIgnoreRules(),
            repository.observePendingDuplicates(),
            repository.observeCategoryRules(),
        ) { ignored, ignoreRules, pending, rules ->
            QuarantineBundle(ignored, ignoreRules, pending, rules)
        }.distinctUntilChanged()

        viewModelScope.launch {
            combine(analyticsFlow, quarantineFlow, localPrefs) { a, q, prefs ->
                val isEmptyDb = a.entries.isEmpty() &&
                    q.ignoredEntries.isEmpty() &&
                    q.pendingDuplicates.isEmpty() &&
                    q.rules.isEmpty() &&
                    a.fixedExpenses.isEmpty() &&
                    a.budget == null

                SilentLedgerUiState(
                    selectedYear = a.period.year,
                    selectedMonth = a.period.monthValue,
                    today = a.today,
                    monthlyBudgetCnyFen = a.budget,
                    entries = a.entries,
                    monthActiveEntries = a.monthActiveEntries,
                    entriesById = a.entriesById,
                    ignoredEntries = q.ignoredEntries,
                    ignoreRules = q.ignoreRules,
                    pendingDuplicates = q.pendingDuplicates,
                    rules = q.rules,
                    fixedExpenses = a.fixedExpenses,
                    metrics = a.metrics.copy(pendingDuplicateCount = q.pendingDuplicates.size),
                    weather = prefs.weather,
                    weatherLocationMode = prefs.weatherLocationMode,
                    networkWeatherEnabled = prefs.networkWeatherEnabled,
                    hasLocationPermission = prefs.hasLocationPermission,
                    selectedCity = prefs.selectedCity,
                    themeMode = prefs.themeMode,
                    previewWeatherOverride = prefs.previewWeatherOverride,
                    isRefreshingWeather = prefs.isRefreshingWeather,
                    vivoHealth = prefs.vivoHealth,
                    lastStatementImport = prefs.lastStatementImport,
                    isBusy = prefs.isBusy,
                    canSeedSampleData = isEmptyDb,
                    statusBannerMessage = prefs.statusBannerMessage,
                )
            }
                .catch { e -> showBanner("数据订阅异常：${e.message}") }
                .collect { combined ->
                    _uiState.value = combined
                }
        }

        if (localPrefs.value.networkWeatherEnabled) {
            refreshWeather(force = false)
        }
    }

    fun observeSourcesForEntry(entryId: String): Flow<List<EntrySource>> =
        repository.observeSourcesForEntry(entryId)

    fun onAppResumed() {
        val nowToday = LocalDate.now(LEDGER_ZONE)
        val nowMonth = YearMonth.from(nowToday)
        if (nowToday != currentToday.value) {
            currentToday.value = nowToday
            if (selectedPeriod.value == lastObservedSystemMonth) {
                selectedPeriod.value = nowMonth
            }
            lastObservedSystemMonth = nowMonth
        }
        refreshVivoHealth()
    }

    fun refreshVivoHealth() {
        localPrefs.update {
            it.copy(
                vivoHealth = VivoSystemHelper.inspectStatus(appContext),
                hasLocationPermission = weatherRepo.hasLocationPermission(),
            )
        }
    }

    fun setNetworkWeatherEnabled(enabled: Boolean) {
        weatherRepo.saveNetworkWeatherEnabled(enabled)
        localPrefs.update {
            it.copy(
                networkWeatherEnabled = enabled,
                previewWeatherOverride = if (enabled) it.previewWeatherOverride else null,
            )
        }
        refreshWeather(force = enabled)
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
        val reqId = weatherRequestGen.incrementAndGet()
        val snapshotMode = localPrefs.value.weatherLocationMode
        val snapshotCity = localPrefs.value.selectedCity
        val snapshotNetwork = localPrefs.value.networkWeatherEnabled

        viewModelScope.launch {
            localPrefs.update { it.copy(isRefreshingWeather = true) }
            try {
                val updated = weatherRepo.refreshWeather(
                    locationMode = snapshotMode,
                    manualCity = snapshotCity,
                    networkEnabled = snapshotNetwork,
                    force = force,
                )
                if (weatherRequestGen.get() != reqId) return@launch
                localPrefs.update {
                    it.copy(
                        weather = updated,
                        hasLocationPermission = weatherRepo.hasLocationPermission(),
                        previewWeatherOverride = null,
                        statusBannerMessage = if (force && snapshotNetwork) {
                            if (updated.isLiveFromNetwork) {
                                val src = if (updated.fromDeviceLocation) "定位实况" else "实况"
                                "已更新 ${updated.cityName} $src：${updated.condition.labelZh} ${updated.temperatureC}°C"
                            } else {
                                "天气拉取失败，当前展示本地离线状态"
                            }
                        } else {
                            it.statusBannerMessage
                        },
                    )
                }
            } finally {
                if (weatherRequestGen.get() == reqId) {
                    localPrefs.update { it.copy(isRefreshingWeather = false) }
                }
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.setMonthlyBudget(period.year, period.monthValue, newBudgetCnyFen)
                }
            }.onSuccess {
                showBanner(if (newBudgetCnyFen == null) "已清除 ${period.monthValue} 月预算" else "已更新 ${period.monthValue} 月预算")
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
            dueDayOfMonth = dueDay.coerceIn(1, 31),
            categoryId = "home",
            matchMerchantKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        viewModelScope.launch {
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.saveFixedExpense(item.copy(enabled = !item.enabled))
                }
            }.onFailure { e -> showBanner("更新固定项失败：${e.message}") }
        }
    }

    fun deleteFixedExpense(id: String) {
        viewModelScope.launch {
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
    ) {
        val isFallback = isPlatformFallbackMerchant(entry.merchant)
        val createPattern = if (rememberMerchantRule && !isFallback && entry.merchant.isNotBlank()) {
            entry.merchant.trim()
        } else {
            null
        }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    // Single atomic Room transaction for category update + optional quick rule (A15)
                    repository.updateEntryCategory(entry.id, newCategoryId, createRulePattern = createPattern)
                }
            }.onSuccess {
                val msg = if (createPattern != null) {
                    "已更新分类，以后「$createPattern」将自动归类"
                } else {
                    "已更新分类"
                }
                showBanner(msg)
            }.onFailure { e ->
                showBanner("更新分类失败：${e.message}")
            }
        }
    }

    fun linkRefundToExpense(refundId: String, originalExpenseId: String) {
        viewModelScope.launch {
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
        onResult: (Boolean) -> Unit,
    ) {
        val money = parseMoneyStrict(amountRaw, currency)
        if (money == null || money.amountMinor <= 0L) {
            showBanner("请输入有效的正数金额（最多 ${currency.minorUnitDigits} 位小数）")
            onResult(false)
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val outcome = repository.ingestDraft(draft)
                    if (outcome is IngestOutcome.Inserted && !outcome.ignored) {
                        repository.updateEntryCategory(outcome.entryId, categoryId)
                    }
                    outcome
                }
            }.onSuccess { outcome ->
                val msg = when (outcome) {
                    is IngestOutcome.Inserted -> if (outcome.ignored) {
                        "该笔触发隔离规则，已放入隔离区"
                    } else {
                        "已记录 ${draft.merchant}"
                    }
                    is IngestOutcome.QueuedDuplicate -> "疑似重复，已放入「核对」待确认（合并后不重复记账）"
                    is IngestOutcome.AttachedToExisting -> "已合并到相近的已有消费记录"
                    is IngestOutcome.Skipped -> "跳过重复：${outcome.reason}"
                }
                showBanner(msg)
                onResult(true)
            }.onFailure { e ->
                showBanner("保存失败：${e.message}")
                onResult(false)
            }
        }
    }

    fun softDeleteEntry(entryId: String) {
        viewModelScope.launch {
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.mergeDuplicate(candidateId) }
            }.onSuccess {
                showBanner("已合并为同一笔消费并保留双来源凭证")
            }.onFailure { e ->
                showBanner("无法合并：${e.message ?: "交易单号冲突，请选择「两笔都保留」"}")
            }
        }
    }

    fun keepBothDuplicateCandidate(candidateId: String) {
        viewModelScope.launch {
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deferDuplicate(candidateId) }
            }.onSuccess {
                showBanner("已延后处理，保留在待核对列表")
            }
        }
    }

    fun toggleRule(rule: CategoryRule) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.saveCategoryRule(rule.copy(enabled = !rule.enabled)) }
            }.onFailure { e -> showBanner("更新规则失败：${e.message}") }
        }
    }

    fun applyRuleToHistory(rule: CategoryRule) {
        viewModelScope.launch {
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deleteCategoryRule(ruleId) }
            }.onSuccess { showBanner("已删除规则") }
        }
    }

    fun toggleIgnoreRule(rule: IgnoreRule) {
        viewModelScope.launch {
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
        viewModelScope.launch {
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
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.deleteIgnoreRule(id) }
            }.onSuccess { showBanner("已删除隔离规则") }
        }
    }

    fun restoreIgnoredEntry(entry: LedgerEntry) {
        val targetType = entry.originalType?.takeIf { it != EntryType.IGNORED } ?: EntryType.EXPENSE
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { repository.restoreIgnoredEntry(entry.id, targetType) }
            }.onSuccess {
                showBanner("已将「${entry.merchant}」恢复到主账本")
            }.onFailure { e ->
                showBanner("恢复失败：${e.message}")
            }
        }
    }

    /** A04: Full SAF URI reading + parsing runs on Dispatchers.IO with Mutex guard. */
    fun importOfficialStatement(uri: Uri) {
        if (!ioMutex.tryLock()) {
            showBanner("正在执行其他导入或恢复操作，请稍候")
            return
        }
        localPrefs.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            try {
                val (fileName, readResult) = withContext(Dispatchers.IO) {
                    val meta = queryUriMetadata(uri)
                    if (meta.sizeBytes > MAX_STATEMENT_BYTES) {
                        meta.fileName to UriReadResult.TooLarge
                    } else {
                        meta.fileName to readUriBounded(uri, MAX_STATEMENT_BYTES)
                    }
                }

                when (readResult) {
                    is UriReadResult.TooLarge -> {
                        showBanner("账单文件超过 8 MiB，请分段导出后再导入")
                        return@launch
                    }
                    is UriReadResult.Failed -> {
                        showBanner("读取文件失败：${readResult.reason}")
                        return@launch
                    }
                    is UriReadResult.Success -> {
                        val summary = withContext(Dispatchers.IO) {
                            val parsed = statementParser.parse(readResult.bytes, fileName)
                            val rejectedWhole = parsed.drafts.isEmpty() && parsed.skippedRows == 0 && parsed.warnings.isNotEmpty()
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
                                rejectedWholeFile = rejectedWhole,
                            )
                        }
                        val banner = when {
                            summary.rejectedWholeFile -> "账单解析被拒绝：${summary.warnings.firstOrNull() ?: "格式不合法"}"
                            summary.insertedActiveCount == 0 && summary.insertedIgnoredCount == 0 &&
                                summary.attachedCount == 0 && summary.queuedDuplicateCount == 0 &&
                                summary.skippedDuplicateCount == 0 && summary.skippedRows == 0 ->
                                "账单有效但没有可导入的流水记录"
                            else ->
                                "导入完成：新增 ${summary.insertedActiveCount} · 隔离 ${summary.insertedIgnoredCount} · 合并 ${summary.attachedCount} · 待核对 ${summary.queuedDuplicateCount}"
                        }
                        localPrefs.update { it.copy(lastStatementImport = summary, statusBannerMessage = banner) }
                    }
                }
            } catch (e: Throwable) {
                showBanner("账单导入失败：${e.message ?: "未知错误"}")
            } finally {
                localPrefs.update { it.copy(isBusy = false) }
                ioMutex.unlock()
            }
        }
    }

    /** A05: Streaming export on IO thread with explicit open/write/flush error reporting. */
    fun exportBackupToUri(uri: Uri) {
        if (!ioMutex.tryLock()) {
            showBanner("正在执行其他读写任务，请稍候")
            return
        }
        localPrefs.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            try {
                val byteCount = withContext(Dispatchers.IO) {
                    val jsonText = repository.exportBackupJson()
                    val bytes = jsonText.toByteArray(Charsets.UTF_8)
                    val out = appContext.contentResolver.openOutputStream(uri)
                        ?: error("无法打开目标文件写入流")
                    out.use {
                        it.write(bytes)
                        it.flush()
                    }
                    check(bytes.isNotEmpty()) { "导出的备份内容为空" }
                    bytes.size
                }
                showBanner("已导出本地备份（${byteCount / 1024} KB），请妥善保管明文 JSON")
            } catch (e: Throwable) {
                showBanner("导出备份失败：${e.message ?: "写入失败"}")
            } finally {
                localPrefs.update { it.copy(isBusy = false) }
                ioMutex.unlock()
            }
        }
    }

    /** A05: Inspect metadata only without loading backup JSON into Compose memory. */
    suspend fun inspectBackupUri(uri: Uri): BackupFilePreview? = withContext(Dispatchers.IO) {
        val meta = runCatching { queryUriMetadata(uri) }.getOrNull() ?: return@withContext null
        BackupFilePreview(uri = uri, fileName = meta.fileName, sizeBytes = meta.sizeBytes)
    }

    /** A05: Bounded 32 MiB IO restore with automatic local pre-restore safety snapshot. */
    fun restoreBackupFromUri(uri: Uri) {
        if (!ioMutex.tryLock()) {
            showBanner("正在执行其他读写任务，请稍候")
            return
        }
        localPrefs.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val meta = queryUriMetadata(uri)
                    if (meta.sizeBytes > MAX_BACKUP_BYTES) {
                        return@withContext Result.failure<Int>(IllegalArgumentException("备份文件超过 32 MiB 上限"))
                    }
                    val read = readUriBounded(uri, MAX_BACKUP_BYTES)
                    val bytes = when (read) {
                        is UriReadResult.Success -> read.bytes
                        is UriReadResult.TooLarge -> return@withContext Result.failure(IllegalArgumentException("备份文件超过 32 MiB 上限"))
                        is UriReadResult.Failed -> return@withContext Result.failure(IllegalArgumentException(read.reason))
                    }
                    // Save a local safety snapshot before replacing database
                    runCatching {
                        val currentJson = repository.exportBackupJson()
                        val safetyFile = File(appContext.noBackupFilesDir, "pre_restore_safety_backup.json")
                        safetyFile.writeText(currentJson, Charsets.UTF_8)
                    }
                    val restoredCount = repository.importBackupJson(String(bytes, Charsets.UTF_8))
                    Result.success(restoredCount)
                }
                result.onSuccess { count ->
                    showBanner("备份恢复成功：共恢复 $count 笔有效账单（已保留恢复前本地快照）")
                }.onFailure { e ->
                    showBanner("备份恢复失败：${e.message ?: "文件校验未通过"}")
                }
            } finally {
                localPrefs.update { it.copy(isBusy = false) }
                ioMutex.unlock()
            }
        }
    }

    /** A07: Strictly guarded empty-ledger sample seeding with unique UUID fingerprints. */
    fun seedSampleDataForPreview() {
        if (!_uiState.value.canSeedSampleData) {
            showBanner("当前账本已有数据，已阻止写入体验样例")
            return
        }
        val period = selectedPeriod.value
        val today = Calendar.getInstance().get(Calendar.DAY_OF_MONTH).coerceAtMost(period.lengthOfMonth())
        val runTag = UUID.randomUUID().toString().take(8)
        fun ts(day: Int, hour: Int, minute: Int): Long = Calendar.getInstance().apply {
            set(Calendar.YEAR, period.year)
            set(Calendar.MONTH, period.monthValue - 1)
            set(Calendar.DAY_OF_MONTH, day.coerceIn(1, period.lengthOfMonth()))
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val taobaoTrade = "DEMO-TB-$runTag"
        val drafts = listOf(
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                merchant = "瑞幸咖啡",
                paymentChannel = "招商银行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 14),
                sourceType = SourceType.WECHAT_ACCESSIBILITY,
                fingerprint = "demo-coffee-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 2400L,
                currency = CurrencyCode.CNY,
                merchant = "楼下川味面馆",
                paymentChannel = "零钱",
                occurredAtEpochMs = ts(today, 12, 8),
                sourceType = SourceType.WECHAT_ACCESSIBILITY,
                fingerprint = "demo-noodle-a11y-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 2400L,
                currency = CurrencyCode.CNY,
                merchant = "楼下川味面馆",
                paymentChannel = "零钱",
                occurredAtEpochMs = ts(today, 12, 8) + 25_000L,
                sourceType = SourceType.WECHAT_BILL_IMPORT,
                externalTradeNo = "DEMO-WX-$runTag",
                fingerprint = "demo-noodle-csv-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 0L,
                currency = CurrencyCode.CNY,
                merchant = "企鹅科技",
                paymentChannel = "通用小票",
                occurredAtEpochMs = ts(today, 13, 8),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = "DEMO-QIE-$runTag",
                fingerprint = "demo-qie-zero-$runTag",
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
                fingerprint = "demo-apple-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 19800L,
                currency = CurrencyCode.CNY,
                merchant = "淘宝旗舰店",
                paymentChannel = "花呗",
                occurredAtEpochMs = ts((today - 2).coerceAtLeast(1), 21, 15),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = taobaoTrade,
                fingerprint = "demo-taobao-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.REFUND,
                originalAmountMinor = 6800L,
                currency = CurrencyCode.CNY,
                merchant = "淘宝旗舰店",
                paymentChannel = "花呗",
                occurredAtEpochMs = ts((today - 1).coerceAtLeast(1), 11, 20),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                relatedExternalTradeNo = taobaoTrade,
                fingerprint = "demo-taobao-refund-$runTag",
            ),
            ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                merchant = "luckin coffee 瑞幸门店",
                paymentChannel = "招商银行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 16),
                sourceType = SourceType.ALIPAY_BILL_IMPORT,
                externalTradeNo = "DEMO-DUP-$runTag",
                fingerprint = "demo-coffee-dup-$runTag",
            ),
        )

        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    repository.ingestDrafts(drafts)
                    repository.setMonthlyBudget(period.year, period.monthValue, 450_000L)
                    repository.saveFixedExpense(
                        FixedExpenseItem(
                            id = "demo-fixed-$runTag",
                            title = "宽带与话费套餐",
                            amountCnyFen = 12_900L,
                            dueDayOfMonth = 28,
                            categoryId = "home",
                            matchMerchantKeyword = "中国电信",
                        ),
                    )
                }
            }.onSuccess {
                showBanner("已写入体验样例（含 0 元隔离、双来源合并、外币与退款冲减）")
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

    private data class UriMeta(val fileName: String, val sizeBytes: Long)

    private sealed interface UriReadResult {
        data class Success(val bytes: ByteArray) : UriReadResult
        data object TooLarge : UriReadResult
        data class Failed(val reason: String) : UriReadResult
    }

    private fun queryUriMetadata(uri: Uri): UriMeta {
        var displayName = "未命名文件"
        var declaredSize = -1L
        runCatching {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) declaredSize = c.getLong(sizeIdx)
                }
            }
        }
        return UriMeta(displayName, declaredSize)
    }

    private fun readUriBounded(uri: Uri, maxBytes: Int): UriReadResult {
        return try {
            val stream = appContext.contentResolver.openInputStream(uri)
                ?: return UriReadResult.Failed("无法打开文件流")
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16_384)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        return UriReadResult.TooLarge
                    }
                    out.write(buf, 0, n)
                }
                UriReadResult.Success(out.toByteArray())
            }
        } catch (e: Throwable) {
            UriReadResult.Failed(e.message ?: "读取异常")
        }
    }

    companion object {
        val LEDGER_ZONE: ZoneOffset = ZoneOffset.ofHours(8)
        const val MAX_STATEMENT_BYTES = 8 * 1024 * 1024 // 8 MiB per core/README.md
        const val MAX_BACKUP_BYTES = 32 * 1024 * 1024   // 32 MiB for full-year JSON backups

        private val PLATFORM_FALLBACKS: Set<String> =
            SourceType.entries.mapNotNull { it.fallbackMerchant() }.toSet()

        fun isPlatformFallbackMerchant(merchant: String): Boolean =
            merchant.trim() in PLATFORM_FALLBACKS

        fun parseMoneyStrict(raw: String, currency: CurrencyCode = CurrencyCode.CNY): Money? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            return runCatching { Money.fromDecimalString(trimmed, currency) }.getOrNull()
        }

        fun formatFenPlain(fen: Long): String {
            val absFen = kotlin.math.abs(fen)
            val yuan = absFen / 100L
            val cents = absFen % 100L
            return if (cents == 0L) yuan.toString() else "$yuan.${cents.toString().padStart(2, '0')}"
        }
    }
}
