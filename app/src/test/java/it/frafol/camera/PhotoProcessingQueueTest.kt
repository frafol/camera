package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoProcessingQueueTest {

    private data class Entry(val name: String, val createdAtMs: Long)

    @Test
    fun queueIsOrderedByDateNotByUuidName() {
        // UUID file names sort randomly; the oldest photo must come first anyway.
        val entries = listOf(
            Entry("aaaaaaaa-0000-0000-0000-000000000000.json", createdAtMs = 3_000L),
            Entry("00000000-0000-0000-0000-000000000000.json", createdAtMs = 2_000L),
            Entry("ffffffff-0000-0000-0000-000000000000.json", createdAtMs = 1_000L)
        )
        val sorted = PhotoQueuePolicy.sortedByDate(entries, { it.createdAtMs }, { it.name })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), sorted.map { it.createdAtMs })
    }

    @Test
    fun sameDateFallsBackToNameForDeterministicOrder() {
        val entries = listOf(
            Entry("b.json", createdAtMs = 1_000L),
            Entry("a.json", createdAtMs = 1_000L)
        )
        val sorted = PhotoQueuePolicy.sortedByDate(entries, { it.createdAtMs }, { it.name })
        assertEquals(listOf("a.json", "b.json"), sorted.map { it.name })
    }

    @Test
    fun poisonPhotoIsGivenUpOnAfterMaxAttempts() {
        var attempts = 0
        repeat(PhotoQueuePolicy.MAX_ATTEMPTS - 1) {
            attempts = PhotoQueuePolicy.attemptsAfterFailure(attempts)
            assertFalse(PhotoQueuePolicy.shouldGiveUp(attempts))
        }
        attempts = PhotoQueuePolicy.attemptsAfterFailure(attempts)
        assertEquals(PhotoQueuePolicy.MAX_ATTEMPTS, attempts)
        assertTrue(PhotoQueuePolicy.shouldGiveUp(attempts))
        // Further failures (e.g. a manifest that could not be updated) stay given up.
        assertTrue(PhotoQueuePolicy.shouldGiveUp(PhotoQueuePolicy.attemptsAfterFailure(attempts)))
    }

    @Test
    fun attemptIsCountedBeforeProcessingSoCrashesConsumeIt() {
        // Each launch counts the attempt up front; after MAX_ATTEMPTS
        // process deaths the manifest is at the cap and the original is
        // saved unprocessed instead of crashing in a loop.
        var attempts = 0
        repeat(PhotoQueuePolicy.MAX_ATTEMPTS) {
            assertFalse(PhotoQueuePolicy.shouldSaveOriginalWithoutProcessing(attempts))
            attempts = PhotoQueuePolicy.attemptsBeforeProcessing(attempts)
        }
        assertEquals(PhotoQueuePolicy.MAX_ATTEMPTS, attempts)
        assertTrue(PhotoQueuePolicy.shouldSaveOriginalWithoutProcessing(attempts))
    }

    @Test
    fun queueFilesDeletedOnlyAfterOriginalSaved() {
        // Storage full: saveRaw returns null and the only copy stays
        // queued for the next launch instead of being deleted.
        assertFalse(PhotoQueuePolicy.shouldDeleteQueuedFiles(savedUriPresent = false))
        assertTrue(PhotoQueuePolicy.shouldDeleteQueuedFiles(savedUriPresent = true))
    }

    @Test
    fun corruptAttemptCountIsClamped() {
        assertEquals(1, PhotoQueuePolicy.attemptsAfterFailure(-5))
        assertFalse(PhotoQueuePolicy.shouldGiveUp(PhotoQueuePolicy.attemptsAfterFailure(-5)))
    }
}
