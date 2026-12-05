package io.github.jerryskywalker.ainotify.core

import android.content.Context
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.Serializable

const val WATCH_REPLY_PATH = "/ainotify/v1/reply"
const val WATCH_FEED_PATH = "/ainotify/v2/feed"
const val WATCH_WAKE_PATH = "/ainotify/v2/wake"
const val WATCH_PAGED = "paged"
const val WATCH_PAGE_SIZE = 12
const val WATCH_REPLY_CHUNK = 24 * 1024
const val WATCH_REPLY_LIMIT = 128 * 1024

@Serializable
data class WatchReplyRequest(val stream: String, val eventId: String, val offset: Int)

data class WatchReply(val text: String, val truncated: Boolean)

@Serializable
data class ForwardedCursor(val streamId: String?, val after: Long, val includeSilent: Boolean = false) {
    fun valid(): Boolean = after >= 0 && (streamId?.length ?: 0) <= 128
}

@Serializable
data class ForwardedPage(val feed: Feed, val hasMore: Boolean = false)

fun Mailbox.forwardedCursor(): ForwardedCursor =
    ForwardedCursor(streamId, if (forwardedPages) cursor else 0, includeSilent = true)

fun Mailbox.forwardedPage(request: ForwardedCursor): ForwardedPage {
    require(request.valid())
    val stream = pairedStreamId(this)
    val reset = request.streamId != null && stream != request.streamId
    val after = if (reset) 0 else request.after
    val entries = events.asReversed().asSequence()
        .filter { it.seq > after && (request.includeSilent || !it.silent) }
        .take(WATCH_PAGE_SIZE + 1).toList()
    val page = entries.take(WATCH_PAGE_SIZE).map { it.copy(message = null) }
    return ForwardedPage(Feed(page, page.lastOrNull()?.seq ?: after, stream,
        resetCursor = reset, retainedFromSeq = retainedFromSeq), hasMore = entries.size > WATCH_PAGE_SIZE)
}

// A Data Layer snapshot is sufficient only when it proves a contiguous prefix from the persisted cursor.
fun Feed.completeForwardedSnapshot(request: ForwardedCursor): ForwardedPage? {
    val reset = request.streamId != null && request.streamId != streamId
    val after = if (reset) 0 else request.after
    val start = maxOf(after, (retainedFromSeq ?: 1) - 1)
    val ordered = events.filter { it.seq > start }.sortedBy { it.seq }
    if (nextCursor < after || (nextCursor > start && (ordered.size.toLong() != nextCursor - start ||
            ordered.withIndex().any { (index, event) -> event.seq != start + index + 1 }))) return null
    return ForwardedPage(copy(events = ordered, nextCursor = maxOf(after, ordered.lastOrNull()?.seq ?: 0), resetCursor = reset))
}

suspend fun requestWatchPage(context: Context, node: String, cursor: ForwardedCursor): ForwardedPage =
    withTimeoutOrNull(6_000) {
        val data = wireJson.encodeToString(cursor).encodeToByteArray()
        val response = Wearable.getMessageClient(context).sendRequest(node, WATCH_FEED_PATH, data).await()
        wireJson.decodeFromString(response.decodeToString(throwOnInvalidSequence = true))
    } ?: error("Phone page request timed out")

fun watchReplyChunk(bytes: ByteArray?, truncated: Boolean, offset: Int): ByteArray {
    if (bytes == null) return ByteArray(0)
    require(bytes.size <= WATCH_REPLY_LIMIT && offset in 0..bytes.size)
    val length = minOf(WATCH_REPLY_CHUNK, bytes.size - offset)
    return ByteBuffer.allocate(5 + length)
        .putInt(bytes.size)
        .put(if (truncated) 1.toByte() else 0.toByte())
        .put(bytes, offset, length)
        .array()
}

suspend fun requestWatchReply(context: Context, node: String?, stream: String, eventId: String): WatchReply? =
    withTimeout(25_000) {
        val peers = Wearable.getNodeClient(context).connectedNodes.await()
        val phone = (if (node == null) peers.singleOrNull() else peers.find { it.id == node })
            ?: error("Phone is unavailable")
        val client = Wearable.getMessageClient(context)
        val output = ByteArrayOutputStream()
        var expectedSize = -1
        var truncated = false
        do {
            val request = wireJson.encodeToString(WatchReplyRequest(stream, eventId, output.size())).encodeToByteArray()
            val payload = client.sendRequest(phone.id, WATCH_REPLY_PATH, request).await()
            if (payload.isEmpty() && output.size() == 0) return@withTimeout null
            require(payload.size in 5..(5 + WATCH_REPLY_CHUNK)) { "Malformed phone reply" }
            val chunk = ByteBuffer.wrap(payload)
            val size = chunk.int
            val cut = chunk.get().toInt() == 1
            require(size in 0..WATCH_REPLY_LIMIT && (expectedSize < 0 || (size == expectedSize && cut == truncated)))
            expectedSize = size
            truncated = cut
            val remaining = expectedSize - output.size()
            require(chunk.remaining() == minOf(WATCH_REPLY_CHUNK, remaining))
            output.write(payload, 5, chunk.remaining())
        } while (output.size() < expectedSize)
        WatchReply(output.toByteArray().decodeToString(throwOnInvalidSequence = true), truncated)
    }

suspend fun sendWearPreview(context: Context, mailbox: Mailbox, nodes: Set<String> = emptySet()) = coroutineScope {
    val request = PutDataMapRequest.create(WATCH_PATH)
    request.dataMap.putString(
        WATCH_PAYLOAD,
        wireJson.encodeToString(wearPreview(mailbox)),
    )
    request.dataMap.putLong(WATCH_UPDATED_AT, System.currentTimeMillis())
    request.dataMap.putBoolean(WATCH_PAGED, true)
    nodes.forEach { node ->
        launch {
            try {
                withTimeoutOrNull(1_000) {
                    Wearable.getMessageClient(context).sendMessage(node, WATCH_WAKE_PATH, ByteArray(0)).await()
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* The snapshot and watch catch-up can still deliver. */ }
        }
    }
    Wearable.getDataClient(context).putDataItem(request.asPutDataRequest().setUrgent()).await()
    Unit
}

fun wearPreview(mailbox: Mailbox): Feed {
    val entries = mailbox.events.asSequence().filterNot { it.silent }.take(WATCH_PAGE_SIZE).map { it.copy(message = null) }.toList()
    return Feed(entries, mailbox.cursor, pairedStreamId(mailbox),
        retainedFromSeq = mailbox.retainedFromSeq)
}

// Older relays lack an ID. Keep their addresses and credentials off the Data Layer.
fun pairedStreamId(mailbox: Mailbox): String? = mailbox.streamId ?: mailbox.relay?.let { relay ->
    MessageDigest.getInstance("SHA-256").digest(relay.toByteArray())
        .joinToString("", prefix = "legacy:") { "%02x".format(it) }
}

suspend fun pairedNodeCount(context: Context): Int =
    reachableWearNodes(context)?.size ?: error("Wear OS nodes are unavailable")
