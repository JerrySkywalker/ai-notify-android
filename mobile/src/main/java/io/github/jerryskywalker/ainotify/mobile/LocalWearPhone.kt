package io.github.jerryskywalker.ainotify.mobile

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jerryskywalker.ainotify.core.LOCAL_WATCH_PORT
import io.github.jerryskywalker.ainotify.core.LocalWatchInvitation
import io.github.jerryskywalker.ainotify.core.LocalWatchControl
import io.github.jerryskywalker.ainotify.core.LocalWatchControlState
import io.github.jerryskywalker.ainotify.core.LocalWatchPeers
import io.github.jerryskywalker.ainotify.core.LocalWatchReply
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.bindLocalWatch
import io.github.jerryskywalker.ainotify.core.listenOnWatchWifi
import io.github.jerryskywalker.ainotify.core.pairedStreamId
import io.github.jerryskywalker.ainotify.core.serveLocalWatch
import io.github.jerryskywalker.ainotify.core.wearPreview
import io.github.jerryskywalker.ainotify.core.forwardedPage
import io.github.jerryskywalker.ainotify.core.WatchCommand
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalWearPhoneScreen(back: () -> Unit, start: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val peers = remember(app) { LocalWatchPeers(app, "phone") }
    val control = remember(app) { LocalWatchControl(app, "phone") }
    var controlState by remember { mutableStateOf<LocalWatchControlState?>(null) }
    var linked by remember { mutableStateOf(peers.load() != null) }
    var invite by remember { mutableStateOf<LocalWatchInvitation?>(null) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Int?>(null) }
    val scope = rememberCoroutineScope()
    val hasRelay = Phone.inbox(app).settings() != null
    LaunchedEffect(linked) {
        while (linked) {
            controlState = withContext(Dispatchers.IO) { peers.load()?.let { control.load(it.id) } }
            delay(800)
        }
        controlState = null
    }
    Scaffold(topBar = { PhoneTopBar(stringResource(R.string.wear_lan), back) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(PhoneGutter),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            Text(stringResource(if (hasRelay) R.string.wear_lan_help else R.string.wear_lan_need_relay))
            if (linked) {
                Text(stringResource(R.string.wear_lan_linked), style = MaterialTheme.typography.titleMedium)
                controlState?.let { state ->
                    val config = state.configuration
                    if (config != null) {
                        if (state.pending != null) Text(stringResource(R.string.wear_lan_pending))
                        config.receipt?.let { Text(stringResource(R.string.wear_lan_receipt, it.result.name, it.revision)) }
                        fun send(receiving: Boolean, previews: Boolean) {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    control.request(state.binding, WatchCommand(UUID.randomUUID().toString(), config.revision,
                                        config.options.copy(receiving = receiving, showPreviews = previews)))
                                    control.load(state.binding)
                                }.let { controlState = it }
                            }
                        }
                        TextButton(enabled = !busy && state.pending == null, onClick = {
                            send(!config.options.receiving, config.options.showPreviews)
                        }) { Text(stringResource(if (config.options.receiving) R.string.wear_lan_pause else R.string.wear_lan_resume)) }
                        TextButton(enabled = !busy && state.pending == null, onClick = {
                            send(config.options.receiving, !config.options.showPreviews)
                        }) { Text(stringResource(if (config.options.showPreviews) R.string.wear_lan_hide else R.string.wear_lan_show)) }
                    }
                }
                TextButton(onClick = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { peers.save(null) }
                            linked = false
                            result = null
                        } catch (error: CancellationException) { throw error }
                        catch (_: Exception) { result = R.string.wear_lan_failed }
                    }
                }, enabled = !busy) { Text(stringResource(R.string.wear_unbind)) }
            }
            QrScanButtons(!busy && hasRelay, { raw ->
                invite = runCatching { LocalWatchInvitation.parse(raw) }.getOrNull()
                result = if (invite == null) R.string.scan_invalid else null
            }, { result = R.string.scan_invalid })
            invite?.let { selected ->
                Button(onClick = {
                    busy = true
                    result = R.string.wear_lan_wait
                    scope.launch {
                        try {
                            val offer = bindLocalWatch(app, selected, Build.MODEL)
                            if (offer != null) {
                                withContext(Dispatchers.IO) { peers.save(offer) }
                                linked = true
                                start()
                                result = null
                            } else result = R.string.wear_lan_failed
                        } catch (error: CancellationException) { throw error }
                        catch (_: Exception) { result = R.string.wear_lan_failed }
                        finally { invite = null; busy = false }
                    }
                }, enabled = !busy) { Text(stringResource(R.string.wear_lan_connect)) }
            }
            result?.let { Text(stringResource(it)) }
        }
    }
}

internal suspend fun runLocalWearEndpoint(context: Context) {
    val peers = LocalWatchPeers(context, "phone")
    val control = LocalWatchControl(context, "phone")
    val inbox = Phone.inbox(context)
    while (currentCoroutineContext().isActive) {
        if (peers.load() != null) try {
            listenOnWatchWifi(context, LOCAL_WATCH_PORT).use { listener ->
                while (currentCoroutineContext().isActive) {
                    val peer = peers.load() ?: break
                    val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    socket.use {
                        runCatching {
                            serveLocalWatch(it, peer) { request ->
                                val mailbox = inbox.mailbox.value
                                if (peers.load()?.id != peer.id) return@serveLocalWatch LocalWatchReply()
                                val eventId = request.eventId ?: return@serveLocalWatch LocalWatchReply(
                                    feed = if (request.cursor == null) wearPreview(mailbox) else null,
                                    page = request.cursor?.takeIf { mailbox.relay != null && mailbox.relay == inbox.settings()?.relay }
                                        ?.let(mailbox::forwardedPage),
                                    command = control.observe(peer.id, request.configuration),
                                )
                                val settings = inbox.settings()
                                if (settings == null || request.stream != pairedStreamId(mailbox) ||
                                    mailbox.events.none { event -> event.id == eventId }) return@serveLocalWatch LocalWatchReply()
                                val entry = Relay(settings, BuildConfig.DEBUG).detail(eventId)
                                if (inbox.settings() == settings && pairedStreamId(inbox.mailbox.value) == request.stream && peers.load()?.id == peer.id) {
                                    LocalWatchReply(text = entry.message, truncated = entry.messageTruncated)
                                } else LocalWatchReply()
                            }
                        }
                    }
                }
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { /* A Wi-Fi transition can reopen the endpoint on the next attempt. */ }
        delay(1_500)
    }
}
