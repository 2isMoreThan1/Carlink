package com.carlink.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DisplaySettings
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PhoneDisabled
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsInputComponent
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VideoSettings
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.carlink.CarlinkManager
import com.carlink.R
import com.carlink.logging.FileLogManager
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import com.carlink.platform.ProjectionAppearance
import com.carlink.ui.components.LoadingSpinner
import com.carlink.ui.settings.AboutTabContent
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.AdapterConfigurationDialog
import com.carlink.ui.settings.DisplayMode
import com.carlink.ui.settings.DisplayModeDialog
import com.carlink.ui.settings.DiagnosticsTabContent
import com.carlink.ui.settings.DisplayModePreference
import com.carlink.ui.settings.LogsTabContent
import com.carlink.ui.settings.PhonesTabContent
import com.carlink.ui.settings.SettingsTab
import com.carlink.ui.theme.AutomotiveDimens
import com.carlink.ui.theme.AppThemePreference
import kotlinx.coroutines.launch

private fun openFiles(context: Context) {
    val systemFileManagers = listOf("com.android.documentsui", "com.google.android.documentsui")
    val intents = systemFileManagers.map { packageName ->
        Intent(Intent.ACTION_MAIN).setClassName(packageName, "com.android.documentsui.files.FilesActivity")
    } + Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_FILES)

    for (intent in intents) {
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: ActivityNotFoundException) {
            // This device doesn't expose this handler.
        } catch (_: SecurityException) {
            // The device or current profile blocks this handler.
        }
    }
    Toast.makeText(context, R.string.files_unavailable, Toast.LENGTH_SHORT).show()
}

/** Settings screen with NavigationRail for device control, display settings, and log management. */
@Composable
fun SettingsScreen(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    initialTab: SettingsTab = SettingsTab.PHONES,
    onNavigateBack: () -> Unit,
    onResetCluster: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit,
) {
    val type = MaterialTheme.typography
    MaterialTheme(
        typography = type.copy(
            headlineMedium = type.headlineMedium.copy(fontSize = 34.sp, lineHeight = 40.sp),
            headlineSmall = type.headlineSmall.copy(fontSize = 28.sp, lineHeight = 34.sp),
            titleLarge = type.titleLarge.copy(fontSize = 26.sp, lineHeight = 32.sp),
            titleMedium = type.titleMedium.copy(fontSize = 21.sp, lineHeight = 27.sp),
            bodyLarge = type.bodyLarge.copy(fontSize = 20.sp, lineHeight = 26.sp),
            bodyMedium = type.bodyMedium.copy(fontSize = 19.sp, lineHeight = 25.sp),
            bodySmall = type.bodySmall.copy(fontSize = 16.sp, lineHeight = 21.sp),
            labelLarge = type.labelLarge.copy(fontSize = 18.sp, lineHeight = 23.sp),
            labelMedium = type.labelMedium.copy(fontSize = 16.sp, lineHeight = 21.sp),
        ),
        content = { SettingsContent(carlinkManager, fileLogManager, initialTab, onNavigateBack, onResetCluster, onReinitForDisplayMode, onResetConnection) },
    )
}

@Composable
private fun SettingsContent(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    initialTab: SettingsTab,
    onNavigateBack: () -> Unit,
    onResetCluster: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit,
    onResetConnection: () -> Unit,
) {
    var selectedTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme

    // Log settings screen entry and tab changes
    LaunchedEffect(Unit) {
        logInfo(
            "[UI_STATE] SettingsScreen opened" +
                " - user is in app settings (NOT viewing CarPlay projection)",
            tag = "UI",
        )
    }

    LaunchedEffect(selectedTab) {
        logInfo("[UI_STATE] Settings tab changed: $selectedTab", tag = "UI")
    }

    // Get app version
    val appVersion =
        remember {
            try {
                val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                "${packageInfo.versionName}+${packageInfo.longVersionCode}"
            } catch (e: PackageManager.NameNotFoundException) {
                // NOTE: inconsistent log tag — all other logWarn/logInfo sites in this file pass
                // tag = "UI". This call omits it and falls back to the default tag. Flagged for
                // a future fix; left as-is to keep this pass comment-only.
                logWarn("[SettingsScreen] Failed to get package info: ${e.message}")
                "Unknown"
            }
        }

    val view = LocalView.current

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colorScheme.surface,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            // Large, labeled targets remain easy to hit on the truck screen.
            val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
            val compactRail = windowWidth < 700.dp
            Column(
                modifier = Modifier.fillMaxHeight().width(if (compactRail) 132.dp else 224.dp).background(colorScheme.surfaceContainerLow),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onNavigateBack()
                    },
                    modifier = Modifier.fillMaxWidth().padding(8.dp).heightIn(min = 60.dp),
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Back", style = MaterialTheme.typography.titleMedium)
                }

                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SettingsTab.visible.forEach { tab ->
                        val selected = selectedTab == tab
                        Surface(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                selectedTab = tab
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                            shape = RoundedCornerShape(18.dp),
                            color = if (selected) colorScheme.primaryContainer else colorScheme.surfaceContainerHigh,
                            contentColor = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface,
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(tab.icon, contentDescription = null, modifier = Modifier.size(if (compactRail) 20.dp else 28.dp))
                                Text(tab.title, style = if (compactRail) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium, maxLines = 2)
                            }
                        }
                    }
                }

                // Close app and version remain distinct from navigation.
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    var showCloseConfirm by remember { mutableStateOf(false) }

                    Button(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            showCloseConfirm = true
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colorScheme.errorContainer,
                            contentColor = colorScheme.onErrorContainer,
                        ),
                    ) {
                        if (!compactRail) {
                            Icon(Icons.Default.Close, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text("Close app", style = MaterialTheme.typography.titleMedium)
                    }

                    if (showCloseConfirm) {
                        AlertDialog(
                            onDismissRequest = { showCloseConfirm = false },
                            title = { Text("Close App?") },
                            text = { Text("This will stop all connections and close the app.") },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        logWarn("[UI_ACTION] Close App confirmed", tag = "UI")
                                        // Graceful teardown: sends 0x0F+0x15 to adapter (see
                                        // AdapterDriver.kt:309-311 + MessageSerializer.kt:297-301).
                                        carlinkManager.stop()
                                        // HAZARD: silent no-op if LocalContext.current is not an
                                        // Activity (e.g. wrapped ContextWrapper). In that case
                                        // stop() still runs but the app window is not closed.
                                        // SettingsScreen is always hosted by MainActivity today, so
                                        // this is a known-safe cast; keep in mind if the hosting
                                        // model changes.
                                        (context as? android.app.Activity)?.finishAffinity()
                                    },
                                ) {
                                    Text("Close", color = colorScheme.error)
                                }
                            },
                            dismissButton = {
                                TextButton(onClick = { showCloseConfirm = false }) {
                                    Text("Cancel")
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        text = "Version:",
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (appVersion.isEmpty()) "- - -" else appVersion,
                        style =
                            MaterialTheme.typography.bodySmall.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                        color = if (appVersion.isEmpty()) colorScheme.onSurfaceVariant else colorScheme.onSurface,
                    )
                }
            }

            // Heading stays visible while each tab scrolls independently.
            Column(modifier = Modifier.fillMaxHeight().weight(1f)) {
                Surface(color = colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                        Text(selectedTab.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        SettingsTab.CONTROL -> ControlTabContent(carlinkManager, onResetCluster, onReinitForDisplayMode, onResetConnection)
                        SettingsTab.PHONES -> PhonesTabContent(carlinkManager)
                        SettingsTab.LOGS -> LogsTabContent(context, fileLogManager)
                        SettingsTab.DIAGNOSTICS -> DiagnosticsTabContent(context)
                        SettingsTab.ABOUT -> AboutTabContent(context, carlinkManager, appVersion)
                    }
                }
            }
        }
    }
}

/**
 * Visual severity class for [ControlButton]. Drives container/content colors only — does not
 * affect behavior or confirmation flow (callers still own any "are you sure?" dialogs).
 *
 * NOTE: the `when(severity)` blocks in [ControlButton] (L631+) are intentionally non-exhaustive
 * on a semantic level but exhaustive on this enum (only two values). Adding a new severity
 * requires extending both `when` arms.
 */
private enum class ButtonSeverity {
    WARNING, // Warning action (tertiary/amber)
    DESTRUCTIVE, // Destructive action (error/red)
}

/**
 * Control tab content: adapter configuration + app control (display mode, reset buttons,
 * reset-connection). Hosts several dialogs (reset-cluster confirm, cluster-nav-off info,
 * adapter-config, display-mode) driven by local state.
 *
 * Recovery controls are disabled while Reset Connection rebuilds the projection manager.
 */
@Composable
private fun ControlTabContent(
    carlinkManager: CarlinkManager,
    onResetCluster: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    // KNOWN UX LIMITATION: `isProcessing` is shared across Disconnect Phone, Disconnect Adapter,
    // Reset Decoder, Reset Cluster, and Reset Connection — but only the Reset Connection
    // onClick actually sets it true (L456/461 below). The other four buttons read it to gate
    // `enabled` and to swap in the spinner, so when Reset Connection is running they all show
    // the spinner and go disabled. They never show their own progress. Fix would be per-action
    // processing flags (e.g. `isResettingConnection`, `isDisconnectingPhone`, …), but that is
    // deliberately out of scope for this pass.
    var isProcessing by remember { mutableStateOf(false) }
    var showResetClusterDialog by remember { mutableStateOf(false) }
    var showClusterNavOffDialog by remember { mutableStateOf(false) }
    val session by carlinkManager.session.collectAsStateWithLifecycle()
    val isDeviceConnected = session.state != CarlinkManager.State.DISCONNECTED
    val ocbmWiredOnly by carlinkManager.ocbmWiredOnly.collectAsStateWithLifecycle()

    val displayModePreference = remember { DisplayModePreference.getInstance(context) }
    // Initial value is the platform-aware default (gminfo37 + AAOS emulator →
    // FULLSCREEN_IMMERSIVE; else SYSTEM_UI_VISIBLE). Flow will overwrite with any
    // persisted user choice on the first emission.
    val displayModeInitial = remember { DisplayMode.platformDefault(context) }
    val currentDisplayMode by displayModePreference.displayModeFlow.collectAsStateWithLifecycle(
        initialValue = displayModeInitial,
    )
    var showDisplayModeDialog by remember { mutableStateOf(false) }
    var showAppearanceDialog by remember { mutableStateOf(false) }
    var appearance by remember(carlinkManager) { mutableStateOf(carlinkManager.projectionAppearance) }
    var appDark by remember { mutableStateOf(AppThemePreference.darkOverride(context)) }
    var audioPriorityEnabled by remember(carlinkManager) { mutableStateOf(carlinkManager.audioPriorityEnabled) }
    var limitCarPlayWhileDriving by remember(carlinkManager) { mutableStateOf(carlinkManager.limitCarPlayWhileDriving) }
    val ocbmMode by carlinkManager.ocbmWiredOnly.collectAsStateWithLifecycle()

    val adapterConfigPreference = remember { AdapterConfigPreference.getInstance(context) }
    var showAdapterConfigDialog by remember { mutableStateOf(false) }
    val clusterNavigationEnabled by adapterConfigPreference.clusterNavigationFlow.collectAsStateWithLifecycle(
        initialValue = adapterConfigPreference.getClusterNavigationSync(),
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val columns = when {
            maxWidth >= 960.dp -> 3
            maxWidth >= 680.dp -> 2
            else -> 1
        }
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                maxItemsInEachRow = columns,
            ) {
                // Adapter Configuration Card (includes device control actions)
                ControlCard(
                    modifier = Modifier.weight(1f),
                    title = "Adapter & phone",
                    icon = Icons.Default.SettingsInputComponent,
                    containerColor = colorScheme.secondaryContainer,
                ) {
                    TextButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                            try {
                                context.startActivity(intent)
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, "Open Android Settings to manage Carlink permissions.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = AutomotiveDimens.ButtonMinHeight),
                    ) {
                        Text("App permissions")
                    }
                    Text(
                        "Microphone for calls and Siri. Location for vehicle GPS forwarding.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    // Configure button
                    FilledTonalButton(
                        onClick = { showAdapterConfigDialog = true },
                        modifier = Modifier.fillMaxWidth().height(AutomotiveDimens.ButtonMinHeight),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Configure adapter",
                            modifier = Modifier.size(AutomotiveDimens.IconSize),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Configure",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    ocbmWiredOnly?.let { wired ->
                        ControlButton(
                            label = if (wired) "Use Wireless CarPlay" else "Use iPhone Cable",
                            icon = Icons.Default.Usb,
                            severity = ButtonSeverity.WARNING,
                            enabled = !isProcessing,
                            isProcessing = false,
                            onClick = { carlinkManager.switchOcbmPhoneConnection(wiredOnly = !wired) },
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                    }

                    ControlButton(
                        label = "Disconnect Phone",
                        icon = Icons.Default.PhoneDisabled,
                        severity = ButtonSeverity.WARNING,
                        enabled = isDeviceConnected && !isProcessing,
                        isProcessing = isProcessing,
                        onClick = {
                            logWarn("[UI_ACTION] Disconnect Phone button clicked", tag = "UI")
                            carlinkManager.disconnectPhone()
                        },
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    ControlButton(
                        label = "Disconnect Adapter",
                        icon = Icons.Default.PowerOff,
                        severity = ButtonSeverity.DESTRUCTIVE,
                        enabled = isDeviceConnected && !isProcessing,
                        isProcessing = isProcessing,
                        onClick = {
                            logWarn("[UI_ACTION] Disconnect Adapter button clicked", tag = "UI")
                            carlinkManager.stop()
                        },
                    )
                }

                // App Control Card
                ControlCard(
                    modifier = Modifier.weight(1f),
                    title = "Display & audio",
                    icon = Icons.Default.DisplaySettings,
                    containerColor = colorScheme.surfaceContainerHigh,
                ) {
                    FilledTonalButton(
                        onClick = { showDisplayModeDialog = true },
                        modifier = Modifier.fillMaxWidth().height(AutomotiveDimens.ButtonMinHeight),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Icon(
                            imageVector =
                                when (currentDisplayMode) {
                                    DisplayMode.SYSTEM_UI_VISIBLE -> Icons.Default.FullscreenExit
                                    DisplayMode.STATUS_BAR_HIDDEN -> Icons.Default.Layers
                                    DisplayMode.NAV_BAR_HIDDEN -> Icons.Default.WebAsset
                                    DisplayMode.FULLSCREEN_IMMERSIVE -> Icons.Default.Fullscreen
                                },
                            contentDescription = "Configure display mode",
                            modifier = Modifier.size(AutomotiveDimens.IconSize),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Display Mode",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Text("App theme", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FilterChip(
                            selected = appDark != true,
                            onClick = {
                                appDark = null
                                AppThemePreference.setDarkOverride(context, null)
                            },
                            label = { Text("Auto · truck") },
                            modifier = Modifier.heightIn(min = 56.dp),
                        )
                        FilterChip(
                            selected = appDark == true,
                            onClick = {
                                appDark = true
                                AppThemePreference.setDarkOverride(context, true)
                            },
                            label = { Text("Dark") },
                            modifier = Modifier.heightIn(min = 56.dp),
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    FilledTonalButton(
                        onClick = { showAppearanceDialog = true },
                        modifier = Modifier.fillMaxWidth().height(AutomotiveDimens.ButtonMinHeight),
                    ) {
                        Text("CarPlay Appearance · ${appearance.label}", style = MaterialTheme.typography.titleMedium)
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 80.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(colorScheme.surfaceContainerLow)
                            .toggleable(
                                value = audioPriorityEnabled,
                                role = Role.Switch,
                                onValueChange = { enabled ->
                                    audioPriorityEnabled = enabled
                                    carlinkManager.setAudioPriorityEnabled(enabled)
                                },
                            )
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Prioritize CPC200 audio", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Raises music and Siri decoder priority. May reduce map video smoothness. No reconnect needed.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = audioPriorityEnabled, onCheckedChange = null)
                    }

                    if (ocbmMode != null) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 80.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colorScheme.surfaceContainerLow)
                                .toggleable(
                                    value = limitCarPlayWhileDriving,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        carlinkManager.setCarPlayDrivingLimit(enabled)
                                        limitCarPlayWhileDriving = carlinkManager.limitCarPlayWhileDriving
                                    },
                                )
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Limit CarPlay while driving", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Ask CarPlay to limit its keyboard, keypad, and lists while driving.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(checked = limitCarPlayWhileDriving, onCheckedChange = null)
                        }
                    }
                }

                ControlCard(modifier = Modifier.weight(1f), title = "Recovery", icon = Icons.Default.VideoSettings) {
                    FilledTonalButton(
                        onClick = { openFiles(context) },
                        modifier = Modifier.fillMaxWidth().height(AutomotiveDimens.ButtonMinHeight),
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.open_files), style = MaterialTheme.typography.titleMedium)
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    ControlButton(
                        label = "Reset Decoder",
                        icon = Icons.Default.VideoSettings,
                        severity = ButtonSeverity.WARNING,
                        enabled = !isProcessing,
                        isProcessing = isProcessing,
                        onClick = {
                            logWarn("[UI_ACTION] Reset Decoder button clicked", tag = "UI")
                            carlinkManager.resetVideoDecoder()
                        },
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    ControlButton(
                        label = "Reset Cluster",
                        icon = Icons.Default.Speed,
                        severity = ButtonSeverity.WARNING,
                        enabled = !isProcessing,
                        isProcessing = isProcessing,
                        onClick = {
                            if (clusterNavigationEnabled) {
                                showResetClusterDialog = true
                            } else {
                                showClusterNavOffDialog = true
                            }
                        },
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    ControlButton(
                        label = "Reset Connection",
                        icon = Icons.Default.Usb,
                        severity = ButtonSeverity.DESTRUCTIVE,
                        enabled = isDeviceConnected && !isProcessing,
                        isProcessing = isProcessing,
                        onClick = {
                            logWarn("[UI_ACTION] Reset Connection button clicked", tag = "UI")
                            isProcessing = true
                            onResetConnection()
                        },
                    )
                }
            }
        }
    }

    if (showAppearanceDialog) {
        AlertDialog(
            onDismissRequest = { showAppearanceDialog = false },
            title = { Text("CarPlay appearance") },
            text = {
                Text(
                    "Auto follows the truck. Light and Dark use a fixed appearance. " +
                        "The Carlink tile on an OCBM adapter picks up its colors when the adapter connects.",
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProjectionAppearance.entries.forEach { option ->
                        FilterChip(
                            selected = appearance == option,
                            onClick = {
                                carlinkManager.setProjectionAppearance(option)
                                appearance = option
                                showAppearanceDialog = false
                            },
                            label = { Text(option.label) },
                            modifier = Modifier.height(AutomotiveDimens.ButtonMinHeight),
                        )
                    }
                }
            },
        )
    }

    // Reset Cluster Confirmation Dialog
    if (showResetClusterDialog) {
        AlertDialog(
            onDismissRequest = { showResetClusterDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Speed,
                    contentDescription = null,
                    tint = colorScheme.tertiary,
                )
            },
            title = { Text("Reset Cluster?") },
            text = {
                Text("The cluster display will be reset. Helper App will reload and take focus momentarily.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        logWarn("[UI_ACTION] Reset Cluster confirmed", tag = "UI")
                        showResetClusterDialog = false
                        onResetCluster()
                    },
                ) {
                    Text("Reset", color = colorScheme.tertiary)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetClusterDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    // Cluster Navigation Off Info Dialog
    if (showClusterNavOffDialog) {
        AlertDialog(
            onDismissRequest = { showClusterNavOffDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Speed,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                )
            },
            title = { Text("Cluster Navigation Off") },
            text = {
                Text("Cluster Navigation is disabled. Enable it in Adapter Configuration to use this feature.")
            },
            confirmButton = {
                TextButton(onClick = { showClusterNavOffDialog = false }) {
                    Text("OK")
                }
            },
        )
    }

    // Adapter Configuration Dialog
    if (showAdapterConfigDialog) {
        AdapterConfigurationDialog(
            adapterConfigPreference = adapterConfigPreference,
            carlinkManager = carlinkManager,
            currentDisplayMode = currentDisplayMode,
            onDismiss = { showAdapterConfigDialog = false },
            onReinitAdapter = {
                showAdapterConfigDialog = false
                onReinitForDisplayMode(currentDisplayMode)
            },
        )
    }

    // Display Mode Dialog with live preview
    if (showDisplayModeDialog) {
        DisplayModeDialog(
            displayModePreference = displayModePreference,
            onDismiss = { showDisplayModeDialog = false },
            onApplyAndRestart = { newMode ->
                showDisplayModeDialog = false
                scope.launch {
                    // Save the new display mode preference
                    displayModePreference.setDisplayMode(newMode)
                    logInfo(
                        "[DISPLAY_REINIT] User applied display mode: ${newMode.name} — " +
                            "reinitializing in-place (no app kill)",
                        tag = "UI",
                    )
                    // Tier-2 session restart: tear down adapter, apply new mode,
                    // recalculate resolution, rebuild CarlinkManager.
                    // Replaces the old Process.killProcess() approach.
                    onReinitForDisplayMode(newMode)
                }
            },
        )
    }
}

/**
 * Material 3 elevated card used as a titled container for groups of control actions
 * (e.g. "Adapter Configuration", "App Control").
 *
 * Renders a leading [icon] + [title] header row, a fixed-height spacer, and then the caller's
 * [content] in a [ColumnScope]. Callers are responsible for laying out their own buttons and
 * inter-button spacing inside [content]. Does not manage any state of its own.
 */
@Composable
private fun ControlCard(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
        ) {
            // Header row
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = title,
                    style =
                        MaterialTheme.typography.headlineSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            content()
        }
    }
}

/**
 * Material 3 action button used inside a [ControlCard]. Swaps its leading icon for a
 * [LoadingSpinner] while [isProcessing] is true, with a fade+scale transition.
 *
 * Colors are picked from [severity]: DESTRUCTIVE uses error container (solid [Button]);
 * WARNING uses tertiary container ([FilledTonalButton]). The button fills the available
 * width and uses [AutomotiveDimens.ButtonMinHeight] to stay within the automotive
 * touch-target spec.
 *
 * Caller contract:
 *   - [enabled] should already factor in any app-level gating (connection state, etc.);
 *     see the redundancy note at the `enabled = enabled && !isProcessing` call sites.
 *   - [isProcessing] controls only the visual swap — this composable does not perform
 *     the work or manage the flag's lifecycle.
 */
@Composable
private fun ControlButton(
    label: String,
    icon: ImageVector,
    severity: ButtonSeverity,
    enabled: Boolean,
    isProcessing: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme

    when (severity) {
        ButtonSeverity.DESTRUCTIVE -> {
            Button(
                onClick = onClick,
                // Redundant-but-intentional: every call site already passes
                // `enabled = X && !isProcessing`. Kept as belt-and-suspenders so the
                // composable is safe against future callers that forget the gate.
                enabled = enabled && !isProcessing,
                modifier =
                    modifier
                        .fillMaxWidth()
                        .height(AutomotiveDimens.ButtonMinHeight),
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = colorScheme.error,
                        contentColor = colorScheme.onError,
                    ),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            ) {
                AnimatedContent(
                    targetState = isProcessing,
                    transitionSpec = {
                        (fadeIn() + scaleIn()).togetherWith(fadeOut() + scaleOut())
                    },
                    label = "iconTransition",
                ) { processing ->
                    if (processing) {
                        LoadingSpinner(
                            size = 24.dp,
                            color = colorScheme.onError,
                        )
                    } else {
                        Icon(
                            imageVector = icon,
                            contentDescription = label,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }

        ButtonSeverity.WARNING -> {
            FilledTonalButton(
                onClick = onClick,
                // Redundant-but-intentional: see note on the DESTRUCTIVE branch above.
                enabled = enabled && !isProcessing,
                modifier =
                    modifier
                        .fillMaxWidth()
                        .height(AutomotiveDimens.ButtonMinHeight),
                colors =
                    ButtonDefaults.filledTonalButtonColors(
                        containerColor = colorScheme.tertiaryContainer,
                        contentColor = colorScheme.onTertiaryContainer,
                    ),
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
            ) {
                AnimatedContent(
                    targetState = isProcessing,
                    transitionSpec = {
                        (fadeIn() + scaleIn()).togetherWith(fadeOut() + scaleOut())
                    },
                    label = "iconTransition",
                ) { processing ->
                    if (processing) {
                        LoadingSpinner(
                            size = 24.dp,
                        )
                    } else {
                        Icon(
                            imageVector = icon,
                            contentDescription = label,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
    }
}
