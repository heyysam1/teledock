package com.teledock.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import com.teledock.app.data.UpdateCheck
import com.teledock.app.data.UpdateDownloadState
import com.teledock.app.data.UpdateInstaller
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
import com.teledock.app.protocol.KeyboardSetTextPayload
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
    DROP(Icons.AutoMirrored.Filled.Send, R.string.nav_drop),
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
 * App shell: bottom navigation Home / Pair / Drop / Settings, no header name or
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
    LaunchedEffect(Unit) {
        val stored = store.settings.first()
        val current = AppCompatDelegate.getApplicationLocales()
            .toLanguageTags().substringBefore('-')
        if (current != stored.language.code) {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(stored.language.code)
            )
        }
    }
    val haptics = LocalHapticFeedback.current
    val pairFailedMessage = stringResource(R.string.pair_failed)
    // Notification permission only when the keyboard session starts.
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    var tab by remember { mutableStateOf(Tab.HOME) }
    // Update check: result of the last GitHub release check, and the
    // version whose banner was dismissed (remembered across launches,
    // so the same release never nags twice; a manual check in Settings
    // brings it back).
    val updatePrefs = remember {
        context.getSharedPreferences(
            "tele-dock-update", android.content.Context.MODE_PRIVATE
        )
    }
    var updateResult by remember {
        mutableStateOf<UpdateCheck.Result?>(null)
    }
    var updateChecking by remember { mutableStateOf(false) }
    var updateDismissedVersion by remember {
        mutableStateOf(updatePrefs.getString("dismissed_version", null))
    }
    var updateDownloadState by remember {
        mutableStateOf(UpdateDownloadState.IDLE)
    }
    var updateDownloadProgress by remember {
        mutableStateOf<Int?>(null)
    }

    fun checkForUpdates(manual: Boolean) {
        if (updateChecking ||
            updateDownloadState == UpdateDownloadState.DOWNLOADING
        ) {
            return
        }
        scope.launch {
            updateChecking = true
            try {
                val result = UpdateCheck.check(BuildConfig.VERSION_NAME)
                updateResult = result
                if (manual &&
                    result.status == UpdateCheck.Status.AVAILABLE &&
                    updateDismissedVersion == result.version
                ) {
                    updateDismissedVersion = null
                    updatePrefs.edit().remove("dismissed_version").apply()
                }
            } finally {
                // Always clear, or the check row stays dead forever
                // after one failed/cancelled check.
                updateChecking = false
            }
        }
    }

    fun dismissUpdate() {
        val version = updateResult?.version ?: return
        updateDismissedVersion = version
        updatePrefs.edit().putString("dismissed_version", version).apply()
    }

    fun openUpdate() {
        val url = updateResult?.url ?: return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    /**
     * Download the release APK inside the app and open Android's
     * install prompt. Without an APK asset in the release there is
     * nothing to install in-app, so fall back to the release page.
     */
    fun installUpdate() {
        if (updateDownloadState == UpdateDownloadState.DOWNLOADING) return
        val update = updateResult
        val version = update?.version
        if (update == null || version == null) {
            // Stale UI with nothing to install: check again instead of
            // swallowing the tap.
            checkForUpdates(manual = true)
            return
        }
        val apkUrl = update.apkUrl
        if (apkUrl == null) {
            openUpdate()
            return
        }
        scope.launch {
            updateDownloadState = UpdateDownloadState.DOWNLOADING
            // Null until the server reports a length: indeterminate
            // progress, not a stuck 0%.
            updateDownloadProgress = null
            try {
                val apk = UpdateInstaller.download(
                    context, version, apkUrl, update.apkSha256
                ) { percent -> updateDownloadProgress = percent }
                updateDownloadState = if (apk == null) {
                    UpdateDownloadState.FAILED
                } else {
                    when (UpdateInstaller.launchInstall(context, apk)) {
                        UpdateInstaller.Launch.LAUNCHED ->
                            UpdateDownloadState.IDLE
                        UpdateInstaller.Launch.NEEDS_PERMISSION ->
                            UpdateDownloadState.NEEDS_PERMISSION
                        UpdateInstaller.Launch.FAILED ->
                            UpdateDownloadState.FAILED
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                updateDownloadState = UpdateDownloadState.IDLE
                throw e
            } catch (e: Exception) {
                // A tap must end in a visible state, never a crash or
                // a spinner that never clears.
                updateDownloadState = UpdateDownloadState.FAILED
            } finally {
                if (updateDownloadState !=
                    UpdateDownloadState.DOWNLOADING
                ) {
                    updateDownloadProgress = null
                }
            }
        }
    }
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
    // Desktop box edit (Clear All / mirror selection delete / paste) set
    // the box while Tele Dock itself is the PC foreground window: the Live
    // diff is held until the next local edit, or the backspaces would be
    // injected into Tele Dock instead of the target app and the baseline
    // would silently desync from the PC text.
    var holdLiveFlush by remember { mutableStateOf(false) }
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

    // Assigned once flushLive exists below; settle events (ack, rejection,
    // send failure, late trackSent) reopen the ack-paced Live gate through
    // it so the latest box state goes out as one diff.
    var settleLiveFlush: (force: Boolean) -> Unit = {}

    /** A batch that cannot go out: keep the text, show not-sent. */
    suspend fun failBatch(batch: QueuedKeyboardBatch) {
        if (batch.messages.isEmpty()) return
        // Baseline rolls back; already-sent chunks stay tracked and their
        // acks still count.
        keyboardSender.onSendFailed(
            batch.sessionGeneration, batch.messages
        )
        settleLiveFlush(true)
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
                    // the resync state now, and reopen the Live gate if that
                    // settled the in-flight batch.
                    withContext(Dispatchers.Main) {
                        syncResyncState()
                        settleLiveFlush(false)
                    }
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
        if (holdLiveFlush && settings.keyboardMode == KeyboardMode.LIVE) return
        sendKeyboardMessages(
            flushCoordinator.flush(
                liveMode = settings.keyboardMode == KeyboardMode.LIVE,
                currentText = keyboardText
            )
        )
        syncResyncState()
    }

    // The in-flight Live batch settled: send the latest box state as one
    // diff from the acked baseline (intermediate voice partials were
    // coalesced away while it was unacked).
    settleLiveFlush = { force ->
        // Held desktop-edit diff: do not consume the coalescer gate; the
        // next local edit releases the hold and settles then.
        if (holdLiveFlush && settings.keyboardMode == KeyboardMode.LIVE) {
            syncResyncState()
        } else {
            val messages = flushCoordinator.onSettled(
                liveMode = settings.keyboardMode == KeyboardMode.LIVE,
                currentText = keyboardText,
                force = force
            )
            if (messages.isNotEmpty()) sendKeyboardMessages(messages)
            syncResyncState()
        }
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

    /**
     * A local edit (typing, paste, selection delete, Clear All, key
     * button): releases a held desktop-edit diff first (the target app is
     * foreground again), then the normal scheduler path. Settle runs
     * before the scheduler so a coalescer gate left shut by the hold
     * reopens instead of wedging.
     */
    fun localEditFlush() {
        if (holdLiveFlush) {
            holdLiveFlush = false
            settleLiveFlush(false)
        }
        // Every mode: Compose direct keys (Backspace on an empty box) must
        // still reach the PC; the coordinator only diffs in Live.
        requestLiveFlush()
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

    // A mode change from the desktop (settings sync) also drops a held
    // desktop-edit diff, like a local mode switch.
    LaunchedEffect(settings.keyboardMode) { holdLiveFlush = false }

    BackHandler(enabled = keyboardOpen) { closeKeyboard() }
    BackHandler(enabled = !keyboardOpen && tab != Tab.HOME) { tab = Tab.HOME }

    fun startSession(session: LiveSession, pc: PairedPc) {
        liveSession?.close()
        // Generation increment and sender reset BEFORE publishing the new
        // session: a queued batch from the previous session must fail as not-
        // sent.
        val generation = sessionGeneration.incrementAndGet()
        composeTracker.resetForNewSession(generation)
        flushCoordinator.resetCoalescer()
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
                            val merged = local.mergedWith(remote)
                            store.saveSettings(merged)
                            if (merged.language != local.language) {
                                withContext(Dispatchers.Main) {
                                    AppCompatDelegate.setApplicationLocales(
                                        LocaleListCompat.forLanguageTags(
                                            merged.language.code
                                        )
                                    )
                                }
                            }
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
                                settleLiveFlush(false)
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
                        MessageType.KEYBOARD_SET_TEXT -> {
                            // Desktop Clear All / mirror selection delete /
                            // paste: replace the box, hold the Live diff
                            // until the next local edit (Tele Dock is the
                            // foreground window while its box is used).
                            val setText =
                                envelope.payloadAs<KeyboardSetTextPayload>()
                            withContext(Dispatchers.Main) {
                                if (liveSession === session) {
                                    keyboardText = setText.text
                                    composeTracker.cancel()
                                    holdLiveFlush =
                                        settings.keyboardMode ==
                                            KeyboardMode.LIVE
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
                            withContext(Dispatchers.Main) {
                                settleLiveFlush(true)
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
                        flushCoordinator.resetCoalescer()
                        // Reconnect re-baselines to the box; a held
                        // desktop-edit diff is dropped with the session.
                        holdLiveFlush = false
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

    /**
     * USB connect: dial this phone's loopback, which the desktop's
     * `adb reverse` forwards to the PC. No IP address is typed. First
     * pairing still uses the QR or the 6-digit code; a paired PC
     * reconnects on its key alone.
     */
    fun connectUsb(payload: PairingPayload?, code: String?) {
        if (connecting) return
        connecting = true
        pairError = null
        scope.launch {
            val identity = store.phoneIdentity()
            val client = PairingClient()
            val result = when {
                payload != null -> client.pairWithQr(
                    payload, identity, Build.MODEL ?: "Android",
                    Transport.USB,
                    dialHost = com.teledock.app.protocol.USB_LOOPBACK_HOST
                )
                !code.isNullOrEmpty() -> client.pairXx(
                    host = "",
                    port = com.teledock.app.protocol.DEFAULT_PORT,
                    code = code,
                    identity = identity,
                    phoneName = Build.MODEL ?: "Android",
                    confirmFingerprint = { pcShort, phoneShort, deadlineMs ->
                        val answer = CompletableDeferred<Boolean>()
                        pendingConfirm =
                            PendingConfirm(pcShort, phoneShort, deadlineMs, answer)
                        answer.await()
                    },
                    selectedTransport = Transport.USB,
                    dialHost = com.teledock.app.protocol.USB_LOOPBACK_HOST
                )
                pairedPc != null -> client.reconnect(
                    pairedPc!!, identity, Build.MODEL ?: "Android",
                    Transport.USB,
                    dialHost = com.teledock.app.protocol.USB_LOOPBACK_HOST
                )
                else -> PairingClient.Result.Failure("no code")
            }
            onPairResult(result)
        }
    }

    /** Bluetooth RFCOMM connect (PC picked in Pair, bonded or nearby). */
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

    // Automatic update check once at launch. Silent either way: a
    // newer release shows a dismissible banner, anything else (up to
    // date, offline, GitHub unreachable) shows nothing.
    LaunchedEffect(Unit) { checkForUpdates(manual = false) }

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
        // Edge-to-edge (MainActivity.enableEdgeToEdge): the bars here
        // are custom, not TopAppBar/NavigationBar, so nothing applies
        // system-bar insets for us. Scaffold is told to pass no insets
        // to the content and every slot handles its own below: banner
        // takes the status bar, bottom nav takes the navigation bar,
        // and the content takes whichever of those is not on screen
        // (status bar when no banner, navigation bar + IME on the
        // keyboard screen, which has no bottom nav).
        val bannerUpdate = updateResult?.takeIf {
            !keyboardOpen &&
                it.status == UpdateCheck.Status.AVAILABLE &&
                it.version != null &&
                updateDismissedVersion != it.version
        }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = {
                val version = bannerUpdate?.version
                if (version != null) {
                    Box(
                        Modifier.windowInsetsPadding(
                            WindowInsets.statusBars
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top)
                        )
                    ) {
                        UpdateBanner(
                            version = version,
                            onDownload = { installUpdate() },
                            onDismiss = { dismissUpdate() },
                            downloadState = updateDownloadState,
                            progress = updateDownloadProgress
                        )
                    }
                }
            },
            bottomBar = {
                // No bottom nav on the keyboard screen (design 14).
                if (!keyboardOpen) {
                // Selected tab is a filled block; Drop's block is accent
                // (design/drop), the rest charcoal (design 12).
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.surface
                        )
                        .navigationBarsPadding()
                        .windowInsetsPadding(
                            WindowInsets.displayCutout
                                .only(WindowInsetsSides.Horizontal)
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement =
                        Arrangement.spacedBy(6.dp)
                ) {
                    Tab.entries.forEach { entry ->
                        val selected = tab == entry
                        val accentBlock = selected && entry == Tab.DROP
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(
                                    RoundedCornerShape(18.dp)
                                )
                                .background(
                                    when {
                                        accentBlock ->
                                            com.teledock.app.ui.theme.TdColors.Accent
                                        selected ->
                                            MaterialTheme.colorScheme.surfaceVariant
                                        else -> Color.Transparent
                                    }
                                )
                                .clickable {
                                    closeKeyboard()
                                    tab = entry
                                    if (settings.hapticFeedback) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                                .padding(vertical = 8.dp),
                            horizontalAlignment =
                                Alignment.CenterHorizontally,
                            verticalArrangement =
                                Arrangement.spacedBy(4.dp)
                        ) {
                            val contentColor = when {
                                accentBlock ->
                                    com.teledock.app.ui.theme.TdColors.DarkText
                                selected -> MaterialTheme.colorScheme.onSurface
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Icon(
                                imageVector = entry.icon,
                                contentDescription = stringResource(entry.labelRes),
                                // Reference nav: selected icon matches its
                                // label (onSurface), not the accent.
                                tint = contentColor,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = stringResource(entry.labelRes),
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor
                            )
                        }
                    }
                }
                }
            }
        ) { padding ->
            var modifier = Modifier.padding(padding)
            if (bannerUpdate == null) {
                modifier = modifier.windowInsetsPadding(
                    WindowInsets.statusBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Top)
                )
            }
            if (keyboardOpen) {
                // No bottom nav here: keep the keyboard screen above
                // the navigation bar and the IME, whichever is taller.
                modifier = modifier.windowInsetsPadding(
                    WindowInsets.ime
                        .union(WindowInsets.navigationBars)
                        .only(WindowInsetsSides.Bottom)
                )
            } else {
                // Bottom nav is on screen and Scaffold's bottom
                // padding already lifts the content above it (tabs +
                // navigation-bar inset). The IME overlays both, so
                // lift the content by only the part of the IME that
                // rises above the bottom nav: the Drop composer (and
                // the Pair code field) then sits right on top of the
                // keyboard, with no double padding and no gap.
                val density = LocalDensity.current
                val imeBottomPx = WindowInsets.ime.getBottom(density)
                val bottomBarPx = with(density) {
                    padding.calculateBottomPadding().roundToPx()
                }
                val aboveKeyboardPx =
                    (imeBottomPx - bottomBarPx).coerceAtLeast(0)
                if (aboveKeyboardPx > 0) {
                    modifier = modifier.padding(
                        bottom = with(density) {
                            aboveKeyboardPx.toDp()
                        }
                    )
                }
            }
            modifier = modifier.windowInsetsPadding(
                WindowInsets.displayCutout
                    .only(WindowInsetsSides.Horizontal)
            )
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
                            localEditFlush()
                        },
                        onModeChange = { mode ->
                            // Mode switch releases and re-claims so the PC
                            // never holds a stale-mode claim, in queue order
                            // with any pending edits.
                            flushCoordinator.resetCoalescer()
                            // Mode switch re-baselines; a held desktop-edit
                            // diff is dropped, never injected late.
                            holdLiveFlush = false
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
                                localEditFlush()
                            } else {
                                keyboardText = updated
                                localEditFlush()
                            }
                        },
                        onBack = { closeKeyboard() },
                        awaitingResync = keyboardResync,
                        onResync = {
                            // Explicit resync sends the held diff too.
                            holdLiveFlush = false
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
                    onConnectUsb = { payload, code ->
                        connectUsb(payload, code)
                    },
                    modifier = modifier
                )
                Tab.DROP -> DropScreen(
                    connection = connection,
                    pairedPc = pairedPc,
                    onBack = { tab = Tab.HOME },
                    modifier = modifier
                )
                Tab.SETTINGS -> SettingsScreen(
                    settings = settings,
                    pairedPc = pairedPc,
                    updateResult = updateResult,
                    updateChecking = updateChecking,
                    onCheckUpdates = { checkForUpdates(manual = true) },
                    onOpenUpdate = { installUpdate() },
                    updateDownloadState = updateDownloadState,
                    updateDownloadProgress = updateDownloadProgress,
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
