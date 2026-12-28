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

    /**
     * Serializes enqueueing against shutdown initiation. A task is
     * therefore either queued on the executor before shutdown starts
     * (so the teardown barrier includes it) or, when it arrives after
     * shutdown, registered as a fallback thread that [awaitClosed]
     * also waits for. It can never slip between the barrier and the
     * release of shared resources.
     */
    private val gate = Any()
    private var shutdownStarted = false
    private val fallbackThreads = mutableSetOf<Thread>()

    val isClosed: Boolean get() = closed.get()
    val isTerminated: Boolean get() = executor.isTerminated
    fun isCloseThread(): Boolean = Thread.currentThread() === closeThread

    /** Queues [task]; false when shutdown has already started. */
    fun enqueue(task: () -> Unit): Boolean = synchronized(gate) {
        if (shutdownStarted) return false
        try {
            executor.execute { task() }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Queues [task] on the close executor, or — when shutdown already
     * started — runs it on a fallback thread registered with this
     * coordinator, so [awaitClosed] cannot report completion before
     * the task finished. Returns true when queued on the executor.
     * Callers that must not run the task inline (WebRTC callbacks)
     * use this instead of spawning an unregistered thread.
     */
    fun enqueueOrFallback(task: () -> Unit, fallbackThreadName: String): Boolean =
        synchronized(gate) {
            if (!shutdownStarted) {
                try {
                    executor.execute { task() }
                    return true
                } catch (_: Exception) {
                    // Fall through to the registered fallback below.
                }
            }
            val fallback = Thread({ task() }, fallbackThreadName)
                .apply { isDaemon = true }
            fallbackThreads.add(fallback)
            fallback.start()
            false
        }

    /**
     * Queues [tasks] and waits for them plus everything queued before.
     * Returns false without waiting when called on the close thread.
     */
    fun runAndAwait(tasks: List<() -> Unit>): Boolean {
        tasks.forEach { enqueueOrFallback(it, "OrderedCloseFallback") }
        if (isCloseThread()) return false
        val barrier = synchronized(gate) {
            if (shutdownStarted) null
            else try {
                executor.submit<Unit> { }
            } catch (_: Exception) {
                null
            }
        }
        if (barrier == null) return awaitClosed()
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
     * Starts final teardown without waiting: queues [tasks] and shuts
     * the executor down, atomically against [enqueue] /
     * [enqueueOrFallback]. Safe to call under a caller's lock that
     * also guards removal of the resources [tasks] close, which makes
     * "remove + enqueue" atomic against "collect + shutdown".
     * Returns false when teardown was already started.
     */
    fun beginShutdown(tasks: List<() -> Unit>): Boolean = synchronized(gate) {
        if (shutdownStarted) return false
        shutdownStarted = true
        closed.set(true)
        tasks.forEach { task ->
            try {
                executor.execute { task() }
            } catch (_: Exception) {
                val fallback = Thread({ task() }, "OrderedCloseFallback")
                    .apply { isDaemon = true }
                fallbackThreads.add(fallback)
                fallback.start()
            }
        }
        executor.shutdown()
        true
    }

    /**
     * Final teardown: queues [tasks], shuts the executor down and waits
     * for termination. False means deferred (called on close thread);
     * shared resources must not be released until [awaitClosed].
     */
    fun shutdownAndAwait(tasks: List<() -> Unit>): Boolean {
        beginShutdown(tasks)
        if (isCloseThread()) return false
        return awaitClosed()
    }

    /**
     * Blocks until the executor terminated and every registered
     * fallback thread finished; false on the close thread. Once this
     * returns true, no close task registered before that moment can
     * still be running.
     */
    fun awaitClosed(): Boolean {
        if (isCloseThread()) return false
        var interrupted = false
        while (true) {
            while (!executor.isTerminated) {
                try {
                    if (executor.awaitTermination(1, TimeUnit.SECONDS)) break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            val aliveFallbacks = synchronized(gate) {
                fallbackThreads.removeIf { !it.isAlive }
                if (fallbackThreads.isEmpty()) {
                    emptyList()
                } else {
                    fallbackThreads.toList()
                }
            }
            if (aliveFallbacks.isEmpty()) break
            for (fallback in aliveFallbacks) {
                while (fallback.isAlive) {
                    try {
                        fallback.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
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
