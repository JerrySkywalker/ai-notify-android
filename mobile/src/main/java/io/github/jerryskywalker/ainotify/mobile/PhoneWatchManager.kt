package io.github.jerryskywalker.ainotify.mobile

import android.content.Context
import android.os.Build
import io.github.jerryskywalker.ainotify.core.ReachableWearNode
import io.github.jerryskywalker.ainotify.core.WATCH_INVITE_LIFETIME_MS
import io.github.jerryskywalker.ainotify.core.WatchCommand
import io.github.jerryskywalker.ainotify.core.WatchConfiguration
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchOperation
import io.github.jerryskywalker.ainotify.core.WatchOptions
import io.github.jerryskywalker.ainotify.core.WatchRequest
import io.github.jerryskywalker.ainotify.core.WatchResponse
import io.github.jerryskywalker.ainotify.core.WatchSource
import io.github.jerryskywalker.ainotify.core.reachableWearNodes
import io.github.jerryskywalker.ainotify.core.wireJson
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal data class DiscoveredWatch(val node: ReachableWearNode, val watchId: String)

@Serializable
internal data class PhoneWatchLink(
    val nodeId: String,
    val watchName: String,
    val watchId: String,
    val bindingId: String,
    val openedAt: Long,
    val status: WatchLinkStatus = WatchLinkStatus.PENDING,
    val configuration: WatchConfiguration? = null,
    val directAvailable: Boolean = false,
    val pendingCommand: WatchCommand? = null,
    val removing: Boolean = false,
) {
    val canRequestWatch: Boolean
        get() = status == WatchLinkStatus.PENDING || status == WatchLinkStatus.BOUND
}

internal data class PhoneWatchState(
    val link: PhoneWatchLink?,
    val busy: Boolean = false,
    val initial: Boolean = true,
    val linkedOnline: Boolean = false,
    val nodeCount: Int? = null,
    val watches: List<DiscoveredWatch> = emptyList(),
    val saveError: Boolean = false,
)

internal class PhoneWatchManager(private val context: Context) {
    private val preferences = context.getSharedPreferences("managed_watch", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(PhoneWatchState(preferences.getString("link", null)?.let {
        wireJson.decodeFromString<PhoneWatchLink>(it)
    }))
    val updates = state.asStateFlow()
    private val mutex = Mutex()

    suspend fun refresh(checkNodes: Boolean = false) = update { probe(checkNodes) }

    suspend fun invite(watch: DiscoveredWatch) = update {
        if (state.value.link != null) return@update
        val link = PhoneWatchLink(watch.node.id, watch.node.name, watch.watchId, UUID.randomUUID().toString(), System.currentTimeMillis())
        if (save(link)) {
            val response = request(link, WatchOperation.INVITE)
            state.value = state.value.copy(linkedOnline = response != null)
            if (response != null) acceptResponse(link, response)
        }
    }

    suspend fun apply(options: WatchOptions) = update {
        val link = state.value.link ?: return@update
        val configuration = link.configuration ?: return@update
        if (link.status != WatchLinkStatus.BOUND || link.pendingCommand != null || link.removing || options == configuration.options) return@update
        val pending = link.copy(pendingCommand = WatchCommand(UUID.randomUUID().toString(), configuration.revision, options))
        if (save(pending)) reconcile(pending)
    }

    suspend fun remove() = update {
        val link = state.value.link ?: return@update
        if (!link.canRequestWatch) {
            if (save(null)) probe()
        } else {
            val removal = link.copy(removing = true, pendingCommand = null)
            if (save(removal)) reconcile(removal)
        }
    }

    private suspend fun update(block: suspend () -> Unit) = mutex.withLock {
        state.value = state.value.copy(busy = true)
        try {
            block()
        } finally {
            state.value = state.value.copy(busy = false, initial = false)
        }
    }

    private suspend fun probe(checkNodes: Boolean = false) {
        val storedLink = state.value.link
        if (storedLink != null && storedLink.canRequestWatch && !storedLink.removing) {
            val cached = PhoneWatchTransport.lastResult(context, storedLink)
            val configuration = cached?.configuration
            if (cached != null &&
                (storedLink.status == WatchLinkStatus.PENDING ||
                    (configuration != null && storedLink.pendingCommand != null && configuration.receipt?.command == storedLink.pendingCommand &&
                        configuration.revision >= (storedLink.configuration?.revision ?: 0L)))) {
                acceptResponse(storedLink, cached)
            }
        }
        val link = state.value.link
        // Keep a completed invitation visible and locally dismissible without a system query.
        if (link != null && !link.canRequestWatch && !checkNodes) return
        // An authenticated app announcement gives us a node even during a transient system query failure.
        val announced = PhoneWatchTransport.recentWatches(context)
        if (link == null && announced.isNotEmpty()) {
            state.value = state.value.copy(nodeCount = announced.size, watches = announced.sortedBy { it.node.name })
            return
        }
        val linkedAnnouncement = link != null && announced.any { it.node.id == link.nodeId && it.watchId == link.watchId }
        if (link != null && link.canRequestWatch && (linkedAnnouncement || link.pendingCommand != null || link.removing)) {
            state.value = state.value.copy(nodeCount = announced.size.takeIf { it > 0 }, watches = emptyList())
            reconcile(link)
            return
        }
        val nodes = reachableWearNodes(context)
        val available = if (link == null && nodes != null) discover(nodes) else emptyList()
        state.value = state.value.copy(nodeCount = nodes?.size, watches = available)
        if (link == null || !link.canRequestWatch) return
        if (nodes.orEmpty().any { it.id == link.nodeId }) {
            reconcile(link)
        } else {
            state.value = state.value.copy(linkedOnline = false)
        }
    }

    private suspend fun discover(nodes: List<ReachableWearNode>): List<DiscoveredWatch> = coroutineScope {
        nodes.map { node ->
            async {
                val id = PhoneWatchTransport.request(context, node.id, WatchRequest(WatchOperation.DISCOVER))
                    ?.takeIf { it.status == WatchLinkStatus.AVAILABLE }?.watchId
                id?.let { DiscoveredWatch(node, it) }
            }
        }.awaitAll().filterNotNull().sortedBy { it.node.name }
    }

    private suspend fun reconcile(link: PhoneWatchLink) {
        if (link.removing) {
            val response = request(link, WatchOperation.REMOVE)
            state.value = state.value.copy(linkedOnline = response != null)
            if (response?.status == WatchLinkStatus.REMOVED || response?.status == WatchLinkStatus.UNKNOWN) {
                if (save(null)) probe()
            }
            return
        }
        val operation = if (link.status == WatchLinkStatus.BOUND && link.pendingCommand != null) WatchOperation.APPLY
            else WatchOperation.STATUS
        var response = request(link, operation)
        if (link.status == WatchLinkStatus.PENDING && response?.status == WatchLinkStatus.UNKNOWN) {
            if (System.currentTimeMillis() - link.openedAt < WATCH_INVITE_LIFETIME_MS) {
                response = request(link, WatchOperation.INVITE)
            } else {
                save(link.copy(status = WatchLinkStatus.EXPIRED))
                return
            }
        }
        state.value = state.value.copy(linkedOnline = response != null)
        if (response == null) return
        acceptResponse(link, response)
    }

    private suspend fun acceptResponse(link: PhoneWatchLink, response: WatchResponse): Boolean {
        val configuration = response.configuration
        if (response.status == WatchLinkStatus.BOUND && configuration == null) return false
        val pending = link.pendingCommand?.takeUnless {
            response.status != WatchLinkStatus.BOUND || configuration?.receipt?.command == it
        }
        val saved = save(link.copy(
            status = response.status,
            configuration = configuration,
            directAvailable = response.directAvailable,
            pendingCommand = pending,
        ))
        val prior = link.configuration?.options
        val options = configuration?.options
        if (saved && response.status == WatchLinkStatus.BOUND && options?.source == WatchSource.PHONE &&
            options.receiving && (prior?.source != WatchSource.PHONE || !prior.receiving)) {
            PhoneSync.republishWearPreview(context)
        }
        return saved
    }

    private suspend fun request(link: PhoneWatchLink, operation: WatchOperation): WatchResponse? =
        PhoneWatchTransport.request(context, link.nodeId, WatchRequest(
            operation, watchId = link.watchId, bindingId = link.bindingId,
            phoneName = Build.MODEL.takeIf { operation == WatchOperation.INVITE },
            command = link.pendingCommand.takeIf { operation == WatchOperation.APPLY },
        ))

    private suspend fun save(link: PhoneWatchLink?): Boolean {
        if (state.value.link == link && !state.value.saveError) return true
        val saved = withContext(Dispatchers.IO) {
            val edit = preferences.edit()
            if (link == null) edit.remove("link") else edit.putString("link", wireJson.encodeToString(link))
            edit.commit()
        }
        state.value = if (saved) state.value.copy(link = link, saveError = false) else state.value.copy(saveError = true)
        return saved
    }
}
