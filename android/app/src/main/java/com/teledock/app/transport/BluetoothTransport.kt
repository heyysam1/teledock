package com.teledock.app.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import com.teledock.app.protocol.TransportClassify
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.NetworkInterface
import java.util.UUID

/**
 * Android transport glue: Bluetooth Classic RFCOMM client and USB-tethering
 * interface detection.
 */
object BluetoothTransport {
    /** Same UUID the Windows desktop registers in its SDP record. */
    val SPP_UUID: UUID = UUID.fromString("8e2f4a10-7b3c-4d5e-9a1f-2c6b8d0e4f51")

    fun adapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    fun isEnabled(context: Context): Boolean = adapter(context)?.isEnabled == true

    /**
     * Bonded devices the user can pick as the PC. Discovery/pairing of new
     * devices stays in Android Settings (system PIN flow); Tele Dock then
     * verifies its own pairing code over the RFCOMM stream.
     */
    @SuppressLint("MissingPermission")
    fun bondedDevices(context: Context): List<BluetoothDevice> =
        adapter(context)?.bondedDevices?.toList() ?: emptyList()

    @SuppressLint("MissingPermission")
    fun deviceName(device: BluetoothDevice): String =
        runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: device.address

    fun isBonded(device: BluetoothDevice): Boolean =
        runCatching { device.bondState == BluetoothDevice.BOND_BONDED }
            .getOrDefault(false)

    /**
     * Start classic discovery for nearby discoverable devices. Results
     * arrive as BluetoothDevice.ACTION_FOUND broadcasts; the caller owns
     * the receiver and must cancelDiscovery when done. False when
     * Bluetooth is off or discovery could not start.
     */
    @SuppressLint("MissingPermission")
    fun startDiscovery(context: Context): Boolean {
        val adapter = adapter(context) ?: return false
        if (!adapter.isEnabled) return false
        if (adapter.isDiscovering) adapter.cancelDiscovery()
        return runCatching { adapter.startDiscovery() }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun cancelDiscovery(context: Context) {
        runCatching { adapter(context)?.cancelDiscovery() }
    }

    fun isDiscovering(context: Context): Boolean =
        runCatching { adapter(context)?.isDiscovering == true }
            .getOrDefault(false)

    /**
     * Open RFCOMM streams to the PC's Tele Dock service. Connecting to a
     * not-yet-bonded PC makes Android run its system pairing first; the
     * Tele Dock code check still happens over the stream afterwards.
     */
    @SuppressLint("MissingPermission")
    fun connect(
        device: BluetoothDevice,
        timeoutMs: Long = 15_000
    ): Triple<DataInputStream, DataOutputStream, java.io.Closeable> {
        val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
        var failure: Exception? = null
        val thread = Thread {
            try {
                socket.connect()
            } catch (e: Exception) {
                failure = e
            }
        }
        thread.start()
        thread.join(timeoutMs)
        if (thread.isAlive) {
            runCatching { socket.close() }
            thread.join(2_000)
            throw java.io.IOException("bluetooth connect timed out")
        }
        failure?.let { throw it }
        return Triple(
            DataInputStream(socket.inputStream),
            DataOutputStream(socket.outputStream),
            socket
        )
    }
}

/**
 * USB tethering detection on the phone: an up RNDIS/USB network interface
 * means tethering is on.
 */
object UsbTethering {
    fun isTetheringInterfaceUp(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()?.any { iface ->
            iface.isUp && !iface.isLoopback &&
                TransportClassify.isUsbInterfaceName(iface.name)
        } ?: false
    }.getOrDefault(false)

    /** Phone-side tethering addresses (usually 192.168.42.129). */
    fun tetheringAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()
            ?.filter { it.isUp && TransportClassify.isUsbInterfaceName(it.name) }
            ?.flatMap { it.inetAddresses.toList() }
            ?.mapNotNull { it.hostAddress }
            ?: emptyList()
    }.getOrDefault(emptyList())
}
