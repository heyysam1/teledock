package com.teledock.app.ui

import android.Manifest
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
 * Android Pairing: QR scan and 6-digit code are two clear options, USB sits
 * quietly at the bottom.
 */
@Composable
fun PairScreen(
    connecting: Boolean,
    errorMessage: String?,
    pairedPc: com.teledock.app.data.PairedPc? = null,
    onConnectQr: (PairingPayload, com.teledock.app.data.Transport?) -> Unit,
    onConnectCode: (code: String, host: String, port: Int, com.teledock.app.data.Transport?) -> Unit,
    onConnectBluetooth: (android.bluetooth.BluetoothDevice, String?) -> Unit = { _, _ -> },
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

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        cameraDenied = !granted
        scanning = granted
    }
    // Bluetooth permission is asked only when the user opens the Bluetooth
    // section, never at launch.
    val bluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { bluetoothTick++ }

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

        // USB: quiet, low priority, at the bottom. Tapping shows the
        // tethering steps; the code + address above then connect over the
        // cable exactly like Wi-Fi.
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
                        val payload = scanned
                        if (payload != null && code == payload.code) {
                            onConnectQr(payload, com.teledock.app.data.Transport.USB)
                        } else {
                            onConnectCode(
                                code, host, port.toIntOrNull() ?: 0,
                                com.teledock.app.data.Transport.USB
                            )
                        }
                    },
                    enabled = !connecting && code.length == 6 &&
                        (scanned != null ||
                            (host.isNotEmpty() && (port.toIntOrNull() ?: 0) in 1..65535)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .height(48.dp)
                )
                Spacer(Modifier.height(16.dp))
            }
            }
        }

        // Bluetooth: bonded PCs, system pairing stays in Android Settings;
        // Tele Dock verifies its own code over RFCOMM.
        TdCard {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            bluetoothOpen = !bluetoothOpen
                            if (bluetoothOpen &&
                                android.os.Build.VERSION.SDK_INT >= 31 &&
                                ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.BLUETOOTH_CONNECT
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                bluetoothLauncher.launch(
                                    Manifest.permission.BLUETOOTH_CONNECT
                                )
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
                    val btGranted = android.os.Build.VERSION.SDK_INT < 31 ||
                        ContextCompat.checkSelfPermission(
                            context, Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED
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
                                val devices = com.teledock.app.transport
                                    .BluetoothTransport.bondedDevices(context)
                                if (devices.isEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.pair_bluetooth_none
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme
                                            .onSurfaceVariant
                                    )
                                }
                                devices.forEach { device ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = com.teledock.app.transport
                                                .BluetoothTransport.deviceName(device),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.weight(1f)
                                        )
                                        TdPrimaryButton(
                                            text = stringResource(R.string.pair_connect),
                                            onClick = {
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
