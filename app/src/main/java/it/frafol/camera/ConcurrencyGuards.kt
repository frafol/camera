package it.frafol.camera

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs close/dispose tasks on one dedicated thread and makes teardown
 * synchronous with respect to them: [shutdownAndAwait] returns true
 * only after every queued task finished and the executor terminated.
 * Called from the close thread itself it cannot wait (that would
 * deadlock), so it queues the tasks, shuts down and returns false;
 * the caller must then defer releasing shared resources until
 * [awaitClosed] succeeds on another thread.
 */
internal class OrderedCloseCoordinator(threadName: String) {
    @Volatile private var closeThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, threadName).apply {
            isDaemon = true
            closeThread = this
        }
    }
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean get() = closed.get()
    val isTerminated: Boolean get() = executor.isTerminated
    fun isCloseThread(): Boolean = Thread.currentThread() === closeThread

    /** Queues [task]; false when the executor is already shut down. */
    fun enqueue(task: () -> Unit): Boolean = try {
        executor.execute { task() }
        true
    } catch (_: Exception) {
        false
    }

    /**
     * Queues [tasks] and waits for them plus everything queued before.
     * Returns false without waiting when called on the close thread.
     */
    fun runAndAwait(tasks: List<() -> Unit>): Boolean {
        tasks.forEach { enqueue(it) }
        if (isCloseThread()) return false
        val barrier = try {
            executor.submit<Unit> { }
        } catch (_: Exception) {
            return executor.isTerminated
        }
        var interrupted = false
        while (true) {
            try {
                barrier.get()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (_: Exception) {
                break
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return true
    }

    /**
     * Final teardown: queues [tasks], shuts the executor down and waits
     * for termination. False means deferred (called on close thread);
     * shared resources must not be released until [awaitClosed].
     */
    fun shutdownAndAwait(tasks: List<() -> Unit>): Boolean {
        if (!closed.compareAndSet(false, true)) return awaitClosed()
        val completed = runAndAwait(tasks)
        executor.shutdown()
        if (!completed) return false
        return awaitClosed()
    }

    /** Blocks until the executor terminated; false on the close thread. */
    fun awaitClosed(): Boolean {
        if (isCloseThread()) return false
        var interrupted = false
        while (!executor.isTerminated) {
            try {
                if (executor.awaitTermination(1, TimeUnit.SECONDS)) break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return true
    }
}

/**
 * Ownership transfer for a resource used by [thread]: [release] runs
 * immediately only when the thread already terminated; otherwise a
 * reaper joins it first and releases afterwards. Returns the reaper
 * thread when release was deferred, or null when it ran immediately.
 * The resource must never be touched by the caller after this call.
 */
internal fun releaseAfterThreadEnds(
    thread: Thread?,
    reaperName: String,
    release: () -> Unit
): Thread? {
    if (thread == null || !thread.isAlive || thread === Thread.currentThread()) {
        release()
        return null
    }
    return Thread({
        var interrupted = false
        while (thread.isAlive) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        release()
    }, reaperName).apply { isDaemon = true; start() }
}

/**
 * Companion (Camera Link) microphone state across rapid desktop,
 * settings and disconnect events. A desktop request is tied to the
 * viewer generation that sent it: commands from a disconnected or
 * superseded viewer are stale and ignored, and capture may only run
 * while that same viewer is still connected, the in-app switch is on
 * and the permission is granted.
 */
internal class CompanionAudioState {
    private var viewerGeneration: Long = 0L
    private var viewerConnected: Boolean = false
    private var desktopRequested: Boolean = false

    @Synchronized
    fun viewerConnected(generation: Long) {
        viewerGeneration = generation
        viewerConnected = true
        desktopRequested = false
    }

    /** Returns true when this disconnect belongs to the current viewer. */
    @Synchronized
    fun viewerDisconnected(generation: Long): Boolean {
        if (generation != viewerGeneration) return false
        viewerConnected = false
        desktopRequested = false
        return true
    }

    @Synchronized
    fun disconnectCurrent() {
        viewerConnected = false
        desktopRequested = false
    }

    /**
     * Records a desktop SetAudioEnabled from [generation]. Returns
     * false for stale commands (old/disconnected viewer).
     */
    @Synchronized
    fun desktopRequest(enabled: Boolean, generation: Long): Boolean {
        if (!viewerConnected || generation != viewerGeneration) return false
        desktopRequested = enabled
        return true
    }

    @Synchronized
    fun canStart(switchOn: Boolean, permissionGranted: Boolean): Boolean =
        viewerConnected && desktopRequested && switchOn && permissionGranted

    @Synchronized
    fun isDesktopRequested(): Boolean = desktopRequested && viewerConnected
}

/**
 * Correlates JPEG candidates with one Camera2 still capture. Images
 * arriving before the capture's sensor timestamp is known are held,
 * never delivered: with an UNKNOWN timestamp source they cannot be
 * told apart from the previous shot's stale frame. Once the sensor
 * timestamp arrives, held candidates older than it are dropped and
 * the first current one is delivered.
 */
internal class StillCandidateGate {
    private val pending = ArrayList<Pair<Long, ByteArray>>()
    private var captureSensorTs: Long = 0L

    /**
     * Offers one image. Returns bytes to deliver now, or null when the
     * image was stale (dropped) or held pending correlation.
     * [minTimestampNs] is the elapsed-realtime floor for REALTIME HALs,
     * or 0 when that comparison is not valid.
     */
    fun offer(imageTs: Long, bytes: ByteArray, minTimestampNs: Long): ByteArray? {
        if (minTimestampNs > 0L && imageTs in 1 until minTimestampNs) return null
        if (captureSensorTs > 0L) {
            return if (imageTs in 1 until captureSensorTs) null else bytes
        }
        pending.add(imageTs to bytes)
        return null
    }

    /**
     * The capture started at [timestamp] (sensor clock). Returns the
     * first held candidate belonging to this capture, dropping older
     * stale ones, or null when none is held yet.
     */
    fun onCaptureSensorTimestamp(timestamp: Long): ByteArray? {
        if (timestamp <= 0L) return null
        captureSensorTs = timestamp
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val (imageTs, bytes) = iterator.next()
            iterator.remove()
            if (imageTs in 1 until timestamp) continue
            pending.clear()
            return bytes
        }
        return null
    }

    val isCorrelated: Boolean get() = captureSensorTs > 0L

    fun clear() {
        pending.clear()
    }
}
