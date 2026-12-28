package it.frafol.camera

/**
 * Reference count for overlapping multi-frame processing.
 *
 * A plain boolean got stuck: a Camera2 multi-frame shot sets the flag, the
 * camera is released before stacking finishes, and a second (single-frame)
 * shot bumps the capture generation. The first shot's finally then skipped
 * clearing the flag because its generation was stale, and the second shot
 * never cleared it because it was not multi-frame. With a count, the flag
 * stays up while any multi-frame job is running and drops when the last
 * one finishes, whatever order shots complete in.
 */
class NightProcessingGate {
    private var count = 0

    val isActive: Boolean
        @Synchronized get() = count > 0

    /** Registers one multi-frame job; returns true while any job is active. */
    @Synchronized
    fun begin(): Boolean {
        count++
        return count > 0
    }

    /** Finishes one multi-frame job; returns true while others still run. */
    @Synchronized
    fun end(): Boolean {
        if (count > 0) count--
        return count > 0
    }
}
