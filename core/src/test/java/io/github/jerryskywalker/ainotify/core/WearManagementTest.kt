package io.github.jerryskywalker.ainotify.core

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WearManagementTest {
    @Test fun rejectedAndStaleCommandsKeepPreviouslyAppliedSettings() {
        val previous = WatchConfiguration(WatchOptions(receiving = false), revision = 7)
        val desired = WatchOptions(source = WatchSource.DIRECT, showPreviews = false)
        val stale = previous.apply(command(6, desired)) { error("Stale commands must not be validated") }
        assertEquals(previous.options, stale.options)
        assertEquals(7L, stale.revision)
        assertEquals(WatchResult.STALE, stale.receipt?.result)

        val rejected = stale.apply(command(7, desired)) { WatchResult.DIRECT_NOT_CONFIGURED }
        assertEquals(previous.options, rejected.options)
        assertEquals(7L, rejected.revision)
        assertEquals(WatchResult.DIRECT_NOT_CONFIGURED, rejected.receipt?.result)
    }

    @Test fun aReplayUsesTheOriginalReceiptAfterProcessRestart() {
        val request = command(0, WatchOptions(receiving = false, showPreviews = false))
        val applied = WatchConfiguration(WatchOptions()).apply(request) { null }
        val restored = wireJson.decodeFromString<WatchConfiguration>(wireJson.encodeToString(applied))
        assertEquals(1L, restored.revision)
        assertEquals(WatchResult.APPLIED, restored.receipt?.result)
        assertEquals(restored, restored.apply(request) { error("Repeats must not apply again") })
        assertEquals(restored, restored.apply(request.copy(options = WatchOptions())) { error("Command IDs cannot be reused") })
    }

    @Test fun localEditsAdvanceTheRevisionBeforeAcceptingRemoteChanges() {
        val previous = WatchConfiguration(WatchOptions())
        val local = previous.editLocally(WatchOptions(source = WatchSource.DIRECT))
        val stale = local.apply(command(0, WatchOptions())) { error("Old commands cannot overwrite a local edit") }
        assertEquals(1L, local.revision)
        assertEquals(local.options, stale.options)
        assertEquals(WatchResult.STALE, stale.receipt?.result)
    }

    @Test fun malformedAndOversizedRequestsAreDiscarded() {
        assertNull(decodeWatchMessage<WatchRequest>(ByteArray(4097)))
        assertNull(decodeWatchMessage<WatchRequest>("{\"operation\":\"INVALID\"}".encodeToByteArray()))
        val request = WatchRequest(WatchOperation.APPLY, command = command(0, WatchOptions()))
        assertEquals(request, decodeWatchMessage<WatchRequest>(wireJson.encodeToString(request).encodeToByteArray()))
    }

    private fun command(revision: Long, options: WatchOptions) = WatchCommand(UUID.randomUUID().toString(), revision, options)
}
