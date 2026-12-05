package io.github.jerryskywalker.ainotify.core

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

const val WATCH_MANAGEMENT_REQUEST = "/ainotify/v1/management/request/"
const val WATCH_MANAGEMENT_RESPONSE = "/ainotify/v1/management/response/"
const val WATCH_MANAGEMENT_PRESENCE = "/ainotify/v1/management/presence"
const val WATCH_MANAGEMENT_RPC = "/ainotify/v1/management/rpc"
const val WATCH_MANAGEMENT_BODY = "management"
const val WATCH_MANAGEMENT_VERSION = 1
const val WATCH_INVITE_LIFETIME_MS = 5 * 60 * 1000L
@PublishedApi internal const val MAX_MANAGEMENT_BYTES = 4096

@Serializable enum class WatchSource { PHONE, DIRECT }
@Serializable enum class WatchOperation { DISCOVER, INVITE, STATUS, APPLY, REMOVE }
@Serializable enum class WatchLinkStatus { AVAILABLE, PENDING, BOUND, DECLINED, EXPIRED, REMOVED, BUSY, UNKNOWN, UNSUPPORTED }
@Serializable enum class WatchResult { APPLIED, STALE, DIRECT_NOT_CONFIGURED, DIRECT_UNREACHABLE, INVALID, SAVE_FAILED }

@Serializable
data class WatchOptions(
    val source: WatchSource = WatchSource.PHONE,
    val receiving: Boolean = true,
    val showPreviews: Boolean = true,
)

@Serializable
data class WatchCommand(val id: String, val expectedRevision: Long, val options: WatchOptions)

@Serializable
data class WatchReceipt(val command: WatchCommand, val result: WatchResult, val revision: Long)

@Serializable
data class WatchConfiguration(
    val options: WatchOptions,
    val revision: Long = 0,
    val receipt: WatchReceipt? = null,
) {
    fun apply(command: WatchCommand, validate: (WatchOptions) -> WatchResult?): WatchConfiguration {
        if (receipt?.command?.id == command.id) return this
        val result = when {
            !isWatchManagementId(command.id) || command.expectedRevision < 0 -> WatchResult.INVALID
            command.expectedRevision != revision -> WatchResult.STALE
            else -> validate(command.options) ?: WatchResult.APPLIED
        }
        val applied = if (result == WatchResult.APPLIED) copy(options = command.options, revision = revision + 1) else this
        return applied.copy(receipt = WatchReceipt(command, result, applied.revision))
    }

    fun editLocally(options: WatchOptions): WatchConfiguration =
        if (options == this.options) this else copy(options = options, revision = revision + 1)
}

@Serializable
data class WatchRequest(
    val operation: WatchOperation,
    val version: Int = WATCH_MANAGEMENT_VERSION,
    val watchId: String? = null,
    val bindingId: String? = null,
    val phoneName: String? = null,
    val command: WatchCommand? = null,
)

@Serializable
data class WatchResponse(
    val watchId: String,
    val status: WatchLinkStatus,
    val version: Int = WATCH_MANAGEMENT_VERSION,
    val bindingId: String? = null,
    val configuration: WatchConfiguration? = null,
    val directAvailable: Boolean = false,
)

@Serializable
data class WatchExchange(val id: String, val issuedAt: Long, val request: WatchRequest)

@Serializable
data class WatchExchangeResult(val id: String, val response: WatchResponse)

@Serializable
data class WatchPresence(val watchId: String, val sentAt: Long, val name: String = "", val version: Int = WATCH_MANAGEMENT_VERSION)

data class ReachableWearNode(val id: String, val name: String)

private val nodeQuery = Mutex()
private var lastNodes: List<ReachableWearNode>? = null
private var checkedNodesAt = 0L

suspend fun reachableWearNodes(context: Context): List<ReachableWearNode>? = nodeQuery.withLock {
    val now = SystemClock.elapsedRealtime()
    if (lastNodes != null && now - checkedNodesAt < 1_500) return@withLock lastNodes
    val nodes = wearableCall {
        withContext(Dispatchers.IO) {
            Wearable.getNodeClient(context.applicationContext).connectedNodes.await().map { ReachableWearNode(it.id, it.displayName) }
        }
    }
    lastNodes = nodes
    checkedNodesAt = SystemClock.elapsedRealtime()
    nodes
}

suspend fun publishWatchManagement(context: Context, path: String, json: String): String? {
    val bytes = json.encodeToByteArray()
    require(bytes.size in 1..MAX_MANAGEMENT_BYTES)
    val item = PutDataMapRequest.create(path)
    item.dataMap.putByteArray(WATCH_MANAGEMENT_BODY, bytes)
    return Wearable.getDataClient(context).putDataItem(item.asPutDataRequest().setUrgent()).await().uri.host
}

suspend fun isLocalWatchTarget(context: Context, nodeId: String): Boolean =
    wearableCall { Wearable.getNodeClient(context).localNode.await().id == nodeId } == true

inline fun <reified T> decodeWatchMessage(bytes: ByteArray): T? =
    if (bytes.isEmpty() || bytes.size > MAX_MANAGEMENT_BYTES) null else runCatching {
        wireJson.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
    }.getOrNull()

fun isWatchManagementId(value: String?): Boolean = value != null && value.length == 36 &&
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

private suspend fun <T> wearableCall(timeout: Long = 4_000, block: suspend () -> T): T? = try {
    withTimeoutOrNull(timeout) { block() }
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    null
}
