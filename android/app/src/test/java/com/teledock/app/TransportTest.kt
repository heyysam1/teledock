package com.teledock.app

import com.teledock.app.data.Transport
import com.teledock.app.protocol.Framing
import com.teledock.app.protocol.PairingClient
import kotlinx.coroutines.runBlocking
import com.teledock.app.protocol.BluetoothDevices
import com.teledock.app.protocol.BtDeviceEntry
import com.teledock.app.protocol.TransportClassify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * (USB + Bluetooth transport) unit tests: honest USB labelling, pill order
 * and slide-back decision, and the length-prefixed framing the RFCOMM stream
 * carries (same framing as TCP.
 */
class TransportTest {

    @Test
    fun pillOrderIsWifiBluetoothUsb() {
        assertEquals(
            listOf(Transport.WIFI, Transport.BLUETOOTH, Transport.USB),
            TransportClassify.PILL_ORDER
        )
    }

    @Test
    fun pillTapSlidesBackUnlessLive() {
        // Tapping the live path stays.
        val stay = TransportClassify.pillTap(Transport.WIFI, Transport.WIFI)
        assertEquals(Transport.WIFI, stay.display)
        assertFalse(stay.revert)
        // Tapping an unavailable path slides there, then back.
        val slide = TransportClassify.pillTap(Transport.WIFI, Transport.BLUETOOTH)
        assertEquals(Transport.BLUETOOTH, slide.display)
        assertTrue(slide.revert)
        val slideUsb = TransportClassify.pillTap(Transport.BLUETOOTH, Transport.USB)
        assertTrue(slideUsb.revert)
        // Disconnected: nothing stays selected.
        val none = TransportClassify.pillTap(null, Transport.USB)
        assertEquals(Transport.USB, none.display)
        assertTrue(none.revert)
    }

    @Test
    fun usbLabellingIsHonest() {
        assertTrue(TransportClassify.isUsbTetheringIp("192.168.42.129"))
        assertTrue(TransportClassify.isUsbTetheringIp("192.168.42.7"))
        assertFalse(TransportClassify.isUsbTetheringIp("192.168.43.1")) // hotspot
        assertFalse(TransportClassify.isUsbTetheringIp("192.168.1.20"))
        assertFalse(TransportClassify.isUsbTetheringIp(null))
        assertFalse(TransportClassify.isUsbTetheringIp("not-an-ip"))

        assertTrue(TransportClassify.isUsbInterfaceName("rndis0"))
        assertTrue(TransportClassify.isUsbInterfaceName("usb0"))
        assertFalse(TransportClassify.isUsbInterfaceName("wlan0"))
        assertFalse(TransportClassify.isUsbInterfaceName(null))

        // RNDIS interface is unambiguous USB.
        assertEquals(
            Transport.USB,
            TransportClassify.classifyTcp("192.168.1.5", null, "rndis0")
        )
        // Tethering subnet + explicit USB selection together: USB.
        assertEquals(
            Transport.USB,
            TransportClassify.classifyTcp("192.168.42.5", Transport.USB)
        )
        // Subnet alone can be a plain LAN: Wi-Fi.
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("192.168.42.5", null)
        )
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("192.168.42.5", Transport.WIFI)
        )
        // USB selection dialling a LAN/QR address: Wi-Fi, no claim.
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("192.168.1.5", Transport.USB)
        )
        // Plain LAN is Wi-Fi; Bluetooth claim over TCP is not trusted.
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("192.168.1.5", null)
        )
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("192.168.1.5", Transport.BLUETOOTH)
        )
    }

    @Test
    fun transportClaimForPairRequest() {
        assertEquals(
            "usb",
            TransportClassify.claimFor(Transport.USB, "192.168.42.5")
        )
        // No USB claim for QR/LAN dials or persisted-label reconnects.
        assertNull(TransportClassify.claimFor(Transport.USB, "192.168.1.5"))
        assertNull(TransportClassify.claimFor(Transport.USB, null))
        assertEquals("bluetooth", TransportClassify.claimFor(Transport.BLUETOOTH))
        assertNull(TransportClassify.claimFor(Transport.WIFI))
        assertNull(TransportClassify.claimFor(null))
    }

    @Test
    fun usbOverAdbReverseLoopbackNeedsNoIp() {
        // The phone dials its own loopback; adb reverse carries it to
        // the PC. Loopback + explicit USB selection is USB with a claim,
        // loopback alone is not.
        assertTrue(TransportClassify.isLoopbackIp("127.0.0.1"))
        assertTrue(TransportClassify.isLoopbackIp("localhost"))
        assertFalse(TransportClassify.isLoopbackIp("192.168.1.5"))
        assertFalse(TransportClassify.isLoopbackIp(null))
        assertEquals(
            Transport.USB,
            TransportClassify.classifyTcp("127.0.0.1", Transport.USB)
        )
        assertEquals(
            Transport.WIFI,
            TransportClassify.classifyTcp("127.0.0.1", null)
        )
        assertEquals(
            "usb",
            TransportClassify.claimFor(Transport.USB, "127.0.0.1")
        )
    }

    @Test
    fun bluetoothListMergesBondedAndDiscovered() {
        // Regression: only bonded devices were listed, so a PC never
        // paired in Android Settings did not show up at all.
        val merged = BluetoothDevices.merge(
            bonded = listOf(
                BtDeviceEntry("AA:BB:CC:DD:EE:01", "Headphones", true, false)
            ),
            discovered = listOf(
                BtDeviceEntry("aa:bb:cc:dd:ee:01", "Headphones", true, true),
                BtDeviceEntry("AA:BB:CC:DD:EE:02", "My PC", false, true),
                BtDeviceEntry("AA:BB:CC:DD:EE:03", null, false, true)
            )
        )
        assertEquals(3, merged.size)
        // Bonded first, then nearby by name; duplicates merged.
        assertEquals("Headphones", merged[0].displayName)
        assertTrue(merged[0].bonded && merged[0].discovered)
        assertEquals("AA:BB:CC:DD:EE:03", merged[1].displayName)
        assertEquals("My PC", merged[2].displayName)
        assertFalse(merged[2].bonded)
    }

    @Test
    fun framingOverBluetoothLikeStream() {
        // The RFCOMM stream carries the same u32-BE length-prefixed frames;
        // partial reads must reassemble exactly.
        val out = ByteArrayOutputStream()
        val dataOut = DataOutputStream(out)
        Framing.write(dataOut, "first".toByteArray())
        Framing.write(dataOut, ByteArray(5000) { (it % 251).toByte() })
        Framing.write(dataOut, "শেষ".toByteArray())

        val input = DataInputStream(ByteArrayInputStream(out.toByteArray()))
        assertEquals("first", Framing.read(input)!!.toString(Charsets.UTF_8))
        val big = Framing.read(input)!!
        assertEquals(5000, big.size)
        assertEquals(4999 % 251, big[4999].toInt() and 0xFF)
        assertEquals("শেষ", Framing.read(input)!!.toString(Charsets.UTF_8))
        assertNull(Framing.read(input))
    }

    @Test
    fun bluetoothAuthWaitTimesOutInsteadOfHanging() {
        // A silent peer during pair_result: the deadline closes the stream
        // and fails the step; it must not hang pairing.
        val client = PairingClient()
        var closed = false
        val closeable = java.io.Closeable { closed = true }
        val started = System.currentTimeMillis()
        val failure = runCatching {
            runBlocking {
                client.withDeadlineOrClose(closeable, 150) {
                    // Blocking read that only the close can end; the deadline
                    // must fire first regardless.
                    Thread.sleep(10_000)
                    "never"
                }
            }
        }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("expected timeout failure, got $failure", failure != null)
        assertTrue("stream must be closed on timeout", closed)
        assertTrue("elapsed=${elapsed}ms", elapsed < 5_000)
        // A step that answers in time returns its value.
        val ok = runBlocking {
            client.withDeadlineOrClose(closeable, 5_000) { "pair_result" }
        }
        assertEquals("pair_result", ok)
    }
}
