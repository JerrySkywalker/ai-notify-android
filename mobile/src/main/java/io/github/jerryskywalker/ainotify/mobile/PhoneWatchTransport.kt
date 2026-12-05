package io.github.jerryskywalker.ainotify.mobile

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_BODY
import io.github.jerryskywalker.ainotify.core.ReachableWearNode
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_PRESENCE
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_REQUEST
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_RESPONSE
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_RPC
import io.github.jerryskywalker.ainotify.core.WATCH_MANAGEMENT_VERSION
import io.github.jerryskywalker.ainotify.core.WatchExchange
import io.github.jerryskywalker.ainotify.core.WatchExchangeResult
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchOperation
import io.github.jerryskywalker.ainotify.core.WatchPresence
import io.github.jerryskywalker.ainotify.core.WatchRequest
import io.github.jerryskywalker.ainotify.core.WatchResponse
import io.github.jerryskywalker.ainotify.core.decodeWatchMessage
import io.github.jerryskywalker.ainotify.core.isWatchManagementId
import io.github.jerryskywalker.ainotify.core.publishWatchManagement
import io.github.jerryskywalker.ainotify.core.wireJson
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

internal object PhoneWatchTransport {
    private data class Pending(val node: String, val result: CompletableDeferred<WatchResponse>)
    @Serializable private data class Announcement(val id: String, val name: String, val receivedAt: Long)
    private val exchanges = ConcurrentHashMap<String, Pending>()

    fun recentWatches(context: Context): List<DiscoveredWatch> {
        val now = System.currentTimeMillis()
        return context.getSharedPreferences("watch_announcements", Context.MODE_PRIVATE).all.mapNotNull { (node, raw) ->
            val announcement = (raw as? String)?.let { runCatching { wireJson.decodeFromString<Announcement>(it) }.getOrNull() }
                ?: return@mapNotNull null
            if (now - announcement.receivedAt !in 0..120_000L) return@mapNotNull null
            DiscoveredWatch(ReachableWearNode(node, announcement.name), announcement.id)
        }
    }

    fun lastResult(context: Context, link: PhoneWatchLink): WatchResponse? {
        val raw = context.getSharedPreferences("watch_results", Context.MODE_PRIVATE).getString(link.nodeId, null)
            ?: return null
        return runCatching { wireJson.decodeFromString<WatchResponse>(raw) }.getOrNull()?.takeIf {
            it.watchId == link.watchId && it.bindingId == link.bindingId &&
                (it.status == WatchLinkStatus.BOUND || link.status == WatchLinkStatus.PENDING)
        }
    }

    private fun observe(context: Context, node: String, path: String, payload: ByteArray) {
        if (path == WATCH_MANAGEMENT_PRESENCE) {
            val presence = decodeWatchMessage<WatchPresence>(payload) ?: return
            if (presence.version == WATCH_MANAGEMENT_VERSION && isWatchManagementId(presence.watchId)) {
                if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "Received watch presence")
                val preferences = context.getSharedPreferences("watch_announcements", Context.MODE_PRIVATE)
                val name = presence.name.filterNot { it.isISOControl() }.trim().take(48)
                val announcement = Announcement(presence.watchId, name, System.currentTimeMillis())
                preferences.edit().putString(node, wireJson.encodeToString(announcement)).apply()
            }
        } else if (path.startsWith(WATCH_MANAGEMENT_RESPONSE)) {
            val result = decodeWatchMessage<WatchExchangeResult>(payload) ?: return
            val response = result.response
            val durable = when (response.status) {
                WatchLinkStatus.BOUND -> response.configuration != null
                WatchLinkStatus.DECLINED, WatchLinkStatus.EXPIRED -> true
                else -> false
            }
            if (response.version == WATCH_MANAGEMENT_VERSION && durable &&
                isWatchManagementId(response.watchId) && isWatchManagementId(response.bindingId)) {
                // Late replies can settle the pending link or option change on the next refresh.
                context.getSharedPreferences("watch_results", Context.MODE_PRIVATE).edit()
                    .putString(node, wireJson.encodeToString(response)).apply()
            }
            val pending = exchanges[result.id]?.takeIf { it.node == node } ?: return
            pending.result.complete(result.response)
        }
    }

    suspend fun request(context: Context, node: String, request: WatchRequest): WatchResponse? {
        if (request.operation == WatchOperation.APPLY || request.operation == WatchOperation.REMOVE) {
            val direct = requestRpc(context, node, request)
            if (direct != null) return direct
        }
        val exchange = WatchExchange(UUID.randomUUID().toString(), System.currentTimeMillis(), request)
        val pending = Pending(node, CompletableDeferred())
        exchanges[exchange.id] = pending
        return try {
            val timeout = if (request.operation == WatchOperation.APPLY) 25_000L else 7_000L
            val response = withTimeoutOrNull(timeout) {
                publishWatchManagement(context, WATCH_MANAGEMENT_REQUEST + node, wireJson.encodeToString(exchange))
                if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "Published ${request.operation} request")
                pending.result.await().takeIf { matches(request, it) }
            }
            if (BuildConfig.DEBUG && response == null) Log.d("AINotifyManagement", "No ${request.operation} response")
            response
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (BuildConfig.DEBUG) Log.d("AINotifyManagement", "${request.operation} failed: ${error.javaClass.simpleName}")
            null
        } finally {
            exchanges.remove(exchange.id)
        }
    }

    private suspend fun requestRpc(context: Context, node: String, request: WatchRequest): WatchResponse? = try {
        val response = withTimeoutOrNull(4_000) {
            val payload = wireJson.encodeToString(request).encodeToByteArray()
            val reply = Wearable.getMessageClient(context).sendRequest(node, WATCH_MANAGEMENT_RPC, payload).await()
            decodeWatchMessage<WatchResponse>(reply)?.takeIf { matches(request, it) }
        }
        if (BuildConfig.DEBUG && response != null) Log.d("AINotifyManagement", "RPC ${request.operation}: ${response.status}")
        response
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        // DataItem delivery works with earlier watches and retains offline retry.
        null
    }

    private fun matches(request: WatchRequest, response: WatchResponse): Boolean =
        response.version == WATCH_MANAGEMENT_VERSION && isWatchManagementId(response.watchId) &&
            (request.watchId == null || response.watchId == request.watchId) && response.bindingId == request.bindingId

    fun receive(context: Context, events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            val item = event.dataItem
            val peer = item.uri.host ?: continue
            val path = item.uri.path ?: continue
            val body = runCatching { DataMapItem.fromDataItem(item).dataMap.getByteArray(WATCH_MANAGEMENT_BODY) }.getOrNull() ?: continue
            observe(context, peer, path, body)
        }
    }
}
