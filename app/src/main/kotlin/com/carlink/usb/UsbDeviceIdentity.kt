package com.carlink.usb

import android.hardware.usb.UsbDevice
import com.carlink.diagnostics.Redactor

/**
 * The subset of a [UsbDevice]'s descriptor that Android uses to key a persisted
 * "always open <app> when <device> is connected" association.
 *
 * ## Why this type exists
 *
 * When the user ticks that checkbox, SystemUI's `UsbPermissionActivity` calls
 * `IUsbManager.setDevicePackage(device, packageName, userId)`. The platform side
 * (`UsbProfileGroupSettingsManager`) stores the entry in
 * `/data/system/users/<u>/usb_device_manager.xml` keyed by a `DeviceFilter` built from the
 * device descriptor — vendor id, product id, device class/subclass/protocol, manufacturer
 * name, product name and serial number. On the next attach the platform rebuilds a
 * `DeviceFilter` from the freshly enumerated device and compares. A mismatch in ANY of those
 * fields means the saved association does not match, so the platform falls back to prompting.
 *
 * That is the whole mechanism, and it is entirely platform-side: an ordinary application
 * cannot read, write or repair `usb_device_manager.xml`. What the app *can* do is prove
 * whether the descriptor is stable, because an unstable descriptor is the one root cause
 * that has an in-app remedy (widen the manifest `usb_device_filter` so every identity the
 * Auto Box presents is claimable by the same app).
 *
 * [snapshot] captures exactly the fields the platform keys on, and
 * [UsbAuthorization.recordIdentity] persists the last-seen snapshot so the next boot can diff
 * against it. A diff means "the Auto Box changed USB identity" — the answer to the
 * "does the box change identity during initialization?" question, recorded rather than
 * guessed.
 *
 * Note on [serialNumber]: since API 29 `UsbDevice.getSerialNumber()` throws
 * `SecurityException` unless the caller holds permission for the device, so the value is
 * often unavailable at exactly the moment it matters (before the grant). [SERIAL_UNAVAILABLE]
 * records that state distinctly from a device that genuinely reports no serial
 * ([SERIAL_ABSENT]) — the two have different implications and must not be conflated. The
 * platform reads the real value regardless of app permission, so an unreadable serial here
 * does NOT mean the platform's filter ignores it.
 *
 * A readable serial is a hardware identifier and is never rendered: [describe] and [diff]
 * use [serialKey], a short fingerprint that still answers "same unit as last time?".
 */
data class UsbDeviceIdentity(
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val manufacturerName: String?,
    val productName: String?,
    val serialNumber: String,
    val interfaceCount: Int,
    /** Per-interface `class/subclass/protocol` triples, in descriptor order. */
    val interfaceDescriptors: List<String>,
) {
    /**
     * Stable one-line rendering used both for logging and for the persisted
     * previous-boot comparison. Deliberately excludes [UsbDevice.getDeviceName] (the
     * `/dev/bus/usb/<bus>/<addr>` node), which changes with bus enumeration order and is
     * NOT part of the platform's association key — including it would produce false
     * "identity changed" reports on every reboot.
     */
    fun describe(): String =
        buildString {
            append("VID=0x").append(vendorId.toString(16))
            append(" PID=0x").append(productId.toString(16))
            append(" cls=").append(deviceClass).append('/').append(deviceSubclass)
            append('/').append(deviceProtocol)
            append(" mfr=").append(manufacturerName ?: "·")
            append(" product=").append(productName ?: "·")
            append(" serial=").append(serialKey())
            append(" ifaces=").append(interfaceCount)
            if (interfaceDescriptors.isNotEmpty()) {
                append('[').append(interfaceDescriptors.joinToString(",")).append(']')
            }
        }

    /**
     * Field-by-field diff against [other], as a human-readable list of changes. Empty when
     * the two descriptors would produce the same platform `DeviceFilter` key.
     *
     * [serialNumber] is only compared when both sides were actually readable — a transition
     * to or from [SERIAL_UNAVAILABLE] reflects this app's permission state, not the box's
     * identity, and reporting it as drift would be a false positive.
     */
    fun diff(other: UsbDeviceIdentity): List<String> =
        buildList {
            fun add(
                field: String,
                a: Any?,
                b: Any?,
            ) {
                if (a != b) add("$field: $a → $b")
            }
            add("vendorId", "0x${other.vendorId.toString(16)}", "0x${vendorId.toString(16)}")
            add("productId", "0x${other.productId.toString(16)}", "0x${productId.toString(16)}")
            add("deviceClass", other.deviceClass, deviceClass)
            add("deviceSubclass", other.deviceSubclass, deviceSubclass)
            add("deviceProtocol", other.deviceProtocol, deviceProtocol)
            add("manufacturerName", other.manufacturerName, manufacturerName)
            add("productName", other.productName, productName)
            if (serialNumber != SERIAL_UNAVAILABLE && other.serialNumber != SERIAL_UNAVAILABLE) {
                add("serialNumber", other.serialKey(), serialKey())
            }
            add("interfaceCount", other.interfaceCount, interfaceCount)
            // Not part of the platform's DeviceFilter key, but a changed interface layout
            // is the signature of a staged enumeration (the box re-enumerating into its
            // working configuration), which is worth seeing next to the fields that are.
            add(
                "interfaces",
                other.interfaceDescriptors.joinToString(","),
                interfaceDescriptors.joinToString(","),
            )
        }

    /**
     * [SERIAL_UNAVAILABLE] / [SERIAL_ABSENT] as-is; a real serial as its fingerprint. A value
     * that is already a fingerprint (the persisted form) is returned unchanged.
     */
    fun serialKey(): String =
        when {
            serialNumber == SERIAL_UNAVAILABLE || serialNumber == SERIAL_ABSENT -> serialNumber
            serialNumber.startsWith(Redactor.FINGERPRINT_PREFIX) -> serialNumber
            else -> Redactor.fingerprint(serialNumber)
        }

    companion object {
        /** `UsbDevice.getSerialNumber()` threw `SecurityException` — permission not held yet. */
        const val SERIAL_UNAVAILABLE = "<no-permission>"

        /** The device reports no serial number at all. A descriptor with no serial is
         *  still matchable (the platform filter skips a null serial), so this is benign. */
        const val SERIAL_ABSENT = "<none>"

        fun snapshot(device: UsbDevice): UsbDeviceIdentity {
            val serial =
                try {
                    device.serialNumber ?: SERIAL_ABSENT
                } catch (_: SecurityException) {
                    SERIAL_UNAVAILABLE
                }
            val interfaces =
                (0 until device.interfaceCount).map { i ->
                    val iface = device.getInterface(i)
                    "${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol}"
                }
            return UsbDeviceIdentity(
                vendorId = device.vendorId,
                productId = device.productId,
                deviceClass = device.deviceClass,
                deviceSubclass = device.deviceSubclass,
                deviceProtocol = device.deviceProtocol,
                manufacturerName = device.manufacturerName,
                productName = device.productName,
                serialNumber = serial,
                interfaceCount = device.interfaceCount,
                interfaceDescriptors = interfaces,
            )
        }
    }
}
