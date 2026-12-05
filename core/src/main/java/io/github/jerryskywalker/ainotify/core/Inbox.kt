package io.github.jerryskywalker.ainotify.core

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

class Inbox(context: Context, profile: String = "phone", private val fullHistory: Boolean = false) {
    private val settingsFile = AtomicFile(File(context.filesDir, "$profile-settings.json"))
    private val boxFile = AtomicFile(File(context.filesDir, "$profile-inbox.json"))
    private var lastSettingsModified: Long = settingsFile.baseFile.lastModified()
    private val secrets = DeviceSecrets("ainotify-relay-$profile-v1")
    private var credentials: Settings? = readSettings()
    private val state = MutableStateFlow(restore())
    val mailbox = state.asStateFlow()

    @Synchronized
    fun settings(): Settings? {
        val modified = settingsFile.baseFile.lastModified()
        if (modified != lastSettingsModified) {
            lastSettingsModified = modified
            val disk = readSettings()
            if (disk != credentials) {
                val changedRelay = credentials?.relay != disk?.relay
                credentials = disk
                if (changedRelay) {
                    boxFile.delete()
                    state.value = restore()
                }
            }
        }
        return credentials
    }

    @Synchronized
    fun saveSettings(settings: Settings?) {
        if (credentials == settings) return
        val changedRelay = credentials?.relay != settings?.relay
        if (settings == null) settingsFile.delete()
        else {
            val stored = StoredSettings(settings.relay, sealedToken = secrets.seal(settings.token, settings.relay),
                expiresAtMs = settings.expiresAtMs)
            write(settingsFile, wireJson.encodeToString(stored))
        }
        credentials = settings
        lastSettingsModified = settingsFile.baseFile.lastModified()
        if (changedRelay) {
            boxFile.delete()
            state.value = Mailbox(fullHistory = fullHistory)
        }
    }

    @Synchronized
    fun merge(feed: Feed, expectedSettings: Settings? = settings(), pairedAt: Long? = null): List<Entry> {
        if (credentials != expectedSettings) return emptyList()
        val before = state.value
        val (next, fresh) = before.mergeFeed(feed, credentials?.relay, pairedAt)
        if (next != before) {
            write(boxFile, wireJson.encodeToString(next))
            state.value = next
        }
        return fresh
    }

    @Synchronized
    fun mergeForwarded(page: ForwardedPage, requested: ForwardedCursor, expectedSettings: Settings?, pairedAt: Long? = null): List<Entry>? {
        val before = state.value
        if (credentials != expectedSettings || before.forwardedCursor() != requested ||
            (pairedAt != null && pairedAt <= before.pairedUpdatedAt)) return null
        val (next, fresh) = before.mergeForwarded(page, credentials?.relay, pairedAt)
        if (next != before) {
            write(boxFile, wireJson.encodeToString(next))
            state.value = next
        }
        return fresh
    }

    private fun restore(): Mailbox {
        val saved = read<Mailbox>(boxFile)?.takeIf { it.relay == credentials?.relay }
            ?: return Mailbox(fullHistory = fullHistory)
        // Older clients skipped silent entries. Replay from the start without repeating alerts.
        return if (!saved.silentHistory || (fullHistory && !saved.fullHistory)) {
            saved.copy(cursor = 0, fullHistory = fullHistory, notifyAfter = maxOf(saved.cursor, saved.notifyAfter),
                silentHistory = true)
        } else {
            saved
        }
    }

    private fun readSettings(): Settings? {
        val data = read<StoredSettings>(settingsFile) ?: return null
        val token = if (data.sealedToken == null) data.token else
            runCatching { secrets.unseal(data.sealedToken, data.relay) }.getOrNull()
        return token?.let { Settings(data.relay, it, data.expiresAtMs) }
    }

    private inline fun <reified T> read(file: AtomicFile): T? = try {
        wireJson.decodeFromString(file.readFully().toString(Charsets.UTF_8))
    } catch (_: FileNotFoundException) {
        null
    }

    private fun write(file: AtomicFile, json: String) {
        val stream = file.startWrite()
        try {
            stream.write(json.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }
}

@Serializable
private data class StoredSettings(val relay: String, val token: String? = null, val sealedToken: String? = null,
    val expiresAtMs: Long? = null)

internal fun Mailbox.mergeForwarded(page: ForwardedPage, relay: String?, pairedAt: Long? = null): Pair<Mailbox, List<Entry>> {
    val base = if (forwardedPages) this else copy(cursor = 0, notifyAfter = maxOf(cursor, notifyAfter))
    val (next, fresh) = base.mergeFeed(page.feed, relay, pairedAt)
    return next.copy(forwardedPages = true) to fresh
}

internal fun Mailbox.mergeFeed(feed: Feed, relay: String?, pairedAt: Long? = null): Pair<Mailbox, List<Entry>> {
    if (pairedAt != null && pairedAt <= pairedUpdatedAt) return this to emptyList()
    val seen = events.mapTo(hashSetOf()) { it.id }
    val changedStream = streamId != null && feed.streamId != null && feed.streamId != streamId
    // An unscoped paired cache can keep its history when the snapshot shares event IDs with it.
    val unrecognizedPairedStream = relay == null && streamId == null && feed.streamId != null &&
        events.isNotEmpty() && feed.events.none { it.id in seen }
    val reset = feed.resetCursor || changedStream || unrecognizedPairedStream
    val before = if (reset) Mailbox(fullHistory = fullHistory) else this
    val floor = maxOf(before.retainedFromSeq ?: 0, feed.retainedFromSeq ?: 0)
    val received = feed.events.distinctBy { it.id }.filter {
        it.seq >= floor && it.seq > before.cursor && (reset || it.id !in seen)
    }
    val fresh = received.filter { !it.silent && it.seq > before.notifyAfter && it.id !in seen }
    val sorted = (before.events + received).filter { it.seq >= floor }.sortedByDescending { it.seq }
    val next = before.copy(
        cursor = maxOf(before.cursor, feed.nextCursor),
        events = if (fullHistory) sorted else sorted.take(100),
        relay = relay,
        streamId = feed.streamId ?: before.streamId,
        pairedUpdatedAt = pairedAt ?: pairedUpdatedAt,
        retainedFromSeq = floor.takeIf { it > 0 },
        silentHistory = true,
    )
    return next to fresh
}
