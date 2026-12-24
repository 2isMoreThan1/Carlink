package com.carlink.ui.settings

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.carlink.CarlinkManager
import com.carlink.R
import com.carlink.ocbm.OcbmPhones
import com.carlink.protocol.PhoneType
import com.carlink.ui.theme.AutomotiveDimens
import kotlinx.coroutines.delay

/** Connections and known phones on the current adapter. */
@Composable
fun PhonesTabContent(carlinkManager: CarlinkManager) {
    val view = LocalView.current
    val ocbmWiredOnly by carlinkManager.ocbmWiredOnly.collectAsStateWithLifecycle()
    val ocbmPhones by carlinkManager.ocbmPhones.collectAsStateWithLifecycle()
    val pairingCode by carlinkManager.ocbmPairing.collectAsStateWithLifecycle()
    val session by carlinkManager.session.collectAsStateWithLifecycle()
    val pairedDevices by carlinkManager.pairedDevices.collectAsStateWithLifecycle()
    val activeBtMac = session.connectedBtMac
    val activeWifi = session.wifi
    val phoneType = session.phoneType
    val managerState = session.state

    LaunchedEffect(carlinkManager) {
        carlinkManager.refreshDeviceList()
    }

    var isProcessing by remember { mutableStateOf(false) }
    var deviceToRemove by remember { mutableStateOf<CarlinkManager.DeviceInfo?>(null) }
    val isUsbConnected = phoneType != null && activeWifi != 1
    val projectionActive = managerState == CarlinkManager.State.STREAMING ||
        managerState == CarlinkManager.State.DEVICE_CONNECTED
    val ocbm = ocbmPhones
    val devices = if (ocbm != null) {
        ocbm.bonded.map { CarlinkManager.DeviceInfo(it.address, it.name, "CarPlay") }
    } else {
        pairedDevices
    }
    val connectedAddress = if (ocbm != null) ocbm.activeAddress else activeBtMac

    val wirelessConnected = activeWifi == 1 && projectionActive
    val orderedDevices = devices.sortedByDescending { wirelessConnected && it.btMac == connectedAddress }
    val showUnlistedConnection = wirelessConnected && orderedDevices.none { it.btMac == connectedAddress }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cardWidth = (maxWidth - 40.dp).coerceIn(1.dp, 380.dp)
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PhonesSectionHeading("Connected and saved devices")
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isUsbConnected) {
                    item(key = "usb-connected") {
                        LoggingControlCard("Connected by USB", Icons.Default.Usb, Modifier.width(cardWidth)) {
                            Text(
                                if (phoneType == PhoneType.CARPLAY || phoneType == PhoneType.CARPLAY_WIRELESS) "Apple CarPlay"
                                else if (phoneType == PhoneType.ANDROID_AUTO) "Android Auto" else "USB device",
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
                if (showUnlistedConnection) {
                    item(key = "wireless-connected") {
                        LoggingControlCard("Connected wirelessly", Icons.Default.Wifi, Modifier.width(cardWidth)) {
                            Text(ocbm?.activeName ?: "Wireless CarPlay", style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
                if (!isUsbConnected && !showUnlistedConnection && orderedDevices.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            if (ocbm?.refreshing == true) "Reading saved phones…" else "No connected or saved devices.",
                            modifier = Modifier.padding(vertical = 12.dp),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(orderedDevices, key = { it.btMac }) { device ->
                    val isDeviceActive = wirelessConnected && device.btMac == connectedAddress
                    WirelessDeviceCard(
                        device = device,
                        isConnected = isDeviceActive,
                        onTap = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            if (ocbm == null) isProcessing = true
                            if (isDeviceActive) carlinkManager.disconnectPhone()
                            else carlinkManager.connectToDevice(device.btMac)
                        },
                        onRemove = { deviceToRemove = device },
                        modifier = Modifier.width(cardWidth),
                        enabled = if (ocbm != null) !ocbm.actionInProgress else !isProcessing,
                        canConnect = ocbm == null || (ocbmWiredOnly == false && !isUsbConnected),
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            PhonesSectionHeading("Configure a connection")
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                UsbDeviceCard(
                    isConnected = isUsbConnected,
                    phoneType = phoneType.takeIf { isUsbConnected },
                    modifier = Modifier.weight(1f),
                )
                if (ocbm != null) {
                    OcbmPhonesCard(
                        phones = ocbm,
                        wiredOnly = ocbmWiredOnly != false,
                        pairingCode = pairingCode,
                        onPair = carlinkManager::pairOcbm,
                        onRefresh = carlinkManager::refreshDeviceList,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    LoggingControlCard(
                        title = "Pair new phone",
                        icon = Icons.Default.Wifi,
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            "Use your phone’s Bluetooth settings to pair it with the adapter.",
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(managerState, activeBtMac) {
        if (managerState == CarlinkManager.State.STREAMING || managerState == CarlinkManager.State.DISCONNECTED) {
            isProcessing = false
        }
    }
    LaunchedEffect(isProcessing) {
        if (isProcessing) {
            delay(12_000)
            isProcessing = false
        }
    }

    // Hoisted remove confirmation dialog.
    // NOTE: forgetDevice is invoked on the main thread here. CarlinkManager optimistically
    // mutates _deviceList on main while IO-dispatched callbacks may also fire — assumed safe
    // pending audit; 2026-04-20 POTATO logs show no ConcurrentModification/IndexOutOfBounds
    // across 3 sessions. Still warrants an explicit main-thread-only contract on _deviceList.
    deviceToRemove?.let { device ->
        RemoveDeviceDialog(
            deviceName = device.name,
            onConfirm = {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                carlinkManager.forgetDevice(device.btMac)
                deviceToRemove = null
            },
            onDismiss = { deviceToRemove = null },
        )
    }
}

@Composable
private fun PhonesSectionHeading(title: String) {
    Text(
        text = title,
        modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() },
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
    )
}

// ==================== USB Device Card ====================

// Active card background tints
private val CarPlayActiveColor = Color(0xFF1B3A1F) // Dark green tint
private val AndroidAutoActiveColor = Color(0xFF1A2A3D) // Dark blue tint

/**
 * Card representing the wired USB slot.
 *
 * Always rendered as the leftmost card; shows a branded CarPlay / Android Auto icon when a
 * USB phone is connected, greyed-out UsbOff icon otherwise. Non-interactive — the adapter
 * owns USB session lifecycle.
 */
@Composable
private fun UsbDeviceCard(
    isConnected: Boolean,
    phoneType: PhoneType?,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val alpha = if (isConnected) 1f else 0.38f

    val containerColor =
        if (isConnected && phoneType != null) {
            activeCardColor(phoneType)
        } else {
            colorScheme.surfaceContainerLow
        }

    val textColor = if (isConnected) Color.White else colorScheme.onSurface.copy(alpha = alpha)

    Card(
        modifier = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column(
            modifier = Modifier.padding(20.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = if (isConnected) Icons.Default.Usb else Icons.Default.UsbOff,
                contentDescription = null,
                tint = textColor,
                modifier = Modifier.size(32.dp),
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "USB device",
                style =
                    MaterialTheme.typography.headlineSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                    ),
                color = textColor,
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (isConnected && phoneType != null) {
                Text(
                    text = "Connected",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.85f),
                )

                // Push icon to bottom
                Spacer(modifier = Modifier.weight(1f))

                // Show CarPlay or Android Auto branded icon
                Image(
                    painter =
                        painterResource(
                            id =
                                when (phoneType) {
                                    PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> R.drawable.ic_carplay
                                    else -> R.drawable.ic_android_auto
                                },
                        ),
                    contentDescription = phoneType.name,
                    modifier = Modifier.size(48.dp),
                )
            } else {
                Text(
                    text = "No device",
                    style = MaterialTheme.typography.bodyLarge,
                    color = colorScheme.onSurface.copy(alpha = 0.38f),
                )
            }
        }
    }
}

// ==================== Wireless Device Card ====================

/**
 * Card representing a single paired wireless device from the adapter's DevList.
 *
 * Tap toggles connect/disconnect (guarded by [enabled] / isProcessing); Remove confirms
 * forget. Active card tint is chosen by [device.type] string match.
 *
 * FRAGILITY: [CarlinkManager.DeviceInfo.type] is a raw String from
 * CarlinkManager.parseDevList. Any adapter spelling drift ("Carplay", "Android Auto",
 * "CarPlay-W") and alternative types like "HiCar" (listed as valid in the DeviceInfo
 * KDoc) silently fall through to the generic icon/surfaceContainerHighest tint.
 * Suggested fix: map to a DeviceType enum at parseDevList boundary and log unknown
 * values; keep the String on DeviceInfo for debugging.
 */
@Composable
private fun WirelessDeviceCard(
    device: CarlinkManager.DeviceInfo,
    isConnected: Boolean,
    onTap: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    canConnect: Boolean = true,
) {
    val colorScheme = MaterialTheme.colorScheme

    val containerColor =
        if (isConnected) {
            // See class KDoc: String match is fragile — unknown types fall through here.
            when (device.type) {
                "CarPlay" -> CarPlayActiveColor
                "AndroidAuto" -> AndroidAutoActiveColor
                else -> colorScheme.surfaceContainerHighest
            }
        } else {
            colorScheme.surfaceContainer
        }

    Card(
        modifier = modifier,
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        val cardTextColor = if (isConnected) Color.White else colorScheme.onSurface
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    Image(
                        painter = painterResource(
                            id = when (device.type) {
                                "CarPlay" -> R.drawable.ic_carplay
                                "AndroidAuto" -> R.drawable.ic_android_auto
                                else -> R.drawable.ic_phone_projection
                            },
                        ),
                        contentDescription = device.type,
                        modifier = Modifier.size(28.dp),
                    )
                    Text(
                        text = device.name,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = cardTextColor,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = if (isConnected) "Connected"
                    else device.lastConnected?.let { "Last seen: $it" } ?: "Saved",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isConnected) Color.White.copy(alpha = 0.85f) else colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onTap,
                    enabled = enabled && canConnect,
                    modifier = Modifier.heightIn(min = AutomotiveDimens.ButtonMinHeight),
                ) {
                    Text(if (isConnected) "Disconnect" else "Connect")
                }
                OutlinedButton(
                    onClick = onRemove,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = AutomotiveDimens.ButtonMinHeight),
                ) {
                    Text("Remove", color = cardTextColor)
                }
            }
        }
    }
}

// ==================== Empty State ====================

@Composable
private fun OcbmPhonesCard(
    phones: OcbmPhones,
    wiredOnly: Boolean,
    pairingCode: String?,
    onPair: (String) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = when {
        wiredOnly -> "Choose wireless CarPlay in Control to connect a paired iPhone."
        phones.actionInProgress -> "Waiting for the adapter…"
        !pairingCode.isNullOrEmpty() -> phones.feedback ?: "Confirm this code matches the one on your iPhone."
        phones.feedback != null -> phones.feedback
        phones.refreshFailed -> "Could not refresh paired iPhones."
        !phones.loaded -> "Reading paired iPhones from the adapter…"
        else -> "Open Bluetooth settings on the iPhone you want to pair."
    }
    LoggingControlCard(
        title = "Pair a new iPhone",
        icon = Icons.Default.Wifi,
        modifier = modifier,
        contentAlignment = Alignment.CenterHorizontally,
    ) {
        Text(status, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!wiredOnly && pairingCode != null) {
                Button(
                    onClick = { onPair(pairingCode) },
                    enabled = !phones.actionInProgress,
                    modifier = Modifier.heightIn(min = AutomotiveDimens.ButtonMinHeight),
                ) {
                    Text(if (pairingCode.isEmpty()) "Pair new iPhone" else "Confirm $pairingCode")
                }
            }
            OutlinedButton(
                onClick = onRefresh,
                enabled = !phones.refreshing && !phones.actionInProgress,
                modifier = Modifier.heightIn(min = AutomotiveDimens.ButtonMinHeight),
            ) {
                Text("Refresh")
            }
        }
    }
}

/** Returns the active card background color based on phone type. */
@Composable
private fun activeCardColor(phoneType: PhoneType): Color =
    when (phoneType) {
        PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> CarPlayActiveColor
        PhoneType.ANDROID_AUTO -> AndroidAutoActiveColor
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }

// ==================== Dialogs ====================

/**
 * Confirmation dialog for forgetting a paired wireless device.
 *
 * Dismissal paths (onDismissRequest + Cancel button) both route to [onDismiss], which the
 * caller wires to clear the hoisted `deviceToRemove` state — verified consistent.
 */
@Composable
private fun RemoveDeviceDialog(
    deviceName: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        // Back press / scrim tap both clear deviceToRemove via onDismiss.
        onDismissRequest = onDismiss,
        title = { Text("Remove Device") },
        text = {
            Text(
                "Remove \"$deviceName\" from the adapter's paired device list? " +
                    "The adapter will no longer auto-connect to this device.",
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors =
                    ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
            ) {
                Text("Remove")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
