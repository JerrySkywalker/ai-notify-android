package io.github.jerryskywalker.ainotify.core

import android.content.Context
import kotlinx.serialization.Serializable

@Serializable
data class LocalWatchControlState(
    val binding: String,
    val configuration: WatchConfiguration? = null,
    val pending: WatchCommand? = null,
)

class LocalWatchControl(context: Context, private val side: String) {
    private val preferences = context.getSharedPreferences("local_watch_control", Context.MODE_PRIVATE)

    fun load(binding: String): LocalWatchControlState = synchronized(guard) { read(binding) }

    fun observe(binding: String, snapshot: WatchConfiguration?): WatchCommand? = synchronized(guard) {
        val before = read(binding)
        if (snapshot == null) return@synchronized before.pending
        val pending = before.pending?.takeUnless { snapshot.receipt?.command?.id == it.id }
        write(before.copy(configuration = snapshot, pending = pending))
        pending
    }

    fun request(binding: String, command: WatchCommand): Boolean = synchronized(guard) {
        val state = read(binding)
        if (state.configuration?.revision != command.expectedRevision || state.pending != null) {
            return@synchronized false
        }
        write(state.copy(pending = command))
        true
    }

    fun apply(binding: String, command: WatchCommand?): WatchConfiguration = synchronized(guard) {
        val state = read(binding)
        val current = state.configuration ?: WatchConfiguration(WatchOptions())
        if (command == null) return@synchronized current
        val result = current.apply(command) {
            if (it.source == WatchSource.PHONE) null else WatchResult.DIRECT_NOT_CONFIGURED
        }
        write(state.copy(configuration = result))
        result
    }

    private fun read(binding: String): LocalWatchControlState =
        preferences.getString(side, null)?.let {
            runCatching { wireJson.decodeFromString<LocalWatchControlState>(it) }.getOrNull()
        }?.takeIf { it.binding == binding } ?: LocalWatchControlState(binding)

    private fun write(state: LocalWatchControlState) {
        if (read(state.binding) == state && preferences.contains(side)) return
        check(preferences.edit().putString(side, wireJson.encodeToString(state)).commit())
    }

    private companion object { val guard = Any() }
}
