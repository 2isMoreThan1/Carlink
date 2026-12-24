package com.carlink.usb

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.carlink.diagnostics.LiveDiagnostics
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUsbManager
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [32],
    application = Application::class,
    shadows = [UsbDeviceWrapperPermissionTest.PermissionUsbManager::class, UsbDeviceWrapperPermissionTest.TestUsbDevice::class],
)
class UsbDeviceWrapperPermissionTest {
    private val context = ApplicationProvider.getApplicationContext<Application>().also {
        // Robolectric doesn't apply the merged AndroidX Core signature permission on API 32.
        shadowOf(it).grantPermissions("${it.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }
    private val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val usb = Shadow.extract<PermissionUsbManager>(manager)
    private val device = Shadow.newInstanceOf(UsbDevice::class.java).apply {
        ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/001/011")
        ReflectionHelpers.setField(this, "mInterfaces", emptyArray<UsbInterface>())
    }
    private val wrapper = UsbDeviceWrapper(context, manager, device) {}

    @Test
    fun automaticConnectDefersPermissionWithoutOpeningDialog() = runBlocking {
        usb.addOrUpdateUsbDevice(device, false)

        assertEquals(UsbDeviceWrapper.OpenResult.PERMISSION_REQUIRED, wrapper.openWithPermission(allowPrompt = false))
        assertNull(usb.permissionRequest)
    }

    @Test
    fun detachCompletesOutstandingPermissionRequestAndCancelsItsCallback() = runBlocking {
        usb.addOrUpdateUsbDevice(device, false)
        val opening = async(start = CoroutineStart.UNDISPATCHED) { wrapper.openWithPermission("surface-ready") }
        val callback = checkNotNull(usb.permissionRequest)

        usb.removeUsbDevice(device)
        context.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(UsbDeviceWrapper.OpenResult.DETACHED, withTimeout(1.seconds) { opening.await() })
        assertTrue(LiveDiagnostics.lastPermissionRequest, "detached (origin=surface-ready" in LiveDiagnostics.lastPermissionRequest)
        assertThrows(PendingIntent.CanceledException::class.java) { callback.send() }
        assertFalse(wrapper.isOpened)
    }

    @Test
    fun systemGrantCompletesAnOutstandingRequestWithoutADialogReply(): Unit = runBlocking {
        usb.addOrUpdateUsbDevice(device, false)
        val opening = async(start = CoroutineStart.UNDISPATCHED) { wrapper.openWithPermission("attach-broadcast") }
        val callback = checkNotNull(usb.permissionRequest)

        usb.addOrUpdateUsbDevice(device, true)

        // The fixture has no USB interface to open. The grant must still finish promptly.
        assertEquals(UsbDeviceWrapper.OpenResult.FAILED, withTimeout(2.seconds) { opening.await() })
        assertTrue(LiveDiagnostics.lastPermissionRequest, "granted (origin=attach-broadcast" in LiveDiagnostics.lastPermissionRequest)
        assertFalse(UsbAuthorization.permissionDialogVisible)
        assertThrows(PendingIntent.CanceledException::class.java) { callback.send() }
    }

    @Test
    fun aCancelledConnectionReleasesPermissionRequestBeforeReplacementConnects() = runBlocking {
        usb.addOrUpdateUsbDevice(device, false)
        val first = async(start = CoroutineStart.UNDISPATCHED) { wrapper.openWithPermission("surface-ready") }
        val retiredCallback = checkNotNull(usb.permissionRequest)

        first.cancelAndJoin()

        assertFalse(UsbAuthorization.permissionDialogVisible)
        assertThrows(PendingIntent.CanceledException::class.java) { retiredCallback.send() }

        val replacement = UsbDeviceWrapper(context, manager, device) {}
        val second = async(start = CoroutineStart.UNDISPATCHED) { replacement.openWithPermission("surface-ready") }
        assertTrue(UsbAuthorization.permissionDialogVisible)
        val activeCallback = checkNotNull(usb.permissionRequest)
        assertTrue(retiredCallback != activeCallback)
        activeCallback.send(context, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(UsbDeviceWrapper.OpenResult.PERMISSION_NOT_GRANTED, withTimeout(1.seconds) { second.await() })
    }

    @Test
    fun answerAfterFortyFiveSecondsStillReachesPermissionRequest() = runBlocking {
        usb.addOrUpdateUsbDevice(device, false)
        val mainLooper = shadowOf(Looper.getMainLooper())
        val opening = async(Dispatchers.Main) { wrapper.openWithPermission("restart") }

        mainLooper.idleFor(Duration.ofSeconds(45))
        assertTrue(UsbAuthorization.permissionDialogVisible)
        assertFalse(opening.isCompleted)
        checkNotNull(usb.permissionRequest).send(context, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
        mainLooper.idle()

        assertEquals(UsbDeviceWrapper.OpenResult.PERMISSION_NOT_GRANTED, withTimeout(1.seconds) { opening.await() })
        assertTrue(LiveDiagnostics.lastPermissionRequest, "denied (origin=restart" in LiveDiagnostics.lastPermissionRequest)
        assertFalse(UsbAuthorization.permissionDialogVisible)
        assertFalse(wrapper.isOpened)
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    @Implements(UsbManager::class)
    class PermissionUsbManager : ShadowUsbManager() {
        var permissionRequest: PendingIntent? = null

        @Implementation
        fun requestPermission(device: UsbDevice, callback: PendingIntent) {
            permissionRequest = callback
        }
    }

    @Suppress("unused")
    @Implements(UsbDevice::class)
    class TestUsbDevice {
        @Implementation
        fun getSerialNumber(): String? = null
    }
}
