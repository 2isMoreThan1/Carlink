package com.carlink.usb

import com.carlink.diagnostics.Redactor
import com.carlink.protocol.KnownDevices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Descriptor-drift detection.
 *
 * [UsbDeviceIdentity.snapshot] needs a real `UsbDevice`, which cannot be constructed off
 * device — so the snapshot itself is covered by the on-vehicle checklist. What is covered
 * here is the comparison logic, which is what turns two log lines into a root-cause answer.
 */
class UsbDeviceIdentityTest {
    private fun identity(
        vendorId: Int = 0x1314,
        productId: Int = 0x1520,
        deviceClass: Int = 255,
        serial: String = "CPC200ABC",
        interfaces: List<String> = listOf("255/255/255"),
    ) = UsbDeviceIdentity(
        vendorId = vendorId,
        productId = productId,
        deviceClass = deviceClass,
        deviceSubclass = 255,
        deviceProtocol = 255,
        manufacturerName = "Carlinkit",
        productName = "Auto Box",
        serialNumber = serial,
        interfaceCount = interfaces.size,
        interfaceDescriptors = interfaces,
    )

    @Test
    fun `an unchanged descriptor reports no drift`() {
        // This is the diagnostically important case: identical descriptors prove the
        // recurring prompt is NOT the adapter changing identity, which leaves only
        // causes outside the app.
        assertTrue(identity().diff(identity()).isEmpty())
    }

    @Test
    fun `a changed product id is reported in hex, as the filter declares it`() {
        val changes = identity(productId = 0x1521).diff(identity(productId = 0x1520))
        assertEquals(1, changes.size)
        assertTrue(changes.single(), changes.single().contains("0x1520 → 0x1521"))
    }

    @Test
    fun `a re-enumeration into a different interface layout is visible`() {
        // The signature of a staged enumeration: same ids, different interfaces.
        val changes = identity(interfaces = listOf("255/255/255", "2/2/1")).diff(identity())
        assertTrue(changes.any { it.startsWith("interfaceCount") })
        assertTrue(changes.any { it.startsWith("interfaces") })
    }

    @Test
    fun `losing read access to the serial is not reported as drift`() {
        // getSerialNumber() throws without device permission on API 29+, so the value is
        // routinely unreadable before the grant. Reporting that as a descriptor change
        // would point triage at the wrong cause on every single boot.
        val unreadable = identity(serial = UsbDeviceIdentity.SERIAL_UNAVAILABLE)
        assertTrue(unreadable.diff(identity()).isEmpty())
        assertTrue(identity().diff(unreadable).isEmpty())
    }

    @Test
    fun `a genuinely different serial is reported`() {
        val changes = identity(serial = "OTHER").diff(identity(serial = "CPC200ABC"))
        assertTrue(changes.any { it.startsWith("serialNumber") })
    }

    @Test
    fun `describe omits the bus path so a re-enumeration is not a false positive`() {
        // /dev/bus/usb/<bus>/<addr> changes on every enumeration and is not part of the
        // platform's association key.
        val text = identity().describe()
        assertTrue(text.contains("VID=0x1314"))
        assertTrue(text.contains("PID=0x1520"))
        assertTrue("bus path must not appear", !text.contains("/dev/"))
    }

    @Test
    fun `describe renders the serial only as a fingerprint`() {
        // describe() feeds logcat, the journal, Crashlytics keys and the support bundle.
        val text = identity().describe()
        assertTrue(text, text.contains("serial=${Redactor.fingerprint("CPC200ABC")}"))
        assertFalse("raw serial must not appear", text.contains("CPC200ABC"))
    }

    @Test
    fun `a persisted fingerprint matches the raw serial it was made from`() {
        // The previous run is stored with its serial already fingerprinted; comparing it
        // with a fresh snapshot that holds the raw serial must not look like drift.
        val persisted = identity(serial = identity().serialKey())
        assertTrue(identity().diff(persisted).isEmpty())
        assertEquals(persisted.serialKey(), identity().serialKey())
    }

    @Test
    fun `unavailable and absent serials are kept distinct and unhashed`() {
        assertEquals(UsbDeviceIdentity.SERIAL_UNAVAILABLE, identity(serial = UsbDeviceIdentity.SERIAL_UNAVAILABLE).serialKey())
        assertEquals(UsbDeviceIdentity.SERIAL_ABSENT, identity(serial = UsbDeviceIdentity.SERIAL_ABSENT).serialKey())
    }

    @Test
    fun `every VID PID pair the app claims is also declared in the manifest filter`() {
        // KnownDevices gates the runtime attach receiver; res/xml/usb_device_filter.xml
        // gates the platform's default-handler association. A pair present in one but not
        // the other yields a device the app connects to but can never become the default
        // handler for — i.e. a permission prompt that can never be made to stop.
        val declaredInFilter =
            setOf(
                0x1314 to 0x1520,
                0x1314 to 0x1521,
                0x1314 to 0x2d00,
                0x08E4 to 0x01C0,
            )
        assertEquals(declaredInFilter, KnownDevices.DEVICES.toSet())
    }
}
