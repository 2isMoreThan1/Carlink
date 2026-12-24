package com.carlink.ui.settings

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.carlink.BuildConfig
import com.carlink.CarlinkManager
import com.carlink.diagnostics.LiveDiagnostics
import com.carlink.protocol.KnownDevices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal const val HUD_ICON_AUTHORITY =
    "com.google.android.apps.automotive.templates.host.ClusterIconContentProvider"

@Composable
internal fun AboutTabContent(context: Context, manager: CarlinkManager, appVersion: String) {
    val window = LocalWindowInfo.current.containerSize
    val wiredOnly by manager.ocbmWiredOnly.collectAsStateWithLifecycle()
    var installed by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var adapter by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    LaunchedEffect(context) {
        installed = withContext(Dispatchers.IO) {
            val packages = context.packageManager
            val iconProvider = packages.resolveContentProvider(HUD_ICON_AUTHORITY, 0)
            listOf(
                "HUD companion" to packages.versionOf("${BuildConfig.APPLICATION_ID}.hud"),
                "HUD artwork provider" to when (iconProvider?.packageName) {
                    context.packageName -> "Built into Carlink"
                    "${BuildConfig.APPLICATION_ID}.hud" -> "Carlink HUD Companion"
                    null -> "Unavailable"
                    else -> iconProvider.packageName
                },
                "GM Templates Host" to packages.versionOf("com.google.android.apps.automotive.templates.host"),
                "Google Play services" to packages.versionOf("com.google.android.gms"),
            )
        }
        while (isActive) {
            adapter = withContext(Dispatchers.IO) {
                val usb = context.getSystemService(UsbManager::class.java)
                val device = usb?.deviceList?.values?.firstOrNull {
                    KnownDevices.isOcbmDevice(it.vendorId, it.productId)
                }
                val version = LiveDiagnostics.lastAdapterFirmware
                listOf(
                    "OCBM adapter" to (device?.let { "CPC200-CCPA · %04x:%04x".format(it.vendorId, it.productId) } ?: "No OCBM adapter detected"),
                    "USB device revision" to (device?.version?.takeIf { it.isNotBlank() } ?: "Unavailable"),
                    "Firmware last reported" to version.takeUnless { it == "none" }.orEmpty().ifBlank { "Unavailable" },
                )
            }
            delay(1_000)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = (maxWidth / 320.dp).toInt().coerceIn(1, 3)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                LoggingControlCard(title = "Infotainment", icon = Icons.Default.Info) {
                    AboutValue("Hardware", "${Build.MANUFACTURER} ${Build.MODEL}")
                    AboutValue("Platform", Build.DEVICE)
                    AboutValue("Android", "${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
                    AboutValue("System build", Build.DISPLAY)
                    AboutValue("Display area", "${window.width} × ${window.height} px")
                    AboutValue("Security patch", Build.VERSION.SECURITY_PATCH.ifBlank { "Unavailable" })
                }
            }
            item {
                LoggingControlCard(title = "Installed software", icon = Icons.Default.Settings) {
                    AboutValue("Carlink", "$appVersion · ${BuildConfig.FLAVOR}")
                    installed.forEach { (label, value) -> AboutValue(label, value) }
                }
            }
            item {
                LoggingControlCard(title = "Adapter", icon = Icons.Default.Usb) {
                    adapter.forEach { (label, value) -> AboutValue(label, value) }
                    AboutValue("Phone connection mode", when (wiredOnly) {
                        true -> "iPhone cable"
                        false -> "Wireless CarPlay"
                        null -> "OCBM session unavailable"
                    })
                }
            }
        }
    }
}

private fun PackageManager.versionOf(packageName: String): String =
    try {
        val info = getPackageInfo(packageName, 0)
        "${info.versionName ?: "Version unavailable"} · build ${info.longVersionCode}"
    } catch (_: PackageManager.NameNotFoundException) {
        "Unavailable"
    }

@Composable
private fun AboutValue(label: String, value: String) {
    Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, modifier = Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyLarge)
}
