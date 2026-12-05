package io.github.jerryskywalker.ainotify.mobile

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.WearableListenerService
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.ForwardedCursor
import io.github.jerryskywalker.ainotify.core.WATCH_FEED_PATH
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.forwardedPage
import io.github.jerryskywalker.ainotify.core.WATCH_REPLY_CHUNK
import io.github.jerryskywalker.ainotify.core.WATCH_REPLY_LIMIT
import io.github.jerryskywalker.ainotify.core.WATCH_REPLY_PATH
import io.github.jerryskywalker.ainotify.core.WatchReplyRequest
import io.github.jerryskywalker.ainotify.core.pairedStreamId
import io.github.jerryskywalker.ainotify.core.watchReplyChunk
import io.github.jerryskywalker.ainotify.core.wireJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class WatchReplyService : WearableListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDataChanged(events: DataEventBuffer) = PhoneWatchTransport.receive(applicationContext, events)

    override fun onRequest(nodeId: String, path: String, request: ByteArray): Task<ByteArray>? {
        if (path == WATCH_FEED_PATH) return requestPage(nodeId, request)
        if (path != WATCH_REPLY_PATH) return null
        val query = runCatching {
            require(request.size <= 512)
            wireJson.decodeFromString<WatchReplyRequest>(request.decodeToString(throwOnInvalidSequence = true))
        }.getOrNull() ?: return Tasks.forException(IllegalArgumentException("Invalid reply request"))
        if (query.offset !in 0..WATCH_REPLY_LIMIT || query.offset % WATCH_REPLY_CHUNK != 0) {
            return Tasks.forException(IllegalArgumentException("Invalid reply offset"))
        }
        val result = TaskCompletionSource<ByteArray>()
        scope.launch {
            try {
                val inbox = Phone.inbox(applicationContext)
                val settings = inbox.settings() ?: error("Phone has no Relay configured")
                val mailbox = inbox.mailbox.value
                require(pairedStreamId(mailbox) == query.stream && mailbox.events.any { it.id == query.eventId })
                val entry = Relay(settings, BuildConfig.DEBUG).detail(query.eventId)
                require(inbox.settings() == settings && pairedStreamId(inbox.mailbox.value) == query.stream)
                result.trySetResult(watchReplyChunk(entry.message?.encodeToByteArray(), entry.messageTruncated, query.offset))
            } catch (error: Exception) {
                result.trySetException(error)
            }
        }
        return result.task
    }

    private fun requestPage(nodeId: String, request: ByteArray): Task<ByteArray> = try {
        require(request.size <= 512)
        val cursor = wireJson.decodeFromString<ForwardedCursor>(request.decodeToString(throwOnInvalidSequence = true))
        val link = getSharedPreferences("managed_watch", MODE_PRIVATE).getString("link", null)
            ?.let { wireJson.decodeFromString<PhoneWatchLink>(it) }
        require(link == null || (link.nodeId == nodeId && link.status == WatchLinkStatus.BOUND && !link.removing))
        val inbox = Phone.inbox(applicationContext)
        val settings = inbox.settings() ?: error("Phone has no Relay configured")
        val mailbox = inbox.mailbox.value
        require(mailbox.relay == settings.relay && inbox.settings() == settings)
        Tasks.forResult(wireJson.encodeToString(mailbox.forwardedPage(cursor)).encodeToByteArray())
    } catch (error: Exception) {
        Tasks.forException(error)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
