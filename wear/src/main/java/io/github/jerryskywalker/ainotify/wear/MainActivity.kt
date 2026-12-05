package io.github.jerryskywalker.ainotify.wear

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import io.github.jerryskywalker.ainotify.core.EVENT_EXTRA
import io.github.jerryskywalker.ainotify.core.Entry
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.Settings
import io.github.jerryskywalker.ainotify.core.WatchReply
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchSource
import io.github.jerryskywalker.ainotify.core.LocalWatchControl
import io.github.jerryskywalker.ainotify.core.LocalWatchPeer
import io.github.jerryskywalker.ainotify.core.LocalWatchPeers
import io.github.jerryskywalker.ainotify.core.LocalWatchRequest
import io.github.jerryskywalker.ainotify.core.readLocalWatch
import io.github.jerryskywalker.ainotify.core.requestWatchReply
import io.github.jerryskywalker.ainotify.core.validateSettings
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ConnectionPage { OVERVIEW, EDIT, MANAGEMENT, LOCAL, LANGUAGE }

private const val LANGUAGE_PAGE_OPEN = "languagePageOpen"

class MainActivity : ComponentActivity() {
    private var eventId by mutableStateOf<String?>(null)
    private var connectionPage by mutableStateOf<ConnectionPage?>(null)
    private var directSettings by mutableStateOf<Settings?>(null)
    private var localPeer by mutableStateOf<LocalWatchPeer?>(null)
    private val inbox get() = Watch.inbox(this)
    private val management get() = WatchManagement.get(this)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(WatchLanguage.localized(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        eventId = selected(intent)
        directSettings = inbox.settings()
        localPeer = LocalWatchPeers(this, "watch").load()
        Watch.localConfiguration.value = localPeer?.let { LocalWatchControl(this, "watch").load(it.id).configuration }
        connectionPage = when {
            savedInstanceState?.getBoolean(LANGUAGE_PAGE_OPEN) == true -> ConnectionPage.LANGUAGE
            intent.getBooleanExtra(OPEN_MANAGEMENT, false) -> ConnectionPage.MANAGEMENT
            else -> null
        }
        checkPermission()
        if (management.updates.value.options?.receiving == false) {
            Watch.status.value = ReceiveStatus.PAUSED
        } else if (Watch.directSettings(this, management.updates.value) != null && Watch.status.value == ReceiveStatus.WAITING_PHONE) {
            Watch.status.value = ReceiveStatus.RECEIVER_OFF
        } else if (Watch.directSettings(this, management.updates.value) == null && Watch.localConfiguration.value?.options?.receiving == false) {
            Watch.status.value = ReceiveStatus.PAUSED
        }
        maybeStartDebugReceiver(intent)
        setContent { AINotifyWearTheme { WatchApp() } }
        lifecycleScope.launch(Dispatchers.IO) {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    try { WatchFeeds.catchUp(applicationContext) }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { /* Data Layer notifications and the next check can reconnect. */ }
                    delay(8_000)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        WatchManagementTransport.announce(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(LANGUAGE_PAGE_OPEN, connectionPage == ConnectionPage.LANGUAGE)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        eventId = selected(intent)
        connectionPage = ConnectionPage.MANAGEMENT.takeIf { intent.getBooleanExtra(OPEN_MANAGEMENT, false) }
        directSettings = inbox.settings()
        maybeStartDebugReceiver(intent)
    }

    @Composable
    private fun WatchApp() {
        val mailbox by inbox.mailbox.collectAsState()
        val status by Watch.status.collectAsState()
        val receiving by Watch.directReceiverRunning.collectAsState()
        val managed by management.updates.collectAsState()
        val lanConfiguration by Watch.localConfiguration.collectAsState()
        val options = managed.options
        val direct = directSettings?.takeIf { options?.source != WatchSource.PHONE }
        val local = localPeer?.takeIf { direct == null }
        val enrollment = managed.enrollment
        var now by remember { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(enrollment) {
            now = System.currentTimeMillis()
            if (enrollment?.status == WatchLinkStatus.PENDING && enrollment.expiresAt > now) {
                delay(enrollment.expiresAt - now)
                now = System.currentTimeMillis()
            }
        }
        val linkStatus = enrollment?.statusAt(now)
        val pending = linkStatus == WatchLinkStatus.PENDING
        val showPreviews = options?.showPreviews != false && (local == null || lanConfiguration?.options?.showPreviews != false)
        val openManagement = { connectionPage = ConnectionPage.MANAGEMENT }
        val phoneNode = enrollment?.takeIf { it.status == WatchLinkStatus.BOUND }?.nodeId ?: Watch.phoneNode
        val current = mailbox.events.find { it.id == eventId }
        val listState = rememberScalingLazyListState(initialCenterItemIndex = 0)

        BackHandler(connectionPage != null || eventId != null) { goBack() }
        when (connectionPage) {
            ConnectionPage.OVERVIEW -> ConnectionScreen(
                relay = direct?.relay,
                status = status,
                receiving = receiving,
                managedReceiving = options?.receiving != false,
                back = ::goBack,
                edit = { connectionPage = ConnectionPage.EDIT },
                toggle = { if (receiving) stopReceiver() else startReceiver() },
                usePhone = ::usePhone,
                openManagement = openManagement,
                localPhone = local?.phone,
                openLocal = { connectionPage = ConnectionPage.LOCAL },
                openLanguage = { connectionPage = ConnectionPage.LANGUAGE },
                removeLocal = {
                    if (runCatching { LocalWatchPeers(this, "watch").save(null) }.isSuccess) {
                        localPeer = null
                        Watch.localConfiguration.value = null
                        stopReceiver()
                        Watch.status.value = ReceiveStatus.WAITING_PHONE
                    }
                },
            )
            ConnectionPage.EDIT -> RelayEditor(
                address = direct?.relay,
                back = ::goBack,
                save = ::saveRelay,
            )
            ConnectionPage.MANAGEMENT -> WatchManagementScreen(
                enrollment, linkStatus, managed.configuration,
                back = ::goBack,
                answer = { accept -> enrollment?.let { link ->
                    runCatching { management.answer(link.bindingId, accept) }.isSuccess
                } ?: false },
                remove = { runCatching { management.removeLocally() }.isSuccess },
            )
            ConnectionPage.LOCAL -> LocalWearWatchScreen(::goBack) { paired ->
                localPeer = paired
                Watch.localConfiguration.value = null
                connectionPage = ConnectionPage.OVERVIEW
                if (options?.receiving != false) startReceiver()
            }
            ConnectionPage.LANGUAGE -> WatchLanguageScreen(WatchLanguage.current(this), ::goBack) {
                WatchLanguage.apply(this, it)
            }
            null -> {
                if (current == null) {
                    InboxScreen(
                        events = if (showPreviews) mailbox.events else mailbox.events.map { it.copy(preview = null) },
                        status = status,
                        state = listState,
                        openConnection = { connectionPage = ConnectionPage.OVERVIEW },
                        openEntry = { eventId = it },
                        reviewInvitation = openManagement.takeIf { pending },
                    )
                } else {
                    val pairedStream = mailbox.streamId?.takeIf { direct == null && (local != null || !managed.wasBound || linkStatus == WatchLinkStatus.BOUND) }
                    key(current.id, pairedStream, direct, showPreviews, phoneNode, local?.id) {
                        ReadReply(current, pairedStream, direct, showPreviews, phoneNode, local)
                    }
                }
            }
        }
    }

    @Composable
    private fun ReadReply(entry: Entry, pairedStream: String?, direct: Settings?, showPreviews: Boolean, phoneNode: String?, local: LocalWatchPeer?) {
        var reply by remember { mutableStateOf<WatchReply?>(null) }
        var request by remember { mutableStateOf(0) }
        var loading by remember { mutableStateOf(false) }
        var issue by remember { mutableStateOf<Int?>(null) }
        val canLoad = entry.preview != null && (pairedStream != null || direct != null)
        LaunchedEffect(request) {
            if (request == 0) return@LaunchedEffect
            try {
                val result = if (direct != null) {
                    withContext(Dispatchers.IO) {
                        val detail = Relay(direct, BuildConfig.DEBUG).detail(entry.id)
                        detail.message?.let { WatchReply(it, detail.messageTruncated) }
                    }
                } else if (local != null) {
                    val received = readLocalWatch(this@MainActivity, local, LocalWatchRequest(pairedStream, entry.id))
                    received.text?.let { WatchReply(it, received.truncated) }
                } else {
                    requestWatchReply(this@MainActivity, phoneNode, checkNotNull(pairedStream), entry.id)
                }
                reply = result
                if (result == null) issue = R.string.wear_reply_missing
                if (BuildConfig.DEBUG && result != null) {
                    val bytes = result.text.encodeToByteArray()
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val size = bytes.size
                    Log.i("AINotifyWearReply", "verified bytes=$size sha256=$digest")
                }
            } catch (_: TimeoutCancellationException) {
                issue = R.string.wear_phone_unavailable
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                issue = if (direct == null) R.string.wear_phone_unavailable else R.string.wear_relay_unavailable
            } finally {
                loading = false
            }
        }
        key(reply != null) {
            ReplyScreen(
                entry = if (showPreviews) entry else entry.copy(preview = null),
                reply = reply,
                canLoadFullReply = canLoad,
                loading = loading,
                issue = issue,
                back = ::goBack,
                load = {
                    loading = true
                    issue = null
                    request++
                },
            )
        }
    }

    private fun goBack() {
        when (connectionPage) {
            ConnectionPage.EDIT, ConnectionPage.LOCAL, ConnectionPage.LANGUAGE -> connectionPage = ConnectionPage.OVERVIEW
            ConnectionPage.OVERVIEW, ConnectionPage.MANAGEMENT -> connectionPage = null
            null -> eventId = null
        }
    }

    private fun maybeStartDebugReceiver(intent: Intent) {
        if (BuildConfig.DEBUG && intent.getBooleanExtra("ainotify_start", false) &&
            Watch.directSettings(this, management.updates.value) != null && management.updates.value.options?.receiving != false) {
            startReceiver()
        }
    }

    private fun selected(intent: Intent): String? = intent.getStringExtra(EVENT_EXTRA)?.let {
        runCatching { UUID.fromString(it).toString() }.getOrNull()
    }

    private fun checkPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun startReceiver() {
        checkPermission()
        startForegroundService(Intent(this, DirectReceiver::class.java))
    }

    private fun stopReceiver() {
        stopService(Intent(this, DirectReceiver::class.java))
    }

    private fun usePhone() {
        if (management.updates.value.configuration != null) {
            management.chooseLocalSource(WatchSource.PHONE)
        } else {
            inbox.saveSettings(null)
            directSettings = null
            stopReceiver()
            Watch.status.value = ReceiveStatus.WAITING_PHONE
        }
    }

    private fun saveRelay(address: String, replacementToken: String): Int? {
        val relay = address.trim().trimEnd('/')
        val saved = inbox.settings()
        // Only the same Relay can retain its stored credential. The editor never receives it.
        val token = replacementToken.ifBlank { saved?.takeIf { it.relay == relay }?.token.orEmpty() }
        if (token.isBlank()) return R.string.wear_token_required
        val validated = try {
            validateSettings(Settings(relay, token), BuildConfig.DEBUG)
        } catch (_: IllegalArgumentException) {
            return R.string.wear_relay_invalid
        }
        try {
            inbox.saveSettings(validated)
            management.chooseLocalSource(WatchSource.DIRECT)
        } catch (_: IOException) {
            return R.string.wear_save_failed
        }
        directSettings = validated
        if (validated != saved) Watch.status.value = ReceiveStatus.CONNECTING_RELAY
        connectionPage = ConnectionPage.OVERVIEW
        startReceiver()
        return null
    }
}
