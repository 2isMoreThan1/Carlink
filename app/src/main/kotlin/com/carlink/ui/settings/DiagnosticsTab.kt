package com.carlink.ui.settings

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.carlink.BuildConfig
import com.carlink.diagnostics.CrashReporter
import com.carlink.diagnostics.DiagnosticJournal
import com.carlink.diagnostics.DiagnosticsSnapshot
import com.carlink.diagnostics.FirebaseReachability
import com.carlink.diagnostics.SupportBundle
import com.carlink.logging.FileExportService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

private enum class DiagnosticPage(val label: String) {
    SYSTEM("System"),
    CONNECTIONS("Connections"),
    FIREBASE("Firebase"),
    SUPPORT("Support"),
}

@Composable
private fun DiagnosticSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        content()
        HorizontalDivider(Modifier.padding(top = 8.dp))
    }
}

private const val JOURNAL_TAIL_LINES = 60
private const val UNSENT_CHECK_TIMEOUT_MS = 10_000L

/**
 * Diagnostics tab: the runtime facts every defect investigation starts from, the network
 * probe, and the sanitized support-bundle export. Every build can queue a test report
 * for Crashlytics. Only debug builds can force a crash.
 */
@Composable
internal fun DiagnosticsTabContent(context: Context) {
    val scope = rememberCoroutineScope()
    val colorScheme = MaterialTheme.colorScheme
    var sections by remember { mutableStateOf<List<DiagnosticsSnapshot.Section>>(emptyList()) }
    var journalTail by remember { mutableStateOf<List<String>>(emptyList()) }
    var lastResult by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showCrashConfirm by remember { mutableStateOf(false) }
    var pendingBundle by remember { mutableStateOf<File?>(null) }

    suspend fun refresh() {
        val (snapshot, tail) =
            withContext(Dispatchers.IO) {
                DiagnosticsSnapshot.collect(context) to DiagnosticJournal.tail(JOURNAL_TAIL_LINES)
            }
        sections = snapshot
        journalTail = tail
    }

    fun runAction(
        label: String,
        action: suspend () -> String,
    ) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                lastResult =
                    try {
                        action()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "$label failed: ${e.javaClass.simpleName}: ${e.message}"
                    }
                refresh()
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            val file = pendingBundle
            pendingBundle = null
            if (uri == null || file == null) {
                busy = false
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                lastResult =
                    FileExportService.writeFileToUri(context, uri, file).fold(
                        onSuccess = { "Support bundle exported (${it / 1024} KB)" },
                        onFailure = { "Support bundle export failed: ${it.message}" },
                    )
                busy = false
            }
        }

    var page by rememberSaveable { mutableStateOf(DiagnosticPage.SYSTEM) }
    Column(Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = page.ordinal) {
            DiagnosticPage.entries.forEach { tab ->
                Tab(
                    selected = page == tab,
                    onClick = { page = tab },
                    modifier = Modifier.heightIn(min = 64.dp),
                    text = { Text(tab.label, style = MaterialTheme.typography.titleMedium) },
                )
            }
        }
        key(page) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                lastResult?.let { result ->
                    run {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.small,
                            color = colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = result,
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }

                if (page == DiagnosticPage.FIREBASE) {
                    DiagnosticSection("Crashlytics test report") {
                        Explanation("Queues a test report for Firebase. Crashlytics uploads it after the app process restarts.")
                        FilledTonalButton(modifier = Modifier.heightIn(min = 56.dp), enabled = !busy, onClick = { runAction("Test report") { CrashReporter.runProof().message } }) {
                            Text("Record test report")
                        }

                        if (BuildConfig.DEBUG) {
                            ActionRow {
                                FilledTonalButton(
                                    enabled = !busy,
                                    onClick = {
                                        runAction("Unsent-report check") {
                                            withTimeoutOrNull(UNSENT_CHECK_TIMEOUT_MS) {
                                                suspendCancellableCoroutine { cont ->
                                                    CrashReporter.checkForUnsentReports { if (cont.isActive) cont.resume(it) }
                                                }
                                            } ?: "checkForUnsentReports did not answer within ${UNSENT_CHECK_TIMEOUT_MS / 1000}s"
                                        }
                                    },
                                ) { Text("Check unsent reports") }
                                FilledTonalButton(modifier = Modifier.heightIn(min = 56.dp), enabled = !busy, onClick = { runAction("Send") { CrashReporter.sendUnsentReports() } }) {
                                    Text("Send unsent reports")
                                }
                            }
                            Explanation("Forces an uncaught exception. Reopen Carlink afterwards so the report uploads.")
                            Button(
                                enabled = !busy,
                                onClick = { showCrashConfirm = true },
                                colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                            ) { Text("Force test crash") }
                        }
                    }
                }

                if (page == DiagnosticPage.FIREBASE) {
                    DiagnosticSection("Network path to Firebase") {
                        Explanation("Checks DNS and TLS for Firebase hosts. Use the test report above to verify delivery.")
                        FilledTonalButton(
                            modifier = Modifier.heightIn(min = 56.dp),
                            enabled = !busy,
                            onClick = {
                                runAction("Probe") {
                                    withContext(Dispatchers.IO) { FirebaseReachability.probeAll() }.joinToString("\n") {
                                        "${if (it.ok) "Reachable" else "Failed"} ${it.url} — ${it.outcome} (${it.millis} ms)"
                                    }
                                }
                            },
                        ) { Text("Probe Firebase endpoints") }
                    }
                }

                if (page == DiagnosticPage.SUPPORT) {
                    DiagnosticSection("Support bundle") {
                        Explanation("Mark the log before testing an issue, then export a redacted support bundle.")
                        ActionRow {
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 56.dp),
                                enabled = !busy,
                                onClick = { runAction("Boundary") { "Boundary #${DiagnosticJournal.markBoundary("manual")} written to the journal" } },
                            ) { Text("Mark reproduction boundary") }
                            FilledTonalButton(
                                modifier = Modifier.heightIn(min = 56.dp),
                                enabled = !busy,
                                onClick = {
                                    busy = true
                                    scope.launch {
                                        try {
                                            val file = SupportBundle.build(context)
                                            pendingBundle = file
                                            exportLauncher.launch(file.name)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            lastResult = "Support bundle failed: ${e.javaClass.simpleName}: ${e.message}"
                                            pendingBundle = null
                                            busy = false
                                        }
                                    }
                                },
                            ) { Text("Export support bundle") }
                            TextButton(enabled = !busy, onClick = { scope.launch { refresh() } }) { Text("Refresh") }
                        }
                    }
                }

                sections.filter { section ->
                    when (page) {
                        DiagnosticPage.SYSTEM -> section.title in setOf("Runtime", "Day/night")
                        DiagnosticPage.CONNECTIONS -> section.title in setOf("USB", "Voice", "Session, input and call state")
                        DiagnosticPage.FIREBASE -> section.title == "Firebase / Crashlytics"
                        DiagnosticPage.SUPPORT -> section.title == "History and Crashlytics keys"
                    }
                }.forEach { section ->
                    DiagnosticSection(section.title) {
                        section.rows.forEach { (label, value) -> DiagnosticRow(label, value) }
                    }
                }

                if (page == DiagnosticPage.SUPPORT) {
                    DiagnosticSection("Journal (latest $JOURNAL_TAIL_LINES)") {
                        if (journalTail.isEmpty()) {
                            Explanation("No journal records yet.")
                        } else {
                            Text(
                                text = journalTail.joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showCrashConfirm && BuildConfig.DEBUG) {
        AlertDialog(
            onDismissRequest = { showCrashConfirm = false },
            icon = { Icon(Icons.Default.BugReport, contentDescription = null, tint = colorScheme.error) },
            title = { Text("Force test crash?") },
            text = { Text("Carlink will crash immediately and any CarPlay session ends. Reopen it to upload the report.") },
            confirmButton = {
                Button(
                    onClick = {
                        showCrashConfirm = false
                        CrashReporter.forceTestCrash()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colorScheme.error, contentColor = colorScheme.onError),
                ) { Text("Crash now") }
            },
            dismissButton = { TextButton(onClick = { showCrashConfirm = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionRow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun Explanation(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(vertical = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            text = label,
            modifier = Modifier.weight(0.4f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            modifier = Modifier.weight(0.6f),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
        )
    }
}
