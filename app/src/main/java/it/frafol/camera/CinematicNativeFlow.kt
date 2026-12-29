package it.frafol.camera

/**
 * Native pyramidal optical flow (app/src/main/cpp/cinematic_flow.cpp).
 *
 * The exhaustive Kotlin block search cost a measured 21.4 ms median
 * per neighbour pair at 288x512 on the host JVM, and the offline
 * renderer runs it for every window neighbour of every frame. The
 * native coarse-to-fine search evaluates 75 candidates per block,
 * most on downsampled planes, with early-terminated SAD.
 *
 * Loading is best-effort: on JVM unit tests, or if the .so cannot
 * load on a device, [estimate] returns null and
 * [CinematicRedesign.estimateFlow] runs the identical pyramidal
 * algorithm in Kotlin. The renderer logs which backend ran.
 */
object CinematicNativeFlow {
    @Volatile
    var available: Boolean = false
        private set

    init {
        available = try {
            System.loadLibrary("cinematic_flow")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Returns packed [dx, dy, confidence] per block plus
     * [meanConfidence, meanResidual], or null when native code is
     * unavailable or rejects the input.
     */
    fun estimate(
        from: FloatArray,
        to: FloatArray,
        width: Int,
        height: Int,
        blockSize: Int,
        searchRadius: Int
    ): FloatArray? {
        if (!available) return null
        return try {
            nativeEstimate(from, to, width, height, blockSize, searchRadius)
        } catch (t: Throwable) {
            available = false
            null
        }
    }

    private external fun nativeEstimate(
        from: FloatArray,
        to: FloatArray,
        width: Int,
        height: Int,
        blockSize: Int,
        searchRadius: Int
    ): FloatArray?
}
