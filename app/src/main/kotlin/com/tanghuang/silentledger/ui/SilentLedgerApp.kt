package com.tanghuang.silentledger.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tanghuang.silentledger.data.LedgerViewModel
import com.tanghuang.silentledger.ui.screens.AnalyticsScreen
import com.tanghuang.silentledger.ui.screens.DashboardScreen
import com.tanghuang.silentledger.ui.screens.ReviewScreen
import com.tanghuang.silentledger.ui.screens.SettingsScreen
import com.tanghuang.silentledger.ui.theme.LocalSilentPalette
import com.tanghuang.silentledger.ui.theme.SilentLedgerTheme
import com.tanghuang.silentledger.ui.theme.resolveIsNightNocturne
import com.tanghuang.silentledger.ui.weather.LiveWeatherBackground
import com.tanghuang.silentledger.weather.WeatherCondition
import kotlinx.coroutines.delay

enum class AppTab(val label: String) {
    DASHBOARD("概览"),
    ANALYTICS("统计"),
    REVIEW("核对"),
    SETTINGS("设置"),
}

@Composable
fun SilentLedgerApp(viewModel: LedgerViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.DASHBOARD) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onAppResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.statusBannerMessage) {
        if (state.statusBannerMessage != null) {
            delay(3600L)
            viewModel.dismissBanner()
        }
    }

    val isSystemDark = isSystemInDarkTheme()
    val isNightNocturne = resolveIsNightNocturne(
        mode = state.themeMode,
        isSystemDark = isSystemDark,
        isDaylight = state.weather.isDaylight && state.previewWeatherOverride != WeatherCondition.CLEAR_NIGHT,
    )

    SilentLedgerTheme(
        condition = state.effectiveWeatherCondition,
        isNightNocturne = isNightNocturne,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            LiveWeatherBackground(condition = state.effectiveWeatherCondition)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars),
            ) {
                val contentBottom = PaddingValues(bottom = 16.dp)
                when (currentTab) {
                    AppTab.DASHBOARD -> DashboardScreen(
                        state = state,
                        observeSourcesForEntry = viewModel::observeSourcesForEntry,
                        previewRuleForEntry = viewModel::previewRuleForEntry,
                        onShiftMonth = viewModel::shiftMonth,
                        onOpenReview = { currentTab = AppTab.REVIEW },
                        onOpenSettings = { currentTab = AppTab.SETTINGS },
                        onSeedSampleData = viewModel::seedSampleDataForPreview,
                        onUpdateEntryCategory = viewModel::updateEntryCategory,
                        onLinkRefundToExpense = viewModel::linkRefundToExpense,
                        onDeleteEntry = viewModel::softDeleteEntry,
                        onAddManualEntry = viewModel::addManualEntry,
                        bottomPadding = contentBottom,
                    )

                    AppTab.ANALYTICS -> AnalyticsScreen(
                        state = state,
                        onShiftMonth = viewModel::shiftMonth,
                        bottomPadding = contentBottom,
                    )

                    AppTab.REVIEW -> ReviewScreen(
                        state = state,
                        onMergeDuplicate = viewModel::mergeDuplicateCandidate,
                        onKeepBothDuplicate = viewModel::keepBothDuplicateCandidate,
                        onDeferDuplicate = viewModel::deferDuplicateCandidate,
                        onToggleRule = viewModel::toggleRule,
                        onApplyRuleToHistory = viewModel::applyRuleToHistory,
                        onDeleteRule = viewModel::deleteRule,
                        onToggleIgnoreRule = viewModel::toggleIgnoreRule,
                        onAddIgnoreRule = viewModel::addIgnoreRule,
                        onDeleteIgnoreRule = viewModel::deleteIgnoreRule,
                        onRestoreIgnoredEntry = viewModel::restoreIgnoredEntry,
                        onImportStatementUri = viewModel::importOfficialStatement,
                        bottomPadding = contentBottom,
                    )

                    AppTab.SETTINGS -> SettingsScreen(
                        state = state,
                        onSelectThemeMode = viewModel::setThemeMode,
                        onSetNetworkWeatherEnabled = viewModel::setNetworkWeatherEnabled,
                        onSelectWeatherLocationMode = viewModel::setWeatherLocationMode,
                        onLocationPermissionUpdated = viewModel::onLocationPermissionUpdated,
                        onSelectCity = viewModel::selectCity,
                        onSearchCities = viewModel::searchCities,
                        onRefreshWeather = { viewModel.refreshWeather(force = true) },
                        onPreviewWeather = viewModel::setPreviewWeather,
                        onUpdateBudget = viewModel::updateMonthlyBudget,
                        onAddFixedExpense = viewModel::addFixedExpense,
                        onToggleFixedExpense = viewModel::toggleFixedExpense,
                        onDeleteFixedExpense = viewModel::deleteFixedExpense,
                        onRefreshVivoHealth = viewModel::refreshVivoHealth,
                        onSeedSampleData = viewModel::seedSampleDataForPreview,
                        onExportBackupUri = viewModel::exportBackupToUri,
                        onInspectBackupUri = viewModel::inspectBackupUri,
                        onRestoreBackupUri = viewModel::restoreBackupFromUri,
                        bottomPadding = contentBottom,
                    )
                }
            }

            AnimatedVisibility(
                visible = state.statusBannerMessage != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 24.dp, vertical = 82.dp),
            ) {
                val palette = LocalSilentPalette.current
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = palette.navPillFill,
                    border = BorderStroke(0.8.dp, palette.cardBorder),
                ) {
                    Text(
                        text = state.statusBannerMessage.orEmpty(),
                        fontSize = 12.sp,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    )
                }
            }

            FloatingBottomNavBar(
                currentTab = currentTab,
                pendingReviewCount = state.pendingDuplicates.size,
                onSelect = { currentTab = it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            )
        }
    }
}

@Composable
private fun FloatingBottomNavBar(
    currentTab: AppTab,
    pendingReviewCount: Int,
    onSelect: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalSilentPalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = palette.navPillFill,
        border = BorderStroke(0.8.dp, palette.cardBorder),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppTab.entries.forEach { tab ->
                val isSelected = tab == currentTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (isSelected) palette.navActivePill else Color.Transparent)
                        .clickable { onSelect(tab) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = tab.label,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) palette.textPrimary else palette.textMuted,
                        )
                        if (tab == AppTab.REVIEW && pendingReviewCount > 0) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(palette.warning),
                            )
                        }
                    }
                }
            }
        }
    }
}
