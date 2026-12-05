package io.github.jerryskywalker.ainotify.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import io.github.jerryskywalker.ainotify.core.Mailbox
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.Settings
import io.github.jerryskywalker.ainotify.core.WATCH_INVITE_LIFETIME_MS
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_BODY
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_PRESENCE
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_REQUEST
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_RESPONSE
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_VERSION
import io.github.jerryskywalker.ainotify.core.WatchConfiguration
import io.github.jerryskywalker.ainotify.core.WatchExchange
import io.github.jerryskywalker.ainotify.core.WatchExchangeResult
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchOperation
import io.github.jerryskywalker.ainotify.core.WatchOptions
import io.github.jerryskywalker.ainotify.core.WatchPresence
import io.github.jerryskywalker.ainotify.core.WatchRequest
import io.github.jerryskywalker.ainotify.core.WatchReceipt
import io.github.jerryskywalker.ainotify.core.WatchResponse
import io.github.jerryskywalker.ainotify.core.WatchResult
import io.github.jerryskywalker.ainotify.core.WatchSource
import io.github.jerryskywalker.ainotify.core.decodeWatchMessage
import io.github.jerryskywalker.ainotify.core.isLocalWatchTarget
import io.github.jerryskywalker.ainotify.core.isWatchManagementId
import io.github.jerryskywalker.ainotify.core.publishWatchManagement
import io.github.jerryskywalker.ainotify.core.wireJson
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

private const val MANAGEMENT_CHANNEL = "ainotify_watch_management"
internal const val OPEN_MANAGEMENT = "ainotify_open_management"

@Serializable
internal data class WatchEnrollment(
    val nodeId: String,
    val bindingId: String,
    val phoneName: String,
    val expiresAt: Long,
    val status: WatchLinkStatus = WatchLinkStatus.PENDING,
) {
    fun statusAt(now: Long): WatchLinkStatus =
        if (status == WatchLinkStatus.PENDING && now >= expiresAt) WatchLinkStatus.EXPIRED else status
}

@Serializable
internal data class WatchManagementState(
    val watchId: String,
    val enrollment: WatchEnrollment? = null,
    val configuration: WatchConfiguration? = null,
    val wasBound: Boolean = false,
) {
    val options get() = configuration?.options

    fun acceptsFeed(node: String): Boolean = options?.receiving != false &&
        (if (wasBound) enrollment?.takeIf { it.status == WatchLinkStatus.BOUND }?.nodeId == node else true)
}

internal class WatchManagement private constructor(private val context: Context) {
    private val preferences = context.getSharedPreferences("watch_management", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getString("state", null)?.let {
        wireJson.decodeFromString<WatchManagementState>(it)
    } ?: WatchManagementState(UUID.randomUUID().toString()).also(::write))
    val updates = state.asStateFlow()

    @Synchronized
    fun <T> read(block: (WatchManagementState) -> T): T = block(state.value)

    fun currentReceipt(): Pair<String, WatchResponse>? = read { current ->
        val link = current.enrollment ?: return@read null
        val bound = link.status == WatchLinkStatus.BOUND
        if (!bound && link.status != WatchLinkStatus.DECLINED) return@read null
        link.nodeId to WatchResponse(current.watchId, link.status, bindingId = link.bindingId,
            configuration = current.configuration, directAvailable = bound && Watch.inbox(context).settings() != null)
    }

    private fun write(value: WatchManagementState) {
        if (!preferences.edit().putString("state", wireJson.encodeToString(value)).commit()) {
            throw IOException("Could not save watch management state")
        }
    }

    private fun save(value: WatchManagementState) {
        if (value == state.value) return
        write(value)
        state.value = value
    }

    @Synchronized
    fun answer(bindingId: String, accept: Boolean) {
        val current = state.value
        val enrollment = current.enrollment ?: return
        if (enrollment.bindingId != bindingId || enrollment.statusAt(System.currentTimeMillis()) != WatchLinkStatus.PENDING) return
        val direct = Watch.inbox(context).settings() != null
        val options = WatchOptions(source = if (direct) WatchSource.DIRECT else WatchSource.PHONE)
        save(current.copy(
            enrollment = enrollment.copy(status = if (accept) WatchLinkStatus.BOUND else WatchLinkStatus.DECLINED),
            configuration = if (accept) WatchConfiguration(options) else null,
            wasBound = current.wasBound || accept,
        ))
        clearInviteNotification()
        WatchManagementTransport.announce(context, force = true)
        if (accept) {
            if (direct) WatchSyncWorker.setManagedDirect(context, true)
            else WatchFeeds.refresh(context, enrollment.nodeId)
        }
    }

    @Synchronized
    fun removeLocally() {
        state.value.enrollment?.takeIf { it.status == WatchLinkStatus.BOUND }?.let(::remove)
    }

    @Synchronized
    fun chooseLocalSource(source: WatchSource) {
        val current = state.value
        val configuration = current.configuration ?: return
        val next = configuration.editLocally(configuration.options.copy(source = source, receiving = true))
        save(current.copy(configuration = next))
        if (next != configuration) reconcile(configuration.options, next.options, current.enrollment?.nodeId)
    }

    fun handle(node: String, request: WatchRequest): WatchResponse {
        val test = if (request.operation == WatchOperation.APPLY) prepareDirectCheck(node, request) else null
        val verification = test?.let { probe ->
            runCatching { Relay(probe, BuildConfig.DEBUG).feed(Mailbox()) }.isSuccess
        }
        return synchronized(this) { respond(node, request, test, verification) }
    }

    private fun matches(current: WatchManagementState, node: String, request: WatchRequest): Boolean =
        request.version == WATCH_MANAGEMENT_VERSION && request.watchId == current.watchId &&
            current.enrollment?.let { it.nodeId == node && it.bindingId == request.bindingId } == true

    @Synchronized
    private fun prepareDirectCheck(node: String, request: WatchRequest): Settings? {
        val current = state.value
        val command = request.command ?: return null
        val configuration = current.configuration ?: return null
        if (!matches(current, node, request) || current.enrollment?.status != WatchLinkStatus.BOUND ||
            command.expectedRevision != configuration.revision || configuration.receipt?.command?.id == command.id ||
            !isWatchManagementId(command.id) || command.options.source != WatchSource.DIRECT ||
            (configuration.options.source == WatchSource.DIRECT && configuration.options.receiving)) return null
        return Watch.inbox(context).settings()
    }

    private fun respond(
        node: String,
        request: WatchRequest,
        testedRelay: Settings?,
        relayReachable: Boolean?,
    ): WatchResponse {
        val current = state.value
        val time = System.currentTimeMillis()
        val active = current.enrollment
        val status = active?.statusAt(time)
        fun reply(result: WatchLinkStatus, configuration: WatchConfiguration? = null, directAvailable: Boolean = false) =
            WatchResponse(current.watchId, result, bindingId = request.bindingId, configuration = configuration, directAvailable = directAvailable)

        if (request.version != WATCH_MANAGEMENT_VERSION) return reply(WatchLinkStatus.UNSUPPORTED)
        if (request.operation == WatchOperation.DISCOVER) return reply(WatchLinkStatus.AVAILABLE)
        if (request.watchId != current.watchId || !isWatchManagementId(request.bindingId)) return reply(WatchLinkStatus.UNKNOWN)
        val sameInvitation = matches(current, node, request)
        if (request.operation == WatchOperation.INVITE && !sameInvitation) {
            if (status == WatchLinkStatus.PENDING || status == WatchLinkStatus.BOUND) return reply(WatchLinkStatus.BUSY)
            val name = request.phoneName.orEmpty().filterNot { it.isISOControl() }.trim().take(48)
            val invitation = WatchEnrollment(node, checkNotNull(request.bindingId), name, time + WATCH_INVITE_LIFETIME_MS)
            save(current.copy(enrollment = invitation))
            showInviteNotification()
            return reply(WatchLinkStatus.PENDING)
        }
        if (!sameInvitation || active == null || status == null) return reply(WatchLinkStatus.UNKNOWN)
        if (request.operation == WatchOperation.REMOVE) {
            remove(active)
            return reply(WatchLinkStatus.REMOVED)
        }
        if (status != WatchLinkStatus.BOUND) return reply(status)
        val direct = Watch.inbox(context).settings()
        val configuration = checkNotNull(current.configuration)
        val command = request.command
        if (request.operation != WatchOperation.APPLY || command == null) {
            return reply(status, configuration, direct != null)
        }
        val next = configuration.apply(command) { options ->
            when {
                options.source != WatchSource.DIRECT -> null
                direct == null -> WatchResult.DIRECT_NOT_CONFIGURED
                configuration.options.source == WatchSource.DIRECT && configuration.options.receiving -> null
                testedRelay != direct || relayReachable != true -> WatchResult.DIRECT_UNREACHABLE
                else -> null
            }
        }
        try {
            save(current.copy(configuration = next))
        } catch (_: IOException) {
            val failure = WatchReceipt(command, WatchResult.SAVE_FAILED, configuration.revision)
            return reply(status, configuration.copy(receipt = failure), direct != null)
        }
        if (next.options != configuration.options) reconcile(configuration.options, next.options, node)
        return reply(status, next, direct != null)
    }

    private fun remove(enrollment: WatchEnrollment) {
        val previous = state.value.options
        save(state.value.copy(enrollment = enrollment.copy(status = WatchLinkStatus.REMOVED), configuration = null))
        clearInviteNotification()
        if (previous != null) reconcile(previous, null, null)
    }

    private fun reconcile(old: WatchOptions, next: WatchOptions?, node: String?) {
        if (old.showPreviews && next?.showPreviews == false) clearWatchReplyNotifications(context)
        if (next != null && old.source == next.source && old.receiving == next.receiving) return
        val direct = next?.let { it.receiving && it.source == WatchSource.DIRECT } == true
        if (!direct) context.stopService(Intent(context, DirectReceiver::class.java))
        WatchSyncWorker.setManagedDirect(context, direct)
        Watch.status.value = when {
            next?.receiving == false -> ReceiveStatus.PAUSED
            direct -> ReceiveStatus.CONNECTING_RELAY
            next == null && Watch.inbox(context).settings() != null -> ReceiveStatus.RECEIVER_OFF
            else -> ReceiveStatus.WAITING_PHONE
        }
        if (direct) WatchSyncWorker.enqueue(context)
        if (next?.source == WatchSource.PHONE && next.receiving && node != null &&
            (old.source != WatchSource.PHONE || !old.receiving)) WatchFeeds.refresh(context, node)
    }

    private fun showInviteNotification() {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return
        val title = context.getString(R.string.wear_link_request)
        manager.createNotificationChannel(NotificationChannel(MANAGEMENT_CHANNEL, title, NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).putExtra(OPEN_MANAGEMENT, true)
        val open = PendingIntent.getActivity(context, 21, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(21, Notification.Builder(context, MANAGEMENT_CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle(title)
            .setContentText(context.getString(R.string.wear_link_confirm_hint))
            .setContentIntent(open).setVisibility(Notification.VISIBILITY_PRIVATE).setLocalOnly(true)
            .setTimeoutAfter(WATCH_INVITE_LIFETIME_MS).setAutoCancel(true).build())
    }

    private fun clearInviteNotification() = context.getSystemService(NotificationManager::class.java).cancel(21)

    companion object {
        private var singleton: WatchManagement? = null

        @Synchronized
        fun get(context: Context): WatchManagement = singleton ?: WatchManagement(context.applicationContext).also { singleton = it }
    }
}

internal object WatchManagementTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastAnnouncement = AtomicLong(0)
    @Volatile private var localNode: String? = null

    fun rpc(context: Context, node: String, payload: ByteArray): Task<ByteArray>? {
        val request = decodeWatchMessage<WatchRequest>(payload) ?: return null
        if (request.operation != WatchOperation.APPLY && request.operation != WatchOperation.REMOVE) return null
        val task = TaskCompletionSource<ByteArray>()
        scope.launch {
            try {
                val response = WatchManagement.get(context).handle(node, request)
                task.setResult(wireJson.encodeToString(response).encodeToByteArray())
            } catch (error: Exception) {
                task.setException(error)
                if (error is CancellationException) throw error
            }
        }
        return task.task
    }

    fun receive(app: Context, events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val item = event.dataItem
            val node = item.uri.host ?: continue
            val path = item.uri.path?.takeIf { it.startsWith(WATCH_MANAGEMENT_REQUEST) } ?: continue
            val target = path.removePrefix(WATCH_MANAGEMENT_REQUEST)
            val payload = runCatching { DataMapItem.fromDataItem(item).dataMap.getByteArray(WATCH_MANAGEMENT_BODY) }.getOrNull() ?: continue
            val exchange = decodeWatchMessage<WatchExchange>(payload) ?: continue
            if (!isWatchManagementId(exchange.id)) continue
            scope.launch {
                try {
                    val now = System.currentTimeMillis()
                    if (exchange.issuedAt !in (now - WATCH_INVITE_LIFETIME_MS)..(now + WATCH_INVITE_LIFETIME_MS) ||
                        (localNode != target && !isLocalWatchTarget(app, target))) return@launch
                    val response = WatchManagement.get(app).handle(node, exchange.request)
                    if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "${exchange.request.operation}: ${response.status}")
                    withTimeoutOrNull(5_000) {
                        publishWatchManagement(app, WATCH_MANAGEMENT_RESPONSE + node, wireJson.encodeToString(WatchExchangeResult(exchange.id, response)))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "${exchange.request.operation} failed: ${error.javaClass.simpleName}")
                    // The phone retains unacknowledged commands and can request a fresh response.
                }
            }
        }
    }

    fun announce(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val previous = lastAnnouncement.get()
        if ((!force && now - previous in 0..8_000) || !lastAnnouncement.compareAndSet(previous, now)) return
        scope.launch {
            try {
                val management = WatchManagement.get(app)
                val identity = management.updates.value.watchId
                withTimeoutOrNull(5_000) {
                    localNode = publishWatchManagement(app, WATCH_MANAGEMENT_PRESENCE,
                        wireJson.encodeToString(WatchPresence(identity, now, Build.MODEL)))
                    if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "Published watch presence")
                } ?: lastAnnouncement.compareAndSet(now, 0)
                val current = management.currentReceipt()
                if (current != null) withTimeoutOrNull(5_000) {
                    val result = WatchExchangeResult(UUID.randomUUID().toString(), current.second)
                    publishWatchManagement(app, WATCH_MANAGEMENT_RESPONSE + current.first, wireJson.encodeToString(result))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "Presence failed: ${error.javaClass.simpleName}")
                lastAnnouncement.compareAndSet(now, 0)
            }
        }
    }
}
