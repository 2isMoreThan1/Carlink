package com.carlink.usb

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Resources
import android.os.Build

/**
 * Read-only facts about how this head unit's platform routes attached USB devices.
 *
 * The framework resource `config_UsbDeviceConnectionHandling_component` decides who sees a
 * newly attached device. When it names a component, `UsbHostManager` hands every device to
 * that component instead of running the standard default-handler resolution
 * (`UsbProfileGroupSettingsManager.deviceAttached`). AOSP car products set it to
 * `android.car.usb.handler/.UsbHostManagementActivity` (CarUsbHandler) in
 * `packages/services/Car/car_product/overlay`. CarUsbHandler keeps its own device→app
 * table and, when exactly one installed app's filter matches, grants that app permission
 * itself and starts it, without asking anyone.
 *
 * Consequence for the "Always open Carlink…" checkbox: it writes the standard association
 * (`usb_device_manager.xml`), and on such a head unit the next attach never consults that
 * association, so the tick cannot take effect however often it is saved.
 */
object UsbPlatformInfo {
    const val AOSP_CAR_USB_HANDLER_PACKAGE = "android.car.usb.handler"
    private const val RESOURCE_NAME = "config_UsbDeviceConnectionHandling_component"

    /**
     * The configured connection handler, or null when the platform uses standard routing.
     * Read through the app's own resources first so runtime overlays on `android` apply.
     */
    fun fixedConnectionHandler(context: Context): ComponentName? =
        readHandler(context.resources) ?: readHandler(Resources.getSystem())

    fun handlerPackageState(
        context: Context,
        component: ComponentName?,
    ): String {
        val pkg = component?.packageName ?: return "n/a"
        return try {
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(pkg, 0)
                }
            "installed, version ${info.versionName}"
        } catch (_: PackageManager.NameNotFoundException) {
            "not installed, or not visible to this app"
        }
    }

    private fun readHandler(res: Resources): ComponentName? {
        @Suppress("DiscouragedApi")
        val id = res.getIdentifier(RESOURCE_NAME, "string", "android")
        if (id == 0) return null
        val raw =
            try {
                res.getString(id)
            } catch (_: Resources.NotFoundException) {
                return null
            }
        return if (raw.isBlank()) null else ComponentName.unflattenFromString(raw)
    }
}
