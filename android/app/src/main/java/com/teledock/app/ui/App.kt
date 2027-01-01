package com.teledock.app.ui

import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.teledock.app.BuildConfig
import com.teledock.app.R
import com.teledock.app.data.ConnectionState
import com.teledock.app.data.FeatureStates
import com.teledock.app.data.KeyboardMode
import com.teledock.app.data.PairedPc
import com.teledock.app.data.Settings
import com.teledock.app.data.SettingsStore
import com.teledock.app.data.Transport
import com.teledock.app.protocol.AckPayload
import com.teledock.app.protocol.EditPayload
import com.teledock.app.protocol.ErrorPayload
import com.teledock.app.protocol.FeatureStatePayload
import com.teledock.app.protocol.HelloPayload
import com.teledock.app.protocol.KeyPayload
import com.teledock.app.protocol.BatchAction
import com.teledock.app.protocol.ComposeSendTracker
import com.teledock.app.protocol.KeyboardFlushCoordinator
import com.teledock.app.protocol.KeyboardMessage
import com.teledock.app.protocol.KeyboardSender
import com.teledock.app.protocol.QueuedKeyboardBatch
import com.teledock.app.protocol.batchAction
import com.teledock.app.protocol.claimOwedBefore
import com.teledock.app.protocol.LiveSession
import com.teledock.app.protocol.MessageType
import com.teledock.app.protocol.PairingClient
import com.teledock.app.protocol.PairingPayload
import com.teledock.app.protocol.PingPayload
import com.teledock.app.protocol.TextInsertPayload
import com.teledock.app.protocol.payloadAs
import com.teledock.app.ui.theme.TeleDockTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Tab(val icon: ImageVector, val labelRes: Int) {
    HOME(Icons.Filled.Home, R.string.nav_home),
    PAIR(Icons.Filled.QrCodeScanner, R.string.nav_pair),
    SETTINGS(Icons.Filled.Settings, R.string.nav_settings)
}

private data class PendingConfirm(
    val pcShort: String,
    val phoneShort: String,
    /** Phone-side XX confirm deadline (55s; desktop waits 60s). */
    val deadlineMs: Long,
    val answer: CompletableDeferred<Boolean>
)

/**
 * App shell: bottom navigation Home / Pair / Settings, no header name or
 * logo.
 */
@Composable
fun TeleDockApp(store: SettingsStore) {
    val settings by store.settings.collectAsStateWithLifecycle(
        initialValue = Settings()
    )
    val pairedPc by store.pairedPc.collectAsStateWithLifecycle(
        initialValue = null
    )
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val pairFailedMessage = stringResource(R.string.pair_failed)
    // Notification permission only when the keyboard session starts.
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    var tab by remember { mutableStateOf(Tab.HOME) }
    var connecting by remember { mutableStateOf(false) }
    var pairError by remember { mutableStateOf<String?>(null) }
    var connection by remember { mutableStateOf<ConnectionState>(ConnectionState.Disconnected) }
    // Measured ping latency, kept apart from [connection] and passed down
    // as a State that only the small header/card composables read. Folding
    // it into the connection state recomposed the whole app shell on every
    // 2s pong.
    val latencyMs = remember { mutableStateOf<Long?>(null) }
    var liveSession by remember { mutableStateOf<LiveSession?>(null) }
    var pendingConfirm by remember { mutableStateOf<PendingConfirm?>(null) }
    var reconnectTriedFor by remember { mutableStateOf<String?>(null) }
    // Keyboard: text is retained across disconnects and never resent
    // automatically; the sender re-baselines on reconnect.
    var keyboardOpen by remember { mutableStateOf(false) }
    var keyboardText by remember { mutableStateOf("") }
    var keyboardError by remember { mutableStateOf<String?>(null) }
    var featureStates by remember { mutableStateOf(FeatureStates()) }
    val keyboardSender = remember { KeyboardSender() }
    val flushScheduler = remember { com.teledock.app.protocol.LiveFlushScheduler() }
    var keyboardResync by remember { mutableStateOf(false) }
    // Rapid direct keys accumulate with counts, never collapse.
    val pendingDirectKeys = remember {
        com.teledock.app.protocol.DirectKeyAccumulator()
    }
    // Claim owed to the PC (screen opened / reconnected while open); the
    // ordered queue sends it before any keyboard batch.
    val keyboardClaimNeeded = remember {
        java.util.concurrent.atomic.AtomicBoolean(false)
    }
    // Compose send tracking: the box clears only when the whole batch was
    // sent AND acked; partial failure/rejection cancels.
    val composeTracker = remember { ComposeSendTracker() }
    val flushCoordinator = remember {
        KeyboardFlushCoordinator(keyboardSender, pendingDirectKeys)
    }
    // Bumped on every session start/drop; batches enqueued under an older
    // generation fail instead of replaying on the new session.
    val sessionGeneration = remember {
        java.util.concurrent.atomic.AtomicLong(0)
    }

    // Single ordered queue: keyboard batches are sent by one consumer in
    // enqueue order, so seqs are assigned in that order and batches can never
    // reorder against each other.
    fun syncResyncState() {
        keyboardResync = keyboardSender.awaitingResync
    }

    val sendQueue = remember {
        kotlinx.coroutines.channels.Channel<QueuedKeyboardBatch>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
    }

    /** A batch that cannot go out: keep the text, show not-sent. */
    suspend fun failBatch(batch: QueuedKeyboardBatch) {
        if (batch.messages.isEmpty()) return
        // Baseline rolls back; already-sent chunks stay tracked and their
        // acks still count.
        keyboardSender.onSendFailed(
            batch.sessionGeneration, batch.messages
        )
        if (batch.compose) composeTracker.cancel(batch.sessionGeneration)
        withContext(Dispatchers.Main) {
            keyboardError = "not_sent"
            syncResyncState()
        }
    }

    LaunchedEffect(Unit) {
        for (batch in sendQueue) {
            val session = liveSession
            when (batchAction(
                batch, sessionGeneration.get(), session != null
            )) {
                // Session changed since enqueue (or none): fail the batch as
                // not-sent, never replay it on a new session.
                BatchAction.FAIL_NOT_SENT -> {
                    failBatch(batch)
                    continue
                }
                BatchAction.DROP -> continue
                BatchAction.SEND -> Unit
            }
            val live = session ?: continue
            withContext(Dispatchers.IO) {
                // Owed copies surfaced at the send moment (owedFirst below)
                // are not in batch.messages, so failBatch cannot release
                // them: collect every one here and release them on failure.
                val surfacedOwedCopies =
                    mutableListOf<KeyboardMessage>()
                runCatching {
                    // Claim/reclaim first, in queue order, so edits can never
                    // race ahead of the claim (open, reconnect while open, or
                    // after a rejection).
                    fun sendClaim() {
                        live.send(
                            MessageType.FEATURE_STATE,
                            FeatureStatePayload(
                                feature = "keyboard",
                                on = true,
                                mode = settings.keyboardMode.name.lowercase()
                            ),
                            FeatureStatePayload.serializer()
                        )
                        keyboardClaimNeeded.set(false)
                        keyboardSender.clearReclaim()
                    }
                    if (claimOwedBefore(
                            batch,
                            keyboardClaimNeeded.get(),
                            keyboardSender.needsReclaim
                        )
                    ) {
                        sendClaim()
                    }
                    for (on in batch.featureStates) {
                        live.send(
                            MessageType.FEATURE_STATE,
                            FeatureStatePayload(
                                feature = "keyboard",
                                on = on,
                                mode = settings.keyboardMode.name.lowercase()
                            ),
                            FeatureStatePayload.serializer()
                        )
                        if (on) {
                            keyboardClaimNeeded.set(false)
                            keyboardSender.clearReclaim()
                        }
                    }
                    // One message on the wire, claim-checked and tracked.
                    fun sendOne(
                        message: KeyboardMessage,
                        generation: Long,
                        epoch: Long,
                        trackCompose: Boolean
                    ) {
                        // Revalidate an owed-key copy at the send moment: a
                        // resend in flight across a disconnect/reconnect
                        // surfaces the same debt into a second queued batch,
                        // and the first copy's late trackSent discharges it.
                        if (!keyboardSender.claimOwedForSend(message)) {
                            return
                        }
                        val seq = when (message) {
                            is KeyboardMessage.Edit -> live.send(
                                MessageType.EDIT, message.payload,
                                EditPayload.serializer()
                            )
                            is KeyboardMessage.Insert -> live.send(
                                MessageType.TEXT_INSERT, message.payload,
                                TextInsertPayload.serializer()
                            )
                            is KeyboardMessage.Key -> live.send(
                                MessageType.KEY, message.payload,
                                KeyPayload.serializer()
                            )
                        }
                        val resend = keyboardSender.trackSent(
                            seq, message,
                            sessionGeneration = generation,
                            epoch = epoch,
                            currentText = keyboardText
                        )
                        if (trackCompose) {
                            composeTracker.trackSent(
                                seq, batch.sessionGeneration
                            )
                        }
                        if (resend.isNotEmpty()) {
                            sendQueue.trySend(
                                QueuedKeyboardBatch(
                                    resend,
                                    sessionGeneration = sessionGeneration.get(),
                                    senderEpoch = keyboardSender.currentEpoch()
                                )
                            )
                        }
                    }
                    for (message in batch.messages) {
                        // Send-moment revalidation: an owed-key batch ahead
                        // of this queued batch may have failed to send
                        // (releasing its debt unsurfaced) or a debt may have
                        // surfaced into a batch queued behind this one.
                        while (true) {
                            val owedFirst =
                                keyboardSender.owedCopiesBeforeSend(
                                    message
                                ) ?: throw IllegalStateException(
                                    "owed debt ahead of queued diff"
                                )
                            if (owedFirst.isEmpty()) break
                            // Record before the claim send: a failure there
                            // (or in sendOne after the copy claimed its debt)
                            // must release these copies too.
                            surfacedOwedCopies.addAll(owedFirst)
                            if (keyboardClaimNeeded.get() ||
                                keyboardSender.needsReclaim
                            ) {
                                sendClaim()
                            }
                            for (owed in owedFirst) {
                                sendOne(
                                    owed,
                                    sessionGeneration.get(),
                                    keyboardSender.currentEpoch(),
                                    trackCompose = false
                                )
                            }
                        }
                        sendOne(
                            message,
                            batch.sessionGeneration,
                            batch.senderEpoch,
                            trackCompose = batch.compose
                        )
                    }
                    if (batch.compose &&
                        composeTracker.markFullySent(
                            keyboardText, batch.sessionGeneration
                        )
                    ) {
                        withContext(Dispatchers.Main) {
                            keyboardText = ""
                            keyboardSender.resetBaseline("")
                        }
                    }
                    // TrackSent may have applied an early ack or rejection
                    // after the reader thread already synced the UI; settle
                    // the resync state now.
                    withContext(Dispatchers.Main) { syncResyncState() }
                }.onFailure {
                    // Send failure (write error or outbound rate limit,
                    // including the pre-claim feature_state send), or a send-
                    // moment revalidation block (unsized owed debt ahead of
                    // this batch): stop the batch.
                    surfacedOwedCopies.forEach {
                        keyboardSender.releaseOwedClaim(it)
                    }
                    failBatch(batch)
                }
            }
        }
    }

    fun sendKeyboardMessages(
        messages: List<KeyboardMessage>,
        compose: Boolean = false,
        featureStates: List<Boolean> = emptyList()
    ) {
        if (messages.isEmpty() && featureStates.isEmpty() &&
            !keyboardClaimNeeded.get() && !keyboardSender.needsReclaim
        ) {
            return
        }
        sendQueue.trySend(
            QueuedKeyboardBatch(
                messages, compose, featureStates, sessionGeneration.get(),
                senderEpoch = keyboardSender.currentEpoch()
            )
        )
    }

    /** Flush direct keys (every mode) + Live diff (Live only). */
    fun flushLive() {
        sendKeyboardMessages(
            flushCoordinator.flush(
                liveMode = settings.keyboardMode == KeyboardMode.LIVE,
                currentText = keyboardText
            )
        )
        syncResyncState()
    }

    /** Every Live change and key button goes through the scheduler. */
    fun requestLiveFlush() {
        when (val decision =
            flushScheduler.onChange(System.currentTimeMillis())) {
            is com.teledock.app.protocol.LiveFlushScheduler.Decision.FlushNow ->
                flushLive()
            is com.teledock.app.protocol.LiveFlushScheduler.Decision.Schedule ->
                scope.launch {
                    var delayMs = decision.delayMs
                    while (true) {
                        delay(delayMs)
                        when (val next =
                            flushScheduler.onTimer(System.currentTimeMillis())) {
                            is com.teledock.app.protocol.LiveFlushScheduler
                                .Decision.FlushNow -> {
                                flushLive()
                                break
                            }
                            is com.teledock.app.protocol.LiveFlushScheduler
                                .Decision.Schedule -> delayMs = next.delayMs
                            else -> break
                        }
                    }
                }
            else -> Unit
        }
    }

    /** Leaving the keyboard screen releases the claim + service. */
    fun closeKeyboard() {
        if (!keyboardOpen) return
        keyboardOpen = false
        keyboardClaimNeeded.set(false)
        // Release goes through the ordered queue, after any edits already
        // queued, so they are not rejected as unclaimed.
        sendKeyboardMessages(emptyList(), featureStates = listOf(false))
        com.teledock.app.transport.KeyboardSessionService.stop(context)
    }

    BackHandler(enabled = keyboardOpen) { closeKeyboard() }
    BackHandler(enabled = !keyboardOpen && tab != Tab.HOME) { tab = Tab.HOME }

    fun startSession(session: LiveSession, pc: PairedPc) {
        liveSession?.close()
        // Generation increment and sender reset BEFORE publishing the new
        // session: a queued batch from the previous session must fail as not-
        // sent.
        val generation = sessionGeneration.incrementAndGet()
        composeTracker.resetForNewSession(generation)
        // Direct keys known not applied before the boundary are owed to this
        // session; they go out after the claim.
        val owedKeys = keyboardSender.onReconnect(
            keyboardText, sessionGeneration = generation
        )
        liveSession = session
        keyboardError = null
        if (keyboardOpen) {
            // Reconnected while the keyboard screen is open: claim again
            // (ordered before any queued edit) and restart the foreground
            // service the disconnect stopped.
            keyboardClaimNeeded.set(true)
            sendKeyboardMessages(emptyList())
            if (owedKeys.isNotEmpty()) sendKeyboardMessages(owedKeys)
            com.teledock.app.transport.KeyboardSessionService
                .start(context, pc.name)
        } else if (owedKeys.isNotEmpty()) {
            // Screen closed: keep the debt for the next open instead of
            // typing into the PC unprompted.
            keyboardSender.deferOwedKeys()
        }
        latencyMs.value = null
        connection = ConnectionState.Connected(pc.name, session.transport)
        scope.launch(Dispatchers.IO) {
            runCatching {
                session.send(
                    MessageType.HELLO,
                    HelloPayload(
                        deviceName = Build.MODEL ?: "Android",
                        appVersion = BuildConfig.VERSION_NAME,
                        protocolVersion = 1,
                        features = mapOf(
                            "keyboard" to true,
                            "microphone" to false,
                            "webcam" to false
                        )
                    ),
                    HelloPayload.serializer()
                )
                session.send(
                    MessageType.PING,
                    PingPayload(System.currentTimeMillis()),
                    PingPayload.serializer()
                )
                session.send(
                    MessageType.SETTINGS_SYNC,
                    store.settings.first(),
                    Settings.serializer()
                )
            }
            // Real latency: ping every 2s, pong echo is measured below.
            launch {
                while (true) {
                    delay(2000)
                    val result = runCatching {
                        session.send(
                            MessageType.PING,
                            PingPayload(System.currentTimeMillis()),
                            PingPayload.serializer()
                        )
                    }
                    // A rate-limited ping is dropped, not fatal; a write
                    // failure means the session is gone.
                    if (result.isFailure &&
                        result.exceptionOrNull() !is
                        com.teledock.app.protocol.ProtocolException
                    ) {
                        break
                    }
                }
            }
            // Reader loop: the session is real until this throws (EOF/drop).
            try {
                while (true) {
                    val envelope = session.recv()
                    when (envelope.messageType) {
                        MessageType.PING -> {
                            val ping = envelope.payloadAs<PingPayload>()
                            // A dropped pong (outbound rate limit) must not
                            // kill the session reader.
                            runCatching {
                                session.send(MessageType.PONG, ping, PingPayload.serializer())
                            }
                        }
                        MessageType.PONG -> {
                            val pong = envelope.payloadAs<PingPayload>()
                            val latency = System.currentTimeMillis() - pong.sentAtMs
                            withContext(Dispatchers.Main) {
                                if (liveSession === session) {
                                    latencyMs.value = latency.coerceAtLeast(0)
                                }
                            }
                        }
                        MessageType.SETTINGS_SYNC -> {
                            val remote = envelope.payloadAs<Settings>()
                            val local = store.settings.first()
                            store.saveSettings(local.mergedWith(remote))
                        }
                        MessageType.ACK -> {
                            val acked = envelope.payloadAs<AckPayload>().ackedSeq
                            keyboardSender.onAck(
                                acked, keyboardText,
                                sessionGeneration = generation
                            )
                            withContext(Dispatchers.Main) {
                                keyboardError = null
                                syncResyncState()
                                if (composeTracker.onAck(
                                        acked, keyboardText, generation
                                    )
                                ) {
                                    keyboardText = ""
                                    keyboardSender.resetBaseline("")
                                }
                            }
                        }
                        MessageType.FEATURE_STATE -> {
                            val state = envelope.payloadAs<FeatureStatePayload>()
                            withContext(Dispatchers.Main) {
                                if (state.feature == "keyboard") {
                                    featureStates =
                                        featureStates.copy(keyboard = state.on)
                                    if (state.on) {
                                        keyboardError = null
                                    } else if (keyboardOpen) {
                                        keyboardError = keyboardError ?: "keyboard_off"
                                    }
                                }
                            }
                        }
                        MessageType.ERROR -> {
                            val error = envelope.payloadAs<ErrorPayload>()
                            val resend = keyboardSender.onRejected(
                                error.seq,
                                appliedBackspaces = error.appliedBackspaces ?: 0,
                                appliedText = error.appliedText ?: "",
                                appliedKeys = error.appliedKeys ?: 0,
                                sessionGeneration = generation,
                                currentText = keyboardText
                            )
                            // A rejected compose chunk cancels the pending
                            // box clear; the text stays.
                            composeTracker.onRejected(error.seq, generation)
                            withContext(Dispatchers.Main) {
                                keyboardError = error.code
                                syncResyncState()
                            }
                            // Direct keys still owed go out again (claim
                            // first, handled by the queue).
                            if (resend.isNotEmpty()) {
                                sendKeyboardMessages(resend)
                            }
                        }
                        else -> Unit
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (liveSession === session) {
                        liveSession = null
                        val droppedGeneration =
                            sessionGeneration.incrementAndGet()
                        composeTracker.cancel()
                        connection = ConnectionState.Disconnected
                        latencyMs.value = null
                        featureStates = FeatureStates()
                        // Text stays in the box; unacked edits become an
                        // explicit not-sent state, never replayed.
                        keyboardSender.onDisconnect(
                            keyboardText,
                            liveMode = settings.keyboardMode == KeyboardMode.LIVE,
                            sessionGeneration = droppedGeneration
                        )
                        syncResyncState()
                        com.teledock.app.transport.KeyboardSessionService
                            .stop(context)
                    }
                }
            }
        }
    }

    fun applySettings(updated: Settings) {
        val stamped = updated.touched(
            sharedChanged = !updated.sharedFieldsEqual(settings)
        )
        scope.launch { store.saveSettings(stamped) }
        liveSession?.let { session ->
            scope.launch(Dispatchers.IO) {
                runCatching {
                    session.send(MessageType.SETTINGS_SYNC, stamped, Settings.serializer())
                }
            }
        }
        if (updated.language != settings.language) {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(updated.language.code)
            )
        }
        if (updated.hapticFeedback) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun onPairResult(result: PairingClient.Result) {
        connecting = false
        when (result) {
            is PairingClient.Result.Success -> {
                scope.launch { store.savePairedPc(result.pc) }
                startSession(result.session, result.pc)
                pairError = null
                tab = Tab.HOME
            }
            is PairingClient.Result.Failure -> {
                if (result.reason != "cancelled") pairError = pairFailedMessage
                if (liveSession == null) connection = ConnectionState.Disconnected
            }
        }
    }

    fun connectQr(payload: PairingPayload, selected: Transport? = null) {
        if (connecting) return
        connecting = true
        pairError = null
        scope.launch {
            val identity = store.phoneIdentity()
            onPairResult(
                PairingClient().pairWithQr(
                    payload, identity, Build.MODEL ?: "Android", selected
                )
            )
        }
    }

    fun connectCode(
        code: String,
        host: String,
        port: Int,
        selected: Transport? = null
    ) {
        if (connecting) return
        connecting = true
        pairError = null
        scope.launch {
            val identity = store.phoneIdentity()
            onPairResult(
                PairingClient().pairXx(
                    host = host,
                    port = port,
                    code = code,
                    identity = identity,
                    phoneName = Build.MODEL ?: "Android",
                    confirmFingerprint = { pcShort, phoneShort, deadlineMs ->
                        val answer = CompletableDeferred<Boolean>()
                        pendingConfirm = PendingConfirm(pcShort, phoneShort, deadlineMs, answer)
                        answer.await()
                    },
                    selectedTransport = selected
                )
            )
        }
    }

    /** Bluetooth RFCOMM connect (bonded PC picked in Pair). */
    fun connectBluetooth(
        device: android.bluetooth.BluetoothDevice,
        code: String?
    ) {
        if (connecting) return
        connecting = true
        pairError = null
        scope.launch {
            val identity = store.phoneIdentity()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    com.teledock.app.transport.BluetoothTransport.connect(device)
                }.fold(
                    onSuccess = { (input, output, closeable) ->
                        PairingClient().connectBluetooth(
                            input = input,
                            output = output,
                            closeable = closeable,
                            identity = identity,
                            phoneName = Build.MODEL ?: "Android",
                            code = if (pairedPc != null && code.isNullOrEmpty()) {
                                null
                            } else {
                                code
                            },
                            pairedPc = pairedPc,
                            confirmFingerprint = { pcShort, phoneShort, deadlineMs ->
                                val answer = CompletableDeferred<Boolean>()
                                pendingConfirm =
                                    PendingConfirm(pcShort, phoneShort, deadlineMs, answer)
                                answer.await()
                            }
                        )
                    },
                    onFailure = {
                        PairingClient.Result.Failure(it.message ?: "bluetooth failed")
                    }
                )
            }
            onPairResult(result)
        }
    }

    fun reconnect(pc: PairedPc) {
        if (connecting || liveSession != null) return
        connecting = true
        connection = ConnectionState.Connecting
        scope.launch {
            val identity = store.phoneIdentity()
            onPairResult(
                PairingClient().reconnect(pc, identity, Build.MODEL ?: "Android")
            )
        }
    }

    // Auto-reconnect once per paired PC when the app opens.
    LaunchedEffect(pairedPc?.id, settings.autoReconnect) {
        val pc = pairedPc
        if (pc != null && settings.autoReconnect && liveSession == null &&
            reconnectTriedFor != pc.id
        ) {
            reconnectTriedFor = pc.id
            reconnect(pc)
        }
    }

    TeleDockTheme(themeMode = settings.theme) {
        pendingConfirm?.let { pending ->
            // Count down the 55s confirm window (5s safety margin under the
            // desktop's 60s); at the deadline the dialog dismisses itself as
            // a rejection.
            var remainingMs by remember(pending) {
                mutableStateOf(pending.deadlineMs - System.currentTimeMillis())
            }
            LaunchedEffect(pending) {
                while (true) {
                    remainingMs = pending.deadlineMs - System.currentTimeMillis()
                    if (remainingMs <= 0) {
                        if (pendingConfirm === pending) pendingConfirm = null
                        pending.answer.complete(false)
                        break
                    }
                    delay(250)
                }
            }
            AlertDialog(
                onDismissRequest = {
                    pendingConfirm = null
                    pending.answer.complete(false)
                },
                title = { Text(stringResource(R.string.pair_confirm_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.pair_confirm_body, pending.pcShort, pending.phoneShort
                        ) + "\n" + stringResource(
                            R.string.pair_confirm_expires,
                            ((remainingMs + 999) / 1000).coerceAtLeast(0)
                        )
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingConfirm = null
                        pending.answer.complete(true)
                    }) { Text(stringResource(R.string.pair_confirm_yes)) }
                },
                dismissButton = {
                    TextButton(onClick = {
                        pendingConfirm = null
                        pending.answer.complete(false)
                    }) { Text(stringResource(R.string.action_cancel)) }
                }
            )
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                // No bottom nav on the keyboard screen (design 14).
                if (!keyboardOpen) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    Tab.entries.forEach { entry ->
                        NavigationBarItem(
                            selected = tab == entry,
                            onClick = {
                                closeKeyboard()
                                tab = entry
                                if (settings.hapticFeedback) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = entry.icon,
                                    contentDescription = stringResource(entry.labelRes)
                                )
                            },
                            label = { Text(stringResource(entry.labelRes)) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                                indicatorColor = MaterialTheme.colorScheme.surfaceVariant,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
                }
            }
        ) { padding ->
            val modifier = Modifier.padding(padding)
            when (tab) {
                Tab.HOME -> if (keyboardOpen) {
                    KeyboardScreen(
                        connection = connection,
                        latencyMs = latencyMs,
                        mode = settings.keyboardMode,
                        text = keyboardText,
                        errorCode = keyboardError,
                        onTextChange = { newText ->
                            keyboardText = newText
                            if (settings.keyboardMode == KeyboardMode.LIVE) {
                                requestLiveFlush()
                            }
                        },
                        onModeChange = { mode ->
                            // Mode switch releases and re-claims so the PC
                            // never holds a stale-mode claim, in queue order
                            // with any pending edits.
                            if (mode == KeyboardMode.LIVE) {
                                keyboardSender.resetBaseline(keyboardText)
                                syncResyncState()
                            }
                            applySettings(settings.copy(keyboardMode = mode))
                            keyboardClaimNeeded.set(true)
                            sendKeyboardMessages(
                                emptyList(),
                                featureStates = listOf(false, true)
                            )
                        },
                        onSend = {
                            if (keyboardText.isNotEmpty()) {
                                // An empty result means the sender held the
                                // insert (owed keys not surfaced yet, or an
                                // unknown outcome still resolving): the box
                                // keeps its text and no compose batch goes
                                // out, or an empty batch would clear it.
                                val messages =
                                    keyboardSender.composeMessages(
                                        keyboardText
                                    )
                                if (messages.isNotEmpty()) {
                                    composeTracker.begin(
                                        keyboardText,
                                        sessionGeneration.get()
                                    )
                                    sendKeyboardMessages(
                                        messages,
                                        compose = true
                                    )
                                }
                                syncResyncState()
                            }
                        },
                        onKey = { key ->
                            val updated =
                                keyboardSender.applyKeyToLocalText(keyboardText, key)
                            if (updated == null) {
                                pendingDirectKeys.add(key)
                                requestLiveFlush()
                            } else {
                                keyboardText = updated
                                if (settings.keyboardMode == KeyboardMode.LIVE) {
                                    requestLiveFlush()
                                }
                            }
                        },
                        onBack = { closeKeyboard() },
                        awaitingResync = keyboardResync,
                        onResync = {
                            sendKeyboardMessages(
                                keyboardSender.resyncMessages(keyboardText)
                            )
                            keyboardError = null
                            syncResyncState()
                        },
                        modifier = modifier
                    )
                } else {
                    HomeScreen(
                        connection = connection,
                        latencyMs = latencyMs,
                        pairedPc = pairedPc,
                        features = featureStates,
                        onPairClick = { tab = Tab.PAIR },
                        onReconnectClick = { pairedPc?.let { reconnect(it) } },
                        onKeyboardClick = {
                            keyboardOpen = true
                            keyboardError = null
                            // Claim the one keyboard slot on the PC (ordered
                            // queue, before any edit) and keep the session
                            // alive in foreground.
                            keyboardClaimNeeded.set(true)
                            sendKeyboardMessages(emptyList())
                            // Direct keys owed from before a boundary go out
                            // after the claim.
                            val owedKeys = keyboardSender.drainOwedKeys()
                            if (owedKeys.isNotEmpty()) {
                                sendKeyboardMessages(owedKeys)
                            }
                            if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.POST_NOTIFICATIONS
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationLauncher.launch(
                                    Manifest.permission.POST_NOTIFICATIONS
                                )
                            }
                            (connection as? ConnectionState.Connected)?.let {
                                com.teledock.app.transport
                                    .KeyboardSessionService.start(context, it.pcName)
                            }
                        },
                        modifier = modifier
                    )
                }
                Tab.PAIR -> PairScreen(
                    connecting = connecting,
                    errorMessage = pairError,
                    pairedPc = pairedPc,
                    onConnectQr = { payload, selected -> connectQr(payload, selected) },
                    onConnectCode = { code, host, port, selected ->
                        connectCode(code, host, port, selected)
                    },
                    onConnectBluetooth = { device, code ->
                        connectBluetooth(device, code)
                    },
                    modifier = modifier
                )
                Tab.SETTINGS -> SettingsScreen(
                    settings = settings,
                    pairedPc = pairedPc,
                    onSettingsChange = { applySettings(it) },
                    onReset = {
                        scope.launch {
                            // Stamped reset, pushed to the PC like any other
                            // settings change so it wins sync.
                            val reset = store.resetSettings()
                            liveSession?.let { session ->
                                launch(Dispatchers.IO) {
                                    runCatching {
                                        session.send(
                                            MessageType.SETTINGS_SYNC, reset,
                                            Settings.serializer()
                                        )
                                    }
                                }
                            }
                            AppCompatDelegate.setApplicationLocales(
                                LocaleListCompat.forLanguageTags(reset.language.code)
                            )
                        }
                    },
                    modifier = modifier
                )
            }
        }
    }
}
