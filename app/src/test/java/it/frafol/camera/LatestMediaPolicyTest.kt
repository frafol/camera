package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestMediaPolicyTest {

    private fun candidate(
        isVideo: Boolean = false,
        added: Long = 100L,
        modified: Long = 100L,
        id: Long = 1L,
        size: Long = 1024L,
        mime: String? = if (isVideo) "video/mp4" else "image/jpeg",
        pending: Boolean = false,
        trashed: Boolean = false
    ) = LatestMediaPolicy.Candidate(
        isVideo, added, modified, id, size, mime, pending, trashed
    )

    @Test
    fun pendingProcessingAndSidecarsNeverReachDock() {
        assertFalse(LatestMediaPolicy.eligible(candidate(pending = true)))
        assertFalse(LatestMediaPolicy.eligible(candidate(trashed = true)))
        assertFalse(LatestMediaPolicy.eligible(candidate(size = 0L)))
        assertFalse(LatestMediaPolicy.eligible(candidate(mime = "image/x-adobe-dng")))
        assertTrue(LatestMediaPolicy.eligible(candidate(isVideo = true)))
    }

    @Test
    fun newestPublishedPhotoOrVideoWins() {
        val photo = candidate(added = 200L, id = 9L)
        val video = candidate(isVideo = true, added = 201L, id = 2L)
        val pendingVideo = candidate(isVideo = true, added = 300L, id = 3L, pending = true)
        assertEquals(video, LatestMediaPolicy.newest(listOf(photo, video, pendingVideo)))
        assertTrue(LatestMediaPolicy.isNewer(video, photo))
        assertFalse(LatestMediaPolicy.isNewer(photo, video))
    }
}
