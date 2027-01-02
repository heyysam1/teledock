package com.teledock.app.protocol

import com.teledock.app.data.Transport

/**
 * Transport labelling and connection-pill logic (pure, unit-tested; mirrors
 * Rust transport.rs).
 */
object TransportClassify {
    /** Pill order everywhere: Wi-Fi, Bluetooth, USB. */
    val PILL_ORDER: List<Transport> =
        listOf(Transport.WIFI, Transport.BLUETOOTH, Transport.USB)

    /** Android USB tethering subnet: phone.129, PC gets 192.168.42.x. */
    fun isUsbTetheringIp(ip: String?): Boolean {
        if (ip == null) return false
        val parts = ip.trim().split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        return nums[0] == 192 && nums[1] == 168 && nums[2] == 42 &&
            nums.all { it in 0..255 }
    }

    /**
     * The phone's own loopback: dialling it reaches the PC only through
     * the desktop's `adb reverse` mapping, i.e. over the USB cable. No IP
     * address is typed for this path.
     */
    fun isLoopbackIp(ip: String?): Boolean {
        if (ip == null) return false
        val host = ip.trim().lowercase()
        return host == "localhost" || host == "::1" ||
            host.startsWith("127.")
    }

    /** Network interface names Android uses for USB tethering (RNDIS). */
    fun isUsbInterfaceName(name: String?): Boolean {
        if (name == null) return false
        val n = name.lowercase()
        return n.startsWith("rndis") || n.startsWith("usb") || n.contains("rndis")
    }

    /**
     * Label a TCP connection. [userSelected] is the path the user explicitly
     * picked (USB section / pill); [peerIp] is the PC address dialled;
     * [localInterface] is the phone interface the route uses, when known.
     */
    fun classifyTcp(
        peerIp: String?,
        userSelected: Transport?,
        localInterface: String? = null
    ): Transport = when {
        // An actual RNDIS interface is unambiguous USB tethering.
        isUsbInterfaceName(localInterface) -> Transport.USB
        // Tethering subnet + explicit user USB selection together.
        isUsbTetheringIp(peerIp) && userSelected == Transport.USB -> Transport.USB
        // adb reverse: loopback dial + explicit USB selection.
        isLoopbackIp(peerIp) && userSelected == Transport.USB -> Transport.USB
        else -> Transport.WIFI
    }

    /**
     * Claim sent in pair_request. A USB claim is only made when the dialled
     * address is on the tethering subnet or loopback (adb reverse) — never
     * for a QR/LAN address, and never persisted into a later Wi-Fi dial.
     */
    fun claimFor(selected: Transport?, peerIp: String? = null): String? = when {
        selected == Transport.USB &&
            (isUsbTetheringIp(peerIp) || isLoopbackIp(peerIp)) -> "usb"
        selected == Transport.BLUETOOTH -> "bluetooth"
        else -> null
    }

    data class PillDecision(val display: Transport?, val revert: Boolean)

    /**
     * Connection pill tap: tapping the live path stays; tapping any other
     * path slides there and back, because only the actually-connected
     * transport may stay selected.
     */
    fun pillTap(active: Transport?, tapped: Transport): PillDecision =
        if (tapped == active) PillDecision(display = active, revert = false)
        else PillDecision(display = tapped, revert = true)
}
