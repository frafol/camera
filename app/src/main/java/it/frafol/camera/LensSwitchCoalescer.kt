package it.frafol.camera

/**
 * Serialization policy for rapid physical-sensor switching.
 *
 * Opening a sensor is the expensive part (close, open, configure session,
 * first frame). A pinch or slider drag across four lenses must therefore
 * open only the final sensor: requests arriving while a switch is being
 * coalesced or executed replace the pending target instead of queueing a
 * reopen for every intermediate lens. The old sensor keeps streaming during
 * the coalesce window, so preview continuity is preserved by the existing
 * GL hold/bridge rather than by opening intermediates.
 */
object LensSwitchCoalescer {
    /** Window that absorbs a fast multi-lens gesture before opening. */
    const val COALESCE_WINDOW_MS = 70L

    data class Target(val cameraId: String, val displayZoom: Float)

    enum class Decision {
        /** Open this target now. */
        EXECUTE,
        /** Wait [COALESCE_WINDOW_MS], then open the latest target. */
        COALESCE,
        /** A switch is in flight; keep only this latest pending target. */
        PENDING_LATEST,
        /** Target is already active; nothing to open. */
        ALREADY_ACTIVE
    }

    fun decide(
        activeCameraId: String?,
        target: Target,
        switchInFlight: Boolean,
        immediate: Boolean
    ): Decision = when {
        target.cameraId == activeCameraId && !switchInFlight -> Decision.ALREADY_ACTIVE
        switchInFlight -> Decision.PENDING_LATEST
        immediate -> Decision.EXECUTE
        else -> Decision.COALESCE
    }

    /**
     * After the coalesce window, the target to open is the latest request,
     * unless the gesture came back to the active sensor, in which case no
     * sensor is opened at all.
     */
    fun targetAfterWindow(activeCameraId: String?, latest: Target?): Target? =
        latest?.takeIf { it.cameraId != activeCameraId }

    /**
     * Desired lens index for [displayZoom] with switch hysteresis: crossing
     * up switches exactly at the next sensor's optical factor; crossing back
     * down requires dropping [HYSTERESIS] below the active sensor's factor,
     * so a gesture hovering on a threshold cannot flap between sensors.
     * [factors] must be sorted ascending; [activeIndex] is the sensor the
     * HAL reports active (or the last confirmed switch target).
     */
    const val HYSTERESIS = 0.97f

    fun desiredLensIndex(factors: List<Float>, displayZoom: Float, activeIndex: Int): Int {
        if (factors.isEmpty()) return -1
        var index = factors.indexOfLast { displayZoom >= it }.coerceAtLeast(0)
        if (index < activeIndex && activeIndex in factors.indices &&
            displayZoom >= factors[activeIndex] * HYSTERESIS
        ) {
            index = activeIndex
        }
        return index
    }

    /** A pending request is stale once a newer generation exists. */
    fun isCurrentGeneration(requestGeneration: Long, latestGeneration: Long): Boolean =
        requestGeneration == latestGeneration

    /** Distinct intermediate lenses skipped between first and final target. */
    fun skippedIntermediates(requestedIds: List<String>, executedId: String): Int =
        requestedIds.distinct().count { it != executedId }
}
