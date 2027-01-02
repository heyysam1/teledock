package com.teledock.app.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.teledock.app.R
import com.teledock.app.protocol.PairingPayload
import com.teledock.app.ui.theme.TdColors
import com.teledock.app.ui.theme.TdShape

/**
 * Android Pairing: QR scan and 6-digit code are two clear options, USB and
 * Bluetooth sit below. USB needs no IP address (adb reverse loopback);
 * Bluetooth lists bonded and nearby discoverable devices.
 */
@Composable
fun PairScreen(
    connecting: Boolean,
    errorMessage: String?,
    pairedPc: com.teledock.app.data.PairedPc? = null,
    onConnectQr: (PairingPayload, com.teledock.app.data.Transport?) -> Unit,
    onConnectCode: (code: String, host: String, port: Int, com.teledock.app.data.Transport?) -> Unit,
    onConnectBluetooth: (android.bluetooth.BluetoothDevice, String?) -> Unit = { _, _ -> },
    onConnectUsb: (PairingPayload?, String?) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    var cameraDenied by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<PairingPayload?>(null) }
    var invalidQr by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(com.teledock.app.protocol.DEFAULT_PORT.toString()) }
    var usbOpen by remember { mutableStateOf(false) }
    var bluetoothOpen by remember { mutableStateOf(false) }
    var bluetoothTick by remember { mutableStateOf(0) }
    // Held as explicit state so the broadcast receiver below always
    // appends to the current list, not a stale composition snapshot.
    val discoveredState = remember {
        mutableStateOf<List<BluetoothDevice>>(emptyList())
    }
    var discovered by discoveredState
    var btSearching by remember { mutableStateOf(false) }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        cameraDenied = !granted
        scanning = granted
    }
    // Bluetooth permission is asked only when the user opens the Bluetooth
    // section, never at launch. CONNECT reads/connects bonded devices,
    // SCAN finds nearby ones; before Android 12 discovery needs location.
    val bluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { bluetoothTick++ }

    fun bluetoothPermissions(): Array<String> =
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasBluetoothPermission(): Boolean = bluetoothPermissions().all {
        ContextCompat.checkSelfPermission(context, it) ==
            PackageManager.PERMISSION_GRANTED
    }

    // Discovery results and bond/state changes while the section is open,
    // so the list is live instead of a one-time bonded snapshot.
    DisposableEffect(bluetoothOpen) {
        if (!bluetoothOpen) return@DisposableEffect onDispose { }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        @Suppress("DEPRECATION")
                        val device = intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE
                        ) as? BluetoothDevice
                        if (device != null &&
                            discoveredState.value.none {
                                it.address == device.address
                            }
                        ) {
                            discoveredState.value =
                                discoveredState.value + device
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED ->
                        btSearching = false
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED,
                    BluetoothAdapter.ACTION_STATE_CHANGED -> bluetoothTick++
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(
                receiver, filter, Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            context.registerReceiver(receiver, filter)
        }
        btSearching = com.teledock.app.transport.BluetoothTransport
            .isDiscovering(context)
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            com.teledock.app.transport.BluetoothTransport
                .cancelDiscovery(context)
        }
    }

    fun startScan() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            cameraDenied = false
            scanning = true
        } else {
            cameraLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.pair_scan_title),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )

        TdCard {
            Column(Modifier.padding(16.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(TdShape.CardRadius))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    if (scanning) {
                        QrScanner(
                            onCode = { raw ->
                                scanning = false
                                val payload = PairingPayload.parse(raw)
                                if (payload == null) {
                                    invalidQr = true
                                    scanned = null
                                } else {
                                    invalidQr = false
                                    scanned = payload
                                    code = payload.code
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Filled.QrCodeScanner,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(Modifier.height(14.dp))
                            TdPrimaryButton(
                                text = stringResource(R.string.pair_scan_button),
                                onClick = { startScan() }
                            )
                        }
                    }
                }
                if (cameraDenied) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.pair_camera_needed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (invalidQr) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.pair_qr_invalid),
                        style = MaterialTheme.typography.bodySmall,
                        color = TdColors.Accent
                    )
                }
                scanned?.let { payload ->
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.pair_found_pc, payload.pcName),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.pair_confirm_fingerprint,
                            PairingPayload.fingerprintShortFromHex(payload.fingerprint)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.pair_or_code),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        CodeEntry(code = code, onCodeChange = { code = it })

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = host,
                onValueChange = { host = it.trim() },
                label = { Text(stringResource(R.string.pair_pc_ip)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(2f)
            )
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter { c -> c.isDigit() }.take(5) },
                label = { Text(stringResource(R.string.pair_port)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
        }
        Text(
            text = stringResource(R.string.pair_pc_ip_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (errorMessage != null) {
            Text(
                text = errorMessage,
                style = MaterialTheme.typography.bodySmall,
                color = TdColors.Accent
            )
        }

        TdPrimaryButton(
            text = stringResource(
                if (connecting) R.string.pair_connecting else R.string.pair_connect
            ),
            onClick = {
                val payload = scanned
                if (payload != null && code == payload.code) onConnectQr(payload, null)
                else onConnectCode(code, host, port.toIntOrNull() ?: 0, null)
            },
            enabled = !connecting && code.length == 6 &&
                (scanned != null || (host.isNotEmpty() && (port.toIntOrNull() ?: 0) in 1..65535)),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        )

        // USB: cable + USB debugging + Start on the PC, then connect
        // here. No IP address and no tethering.
        TdCard {
            Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { usbOpen = !usbOpen }
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TdIconSquare(icon = Icons.Filled.Usb, contentDescription = null)
                Spacer(Modifier.size(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.pair_usb_title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.pair_usb_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (usbOpen) {
                Text(
                    text = stringResource(R.string.pair_usb_steps),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                )
                TdPrimaryButton(
                    text = stringResource(R.string.pair_usb_connect),
                    onClick = {
                        // No IP address: the desktop's adb reverse makes
                        // this phone's loopback reach the PC. The QR/code
                        // above is only the first pairing; a paired PC
                        // reconnects with no code at all.
                        val payload = scanned
                        if (payload != null && code == payload.code) {
                            onConnectUsb(payload, null)
                        } else {
                            onConnectUsb(
                                null,
                                code.takeIf { it.length == 6 }
                            )
                        }
                    },
                    enabled = !connecting &&
                        (pairedPc != null || code.length == 6),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(48.dp)
                )
                Spacer(Modifier.height(16.dp))
            }
            }
        }

        // Bluetooth: bonded and nearby discoverable devices in one list.
        // Connecting to a new PC runs Android's system pairing first;
        // Tele Dock then verifies its own code over RFCOMM.
        TdCard {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            bluetoothOpen = !bluetoothOpen
                            if (bluetoothOpen && !hasBluetoothPermission()) {
                                bluetoothLauncher.launch(bluetoothPermissions())
                            }
                        }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TdIconSquare(
                        icon = Icons.Filled.Bluetooth,
                        contentDescription = null
                    )
                    Spacer(Modifier.size(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.pair_bluetooth_title),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.pair_bluetooth_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (bluetoothOpen) {
                    @Suppress("UNUSED_EXPRESSION")
                    bluetoothTick // re-read permission/devices after a grant
                    // Before Android 12 the bonded list needs no runtime
                    // permission; only discovery needs location, which
                    // the Search button asks for separately.
                    val btGranted =
                        android.os.Build.VERSION.SDK_INT < 31 ||
                            hasBluetoothPermission()
                    Column(
                        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.pair_bluetooth_steps),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        when {
                            !btGranted -> Text(
                                text = stringResource(R.string.pair_bluetooth_permission),
                                style = MaterialTheme.typography.bodySmall,
                                color = TdColors.Accent
                            )
                            !com.teledock.app.transport.BluetoothTransport
                                .isEnabled(context) -> Text(
                                text = stringResource(R.string.pair_bluetooth_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = TdColors.Accent
                            )
                            else -> {
                                val transport = com.teledock.app.transport
                                    .BluetoothTransport
                                val bonded = transport.bondedDevices(context)
                                val byAddress = (bonded + discovered)
                                    .associateBy { it.address.uppercase() }
                                fun entry(
                                    device: BluetoothDevice,
                                    isBonded: Boolean,
                                    isDiscovered: Boolean
                                ) = com.teledock.app.protocol.BtDeviceEntry(
                                    address = device.address,
                                    name = transport.deviceName(device),
                                    bonded = isBonded,
                                    discovered = isDiscovered
                                )
                                val entries = com.teledock.app.protocol
                                    .BluetoothDevices.merge(
                                        bonded.map { entry(it, true, false) },
                                        discovered.map {
                                            entry(
                                                it,
                                                transport.isBonded(it),
                                                true
                                            )
                                        }
                                    )
                                if (entries.isEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.pair_bluetooth_none
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant
                                    )
                                }
                                entries.forEach { item ->
                                    val device = byAddress[
                                        item.address.uppercase()
                                    ] ?: return@forEach
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = item.displayName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                            Text(
                                                text = stringResource(
                                                    if (item.bonded) {
                                                        R.string.pair_bluetooth_paired
                                                    } else {
                                                        R.string.pair_bluetooth_nearby
                                                    }
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme
                                                    .onSurfaceVariant
                                            )
                                        }
                                        TdPrimaryButton(
                                            text = stringResource(R.string.pair_connect),
                                            onClick = {
                                                transport.cancelDiscovery(context)
                                                btSearching = false
                                                onConnectBluetooth(
                                                    device,
                                                    code.ifEmpty { null }
                                                )
                                            },
                                            enabled = !connecting &&
                                                (code.isEmpty() && pairedPc != null ||
                                                    code.length == 6 &&
                                                    code.all { it.isDigit() })
                                        )
                                    }
                                }
                                TdPrimaryButton(
                                    text = stringResource(
                                        if (btSearching) {
                                            R.string.pair_bluetooth_searching
                                        } else {
                                            R.string.pair_bluetooth_search
                                        }
                                    ),
                                    onClick = {
                                        if (!hasBluetoothPermission()) {
                                            bluetoothLauncher.launch(
                                                bluetoothPermissions()
                                            )
                                        } else {
                                            btSearching = transport
                                                .startDiscovery(context)
                                        }
                                    },
                                    enabled = !connecting && !btSearching,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Six digit cells driven by one numeric field. */
@Composable
private fun CodeEntry(code: String, onCodeChange: (String) -> Unit) {
    Box {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            repeat(6) { index ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(0.82f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(
                            1.dp,
                            if (index == code.length) TdColors.Accent
                            else MaterialTheme.colorScheme.outline,
                            RoundedCornerShape(16.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = code.getOrNull(index)?.toString() ?: "",
                        style = TextStyle(
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        BasicTextField(
            value = code,
            onValueChange = { value ->
                onCodeChange(value.filter { it.isDigit() }.take(6))
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp),
            textStyle = TextStyle(color = Color.Transparent, fontSize = 24.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            cursorBrush = SolidColor(Color.Transparent)
        )
    }
}
