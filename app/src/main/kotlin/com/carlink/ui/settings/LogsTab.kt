package com.carlink.ui.settings

import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.carlink.diagnostics.UsbLogExport
import com.carlink.logging.FileExportService
import com.carlink.logging.FileLogManager
import com.carlink.logging.LogPreset
import com.carlink.logging.LoggingPreferences
import com.carlink.logging.apply
import com.carlink.logging.logError
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Content for the Logs tab in SettingsScreen.
 * Provides controls for file logging, log level selection, and log file management.
 *
 * Known hazards (documented for future cleanup — do not silently fix):
 *  - Main-thread disk I/O: enable()/disable()/flush()/deleteLogFile() and size queries
 *    run on AndroidUiDispatcher.Main via rememberCoroutineScope(). ANR risk on slow
 *    storage. Fix: wrap in withContext(Dispatchers.IO). See call sites L207-221,
 *    L272-273, L403-407, L581-585.
 *  - LogLevelSelectorDialog uses a hardcoded 2x5 chip grid (L616-631). Adding an
 *    11th LogPreset silently drops it (no exhaustiveness check). Fix: drive from
 *    LogPreset.entries.chunked(5) or similar.
 *  - formatBytes vs formatFileSize are inconsistent (L938 vs L945) — see their docs.
 */
@Composable
internal fun LogsTabContent(
    context: android.content.Context,
    fileLogManager: FileLogManager?,
) {
    val scope = rememberCoroutineScope()
    var logFiles by remember { mutableStateOf(emptyList<File>()) }
    var selectedPaths by remember { mutableStateOf(setOf<String>()) }
    var deleteTargets by remember { mutableStateOf(emptyList<File>()) }
    var isDeleting by remember { mutableStateOf(false) }
    val selectedFiles = logFiles.filter { it.absolutePath in selectedPaths }
    var showLogLevelDialog by remember { mutableStateOf(false) }
    var showDebugWarningDialog by remember { mutableStateOf(false) }
    val colorScheme = MaterialTheme.colorScheme

    var pendingExportFile by remember { mutableStateOf<File?>(null) }
    var isExporting by remember { mutableStateOf(false) }
    val usbExport by UsbLogExport.settings.collectAsStateWithLifecycle()
    val chooseUsbFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch { UsbLogExport.selectFolder(context.applicationContext, uri) }
    }

    val createDocumentLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("text/plain"),
        ) { uri: Uri? ->
            val fileToExport = pendingExportFile
            if (uri != null && fileToExport != null) {
                scope.launch {
                    val result = FileExportService.writeFileToUri(context, uri, fileToExport)
                    result
                        // TODO(cleanup): bytesWritten is unused — rename to `_` in a future cleanup.
                        .onSuccess { bytesWritten ->
                            Toast.makeText(context, "Exported: ${fileToExport.name}", Toast.LENGTH_SHORT).show()
                        }.onFailure { error ->
                            logError("[FILE_EXPORT] Export failed: ${error.message}", tag = "FILE_LOG")
                            Toast.makeText(context, "Export failed: ${error.message}", Toast.LENGTH_SHORT).show()
                        }
                    pendingExportFile = null
                    isExporting = false
                }
            } else {
                logInfo("[FILE_EXPORT] User cancelled document picker", tag = "FILE_LOG")
                pendingExportFile = null
                isExporting = false
            }
        }

    val loggingPreferences = remember { LoggingPreferences.getInstance(context) }
    val isLoggingEnabled by loggingPreferences.loggingEnabledFlow.collectAsStateWithLifecycle(initialValue = false)
    val currentLogLevel by loggingPreferences.logLevelFlow.collectAsStateWithLifecycle(initialValue = LogPreset.SILENT)

    // remember{} with no key is correct: the debuggable flag is immutable for the process lifetime.
    val isDebugBuild =
        remember {
            try {
                val appInfo = context.packageManager.getApplicationInfo(context.packageName, 0)
                (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            } catch (e: PackageManager.NameNotFoundException) {
                logWarn("[SettingsScreen] Failed to check debug build status: ${e.message}")
                false
            }
        }

    val dateFormat = remember { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()) }

    // Seeds once per fileLogManager instance (stable for process lifetime). Subsequent
    // file-list changes driven elsewhere in FileLogManager (e.g. rotation) will NOT
    // re-run this effect, so `logFiles.size` can lag behind the live size readouts
    // at L272-273. Fix: observe a StateFlow from FileLogManager if staleness matters.
    LaunchedEffect(fileLogManager) {
        logFiles = fileLogManager?.getLogFiles() ?: emptyList()
    }

    if (fileLogManager == null) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "File logging not available",
                style = MaterialTheme.typography.bodyLarge,
                color = colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val logListHeight = (maxHeight * 0.48f).coerceAtLeast(144.dp)
        val columns = when {
            maxWidth >= 1_180.dp && logFiles.isNotEmpty() -> 3
            maxWidth >= 740.dp -> 2
            else -> 1
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            maxItemsInEachRow = columns,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            LoggingControlCard(
                title = "Automatic USB export",
                modifier = Modifier.weight(1f),
                icon = Icons.Default.Folder,
                containerColor = colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Save support snapshots to USB", modifier = Modifier.weight(1f))
                    Switch(
                        checked = usbExport.enabled,
                        enabled = usbExport.hasFolder,
                        onCheckedChange = { enabled ->
                            scope.launch { UsbLogExport.setEnabled(context.applicationContext, enabled) }
                        },
                    )
                }
                FilledTonalButton(
                    onClick = {
                        try {
                            chooseUsbFolder.launch(null)
                        } catch (_: android.content.ActivityNotFoundException) {
                            Toast.makeText(context, "This head unit has no folder picker", Toast.LENGTH_SHORT).show()
                        } catch (_: SecurityException) {
                            Toast.makeText(context, "Android blocked access to the folder picker", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
                ) {
                    Text(
                        if (usbExport.hasFolder) "Change USB log folder" else "Choose USB log folder",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                Text(
                    "Exports a redacted snapshot of connection events, errors, and device information when a CarPlay session ends. For USB only, choose a folder and turn this on. Detailed app logs can stay off.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (usbExport.status.isNotEmpty()) {
                    Text(usbExport.status, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                }
            }

            LoggingControlCard(
                title = "Detailed app logs",
                modifier = Modifier.weight(1f),
                icon = Icons.AutoMirrored.Filled.Article,
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Record detailed app logs",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Saves extra debug detail to the radio’s internal storage while enabled. Use Log Files to export these separately when requested.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Switch(
                        checked = isLoggingEnabled,
                        onCheckedChange = { enabled ->
                            // HAZARD: scope is AndroidUiDispatcher.Main. enable() acquires
                            // writerLock, opens FileOutputStream, writes header, and runs
                            // cleanOldLogs() (iterates + deletes). disable() flushes + closes.
                            // getLogFiles() stats the log dir. All synchronous disk I/O on the
                            // main thread — ANR risk on slow storage. Fix: wrap each call in
                            // withContext(Dispatchers.IO).
                            scope.launch {
                                if (enabled && isDebugBuild) {
                                    showDebugWarningDialog = true
                                } else {
                                    loggingPreferences.setLoggingEnabled(enabled)
                                    if (enabled) {
                                        fileLogManager.enable()
                                    } else {
                                        fileLogManager.disable()
                                    }
                                    logFiles = fileLogManager.getLogFiles()
                                }
                            }
                        },
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Column {
                    Text(
                        text = "Log Level",
                        style =
                            MaterialTheme.typography.titleMedium.copy(
                                fontWeight = FontWeight.Medium,
                            ),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        onClick = { showLogLevelDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        color = colorScheme.surfaceContainerHighest,
                        border = BorderStroke(1.dp, colorScheme.outline),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = currentLogLevel.displayName,
                                    style =
                                        MaterialTheme.typography.titleMedium.copy(
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    color = currentLogLevel.color,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = currentLogLevel.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = null,
                                tint = colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                // PERF SMELL: recomputed every recomposition on the main thread.
                // getTotalLogSize() stats every file in the log dir; getCurrentLogFileSize()
                // contends with the 1 Hz flush executor's writerLock. Fix: hoist behind a
                // StateFlow updated on a background dispatcher, or cache via remember with
                // an explicit invalidation key.
                val totalSize = fileLogManager.getTotalLogSize()
                val currentFileSize = fileLogManager.getCurrentLogFileSize()

                if (isLoggingEnabled || logFiles.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.small,
                        color = colorScheme.surfaceContainerHighest,
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Status",
                                style =
                                    MaterialTheme.typography.labelLarge.copy(
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                color = colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            FileLoggingStatusRow(
                                label = "Logging:",
                                value = if (isLoggingEnabled) "Enabled" else "Disabled",
                            )
                            FileLoggingStatusRow(
                                label = "Log files:",
                                value = logFiles.size.toString(),
                            )
                            FileLoggingStatusRow(
                                label = "Total size:",
                                value = formatBytes(totalSize),
                            )
                            if (isLoggingEnabled && currentFileSize > 0) {
                                FileLoggingStatusRow(
                                    label = "Current file:",
                                    value = formatBytes(currentFileSize),
                                )
                            }
                        }
                    }
                }
            }

            // Log Files Card
            if (logFiles.isNotEmpty()) {
                LoggingControlCard(
                    title = "Log Files",
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.Folder,
                ) {
                    val selectionEnabled = !isDeleting && !isExporting
                    val allSelected = selectedFiles.size == logFiles.size
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = {
                                selectedPaths = if (allSelected) emptySet()
                                else logFiles.mapTo(mutableSetOf()) { it.absolutePath }
                            },
                            enabled = selectionEnabled,
                            modifier = Modifier.heightIn(min = 56.dp),
                        ) {
                            Text(if (allSelected) "Clear selection" else "Select all")
                        }
                        Button(
                            onClick = { deleteTargets = selectedFiles },
                            enabled = selectedFiles.isNotEmpty() && selectionEnabled,
                            modifier = Modifier.heightIn(min = 56.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colorScheme.errorContainer,
                                contentColor = colorScheme.onErrorContainer,
                            ),
                        ) {
                            Text(if (isDeleting) "Deleting…" else "Delete selected (${selectedFiles.size})")
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = logListHeight)
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        logFiles.forEach { file ->
                            LogFileItem(
                                file = file,
                                dateFormat = dateFormat,
                                isExportEnabled = !isExporting && !isDeleting,
                                selected = file.absolutePath in selectedPaths,
                                selectionEnabled = selectionEnabled,
                                onCheckedChange = { checked ->
                                    val path = file.absolutePath
                                    selectedPaths = if (checked) selectedPaths + path else selectedPaths - path
                                },
                                onExport = {
                                    if (isDeleting || isExporting) return@LogFileItem
                                    // Check file still exists before export
                                    if (!file.exists()) {
                                        Toast.makeText(context, "File no longer exists", Toast.LENGTH_SHORT).show()
                                        logFiles = fileLogManager.getLogFiles()
                                        return@LogFileItem
                                    }

                                    // SOFT-GATE RACE: `isExporting = true` is set synchronously,
                                    // but the IconButton's `enabled` flag only flips after
                                    // recomposition. A second fast tap in that window can
                                    // stomp `pendingExportFile`. Fix: gate the SAF launcher
                                    // itself (e.g. a MutexOrAtomicRef) instead of the button.
                                    pendingExportFile = file
                                    isExporting = true

                                    // flush() is synchronous — wrap in Dispatchers.IO to keep
                                    // main responsive. Drains the queue before SAF handoff so
                                    // the exported file reflects latest writes.
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            fileLogManager.flush()
                                        }
                                        try {
                                            createDocumentLauncher.launch(file.name)
                                        } catch (e: Exception) {
                                            logError(
                                                "[FILE_EXPORT] Failed to launch document picker: ${e.message}",
                                                tag = "FILE_LOG",
                                            )
                                            Toast.makeText(context, "Cannot open file picker", Toast.LENGTH_SHORT).show()
                                            pendingExportFile = null
                                            isExporting = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    // Log Level Selector Dialog
    if (showLogLevelDialog) {
        LogLevelSelectorDialog(
            currentLevel = currentLogLevel,
            onDismiss = { showLogLevelDialog = false },
            onSelectLevel = { preset ->
                scope.launch {
                    loggingPreferences.setLogLevel(preset)
                    preset.apply()
                    showLogLevelDialog = false
                }
            },
        )
    }

    // Debug Build Warning Dialog
    if (showDebugWarningDialog) {
        AlertDialog(
            onDismissRequest = { showDebugWarningDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = colorScheme.error,
                )
            },
            title = { Text("Debug Build Warning") },
            text = {
                Text(
                    "This is a debug build. File logging will capture additional debug information " +
                        "which may include sensitive data. Only enable this for debugging purposes.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        // HAZARD: same main-thread I/O as the Switch handler above —
                        // enable() + getLogFiles() run synchronously on the UI dispatcher.
                        // Fix: wrap in withContext(Dispatchers.IO).
                        scope.launch {
                            loggingPreferences.setLoggingEnabled(true)
                            fileLogManager.enable()
                            logFiles = fileLogManager.getLogFiles()
                            showDebugWarningDialog = false
                        }
                    },
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = colorScheme.error,
                        ),
                ) {
                    Text("Enable Anyway")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDebugWarningDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (deleteTargets.isNotEmpty()) {
        val count = deleteTargets.size
        AlertDialog(
            onDismissRequest = { deleteTargets = emptyList() },
            title = { Text(if (count == 1) "Delete this log?" else "Delete $count logs?") },
            text = { Text("The selected log files will be permanently deleted from this radio.") },
            dismissButton = { TextButton(onClick = { deleteTargets = emptyList() }) { Text("Cancel") } },
            confirmButton = {
                Button(
                    onClick = {
                        if (isDeleting || isExporting) return@Button
                        val targets = deleteTargets
                        deleteTargets = emptyList()
                        isDeleting = true
                        scope.launch {
                            try {
                                val (deleted, remaining) = withContext(Dispatchers.IO) {
                                    val deleted = targets.filter(fileLogManager::deleteLogFile)
                                    deleted to fileLogManager.getLogFiles()
                                }
                                logFiles = remaining
                                val deletedPaths = deleted.mapTo(mutableSetOf()) { it.absolutePath }
                                selectedPaths = (selectedPaths - deletedPaths).intersect(remaining.map { it.absolutePath }.toSet())
                                val failed = targets.size - deleted.size
                                val result = if (failed == 0) "Deleted ${deleted.size} log file(s)"
                                    else "Deleted ${deleted.size} of ${targets.size}. $failed could not be deleted."
                                Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
                            } finally {
                                isDeleting = false
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                ) { Text("Delete selected") }
            },
        )
    }
}

/**
 * Modal dialog presenting available [LogPreset]s as a 2-column chip grid.
 *
 * HAZARD: the column lists below are hand-maintained against the 10 current
 * LogPreset values. Adding an 11th preset will silently drop it from the UI —
 * there is no compile-time exhaustiveness check (a `when` over LogPreset would
 * fail; two hardcoded lists will not). Fix: drive the grid from
 * `LogPreset.entries.chunked(5)` (or chunked(ceil(n/2))) so new presets are
 * picked up automatically.
 */
@Composable
private fun LogLevelSelectorDialog(
    currentLevel: LogPreset,
    onDismiss: () -> Unit,
    onSelectLevel: (LogPreset) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme

    // WARNING: hand-enumerated — must be kept in sync with LogPreset. See KDoc above.
    val leftColumn =
        listOf(
            LogPreset.SILENT,
            LogPreset.MINIMAL,
            LogPreset.NORMAL,
            LogPreset.DEBUG,
            LogPreset.PERFORMANCE,
        )
    val rightColumn =
        listOf(
            LogPreset.RX_MESSAGES,
            LogPreset.VIDEO_ONLY,
            LogPreset.AUDIO_ONLY,
            LogPreset.PIPELINE_DEBUG,
            LogPreset.CLUSTER_MEDIA,
        )

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier =
                    Modifier
                        .padding(28.dp)
                        .verticalScroll(rememberScrollState()),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Tune,
                        contentDescription = null,
                        tint = colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = "Select Log Level",
                        style =
                            MaterialTheme.typography.headlineSmall.copy(
                                fontWeight = FontWeight.Bold,
                            ),
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                // Two columns with specific preset order
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    // Left column
                    Column(modifier = Modifier.weight(1f)) {
                        leftColumn.forEach { preset ->
                            LogPresetChip(
                                preset = preset,
                                isSelected = preset == currentLevel,
                                onClick = { onSelectLevel(preset) },
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                    // Right column
                    Column(modifier = Modifier.weight(1f)) {
                        rightColumn.forEach { preset ->
                            LogPresetChip(
                                preset = preset,
                                isSelected = preset == currentLevel,
                                onClick = { onSelectLevel(preset) },
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Cancel button aligned right
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                }
            }
        }
    }
}

/**
 * Single selectable chip inside [LogLevelSelectorDialog].
 * Displays the preset's display name, description, and color-coded selection state.
 */
@Composable
private fun LogPresetChip(
    preset: LogPreset,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme

    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (isSelected) preset.color.copy(alpha = 0.15f) else colorScheme.surfaceContainerHighest,
        border =
            BorderStroke(
                width = if (isSelected) 2.dp else 1.dp,
                color = if (isSelected) preset.color else colorScheme.outline,
            ),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(20.dp)
                        .then(
                            if (isSelected) {
                                Modifier.background(preset.color, shape = CircleShape)
                            } else {
                                Modifier.background(Color.Transparent, shape = CircleShape)
                            },
                        ).border(
                            width = 2.dp,
                            color = preset.color,
                            shape = CircleShape,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = colorScheme.surface,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = preset.displayName,
                    style =
                        MaterialTheme.typography.titleSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                        ),
                    color = preset.color,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = preset.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Material 3 card container used as a section wrapper inside the Logs and Diagnostics tabs.
 * Renders an icon + title header followed by caller-provided [content] in a
 * padded column.
 */
@Composable
internal fun LoggingControlCard(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = contentAlignment,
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
                    modifier = Modifier.weight(1f, fill = false),
                    textAlign = if (contentAlignment == Alignment.CenterHorizontally) {
                        androidx.compose.ui.text.style.TextAlign.Center
                    } else androidx.compose.ui.text.style.TextAlign.Start,
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            content()
        }
    }
}

/**
 * Single row in the Log Files list. Shows filename, size + last-modified timestamp,
 * and export/delete icon buttons. `isExportEnabled` is the soft gate driven by
 * the parent's `isExporting` flag — see race note at the call site.
 */
@Composable
private fun LogFileItem(
    file: File,
    dateFormat: SimpleDateFormat,
    isExportEnabled: Boolean = true,
    selected: Boolean,
    selectionEnabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onExport: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = colorScheme.surfaceContainerHighest,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 64.dp)
                    .toggleable(
                        value = selected,
                        enabled = selectionEnabled,
                        role = Role.Checkbox,
                        onValueChange = onCheckedChange,
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Checkbox(checked = selected, onCheckedChange = null, enabled = selectionEnabled)

                Column {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${formatFileSize(file.length())} • ${dateFormat.format(Date(file.lastModified()))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }

            IconButton(
                onClick = onExport,
                enabled = isExportEnabled,
            ) {
                Icon(
                    imageVector = Icons.Default.SaveAlt,
                    contentDescription = "Export",
                    tint = if (isExportEnabled) colorScheme.primary else colorScheme.onSurface.copy(alpha = 0.38f),
                    modifier = Modifier.size(24.dp),
                )
            }

        }
    }
}

/**
 * Label/value row used in the Status panel (logging state, file count, sizes).
 * Spaces label and value to opposite ends of the available width.
 */
@Composable
private fun FileLoggingStatusRow(
    label: String,
    value: String,
) {
    val colorScheme = MaterialTheme.colorScheme

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style =
                MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.Medium,
                ),
        )
    }
}

// ==================== UTILITY FUNCTIONS ====================

/** Human-readable size with unit auto-selected (B / KB / MB). Preferred formatter. */
private fun formatBytes(bytes: Long): String =
    when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

/**
 * Legacy: always renders in KB regardless of magnitude (e.g. a 5 MB file reads as
 * "5120.0 KB"). Kept only to avoid a UX diff at call sites L428 and L875.
 *
 * TODO(cleanup): consolidate on [formatBytes] and delete this function.
 */
private fun formatFileSize(bytes: Long): String {
    val kb = bytes / 1024.0
    return "${String.format(Locale.US, "%.1f", kb)} KB"
}
