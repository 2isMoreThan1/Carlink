package com.carlink.ocbm

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import android.os.Looper
import com.carlink.navigation.NavigationStateManager
import com.carlink.ocbm.seam.SeamCrypto
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.Message
import com.carlink.protocol.StreamPurpose
import com.carlink.protocol.VideoStreamingSignal
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class)
class OcbmProjectionDriverTest {
    @After
    fun clear() = NavigationStateManager.clear()

    @Test
    fun usbSubscriptionRequestsLanesAndMetadataPublishesActiveLaneBlock() = runBlocking {
        val usb = OcbmAdapter()
        val driver = driver(usb, askForLanes = true)
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            assertEquals(listOf(Ocbm.CT_HELLO, Ocbm.CT_SETTIME, Ocbm.CT_SUBSCRIBE), usb.control.take(3))
            assertTrue(requireNotNull(usb.config).contains("metadata:\n  tier: extended"))
            usb.metadata("""{"kind":"maneuver","index":0,"maneuverType":2,"description":"Take the exit","exitInfo":"23"}""")
            usb.metadata("""{"kind":"laneGuidance","guidanceIndex":9,"index":0,"laneCount":1,"laneStatus":2,"laneAngles":[90]}""")
            usb.metadata("""{"kind":"laneGuidance","guidanceIndex":5,"index":0,"laneCount":2,"laneStatus":0,"laneAngles":[0]}""")
            usb.metadata("""{"kind":"routeGuidance","routeGuidanceState":1,"currentManeuverIndex":0,"laneGuidanceCurrentIndex":5,"presentLaneGuidance":1}""")

            assertTrue(NavigationStateManager.state.value.lanes.isEmpty())
            usb.metadata("""{"kind":"laneGuidance","guidanceIndex":5,"index":1,"laneCount":2,"laneStatus":2,"laneAngles":[0],"laneAngleHighlight":90}""")
            val active = NavigationStateManager.state.value
            assertEquals("Exit 23 · Take the exit", active.stepCue)
            assertEquals(listOf(false, true), active.lanes.map { it.recommended })
            assertEquals(listOf(0, 90), active.lanes.map { it.angle })

            usb.metadata("""{"kind":"routeGuidance","routeGuidanceState":0}""")
            assertTrue(NavigationStateManager.state.value.lanes.isEmpty())
            assertTrue(NavigationStateManager.state.value.isActive)
            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            assertFalse(NavigationStateManager.state.value.isActive)
        } finally {
            driver.stop()
        }
        assertTrue(usb.control.contains(Ocbm.CT_STOP))
    }

    @Test
    fun oemAudioTagsKeepCallsAndSiriOffTheMusicTrack() {
        val tag = ::ocbmAudioPurpose
        assertEquals(StreamPurpose.PHONE_CALL, tag(SeamCrypto.ATYPE_TELEPHONY, 16_000, 1))
        assertEquals(StreamPurpose.SIRI, tag(SeamCrypto.ATYPE_SPEECH_RECOGNITION, 16_000, 1))
        assertEquals(StreamPurpose.SIRI, tag(SeamCrypto.ATYPE_DEFAULT, 16_000, 1))
        assertEquals(StreamPurpose.NAVIGATION, tag(SeamCrypto.ATYPE_DEFAULT, 48_000, 2))
        assertEquals(StreamPurpose.MEDIA, tag(SeamCrypto.ATYPE_COMPATIBILITY, 48_000, 2))
        assertEquals(StreamPurpose.ALERT, tag(SeamCrypto.ATYPE_ALERT, 48_000, 2))
    }

    @Test
    fun ocbmKeepsTheRealBearingForARoundaboutSecondExit() = runBlocking {
        val usb = OcbmAdapter()
        val driver = driver(usb, askForLanes = true)
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            usb.metadata("""{"kind":"maneuver","index":1,"maneuverType":29,"junctionAngles":[0,90],"junctionExitAngle":-90}""")
            usb.metadata("""{"kind":"routeGuidance","routeGuidanceState":1,"currentManeuverIndex":1,"distanceToManeuverM":320}""")
            val state = NavigationStateManager.state.value
            assertEquals(29, state.maneuverType)
            assertEquals(-90, state.exitAngle)
            assertEquals(listOf(0, 90), state.routeManeuver?.entryAngles)
        } finally {
            driver.stop()
        }
    }

    @Test
    fun ocbmListsBothBondsRemembersNameAndSwitchesToTheSelectedAddress() = runBlocking {
        val first = "02:00:00:00:11:22"
        val second = "02:00:00:00:33:44"
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("ocbm_driver_test_phones", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val usb = OcbmAdapter(caps = Ocbm.CAP_PHONE_SWITCH)
        usb.adapterInfo = """{"devices":["$first","${second.lowercase()}"]}"""
        val states = LinkedBlockingQueue<OcbmPhones>()
        val driver = driver(usb, askForLanes = false, phoneNameCache = prefs, phonesChanged = { it?.let(states::add) })
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            val initial = generateSequence { states.poll(2, TimeUnit.SECONDS) }.first { it.loaded }
            assertEquals(listOf(first, second), initial.bonded.map { it.address })
            assertEquals("iPhone · 11:22", initial.bonded.first().name)

            usb.phoneIdentity("""{"deviceID":"${first.lowercase()}","name":"First iPhone"}""")
            val connected = generateSequence { states.poll(2, TimeUnit.SECONDS) }.first { it.activeAddress == first }
            assertEquals("First iPhone", connected.bonded.first().name)
            assertEquals("First iPhone", prefs.getString(first, null))

            assertTrue(driver.sendAutoConnectByBtAddress(second))
            val switch = generateSequence { usb.management.poll(2, TimeUnit.SECONDS) }
                .first { it.first() == Ocbm.MGMT_SWITCH_DEVICE }
            assertEquals(second, switch.copyOfRange(1, switch.size).toString(Charsets.US_ASCII))

            usb.phoneIdentity("""{"deviceID":"$second","name":"Second iPhone"}""")
            val switched = generateSequence { states.poll(2, TimeUnit.SECONDS) }.first { it.activeAddress == second }
            assertEquals("Second iPhone", switched.activeName)
        } finally {
            driver.stop()
        }
        val reopened = OcbmPhoneDirectory(prefs) {}
        assertTrue(reopened.applyAdapterInfo("""{"devices":["$first"]}"""))
        assertEquals("First iPhone", reopened.snapshot.bonded.single().name)
        assertFalse(reopened.applyAdapterInfo("""{"status":"incomplete"}"""))
        assertEquals(first, reopened.snapshot.bonded.single().address)
        assertTrue(reopened.applyAdapterInfo("""{"devices":[]}"""))
        assertTrue(reopened.snapshot.bonded.isEmpty())
    }

    @Test
    fun regularNavigationUsesProvenMetadataWhenLaneRequestIsDisabled() = runBlocking {
        val usb = OcbmAdapter()
        val driver = driver(usb, askForLanes = false)
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            assertTrue(requireNotNull(usb.config).contains("metadata:\n  tier: proven"))
            assertFalse(usb.control.contains(Ocbm.CT_LOG_CTL))
        } finally {
            driver.stop()
        }
    }

    @Test
    fun encryptedVideoReachesTheExistingProjectionSinkAsAnnexB() = runBlocking {
        val usb = OcbmAdapter()
        val frames = LinkedBlockingQueue<ByteArray>()
        val driver = driver(usb, askForLanes = true, video = { frame, size -> frames.offer(frame.copyOf(size)) })
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            val key = ByteArray(32) { 0x5A }
            val stream = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(7L).array()
            usb.video(SeamCrypto.MARK_KEY, key + stream)

            usb.accessUnit(key, sequence = 0, nal = 0x65)

            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x10), frames.poll(2, TimeUnit.SECONDS))
        } finally {
            driver.stop()
        }
    }

    @Test
    fun rendererDropSkipsDependentFramesUntilNextKeyframe() = runBlocking {
        val usb = OcbmAdapter()
        val attempted = LinkedBlockingQueue<Byte>()
        var first = true
        val driver = driver(usb, askForLanes = false, video = { frame, _ ->
            attempted.offer(frame[4])
            val accepted = !first
            first = false
            accepted
        })
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            val key = ByteArray(32) { 0x5A }
            usb.video(SeamCrypto.MARK_KEY, key + ByteArray(8))
            usb.accessUnit(key, sequence = 0, nal = 0x65)
            assertEquals(0x65.toByte(), attempted.poll(2, TimeUnit.SECONDS))

            usb.accessUnit(key, sequence = 1, nal = 0x41)
            usb.accessUnit(key, sequence = 2, nal = 0x65)
            usb.accessUnit(key, sequence = 3, nal = 0x41)
            assertEquals(0x65.toByte(), attempted.poll(2, TimeUnit.SECONDS))
            assertEquals(0x41.toByte(), attempted.poll(2, TimeUnit.SECONDS))
        } finally {
            driver.stop()
        }
    }

    @Test
    fun backgroundVideoIsSkippedWithoutRendererDropsAndResumesOnKeyframe() = runBlocking {
        val usb = OcbmAdapter()
        val ready = AtomicBoolean(true)
        val attempted = LinkedBlockingQueue<Byte>()
        val streaming = LinkedBlockingQueue<Unit>()
        val driver = driver(
            usb,
            askForLanes = false,
            video = { frame, _ -> attempted.offer(frame[4]) },
            videoReady = { ready.get() },
            onMessage = { if (it === VideoStreamingSignal) streaming.offer(Unit) },
        )
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            val key = ByteArray(32) { 0x5A }
            usb.video(SeamCrypto.MARK_KEY, key + ByteArray(8))
            usb.accessUnit(key, sequence = 0, nal = 0x65)
            assertEquals(0x65.toByte(), attempted.poll(2, TimeUnit.SECONDS))
            assertTrue(streaming.poll(2, TimeUnit.SECONDS) != null)

            ready.set(false)
            usb.accessUnit(key, sequence = 1, nal = 0x41)
            assertTrue(streaming.poll(2, TimeUnit.SECONDS) != null)
            assertTrue(attempted.isEmpty())
            assertTrue(usb.keyframeRequests.isEmpty())

            ready.set(true)
            usb.accessUnit(key, sequence = 2, nal = 0x41)
            usb.accessUnit(key, sequence = 3, nal = 0x65)
            assertEquals(0x65.toByte(), attempted.poll(2, TimeUnit.SECONDS))
            assertEquals(Unit, usb.keyframeRequests.poll(2, TimeUnit.SECONDS))
            assertTrue(usb.keyframeRequests.isEmpty())
        } finally {
            driver.stop()
        }
    }

    @Test
    fun zeroWaitVideoPipeShedsAFullQueueAndStillAcceptsLaterFrames() {
        val pipe = com.carlink.ocbm.seam.SeamPipe(1024, queueDepth = 1, stallLimitMs = 0)
        assertTrue(pipe.write(byteArrayOf(1)))
        Thread.currentThread().interrupt()
        try {
            // A timed queue offer would throw here, even with a zero deadline.
            assertFalse(pipe.write(byteArrayOf(2)))
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, pipe.read())
        assertTrue(pipe.write(byteArrayOf(3)))
        assertEquals(3, pipe.read())
        assertEquals(1L, pipe.shed.get())
    }

    @Test
    fun wiredProfileDisablesWirelessPairingAndSendsCurrentDrivingRestrictions() = runBlocking {
        val usb = OcbmAdapter()
        var restricted = true
        var appLimitsEnabled = true
        val driver = driver(usb, askForLanes = true, wiredOnly = true, restricted = { appLimitsEnabled && restricted })
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            assertTrue(requireNotNull(usb.config).contains("wireless: false"))
            assertTrue(requireNotNull(usb.config).contains("enablesVideoPlayback: false"))
            assertFalse(driver.pair(""))
            assertEquals(Ocbm.CMD_LIMITED_UI_ON, usb.commands.poll(2, TimeUnit.SECONDS))

            restricted = false
            driver.syncLimitedUi()
            assertEquals(Ocbm.CMD_LIMITED_UI_OFF, usb.commands.poll(2, TimeUnit.SECONDS))

            restricted = true
            driver.syncLimitedUi()
            assertEquals(Ocbm.CMD_LIMITED_UI_ON, usb.commands.poll(2, TimeUnit.SECONDS))

            appLimitsEnabled = false
            driver.syncLimitedUi()
            assertEquals(Ocbm.CMD_LIMITED_UI_OFF, usb.commands.poll(2, TimeUnit.SECONDS))
        } finally {
            driver.stop()
        }
    }

    @Test
    fun nightModeWritesGlobalAndMainUiAppearance() = runBlocking {
        val usb = OcbmAdapter()
        val driver = driver(usb, askForLanes = false)
        try {
            assertTrue(driver.start(AdapterConfig(), "", emptySet(), 1920, 720))
            assertEquals(Ocbm.CMD_LIMITED_UI_ON, usb.commands.poll(2, TimeUnit.SECONDS))

            for (command in listOf(
                com.carlink.protocol.CommandMapping.ENABLE_NIGHT_MODE,
                com.carlink.protocol.CommandMapping.DISABLE_NIGHT_MODE,
            )) {
                assertTrue(driver.sendCommand(command))
                assertEquals(Ocbm.CMD_NIGHT_MODE, usb.commands.poll(2, TimeUnit.SECONDS))
                assertEquals(Ocbm.CMD_UI_APPEARANCE, usb.commands.poll(2, TimeUnit.SECONDS))
            }
        } finally {
            driver.stop()
        }
    }

    @Test
    fun oemTileCommandIsRecognizedWithoutTreatingVideoAsSettings() {
        val data = java.util.Base64.getDecoder()
        val openSettings = data.decode("YnBsaXN0MDDRAQJUdHlwZVlyZXF1ZXN0VUkICxAAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAGg==")
        val openVideo = data.decode(
            "YnBsaXN0MDDSAQIDBFR0eXBlVnBhcmFtc1lyZXF1ZXN0VUnRBQZTdXJsXnZpZGVvcGxheWJhY2s6CA0SGSMmKgAAAAAAAAEBAAAAAAAAAAcAAAAAAAAAAAAAAAAAAAA5",
        )
        assertTrue(OcbmHostUiRequest.matches(openSettings))
        assertFalse(OcbmHostUiRequest.matches(openSettings.copyOf(openSettings.size - 1)))
        assertFalse(OcbmHostUiRequest.matches(openVideo))
    }

    private fun driver(
        usb: OcbmAdapter,
        askForLanes: Boolean,
        video: (ByteArray, Int) -> Boolean = { _, _ -> true },
        videoReady: () -> Boolean = { true },
        onMessage: (Message) -> Unit = {},
        wiredOnly: Boolean = false,
        restricted: () -> Boolean = { true },
        phoneNameCache: android.content.SharedPreferences? = null,
        phonesChanged: (OcbmPhones?) -> Unit = {},
    ) = OcbmProjectionDriver(
        transport = usb,
        instanceNonce = 42,
        askForLanes = askForLanes,
        wiredOnly = wiredOnly,
        limitedUi = restricted,
        clusterEnabled = { true },
        message = onMessage,
        video = video,
        videoReady = videoReady,
        phoneLeft = {},
        micGate = {},
        status = {},
        pairingState = {},
        error = { throw AssertionError(it) },
        laneRefused = { throw AssertionError("Unexpected lane rejection") },
        phoneNameCache = phoneNameCache,
        phonesChanged = phonesChanged,
    )

    private class OcbmAdapter(private val caps: Int = 0) : RawBulkTransport {
        val management = LinkedBlockingQueue<ByteArray>()
        @Volatile var adapterInfo = """{"devices":[]}"""
        val control = java.util.concurrent.CopyOnWriteArrayList<Byte>()
        val commands = LinkedBlockingQueue<Byte>()
        val keyframeRequests = LinkedBlockingQueue<Unit>()
        var config: String? = null
        private lateinit var receive: (ByteArray, Int) -> Unit
        private var sequence = 0

        override fun setReadHandler(handler: (ByteArray, Int) -> Unit) {
            receive = handler
        }

        override fun setDeadHandler(handler: () -> Unit) = Unit
        override fun start() = Unit
        override fun stop() = Unit

        override fun writeBulk(data: ByteArray): Boolean {
            val reader = Reassembler()
            reader.push(data, data.size)
            val frame = requireNotNull(reader.next())
            if (frame.channel == Ocbm.CH_INPUT) {
                if (frame.payload.firstOrNull() == Ocbm.INPUT_COMMAND) commands.add(frame.payload[1])
                if (frame.payload.firstOrNull() == Ocbm.INPUT_KEYFRAME) keyframeRequests.add(Unit)
            }
            if (frame.channel == Ocbm.CH_MGMT) {
                val verb = frame.payload[0]
                val response = if (verb == Ocbm.MGMT_GET_INFO) {
                    byteArrayOf(Ocbm.MGMT_INFO) + adapterInfo.toByteArray()
                } else {
                    byteArrayOf(Ocbm.MGMT_ACK, verb, 0)
                }
                send(Ocbm.CH_MGMT, response)
                management.add(frame.payload)
            }
            if (frame.channel == Ocbm.CH_CTRL) {
                control.add(frame.payload[0])
                when (frame.payload[0]) {
                    Ocbm.CT_HELLO -> send(
                        Ocbm.CH_CTRL,
                        ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                            .put(Ocbm.CT_HELLO_ACK).put(Ocbm.VERSION).putInt(caps).array(),
                    )
                    Ocbm.CT_SETTIME -> send(Ocbm.CH_CTRL, frame.payload + 0.toByte())
                    Ocbm.CT_SUBSCRIBE -> config = frame.payload.copyOfRange(1, frame.payload.size).toString(Charsets.UTF_8)
                }
            }
            return true
        }

        fun phoneIdentity(json: String) {
            send(Ocbm.CH_CTRL, byteArrayOf(Ocbm.CT_PHONE_IDENT) + json.toByteArray())
        }

        fun metadata(json: String) {
            val bytes = json.toByteArray(Charsets.UTF_8)
            val packet = ByteBuffer.allocate(9 + bytes.size)
                .put(Ocbm.META_SEAM_MAGIC)
                .putInt(bytes.size + 1)
                .put(Ocbm.META_JSON.toByte())
                .put(bytes)
                .array()
            // Metadata records may span OCBM frames, including in their own header.
            send(Ocbm.CH_METADATA, packet.copyOfRange(0, 6))
            send(Ocbm.CH_METADATA, packet.copyOfRange(6, packet.size))
        }

        fun accessUnit(key: ByteArray, sequence: Long, nal: Int) {
            val sequenceBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(sequence).array()
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putLong(sequence).array()
            val header = ByteArray(128).apply { this[5] = 1 }
            val cipher = Cipher.getInstance("ChaCha20-Poly1305")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
            cipher.updateAAD(header)
            val accessUnit = byteArrayOf(0, 0, 0, 2, nal.toByte(), 0x10)
            video(SeamCrypto.MARK_FRAME, sequenceBytes + header + cipher.doFinal(accessUnit))
        }

        fun video(marker: Int, payload: ByteArray) {
            val packet = ByteBuffer.allocate(9 + payload.size)
                .putInt(5 + payload.size)
                .put(SeamCrypto.SEAM_MAGIC)
                .put(marker.toByte())
                .put(payload)
                .array()
            send(Ocbm.CH_VIDEO, packet)
        }

        @Synchronized
        private fun send(channel: Int, payload: ByteArray) {
            val bytes = Framing.frame(channel, Ocbm.F_BOTH, sequence++, payload)
            receive(bytes, bytes.size)
        }
    }
}
