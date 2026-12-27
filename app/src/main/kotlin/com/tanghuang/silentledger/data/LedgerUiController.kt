package com.tanghuang.silentledger.data

import android.content.Context
import com.tanghuang.silentledger.core.engine.CategoryBreakdown
import com.tanghuang.silentledger.core.engine.DailySpendPoint
import com.tanghuang.silentledger.core.engine.MerchantSpend
import com.tanghuang.silentledger.core.engine.MonthlyDashboardMetrics
import com.tanghuang.silentledger.core.engine.SafeBudgetSummary
import com.tanghuang.silentledger.core.model.CategoryRule
import com.tanghuang.silentledger.core.model.CurrencyCode
import com.tanghuang.silentledger.core.model.DuplicateCandidate
import com.tanghuang.silentledger.core.model.EntrySource
import com.tanghuang.silentledger.core.model.EntryType
import com.tanghuang.silentledger.core.model.FixedExpenseItem
import com.tanghuang.silentledger.core.model.FxConverter
import com.tanghuang.silentledger.core.model.LedgerEntry
import com.tanghuang.silentledger.core.model.MatchMode
import com.tanghuang.silentledger.core.model.Money
import com.tanghuang.silentledger.core.model.ParsedTransactionDraft
import com.tanghuang.silentledger.core.model.ReviewStatus
import com.tanghuang.silentledger.core.model.SourceType
import com.tanghuang.silentledger.util.VivoHealthStatus
import com.tanghuang.silentledger.util.VivoSystemHelper
import com.tanghuang.silentledger.weather.CityOption
import com.tanghuang.silentledger.weather.VisualThemeMode
import com.tanghuang.silentledger.weather.WeatherCondition
import com.tanghuang.silentledger.weather.WeatherRepository
import com.tanghuang.silentledger.weather.WeatherSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Calendar
import java.util.UUID

data class SilentLedgerUiState(
    val selectedYear: Int,
    val selectedMonth: Int, // 1..12
    val monthlyBudgetCnyFen: Long = 450_000L, // ¥4,500.00 default
    val entries: List<LedgerEntry> = emptyList(),
    val sourcesByEntryId: Map<String, List<EntrySource>> = emptyMap(),
    val pendingDuplicates: List<DuplicateCandidate> = emptyList(),
    val rules: List<CategoryRule> = emptyList(),
    val fixedExpenses: List<FixedExpenseItem> = emptyList(),
    val metrics: MonthlyDashboardMetrics,
    val weather: WeatherSnapshot,
    val selectedCity: CityOption,
    val themeMode: VisualThemeMode,
    val previewWeatherOverride: WeatherCondition? = null,
    val isRefreshingWeather: Boolean = false,
    val vivoHealth: VivoHealthStatus,
    val isSampleDataLoaded: Boolean = true,
    val statusBannerMessage: String? = null,
) {
    val effectiveWeatherCondition: WeatherCondition
        get() = previewWeatherOverride ?: weather.condition
}

/**
 * Reactive UI controller for :app.
 * Designed around :core:model & :core:engine types so swapping in RoomLedgerRepository +
 * engine implementations from codex/core-engine requires zero UI screen refactors.
 */
class LedgerUiController(private val appContext: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val weatherRepo = WeatherRepository(appContext)
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val keptBothFingerprints = mutableSetOf<String>()

    private val initialYear: Int
    private val initialMonth: Int

    init {
        val cal = Calendar.getInstance()
        initialYear = cal.get(Calendar.YEAR)
        initialMonth = cal.get(Calendar.MONTH) + 1
    }

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<SilentLedgerUiState> = _uiState.asStateFlow()

    init {
        refreshWeather(force = false)
    }

    private fun buildInitialState(): SilentLedgerUiState {
        val seed = createShowcaseSeed(initialYear, initialMonth)
        val cachedWeather = weatherRepo.loadCachedSnapshot()
        val selectedCity = weatherRepo.loadSelectedCity()
        val themeMode = weatherRepo.loadThemeMode()
        val health = VivoSystemHelper.inspectStatus(appContext)
        val metrics = computeMetrics(
            year = initialYear,
            month = initialMonth,
            entries = seed.entries,
            fixedExpenses = seed.fixedExpenses,
            monthlyBudgetCnyFen = 450_000L,
        )
        return SilentLedgerUiState(
            selectedYear = initialYear,
            selectedMonth = initialMonth,
            monthlyBudgetCnyFen = 450_000L,
            entries = seed.entries,
            sourcesByEntryId = seed.sourcesByEntryId,
            pendingDuplicates = seed.duplicates,
            rules = seed.rules,
            fixedExpenses = seed.fixedExpenses,
            metrics = metrics,
            weather = cachedWeather,
            selectedCity = selectedCity,
            themeMode = themeMode,
            vivoHealth = health,
            isSampleDataLoaded = true,
        )
    }

    fun refreshVivoHealth() {
        _uiState.update { it.copy(vivoHealth = VivoSystemHelper.inspectStatus(appContext)) }
    }

    fun refreshWeather(force: Boolean = true) {
        scope.launch {
            _uiState.update { it.copy(isRefreshingWeather = true) }
            val updated = weatherRepo.refreshWeather(_uiState.value.selectedCity, force = force)
            _uiState.update {
                it.copy(
                    weather = updated,
                    isRefreshingWeather = false,
                    previewWeatherOverride = null,
                    statusBannerMessage = if (force && updated.isLiveFromNetwork) {
                        "已更新 ${updated.cityName} 实时天气：${updated.condition.labelZh} ${updated.temperatureC}°C"
                    } else {
                        it.statusBannerMessage
                    },
                )
            }
        }
    }

    fun selectCity(city: CityOption) {
        weatherRepo.saveSelectedCity(city)
        _uiState.update { it.copy(selectedCity = city, previewWeatherOverride = null) }
        refreshWeather(force = true)
    }

    suspend fun searchCities(query: String): List<CityOption> = weatherRepo.searchCity(query)

    fun setThemeMode(mode: VisualThemeMode) {
        weatherRepo.saveThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setPreviewWeather(condition: WeatherCondition?) {
        _uiState.update { it.copy(previewWeatherOverride = condition) }
    }

    fun shiftMonth(delta: Int) {
        _uiState.update { state ->
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, state.selectedYear)
                set(Calendar.MONTH, state.selectedMonth - 1)
                set(Calendar.DAY_OF_MONTH, 1)
                add(Calendar.MONTH, delta)
            }
            val newYear = cal.get(Calendar.YEAR)
            val newMonth = cal.get(Calendar.MONTH) + 1
            state.copy(
                selectedYear = newYear,
                selectedMonth = newMonth,
                metrics = computeMetrics(
                    year = newYear,
                    month = newMonth,
                    entries = state.entries,
                    fixedExpenses = state.fixedExpenses,
                    monthlyBudgetCnyFen = state.monthlyBudgetCnyFen,
                ),
            )
        }
    }

    fun updateMonthlyBudget(newBudgetCnyFen: Long) {
        if (newBudgetCnyFen < 0L) return
        _uiState.update { state ->
            state.copy(
                monthlyBudgetCnyFen = newBudgetCnyFen,
                metrics = computeMetrics(
                    year = state.selectedYear,
                    month = state.selectedMonth,
                    entries = state.entries,
                    fixedExpenses = state.fixedExpenses,
                    monthlyBudgetCnyFen = newBudgetCnyFen,
                ),
            )
        }
    }

    fun addFixedExpense(title: String, amountCnyFen: Long, dueDay: Int, keyword: String?) {
        if (title.isBlank() || amountCnyFen <= 0L) return
        val item = FixedExpenseItem(
            id = UUID.randomUUID().toString(),
            title = title.trim(),
            amountCnyFen = amountCnyFen,
            dueDayOfMonth = dueDay.coerceIn(1, 28),
            categoryId = "housing",
            matchMerchantKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() },
            enabled = true,
        )
        _uiState.update { state ->
            val next = state.fixedExpenses + item
            state.copy(
                fixedExpenses = next,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, state.entries, next, state.monthlyBudgetCnyFen),
            )
        }
    }

    fun toggleFixedExpense(id: String) {
        _uiState.update { state ->
            val next = state.fixedExpenses.map { if (it.id == id) it.copy(enabled = !it.enabled) else it }
            state.copy(
                fixedExpenses = next,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, state.entries, next, state.monthlyBudgetCnyFen),
            )
        }
    }

    fun deleteFixedExpense(id: String) {
        _uiState.update { state ->
            val next = state.fixedExpenses.filterNot { it.id == id }
            state.copy(
                fixedExpenses = next,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, state.entries, next, state.monthlyBudgetCnyFen),
            )
        }
    }

    fun updateEntryCategory(
        entryId: String,
        newCategoryId: String,
        note: String,
        rememberMerchantRule: Boolean,
    ) {
        val now = System.currentTimeMillis()
        _uiState.update { state ->
            val target = state.entries.firstOrNull { it.id == entryId } ?: return@update state
            val updatedEntries = state.entries.map {
                if (it.id == entryId) {
                    it.copy(
                        categoryId = newCategoryId,
                        note = note.trim(),
                        needsCategoryReview = false,
                        updatedAtEpochMs = now,
                    )
                } else {
                    it
                }
            }
            val updatedRules = if (rememberMerchantRule && target.merchant.isNotBlank()) {
                val pattern = target.merchant.trim()
                val alreadyExists = state.rules.any {
                    it.merchantPattern.equals(pattern, ignoreCase = true) && it.targetCategoryId == newCategoryId
                }
                if (alreadyExists) {
                    state.rules
                } else {
                    listOf(
                        CategoryRule(
                            id = UUID.randomUUID().toString(),
                            name = "商户「$pattern」自动归类",
                            merchantPattern = pattern,
                            matchMode = MatchMode.CONTAINS,
                            targetCategoryId = newCategoryId,
                            priority = 10,
                            enabled = true,
                        ),
                    ) + state.rules
                }
            } else {
                state.rules
            }

            state.copy(
                entries = updatedEntries,
                rules = updatedRules,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, updatedEntries, state.fixedExpenses, state.monthlyBudgetCnyFen),
                statusBannerMessage = if (rememberMerchantRule) "已更新分类，以后「${target.merchant}」将自动归类" else "已更新账单",
            )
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
        val money = runCatching { Money.fromDecimalString(amountRaw, currency) }.getOrNull() ?: return
        val fx = FxConverter.toCnyFen(money)
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val entry = LedgerEntry(
            id = id,
            type = type,
            originalAmountMinor = money.amountMinor,
            currency = currency,
            amountCnyFen = fx.amountCnyFen,
            fxRateToCnyMicros = fx.rateToCnyMicros,
            fxRateSource = fx.rateSource,
            merchant = merchant.trim().ifBlank { "手动记账" },
            categoryId = categoryId,
            accountName = accountName.trim().ifBlank { "微信零钱" },
            note = note.trim(),
            occurredAtEpochMs = now,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )
        val source = EntrySource(
            id = UUID.randomUUID().toString(),
            entryId = id,
            sourceType = SourceType.MANUAL,
            paymentChannel = entry.accountName,
            rawMerchant = entry.merchant,
            rawTimestampEpochMs = now,
            fingerprint = "manual:$id",
        )
        _uiState.update { state ->
            val nextEntries = (listOf(entry) + state.entries).sortedByDescending { it.occurredAtEpochMs }
            val nextSources = state.sourcesByEntryId + (id to listOf(source))
            state.copy(
                entries = nextEntries,
                sourcesByEntryId = nextSources,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, nextEntries, state.fixedExpenses, state.monthlyBudgetCnyFen),
                statusBannerMessage = "已记录 ${entry.merchant}",
            )
        }
    }

    fun softDeleteEntry(entryId: String) {
        val now = System.currentTimeMillis()
        _uiState.update { state ->
            val nextEntries = state.entries.map {
                if (it.id == entryId) it.copy(deletedAtEpochMs = now, updatedAtEpochMs = now) else it
            }
            state.copy(
                entries = nextEntries,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, nextEntries, state.fixedExpenses, state.monthlyBudgetCnyFen),
                statusBannerMessage = "已移入软删除",
            )
        }
    }

    fun mergeDuplicateCandidate(candidateId: String) {
        _uiState.update { state ->
            val candidate = state.pendingDuplicates.firstOrNull { it.id == candidateId } ?: return@update state
            val draft = candidate.incomingDraft
            val newSource = EntrySource(
                id = UUID.randomUUID().toString(),
                entryId = candidate.existingEntryId,
                sourceType = draft.sourceType,
                externalTradeNo = draft.externalTradeNo,
                paymentChannel = draft.paymentChannel,
                rawMerchant = draft.merchant,
                rawTimestampEpochMs = draft.occurredAtEpochMs,
                fingerprint = draft.fingerprint,
                rawSnippet = draft.rawSnippet,
                confidence = draft.confidence,
            )
            val existingSources = state.sourcesByEntryId[candidate.existingEntryId].orEmpty()
            val nextSources = state.sourcesByEntryId + (candidate.existingEntryId to (existingSources + newSource))
            val nextPending = state.pendingDuplicates.filterNot { it.id == candidateId }
            state.copy(
                sourcesByEntryId = nextSources,
                pendingDuplicates = nextPending,
                statusBannerMessage = "已合并为同一笔消费并保留双来源凭证",
            )
        }
    }

    fun keepBothDuplicateCandidate(candidateId: String) {
        val now = System.currentTimeMillis()
        _uiState.update { state ->
            val candidate = state.pendingDuplicates.firstOrNull { it.id == candidateId } ?: return@update state
            keptBothFingerprints.add(candidate.pairFingerprint)
            val draft = candidate.incomingDraft
            val fx = if (draft.explicitCnyFen != null) {
                FxConverter.toCnyFen(Money(draft.originalAmountMinor, draft.currency)).copy(amountCnyFen = draft.explicitCnyFen!!)
            } else {
                FxConverter.toCnyFen(Money(draft.originalAmountMinor, draft.currency))
            }
            val newId = UUID.randomUUID().toString()
            val newEntry = LedgerEntry(
                id = newId,
                type = draft.type,
                originalAmountMinor = draft.originalAmountMinor,
                currency = draft.currency,
                amountCnyFen = fx.amountCnyFen,
                fxRateToCnyMicros = fx.rateToCnyMicros,
                fxRateSource = fx.rateSource,
                merchant = draft.merchant,
                categoryId = "food",
                accountName = draft.paymentChannel ?: "微信支付",
                note = draft.note,
                occurredAtEpochMs = draft.occurredAtEpochMs,
                createdAtEpochMs = now,
                updatedAtEpochMs = now,
            )
            val source = EntrySource(
                id = UUID.randomUUID().toString(),
                entryId = newId,
                sourceType = draft.sourceType,
                externalTradeNo = draft.externalTradeNo,
                paymentChannel = draft.paymentChannel,
                rawMerchant = draft.merchant,
                rawTimestampEpochMs = draft.occurredAtEpochMs,
                fingerprint = draft.fingerprint,
            )
            val nextEntries = (listOf(newEntry) + state.entries).sortedByDescending { it.occurredAtEpochMs }
            state.copy(
                entries = nextEntries,
                sourcesByEntryId = state.sourcesByEntryId + (newId to listOf(source)),
                pendingDuplicates = state.pendingDuplicates.filterNot { it.id == candidateId },
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, nextEntries, state.fixedExpenses, state.monthlyBudgetCnyFen),
                statusBannerMessage = "已保留两笔独立消费，下次导入将不再重复询问",
            )
        }
    }

    fun toggleRule(ruleId: String) {
        _uiState.update { state ->
            state.copy(rules = state.rules.map { if (it.id == ruleId) it.copy(enabled = !it.enabled) else it })
        }
    }

    fun deleteRule(ruleId: String) {
        _uiState.update { state ->
            state.copy(rules = state.rules.filterNot { it.id == ruleId })
        }
    }

    fun clearSampleData() {
        _uiState.update { state ->
            state.copy(
                entries = emptyList(),
                sourcesByEntryId = emptyMap(),
                pendingDuplicates = emptyList(),
                isSampleDataLoaded = false,
                metrics = computeMetrics(state.selectedYear, state.selectedMonth, emptyList(), state.fixedExpenses, state.monthlyBudgetCnyFen),
                statusBannerMessage = "已清空示例数据，等待真实消费自动记账",
            )
        }
    }

    fun notifyBillFileSelected(fileName: String, byteCount: Int) {
        _uiState.update {
            it.copy(
                statusBannerMessage = "已读取账单「$fileName」(${byteCount / 1024} KB)，待核心 CSV 引擎合入后自动执行去重导入",
            )
        }
    }

    fun exportBackupJson(): String = json.encodeToString(_uiState.value.entries)

    fun dismissBanner() {
        _uiState.update { it.copy(statusBannerMessage = null) }
    }

    private fun computeMetrics(
        year: Int,
        month: Int,
        entries: List<LedgerEntry>,
        fixedExpenses: List<FixedExpenseItem>,
        monthlyBudgetCnyFen: Long,
    ): MonthlyDashboardMetrics {
        val active = entries.filter { it.deletedAtEpochMs == null }
        val cal = Calendar.getInstance()
        val monthEntries = active.filter { entry ->
            cal.timeInMillis = entry.occurredAtEpochMs
            cal.get(Calendar.YEAR) == year && (cal.get(Calendar.MONTH) + 1) == month
        }

        // Refund netting by linkedEntryId or category fallback
        val refundsByLinkedId = monthEntries
            .filter { it.type == EntryType.REFUND && it.linkedEntryId != null }
            .groupBy { it.linkedEntryId!! }
            .mapValues { (_, list) -> list.sumOf { it.amountCnyFen } }

        val unlinkedRefundTotal = monthEntries
            .filter { it.type == EntryType.REFUND && it.linkedEntryId == null }
            .sumOf { it.amountCnyFen }

        val totalRefunds = monthEntries.filter { it.type == EntryType.REFUND }.sumOf { it.amountCnyFen }
        val totalIncome = monthEntries.filter { it.type == EntryType.INCOME }.sumOf { it.amountCnyFen }

        val expenses = monthEntries.filter { it.type == EntryType.EXPENSE }
        val grossExpense = expenses.sumOf { it.amountCnyFen }
        val netExpense = (grossExpense - totalRefunds).coerceAtLeast(0L)

        val daysInMonth = Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, 1)
        }.getActualMaximum(Calendar.DAY_OF_MONTH)

        val todayCal = Calendar.getInstance()
        val isCurrentMonth = todayCal.get(Calendar.YEAR) == year && (todayCal.get(Calendar.MONTH) + 1) == month
        val currentDay = if (isCurrentMonth) todayCal.get(Calendar.DAY_OF_MONTH).coerceIn(1, daysInMonth) else daysInMonth
        val remainingDaysInclusive = if (isCurrentMonth) (daysInMonth - currentDay + 1).coerceAtLeast(1) else 1

        // Daily series
        val dailyExpenseMap = mutableMapOf<Int, Long>()
        val dailyIncomeMap = mutableMapOf<Int, Long>()
        expenses.forEach { e ->
            cal.timeInMillis = e.occurredAtEpochMs
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val net = (e.amountCnyFen - (refundsByLinkedId[e.id] ?: 0L)).coerceAtLeast(0L)
            dailyExpenseMap[day] = (dailyExpenseMap[day] ?: 0L) + net
        }
        monthEntries.filter { it.type == EntryType.INCOME }.forEach { i ->
            cal.timeInMillis = i.occurredAtEpochMs
            val day = cal.get(Calendar.DAY_OF_MONTH)
            dailyIncomeMap[day] = (dailyIncomeMap[day] ?: 0L) + i.amountCnyFen
        }

        val dailyPoints = (1..daysInMonth).map { day ->
            DailySpendPoint(
                dayOfMonth = day,
                netExpenseCnyFen = dailyExpenseMap[day] ?: 0L,
                incomeCnyFen = dailyIncomeMap[day] ?: 0L,
            )
        }

        // Category breakdowns + top merchants drill-down
        val categoryBreakdowns = expenses
            .groupBy { it.categoryId }
            .map { (catId, catExpenses) ->
                val catNet = catExpenses.sumOf { (it.amountCnyFen - (refundsByLinkedId[it.id] ?: 0L)).coerceAtLeast(0L) }
                val merchants = catExpenses
                    .groupBy { it.merchant }
                    .map { (merchant, list) ->
                        val mNet = list.sumOf { (it.amountCnyFen - (refundsByLinkedId[it.id] ?: 0L)).coerceAtLeast(0L) }
                        MerchantSpend(merchant = merchant, netExpenseCnyFen = mNet, transactionCount = list.size)
                    }
                    .sortedByDescending { it.netExpenseCnyFen }
                    .take(5)
                CategoryBreakdown(
                    categoryId = catId,
                    netExpenseCnyFen = catNet,
                    transactionCount = catExpenses.size,
                    topMerchants = merchants,
                )
            }
            .filter { it.netExpenseCnyFen > 0L }
            .sortedByDescending { it.netExpenseCnyFen }

        // Fixed expenses auto-release check (Leftovers style)
        val unpaidFixed = fixedExpenses.filter { fixed ->
            if (!fixed.enabled) return@filter false
            val kw = fixed.matchMerchantKeyword
            val paidThisMonth = expenses.any { exp ->
                (kw != null && exp.merchant.contains(kw, ignoreCase = true)) ||
                    (exp.categoryId == fixed.categoryId && exp.amountCnyFen == fixed.amountCnyFen)
            }
            !paidThisMonth
        }
        val unpaidFixedTotal = unpaidFixed.sumOf { it.amountCnyFen }
        val remainingSafe = monthlyBudgetCnyFen - netExpense - unpaidFixedTotal
        val dailyAvailable = remainingSafe / remainingDaysInclusive

        return MonthlyDashboardMetrics(
            year = year,
            month = month,
            netExpenseCnyFen = (netExpense - unlinkedRefundTotal * 0L).coerceAtLeast(0L),
            totalIncomeCnyFen = totalIncome,
            refundedCnyFen = totalRefunds,
            dailyAverageExpenseCnyFen = netExpense / currentDay.coerceAtLeast(1),
            safeBudget = SafeBudgetSummary(
                monthlyBudgetCnyFen = monthlyBudgetCnyFen,
                monthNetExpenseCnyFen = netExpense,
                unpaidFixedExpensesCnyFen = unpaidFixedTotal,
                remainingSafeBudgetCnyFen = remainingSafe,
                remainingDaysInclusive = remainingDaysInclusive,
                dailyAvailableCnyFen = dailyAvailable,
                unpaidFixedItems = unpaidFixed,
            ),
            dailyPoints = dailyPoints,
            categoryBreakdowns = categoryBreakdowns,
        )
    }

    private data class ShowcaseSeed(
        val entries: List<LedgerEntry>,
        val sourcesByEntryId: Map<String, List<EntrySource>>,
        val duplicates: List<DuplicateCandidate>,
        val rules: List<CategoryRule>,
        val fixedExpenses: List<FixedExpenseItem>,
    )

    private fun createShowcaseSeed(year: Int, month: Int): ShowcaseSeed {
        fun ts(day: Int, hour: Int, minute: Int): Long = Calendar.getInstance().apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month - 1)
            set(Calendar.DAY_OF_MONTH, day.coerceIn(1, getActualMaximum(Calendar.DAY_OF_MONTH)))
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val today = Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
        val taobaoId = "seed-taobao-1"
        val noodleId = "seed-noodle-1"
        val coffeeId = "seed-coffee-1"
        val appleId = "seed-apple-1"
        val jpyId = "seed-jpy-1"
        val subwayId = "seed-subway-1"
        val mcdId = "seed-mcd-1"
        val refundId = "seed-refund-1"

        val entries = listOf(
            LedgerEntry(
                id = coffeeId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 1600L,
                merchant = "瑞幸咖啡",
                categoryId = "drink",
                accountName = "微信 · 招行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 14),
                createdAtEpochMs = ts(today, 9, 14),
                updatedAtEpochMs = ts(today, 9, 14),
            ),
            LedgerEntry(
                id = noodleId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 2400L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 2400L,
                merchant = "楼下川味面馆",
                categoryId = "food",
                accountName = "微信 · 零钱",
                occurredAtEpochMs = ts(today, 12, 8),
                createdAtEpochMs = ts(today, 12, 8),
                updatedAtEpochMs = ts(today, 12, 8),
            ),
            LedgerEntry(
                id = appleId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 499L,
                currency = CurrencyCode.USD,
                amountCnyFen = 3618L,
                fxRateToCnyMicros = 7_250_000L,
                fxRateSource = "builtin-default",
                merchant = "APPLE.COM/BILL",
                categoryId = "overseas",
                accountName = "招行 Visa 尾号 5678",
                note = "iCloud+ 境外月付",
                occurredAtEpochMs = ts((today - 1).coerceAtLeast(1), 15, 42),
                createdAtEpochMs = ts((today - 1).coerceAtLeast(1), 15, 42),
                updatedAtEpochMs = ts((today - 1).coerceAtLeast(1), 15, 42),
            ),
            LedgerEntry(
                id = taobaoId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 19800L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 19800L,
                merchant = "淘宝旗舰店 · 冬季围巾",
                categoryId = "shopping",
                accountName = "支付宝 · 花呗",
                occurredAtEpochMs = ts((today - 2).coerceAtLeast(1), 21, 15),
                createdAtEpochMs = ts((today - 2).coerceAtLeast(1), 21, 15),
                updatedAtEpochMs = ts((today - 2).coerceAtLeast(1), 21, 15),
            ),
            LedgerEntry(
                id = refundId,
                type = EntryType.REFUND,
                originalAmountMinor = 6800L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 6800L,
                merchant = "淘宝部分退货冲减",
                categoryId = "shopping",
                accountName = "支付宝 · 花呗",
                note = "已关联原订单自动冲减净支出",
                occurredAtEpochMs = ts((today - 1).coerceAtLeast(1), 11, 20),
                linkedEntryId = taobaoId,
                createdAtEpochMs = ts((today - 1).coerceAtLeast(1), 11, 20),
                updatedAtEpochMs = ts((today - 1).coerceAtLeast(1), 11, 20),
            ),
            LedgerEntry(
                id = jpyId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 3500L,
                currency = CurrencyCode.JPY,
                amountCnyFen = 16800L,
                fxRateToCnyMicros = 48_000L,
                fxRateSource = "builtin-default",
                merchant = "AMAZON JP",
                categoryId = "overseas",
                accountName = "中行 JCB 尾号 8812",
                occurredAtEpochMs = ts((today - 3).coerceAtLeast(1), 18, 5),
                createdAtEpochMs = ts((today - 3).coerceAtLeast(1), 18, 5),
                updatedAtEpochMs = ts((today - 3).coerceAtLeast(1), 18, 5),
            ),
            LedgerEntry(
                id = mcdId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 4250L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 4250L,
                merchant = "麦当劳",
                categoryId = "food",
                accountName = "支付宝 · 余额宝",
                occurredAtEpochMs = ts((today - 4).coerceAtLeast(1), 19, 30),
                createdAtEpochMs = ts((today - 4).coerceAtLeast(1), 19, 30),
                updatedAtEpochMs = ts((today - 4).coerceAtLeast(1), 19, 30),
            ),
            LedgerEntry(
                id = subwayId,
                type = EntryType.EXPENSE,
                originalAmountMinor = 600L,
                currency = CurrencyCode.CNY,
                amountCnyFen = 600L,
                merchant = "上海地铁乘车码",
                categoryId = "transport",
                accountName = "支付宝 · 招行卡(1234)",
                occurredAtEpochMs = ts((today - 5).coerceAtLeast(1), 8, 50),
                createdAtEpochMs = ts((today - 5).coerceAtLeast(1), 8, 50),
                updatedAtEpochMs = ts((today - 5).coerceAtLeast(1), 8, 50),
            ),
        ).sortedByDescending { it.occurredAtEpochMs }

        val sources = mapOf(
            coffeeId to listOf(
                EntrySource("s1", coffeeId, SourceType.WECHAT_ACCESSIBILITY, null, "招行储蓄卡(1234)", "瑞幸咖啡", ts(today, 9, 14), "fp-1"),
            ),
            noodleId to listOf(
                EntrySource("s2", noodleId, SourceType.WECHAT_ACCESSIBILITY, null, "零钱", "楼下川味面馆", ts(today, 12, 8), "fp-2"),
                EntrySource("s2b", noodleId, SourceType.WECHAT_BILL_IMPORT, "42000023918827", "零钱", "川味小面馆", ts(today, 12, 8), "fp-2b"),
            ),
            appleId to listOf(
                EntrySource("s3", appleId, SourceType.BANK_SMS_OVERSEAS, null, "招行 Visa 尾号 5678", "APPLE.COM/BILL", ts((today - 1).coerceAtLeast(1), 15, 42), "fp-3"),
            ),
            taobaoId to listOf(
                EntrySource("s4", taobaoId, SourceType.ALIPAY_ACCESSIBILITY, null, "花呗", "淘宝旗舰店", ts((today - 2).coerceAtLeast(1), 21, 15), "fp-4"),
            ),
            refundId to listOf(
                EntrySource("s5", refundId, SourceType.ALIPAY_BILL_IMPORT, "2026122622001488", "花呗", "淘宝退款", ts((today - 1).coerceAtLeast(1), 11, 20), "fp-5"),
            ),
            jpyId to listOf(
                EntrySource("s6", jpyId, SourceType.BANK_SMS_OVERSEAS, null, "中行 JCB 尾号 8812", "AMAZON JP", ts((today - 3).coerceAtLeast(1), 18, 5), "fp-6"),
            ),
            mcdId to listOf(
                EntrySource("s7", mcdId, SourceType.ALIPAY_ACCESSIBILITY, null, "余额宝", "麦当劳", ts((today - 4).coerceAtLeast(1), 19, 30), "fp-7"),
            ),
            subwayId to listOf(
                EntrySource("s8", subwayId, SourceType.ALIPAY_BILL_IMPORT, "2026122222009911", "招行卡(1234)", "上海地铁乘车码", ts((today - 5).coerceAtLeast(1), 8, 50), "fp-8"),
            ),
        )

        val duplicate = DuplicateCandidate(
            id = "dup-1",
            existingEntryId = coffeeId,
            incomingDraft = ParsedTransactionDraft(
                type = EntryType.EXPENSE,
                originalAmountMinor = 1600L,
                currency = CurrencyCode.CNY,
                merchant = "luckin coffee 瑞幸",
                paymentChannel = "招商银行储蓄卡(1234)",
                occurredAtEpochMs = ts(today, 9, 15),
                sourceType = SourceType.WECHAT_BILL_IMPORT,
                externalTradeNo = "42000024998120",
                fingerprint = "fp-dup-coffee",
            ),
            score = 86,
            reasons = listOf("金额完全一致 ¥16.00", "时间相差 58 秒", "商户名高度相似"),
            pairFingerprint = "$coffeeId|fp-dup-coffee",
            status = ReviewStatus.PENDING,
            createdAtEpochMs = ts(today, 9, 20),
        )

        val rules = listOf(
            CategoryRule("r1", "瑞幸自动归类咖啡", "瑞幸", MatchMode.CONTAINS, targetCategoryId = "drink", priority = 10),
            CategoryRule("r2", "地铁/滴滴归类交通", "地铁", MatchMode.CONTAINS, targetCategoryId = "transport", priority = 20),
            CategoryRule("r3", "Apple 境外扣款归类订阅", "APPLE.COM", MatchMode.CONTAINS, SourceType.BANK_SMS_OVERSEAS, targetCategoryId = "overseas", priority = 15),
        )

        val fixedExpenses = listOf(
            FixedExpenseItem("f1", "宽带与话费套餐", 12_900L, dueDayOfMonth = 28, categoryId = "housing", matchMerchantKeyword = "中国电信"),
            FixedExpenseItem("f2", "月末物业与水电预留", 35_000L, dueDayOfMonth = 30, categoryId = "housing", matchMerchantKeyword = "物业"),
        )

        return ShowcaseSeed(entries, sources, listOf(duplicate), rules, fixedExpenses)
    }
}
