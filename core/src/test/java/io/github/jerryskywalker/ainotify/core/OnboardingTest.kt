package io.github.jerryskywalker.ainotify.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OnboardingTest {
    private fun event(seq: Long): Entry = Entry("event-$seq", seq, "device", "agent", "codex", "test",
        occurredAt = seq, message = "private body")

    @Test fun forwardedPagesRepairLegacyGapsAndAdvanceOnlyThroughTransferredRows() {
        val phone = Mailbox(cursor = 20, events = (20L downTo 1L).map(::event), streamId = "stream")
        val watch = Mailbox(cursor = 14, events = listOf(event(14)), streamId = "stream")
        assertEquals(null, wearPreview(phone).completeForwardedSnapshot(watch.forwardedCursor()))
        val firstPage = phone.forwardedPage(watch.forwardedCursor())
        assertEquals(12L, firstPage.feed.nextCursor)
        assertEquals(true, firstPage.hasMore)
        val (partial, oldAlerts) = watch.mergeForwarded(firstPage, null)
        assertEquals(emptyList<Entry>(), oldAlerts)
        val secondPage = phone.forwardedPage(partial.forwardedCursor())
        val (caughtUp, newAlerts) = partial.mergeForwarded(secondPage, null)
        assertEquals((20L downTo 1L).toList(), caughtUp.events.map { it.seq })
        assertEquals((15L..20L).toList(), newAlerts.map { it.seq })
        assertEquals(emptyList<String>(), firstPage.feed.events.mapNotNull { it.message })
        assertEquals(emptyList<Entry>(), caughtUp.mergeForwarded(phone.forwardedPage(caughtUp.forwardedCursor()), null).second)
    }

    @Test fun retainedFloorAllowsSnapshotAndReplacementStreamRestartsPaging() {
        val phone = Mailbox(cursor = 51, events = listOf(event(51), event(50)), streamId = "new", retainedFromSeq = 50)
        assertEquals(51L, wearPreview(phone).completeForwardedSnapshot(ForwardedCursor("new", 1))?.feed?.nextCursor)
        val first = phone.forwardedPage(ForwardedCursor("old", 100L)).feed
        assertEquals(true, first.resetCursor)
        assertEquals(listOf(50L, 51L), first.events.map { it.seq })
    }
    private val code = "ab".repeat(32)
    private val prefix = "ainotify-enroll:v1?"

    @Test fun enrollmentAcceptsTheDisplayedHttpsAddressAndRejectsAmbiguousPayloads() {
        val invitation = RelayInvitation.parse(prefix + "relay=https%3A%2F%2Frelay.example.org%2Fainotify%2F&code=$code", false)
        assertEquals("https://relay.example.org/ainotify", invitation.relay)
        val valid = prefix + "relay=https%3A%2F%2Frelay.example.org&code=$code"
        assertThrows(IllegalArgumentException::class.java) { RelayInvitation.parse("$valid&code=$code", false) }
        assertThrows(IllegalArgumentException::class.java) { RelayInvitation.parse("$valid&token=extra", false) }
        assertThrows(IllegalArgumentException::class.java) {
            RelayInvitation.parse(prefix + "relay=http%3A%2F%2F127.0.0.1&code=$code", false)
        }
    }

    @Test fun pollingReturnsToShortIntervalsAfterNewEventsAndRecovery() {
        val pacing = PollPacing()
        assertEquals(List(4) { 2_000L } + List(4) { 5_000L } + 10_000L, List(9) { pacing.success(false) })
        assertEquals(2_000L, pacing.success(true))
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), List(6) { pacing.failure() })
        assertEquals(2_000L, pacing.success(false))
        assertEquals(2_000L, pacing.failure())
    }

    @Test fun oldPairedSnapshotCannotReplaceANewerStreamAfterRestart() {
        val newer = Feed(emptyList(), 1, "new-stream")
        val older = Feed(emptyList(), 30, "old-stream")
        val (synced, _) = Mailbox().mergeFeed(newer, null, pairedAt = 200)
        val restored = wireJson.decodeFromString<Mailbox>(wireJson.encodeToString(synced))
        assertEquals(restored, restored.mergeFeed(older, null, pairedAt = 100).first)
        val replaced = restored.mergeFeed(older, null, pairedAt = 300).first
        assertEquals("old-stream", replaced.streamId)
        assertEquals(30L, replaced.cursor)
    }

    @Test fun retentionFloorEvictsCachedPreviewsAndSurvivesAnOlderFeed() {
        fun event(seq: Long) = Entry("event-$seq", seq, "device", "agent", "codex", "test", occurredAt = seq)
        val prior = Mailbox(cursor = 2, events = listOf(event(2), event(1)), streamId = "current")
        val (retained, fresh) = prior.mergeFeed(Feed(listOf(event(3), event(4)), 4, "current", retainedFromSeq = 4), null)
        assertEquals(listOf(event(4)), retained.events)
        assertEquals(listOf(event(4)), fresh)
        val compatible = retained.mergeFeed(Feed(listOf(event(1)), 1, "current"), null).first
        assertEquals(retained, compatible)
        val changed = compatible.mergeFeed(Feed(listOf(event(1)), 1, "new"), null).first
        assertEquals(listOf(event(1)), changed.events)
    }
}
