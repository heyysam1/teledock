package com.teledock.app.protocol

/**
 * One row of the phone's Bluetooth device list: a bonded device, a
 * discovered (nearby, discoverable) device, or both. Pure data so the
 * merge is unit-tested without Android Bluetooth objects.
 */
data class BtDeviceEntry(
    val address: String,
    val name: String?,
    val bonded: Boolean,
    val discovered: Boolean
) {
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() } ?: address
}

/**
 * Merge bonded and discovered devices into one list. Before this, only
 * bonded devices were shown, so a PC that had never been paired in
 * Android Settings simply did not exist in the app. Bonded devices come
 * first (they connect without a system pairing round), then discovered
 * ones, each group by name.
 */
object BluetoothDevices {
    fun merge(
        bonded: List<BtDeviceEntry>,
        discovered: List<BtDeviceEntry>
    ): List<BtDeviceEntry> {
        val byAddress = LinkedHashMap<String, BtDeviceEntry>()
        for (entry in bonded + discovered) {
            val key = entry.address.uppercase()
            val existing = byAddress[key]
            byAddress[key] = if (existing == null) {
                entry
            } else {
                existing.copy(
                    name = existing.name?.takeIf { it.isNotBlank() }
                        ?: entry.name,
                    bonded = existing.bonded || entry.bonded,
                    discovered = existing.discovered || entry.discovered
                )
            }
        }
        return byAddress.values.sortedWith(
            compareByDescending<BtDeviceEntry> { it.bonded }
                .thenBy { it.displayName.lowercase() }
                .thenBy { it.address }
        )
    }
}
