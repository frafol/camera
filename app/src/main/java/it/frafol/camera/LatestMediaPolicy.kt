package it.frafol.camera

/**
 * Pure eligibility/ordering rules for the gallery dock.
 *
 * The dock must only ever point at a finished, published item: never a
 * MediaStore row that is still IS_PENDING (recording, rendering or being
 * composed), never a trashed row, never an empty file and never a sidecar
 * such as the DNG half of a RAW+JPEG pair.
 */
object LatestMediaPolicy {
    data class Candidate(
        val isVideo: Boolean,
        val dateAddedSeconds: Long,
        val dateModifiedSeconds: Long,
        val id: Long,
        val sizeBytes: Long,
        val mimeType: String?,
        val pending: Boolean,
        val trashed: Boolean
    ) {
        val savedAtMs: Long
            get() = dateAddedSeconds.coerceAtLeast(0L) * 1_000L
    }

    fun eligible(candidate: Candidate): Boolean {
        if (candidate.pending || candidate.trashed || candidate.sizeBytes <= 0L) return false
        val mime = candidate.mimeType?.lowercase()
        return if (candidate.isVideo) {
            mime == null || mime == "video/mp4"
        } else {
            mime == null || mime == "image/jpeg"
        }
    }

    /** True when [a] should replace [b] as the latest item. */
    fun isNewer(a: Candidate, b: Candidate?): Boolean {
        if (!eligible(a)) return false
        if (b == null) return true
        if (a.dateAddedSeconds != b.dateAddedSeconds) {
            return a.dateAddedSeconds > b.dateAddedSeconds
        }
        if (a.dateModifiedSeconds != b.dateModifiedSeconds) {
            return a.dateModifiedSeconds > b.dateModifiedSeconds
        }
        return a.id > b.id
    }

    fun newest(candidates: Iterable<Candidate>): Candidate? =
        candidates.filter(::eligible).maxWithOrNull(
            compareBy<Candidate> { it.dateAddedSeconds }
                .thenBy { it.dateModifiedSeconds }
                .thenBy { it.id }
        )
}
