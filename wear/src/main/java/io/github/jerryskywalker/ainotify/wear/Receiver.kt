package io.github.jerryskywalker.ainotify.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.IBinder
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.jerryskywalker.ainotify.core.EVENT_EXTRA
import io.github.jerryskywalker.ainotify.core.Entry
import io.github.jerryskywalker.ainotify.core.Feed
import io.github.jerryskywalker.ainotify.core.Inbox
import io.github.jerryskywalker.ainotify.core.WATCH_PATH
import io.github.jerryskywalker.ainotify.core.WATCH_PAGED
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_RPC
import io.github.jerryskywalker.ainotify.core.WATCH_WAKE_PATH
import io.github.jerryskywalker.ainotify.core.WATCH_PAYLOAD
import io.github.jerryskywalker.ainotify.core.WATCH_UPDATED_AT
import io.github.jerryskywalker.ainotify.core.Settings
import io.github.jerryskywalker.ainotify.core.WatchSource
import io.github.jerryskywalker.ainotify.core.LocalWatchPeers
import io.github.jerryskywalker.ainotify.core.PollPacing
import io.github.jerryskywalker.ainotify.core.readLocalWatch
import io.github.jerryskywalker.ainotify.core.LocalWatchRequest
import io.github.jerryskywalker.ainotify.core.LocalWatchControl
import io.github.jerryskywalker.ainotify.core.WatchConfiguration
import io.github.jerryskywalker.ainotify.core.wireJson
import io.github.jerryskywalker.ainotify.core.completeForwardedSnapshot
import io.github.jerryskywalker.ainotify.core.forwardedCursor
import io.github.jerryskywalker.ainotify.core.requestWatchPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import io.github.jerryskywalker.ainotify.core.Relay

private const val REPLIES = "ainotify_replies"
private const val CONNECTION = "ainotify_connection"

internal enum class ReceiveStatus(val label: Int) {
    WAITING_PHONE(R.string.wear_waiting_phone),
    SYNCED_PHONE(R.string.wear_synced_phone),
    SYNCED_LOCAL(R.string.wear_synced_lan),
    PAUSED(R.string.wear_management_paused),
    RECEIVER_OFF(R.string.wear_receiver_off),
    CONNECTING_RELAY(R.string.wear_connecting_relay),
    RELAY_CONNECTED(R.string.wear_relay_connected),
    RETRYING_RELAY(R.string.wear_retrying_relay),
}

internal object Watch {
    @Volatile private var store: Inbox? = null
    @Volatile var phoneNode: String? = null
    val status = MutableStateFlow(ReceiveStatus.WAITING_PHONE)
    val directReceiverRunning = MutableStateFlow(false)
    val localConfiguration = MutableStateFlow<WatchConfiguration?>(null)

    @Synchronized fun inbox(context: Context): Inbox =
        store ?: Inbox(context.applicationContext, "wear").also { store = it }

    fun directSettings(context: Context, state: WatchManagementState): Settings? =
        inbox(context).settings()?.takeIf { state.options?.let { it.source == WatchSource.DIRECT } != false }
}

class PhoneListener : WearableListenerService() {
    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray>? =
        if (path == WATCH_MANAGEMENT_RPC) WatchManagementTransport.rpc(applicationContext, nodeId, request)
        else super.onRequest(nodeId, path, request)

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WATCH_WAKE_PATH) WatchFeeds.refresh(applicationContext, event.sourceNodeId)
    }

    override fun onDataChanged(events: DataEventBuffer) {
        android.util.Log.i("AINotifyWatch", "onDataChanged received ${events.count} events")
        WatchManagementTransport.receive(applicationContext, events)
        for (event in events) {
            android.util.Log.i("AINotifyWatch", "event type=${event.type} uri=${event.dataItem.uri.path}")
            if (event.type != DataEvent.TYPE_CHANGED || event.dataItem.uri.path != WATCH_PATH) continue
            WatchManagementTransport.announce(this)
            try {
                val data = DataMapItem.fromDataItem(event.dataItem).dataMap
                val payload = data.getString(WATCH_PAYLOAD) ?: continue
                val node = event.dataItem.uri.host ?: continue
                WatchFeeds.consume(applicationContext, node, payload, data.getLong(WATCH_UPDATED_AT), data.getBoolean(WATCH_PAGED))
            } catch (e: Exception) {
                android.util.Log.w("AINotifyWatch", "error handling data event: ${e.message}", e)
            }
        }
    }
}

internal object WatchFeeds {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pullLock = Mutex()

    private fun accepts(context: Context, state: WatchManagementState, node: String): Boolean =
        state.acceptsFeed(node) && Watch.directSettings(context, state) == null &&
            LocalWatchPeers(context, "watch").load() == null

    fun consume(context: Context, node: String, payload: String, publishedAt: Long, paged: Boolean, requestMissing: Boolean = true) =
        WatchManagement.get(context).read { state ->
        if (!accepts(context, state, node)) return@read
        val inbox = Watch.inbox(context)
        if (publishedAt <= inbox.mailbox.value.pairedUpdatedAt) return@read
        val feed = wireJson.decodeFromString<Feed>(payload)
        val cursor = inbox.mailbox.value.forwardedCursor()
        val fresh = if (paged) {
            val page = feed.completeForwardedSnapshot(cursor)
            if (page == null || (cursor.streamId != null && feed.streamId != cursor.streamId)) {
                if (requestMissing) refresh(context, node)
                return@read
            }
            inbox.mergeForwarded(page, cursor, inbox.settings(), publishedAt) ?: return@read
        } else {
            if (inbox.mailbox.value.forwardedPages) return@read
            inbox.merge(feed, inbox.settings(), pairedAt = publishedAt)
        }
        Watch.phoneNode = node
        android.util.Log.i("AINotifyWatch", "merged feed: events=${feed.events.size} cursor=${feed.nextCursor} fresh=${fresh.size}")
        fresh.sortedBy { it.seq }.takeLast(3).forEach { notifyReply(context, it, state.options?.showPreviews != false) }
        Watch.status.value = ReceiveStatus.SYNCED_PHONE
    }

    suspend fun catchUp(context: Context, source: String? = null): Boolean = pullLock.withLock {
        val management = WatchManagement.get(context)
        val known = source ?: management.read { it.enrollment?.nodeId } ?: Watch.phoneNode
        if (known != null && !management.read { accepts(context, it, known) }) return@withLock true
        if (known == null && !management.read { accepts(context, it, "") }) return@withLock true
        val node = known ?: withTimeoutOrNull(2_000) {
            Wearable.getNodeClient(context).connectedNodes.await().singleOrNull()?.id
        } ?: return@withLock false
        val inbox = Watch.inbox(context)
        repeat(8) {
            val settings = inbox.settings()
            val cursor = inbox.mailbox.value.forwardedCursor()
            val page = requestWatchPage(context, node, cursor)
            val received = management.read { state ->
                if (!accepts(context, state, node)) return@read false
                val fresh = inbox.mergeForwarded(page, cursor, settings) ?: return@read false
                Watch.phoneNode = node
                Watch.status.value = ReceiveStatus.SYNCED_PHONE
                fresh.takeLast(3).forEach { notifyReply(context, it, state.options?.showPreviews != false) }
                android.util.Log.i("AINotifyWatch", "paired page after=${cursor.after} next=${page.feed.nextCursor} fresh=${fresh.size} more=${page.hasMore}")
                true
            }
            if (!received) return@repeat
            if (!page.hasMore) return@withLock true
        }
        false
    }

    fun refresh(context: Context, node: String) {
        io.launch {
            try {
                if (catchUp(context, node)) return@launch
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* The previous protocol may still supply its last snapshot. */ }
            try {
                val uri = "wear://$node$WATCH_PATH".toUri()
                val item = withTimeoutOrNull(5_000) { Wearable.getDataClient(context).getDataItem(uri).await() }
                val data = item?.let { DataMapItem.fromDataItem(it).dataMap }
                val payload = data?.getString(WATCH_PAYLOAD)
                if (data != null && payload != null) {
                    val paged = data.getBoolean(WATCH_PAGED)
                    consume(context, node, payload, data.getLong(WATCH_UPDATED_AT), paged, requestMissing = false)
                    if (!paged) return@launch
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // WorkManager retries when the phone is reachable again.
            }
            WatchSyncWorker.enqueuePaired(context, node)
        }
    }
}

class DirectReceiver : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val words = WatchLanguage.localized(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CONNECTION, words.getString(R.string.wear_relay_channel), NotificationManager.IMPORTANCE_LOW),
        )
        startForeground(
            9001,
            Notification.Builder(this, CONNECTION)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(words.getString(R.string.wear_listening))
                .setContentIntent(openIntent(this, null))
                .setLocalOnly(true)
                .setOngoing(true)
                .build(),
        )
        Watch.directReceiverRunning.value = true
        if (job?.isActive != true) {
            Watch.status.value = ReceiveStatus.CONNECTING_RELAY
            job = scope.launch { receive() }
        }
        return START_NOT_STICKY
    }

    private suspend fun receive() {
        val pacing = PollPacing()
        while (true) {
            val pause = try {
                val page = WatchSync.page(this)
                if (page == null) { stopSelf(); return }
                if (page.hasMore) continue
                pacing.success(page.freshCount > 0)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Watch.status.value = ReceiveStatus.RETRYING_RELAY
                pacing.failure()
            }
            delay(pause)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        Watch.directReceiverRunning.value = false
        WatchManagement.get(this).read { state ->
            Watch.status.value = when {
                state.options?.receiving == false -> ReceiveStatus.PAUSED
                Watch.directSettings(this, state) != null -> ReceiveStatus.RECEIVER_OFF
                Watch.status.value == ReceiveStatus.SYNCED_PHONE -> ReceiveStatus.SYNCED_PHONE
                else -> ReceiveStatus.WAITING_PHONE
            }
        }
        super.onDestroy()
    }
}

internal object WatchSync {
    data class Page(val freshCount: Int, val hasMore: Boolean)

    private val mutex = Mutex()

    suspend fun page(context: Context): Page? = mutex.withLock {
        val inbox = Watch.inbox(context)
        val management = WatchManagement.get(context)
        val settings = management.read { state ->
            Watch.directSettings(context, state)?.takeIf { state.options?.receiving != false }
        }
        if (settings == null) {
            if (management.read { it.options?.receiving == false }) return@withLock null
            val peers = LocalWatchPeers(context, "watch")
            val peer = peers.load() ?: return@withLock null
            val control = LocalWatchControl(context, "watch")
            val before = control.apply(peer.id, null)
            val cursor = inbox.mailbox.value.forwardedCursor()
            val response = readLocalWatch(context, peer, LocalWatchRequest(configuration = before, cursor = cursor))
            if (peers.load()?.id != peer.id) return@withLock null
            val next = control.apply(peer.id, response.command)
            Watch.localConfiguration.value = next
            if (before.options.showPreviews && !next.options.showPreviews) clearWatchReplyNotifications(context)
            if (!next.options.receiving) {
                Watch.status.value = ReceiveStatus.PAUSED
                return@withLock Page(0, false)
            }
            val page = response.page
            val feed = page?.feed ?: response.feed ?: return@withLock Page(0, false)
            return@withLock management.read { state ->
                if (state.options?.receiving == false || Watch.directSettings(context, state) != null ||
                    peers.load()?.id != peer.id) return@read null
                val fresh = if (page == null) inbox.merge(feed, inbox.settings())
                    else inbox.mergeForwarded(page, cursor, inbox.settings()) ?: return@read Page(0, true)
                fresh.takeLast(3).forEach { notifyReply(context, it, next.options.showPreviews && state.options?.showPreviews != false) }
                Watch.status.value = ReceiveStatus.SYNCED_LOCAL
                Page(fresh.size, page?.hasMore == true)
            }
        }
        val feed = Relay(settings, BuildConfig.DEBUG).feed(inbox.mailbox.value)
        management.read { state ->
            if (state.options?.receiving == false || Watch.directSettings(context, state) != settings) return@read null
            val fresh = inbox.merge(feed, settings)
            fresh.takeLast(3).forEach { notifyReply(context, it, state.options?.showPreviews != false) }
            Watch.status.value = ReceiveStatus.RELAY_CONNECTED
            Page(fresh.size, feed.events.size == 50)
        }
    }
}

internal fun clearWatchReplyNotifications(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter { it.notification.channelId == REPLIES }
        .forEach { manager.cancel(it.tag, it.id) }
}

private fun notifyReply(context: Context, entry: Entry, showPreview: Boolean) {
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val words = WatchLanguage.localized(context)
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(REPLIES, words.getString(R.string.wear_reply_channel), NotificationManager.IMPORTANCE_DEFAULT))
    val text = if (entry.kind == "test") R.string.wear_test_message else R.string.wear_reply_complete
    manager.notify(
        entry.id, 1,
        Notification.Builder(context, REPLIES)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(entry.heading)
            .setContentText(entry.preview?.takeIf { showPreview } ?: words.getString(text))
            .setContentIntent(openIntent(context, entry.id))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .build(),
    )
}

private fun openIntent(context: Context, id: String?): PendingIntent {
    val intent = Intent(context, MainActivity::class.java)
    if (id != null) {
        intent.data = "ainotify://event/$id".toUri()
        intent.putExtra(EVENT_EXTRA, id)
    }
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
