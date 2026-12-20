package io.github.xom11.vibedebug.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xom11.vibedebug.R
import io.github.xom11.vibedebug.data.KeepAwakeMode
import io.github.xom11.vibedebug.data.ThemePreference
import io.github.xom11.vibedebug.model.DevState
import io.github.xom11.vibedebug.model.OemBrand
import io.github.xom11.vibedebug.shortcut.HomePinFallbackKind
import io.github.xom11.vibedebug.shortcut.HomePinOutcome
import io.github.xom11.vibedebug.shortcut.QuickSurfaceState
import io.github.xom11.vibedebug.shortcut.QuickTileType
import io.github.xom11.vibedebug.shortcut.TileAddOutcome
import io.github.xom11.vibedebug.ui.theme.AppTheme
import io.github.xom11.vibedebug.ui.theme.MonoFont
import kotlinx.coroutines.launch

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun UsbDebugScreen(
    devState: DevState,
    hasWritePermission: Boolean,
    detectedBrand: OemBrand,
    autoJumpEnabled: Boolean,
    autoJumpPending: Boolean,
    autoOffEnabled: Boolean,
    autoOffMinutes: Int,
    autoOffTargetAtMs: Long,
    keepAwakeOnUsb: Boolean = false,
    keepAwakeMode: KeepAwakeMode = KeepAwakeMode.USB_ONLY,
    themePreference: ThemePreference,
    safeLaunchPackages: List<String>,
    autoAppRulesEnabled: Boolean = false,
    autoRestoreOnExit: Boolean = true,
    hasUsageAccess: Boolean = false,
    isBatteryUnrestricted: Boolean = true,
    quickSurfaceState: QuickSurfaceState = QuickSurfaceState(),
    wirelessWifiWarning: Boolean = false,
    wirelessBlockedTick: Int = 0,
    homePinFallbackTick: Int = 0,
    homePinFallbackKind: HomePinFallbackKind = HomePinFallbackKind.XIAOMI_PERMISSION,
    initialTab: String? = null,
    initialTabTick: Int = 0,
    debugPreviewBanner: String?,
    onRefreshState: () -> Unit,
    onRecheckPermission: () -> Boolean,
    onCancelAutoJump: () -> Unit,
    onAutoJumpChanged: (Boolean) -> Unit,
    onAutoOffEnabledChanged: (Boolean) -> Unit,
    onAutoOffMinutesChanged: (Int) -> Unit,
    onKeepAwakeOnUsbChanged: (Boolean) -> Unit = {},
    onKeepAwakeModeChanged: (KeepAwakeMode) -> Unit = {},
    onThemePreferenceChanged: (ThemePreference) -> Unit,
    onAddSafeLaunchPackage: (String) -> Unit,
    onAddSafeLaunchPackages: (List<String>) -> Unit = { pkgs -> pkgs.forEach(onAddSafeLaunchPackage) },
    onRemoveSafeLaunchPackage: (String) -> Unit,
    onClearSafeLaunchPackages: () -> Unit = {},
    onAutoAppRulesEnabledChanged: (Boolean) -> Unit = {},
    onAutoRestoreOnExitChanged: (Boolean) -> Unit = {},
    onOpenUsageAccessSettings: () -> Unit = {},
    onOpenBatterySettings: () -> Unit = {},
    onOpenBuildNumberScreen: () -> Unit,
    onOpenEnableAdbScreen: () -> Unit,
    onOpenEnableWirelessAdbScreen: () -> Unit,
    onOpenDeveloperOptionsTop: () -> Unit,
    onAddUsbQuickTile: ((TileAddOutcome) -> Unit) -> Unit,
    onAddWirelessQuickTile: ((TileAddOutcome) -> Unit) -> Unit,
    onRemoveQuickTile: (QuickTileType) -> String = { "" },
    onPinHomeWidget: () -> HomePinOutcome = { HomePinOutcome.UNSUPPORTED },
    onOpenHomeShortcutPermissions: () -> Unit = {},
    onScheduleSurfaceRefresh: () -> Unit = {},
    onWatchSafeLaunchPin: (String) -> Unit = {},
    onOpenHomeScreen: () -> Unit = {},
    onSetUsbDebugging: (Boolean) -> Unit,
    onSetWirelessDebugging: (Boolean) -> Unit,
    onSetDeveloperOptions: (Boolean) -> Unit,
    onSetKeepAwake: (Boolean) -> Unit = {},
) {
    val palette = AppTheme.palette
    val context = LocalContext.current
    val resources = LocalResources.current
    var currentTab by rememberSaveable(initialTab) {
        mutableStateOf(AppTab.fromRoute(initialTab))
    }
    LaunchedEffect(initialTab, initialTabTick) {
        if (initialTabTick > 0) {
            currentTab = AppTab.fromRoute(initialTab)
        }
    }
    var manualQsTileLabel by rememberSaveable { mutableStateOf<String?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val showSnackbar: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val showActionSnackbar: (String, String, () -> Unit) -> Unit = { message, actionLabel, onAction ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                withDismissAction = true,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                onAction()
            }
        }
    }

    LaunchedEffect(wirelessBlockedTick) {
        if (wirelessBlockedTick > 0) {
            showSnackbar(resources.getString(R.string.wireless_err_need_wifi))
        }
    }

    BackHandler(enabled = currentTab != AppTab.HOME) {
        currentTab = AppTab.HOME
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
    ) {
        val adaptive = remember(maxWidth, maxHeight) {
            AdaptiveLayoutSpec.fromWindowSize(maxWidth, maxHeight)
        }

        CompositionLocalProvider(LocalAdaptiveLayout provides adaptive) {
            val renderContent: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit = { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    if (debugPreviewBanner != null) {
                        val shape = RoundedCornerShape(10.dp)
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Box(
                                Modifier
                                    .widthIn(max = adaptive.contentMaxWidthDp.dp)
                                    .fillMaxWidth()
                                    .padding(
                                        start = adaptive.horizontalPaddingDp.dp,
                                        end = adaptive.horizontalPaddingDp.dp,
                                        top = 10.dp,
                                    )
                                    .testTag("debug_preview_banner")
                                    .clip(shape)
                                    .background(palette.amberBg)
                                    .border(1.dp, palette.amberBorder, shape)
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = debugPreviewBanner,
                                    fontFamily = MonoFont,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.amberText,
                                )
                            }
                        }
                    }

                    if (autoJumpPending) {
                        val shape = RoundedCornerShape(12.dp)
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            Row(
                                Modifier
                                    .widthIn(max = adaptive.contentMaxWidthDp.dp)
                                    .fillMaxWidth()
                                    .padding(
                                        start = adaptive.horizontalPaddingDp.dp,
                                        end = adaptive.horizontalPaddingDp.dp,
                                        top = 10.dp,
                                    )
                                    .testTag("auto_jump_banner")
                                    .clip(shape)
                                    .background(palette.blueBg)
                                    .border(1.dp, palette.blueBorder, shape)
                                    .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = stringResource(R.string.auto_jump_countdown_notice),
                                    modifier = Modifier.weight(1f),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = palette.blueText,
                                )
                                TextButton(onClick = onCancelAutoJump) {
                                    Text(
                                        text = stringResource(R.string.action_cancel),
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.blue,
                                    )
                                }
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        when (currentTab) {
                            AppTab.HOME -> {
                                HomeTab(
                                    devState = devState,
                                    hasWritePermission = hasWritePermission,
                                    detectedBrand = detectedBrand,
                                    autoJumpEnabled = autoJumpEnabled,
                                    autoOffEnabled = autoOffEnabled,
                                    autoOffMinutes = autoOffMinutes,
                                    autoOffTargetAtMs = autoOffTargetAtMs,
                                    keepAwakeOnUsb = keepAwakeOnUsb,
                                    keepAwakeMode = keepAwakeMode,
                                    wirelessWifiWarning = wirelessWifiWarning,
                                    onRefreshState = onRefreshState,
                                    onNavigateTab = { currentTab = it },
                                    onAutoJumpChanged = onAutoJumpChanged,
                                    onToggleAutoOff = onAutoOffEnabledChanged,
                                    onKeepAwakeOnUsbChanged = onKeepAwakeOnUsbChanged,
                                    onOpenBuildNumberScreen = onOpenBuildNumberScreen,
                                    onOpenEnableAdbScreen = onOpenEnableAdbScreen,
                                    onOpenEnableWirelessAdbScreen = onOpenEnableWirelessAdbScreen,
                                    onOpenDeveloperOptionsTop = onOpenDeveloperOptionsTop,
                                    onSetUsbDebugging = onSetUsbDebugging,
                                    onSetWirelessDebugging = onSetWirelessDebugging,
                                    onSetDeveloperOptions = onSetDeveloperOptions,
                                    onSetKeepAwake = onSetKeepAwake,
                                )
                            }

                            AppTab.SHORTCUTS -> {
                                ShortcutsTab(
                                    devState = devState,
                                    hasWritePermission = hasWritePermission,
                                    safeLaunchPackages = safeLaunchPackages,
                                    autoAppRulesEnabled = autoAppRulesEnabled,
                                    autoRestoreOnExit = autoRestoreOnExit,
                                    hasUsageAccess = hasUsageAccess,
                                    isBatteryUnrestricted = isBatteryUnrestricted,
                                    quickSurfaceState = quickSurfaceState,
                                    homePinFallbackTick = homePinFallbackTick,
                                    homePinFallbackKind = homePinFallbackKind,
                                    onShowSnackbar = showSnackbar,
                                    onShowActionSnackbar = showActionSnackbar,
                                    onShowManualTileDialog = { manualQsTileLabel = it },
                                    onAddUsbTile = onAddUsbQuickTile,
                                    onAddWirelessTile = onAddWirelessQuickTile,
                                    onRemoveTile = onRemoveQuickTile,
                                    onPinHomeWidget = onPinHomeWidget,
                                    onOpenHomeShortcutPermissions = onOpenHomeShortcutPermissions,
                                    onScheduleSurfaceRefresh = onScheduleSurfaceRefresh,
                                    onWatchSafeLaunchPin = onWatchSafeLaunchPin,
                                    onOpenHomeScreen = onOpenHomeScreen,
                                    onAddSafeLaunchPackage = onAddSafeLaunchPackage,
                                    onAddSafeLaunchPackages = onAddSafeLaunchPackages,
                                    onRemoveSafeLaunchPackage = onRemoveSafeLaunchPackage,
                                    onClearSafeLaunchPackages = onClearSafeLaunchPackages,
                                    onAutoAppRulesEnabledChanged = onAutoAppRulesEnabledChanged,
                                    onAutoRestoreOnExitChanged = onAutoRestoreOnExitChanged,
                                    onOpenUsageAccessSettings = onOpenUsageAccessSettings,
                                    onOpenBatterySettings = onOpenBatterySettings,
                                    onOpenDeveloperOptionsTop = onOpenDeveloperOptionsTop,
                                    onRefreshState = onRefreshState,
                                )
                            }

                            AppTab.SETUP -> {
                                SetupTab(
                                    devState = devState,
                                    hasWritePermission = hasWritePermission,
                                    detectedBrand = detectedBrand,
                                    autoOffEnabled = autoOffEnabled,
                                    autoOffMinutes = autoOffMinutes,
                                    keepAwakeOnUsb = keepAwakeOnUsb,
                                    keepAwakeMode = keepAwakeMode,
                                    themePreference = themePreference,
                                    autoJumpEnabled = autoJumpEnabled,
                                    onOpenBuildNumberScreen = onOpenBuildNumberScreen,
                                    onRecheckPermission = onRecheckPermission,
                                    onAutoOffEnabledChanged = onAutoOffEnabledChanged,
                                    onAutoOffMinutesChanged = onAutoOffMinutesChanged,
                                    onKeepAwakeOnUsbChanged = onKeepAwakeOnUsbChanged,
                                    onKeepAwakeModeChanged = onKeepAwakeModeChanged,
                                    onThemePreferenceChanged = onThemePreferenceChanged,
                                    onAutoJumpChanged = onAutoJumpChanged,
                                )
                            }
                        }
                    }
                }
            }

            val renderSnackbarHost: @Composable () -> Unit = {
                SnackbarHost(hostState = snackbarHostState) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = palette.surface2,
                        contentColor = palette.text,
                        actionColor = palette.mint,
                        shape = RoundedCornerShape(12.dp),
                    )
                }
            }

            if (adaptive.navigationChrome == NavigationChrome.SIDE_RAIL) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true },
                ) {
                    SideNavRail(
                        currentTab = currentTab,
                        onSelect = { currentTab = it },
                    )
                    Scaffold(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        containerColor = palette.bg,
                        contentWindowInsets = WindowInsets.systemBars
                            .union(WindowInsets.displayCutout)
                            .only(WindowInsetsSides.Vertical + WindowInsetsSides.End),
                        snackbarHost = renderSnackbarHost,
                        content = renderContent,
                    )
                }
            } else {
                Scaffold(
                    modifier = Modifier
                        .fillMaxSize()
                        .semantics { testTagsAsResourceId = true },
                    containerColor = palette.bg,
                    contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
                    snackbarHost = renderSnackbarHost,
                    bottomBar = {
                        BottomNavBar(
                            currentTab = currentTab,
                            onSelect = { currentTab = it },
                        )
                    },
                    content = renderContent,
                )
            }
        }
    }

    manualQsTileLabel?.let { tileLabel ->
        AlertDialog(
            onDismissRequest = { manualQsTileLabel = null },
            containerColor = palette.surface,
            titleContentColor = palette.text,
            textContentColor = palette.soft,
            title = {
                Text(
                    text = stringResource(R.string.dialog_manual_qs_title),
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.dialog_manual_qs_body, tileLabel),
                    lineHeight = 20.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = { manualQsTileLabel = null },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.mint,
                        contentColor = palette.onMint,
                    ),
                ) {
                    Text(text = stringResource(R.string.action_got_it), fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }
}
