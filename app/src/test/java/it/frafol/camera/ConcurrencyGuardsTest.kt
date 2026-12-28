package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ConcurrencyGuardsTest {

    @Test
    fun closeCoordinatorWaitsForQueuedCloses() {
        val coordinator = OrderedCloseCoordinator("test-close")
        val order = ConcurrentLinkedQueue<Int>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        coordinator.enqueue {
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            order.add(1)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val done = AtomicBoolean(false)
        val closer = Thread {
            val completed = coordinator.shutdownAndAwait(listOf { order.add(2) })
            assertTrue(completed)
            done.set(true)
        }
        closer.start()
        Thread.sleep(150)
        // Barrier must not pass while the first close is blocked.
        assertFalse(done.get())
        release.countDown()
        closer.join(5_000)
        assertFalse(closer.isAlive)
        assertTrue(done.get())
        assertEquals(listOf(1, 2), order.toList())
        assertTrue(coordinator.isTerminated)
    }

    @Test
    fun closeAllFromCloseThreadDefersInsteadOfBypassing() {
        val coordinator = OrderedCloseCoordinator("test-close-self")
        val order = ConcurrentLinkedQueue<Int>()
        val selfResult = arrayOfNulls<Boolean>(1)
        val ran = CountDownLatch(1)
        coordinator.enqueue {
            // Teardown requested from inside a close task: it must
            // report deferred, not pretend the barrier passed.
            selfResult[0] = coordinator.shutdownAndAwait(listOf { order.add(2) })
            order.add(1)
            ran.countDown()
        }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        assertEquals(false, selfResult[0])
        // Another thread can now wait for real completion.
        assertTrue(coordinator.awaitClosed())
        assertEquals(listOf(1, 2), order.toList())
        assertTrue(coordinator.isTerminated)
    }

    @Test
    fun releaseAfterThreadEndsWaitsForBlockedThread() {
        val release = CountDownLatch(1)
        val worker = Thread {
            release.await(5, TimeUnit.SECONDS)
        }.apply { isDaemon = true; start() }
        val released = AtomicBoolean(false)
        val deferred = releaseAfterThreadEnds(worker, "test-reaper") {
            released.set(true)
        }
        assertTrue(deferred != null)
        Thread.sleep(150)
        assertFalse(released.get())
        release.countDown()
        val deadline = System.currentTimeMillis() + 5_000
        while (!released.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(released.get())
    }

    @Test
    fun releaseAfterThreadEndsImmediateWhenDead() {
        val released = AtomicBoolean(false)
        val deferred = releaseAfterThreadEnds(null, "test-reaper") {
            released.set(true)
        }
        assertNull(deferred)
        assertTrue(released.get())
    }

    @Test
    fun staleJpegHeldUntilCorrelated() {
        val gate = StillCandidateGate()
        val stale = byteArrayOf(1)
        val current = byteArrayOf(2)
        // Both arrive before onCaptureStarted (UNKNOWN clock domain):
        // neither may be delivered yet.
        assertNull(gate.offer(100L, stale, minTimestampNs = 0L))
        assertNull(gate.offer(200L, current, minTimestampNs = 0L))
        // Capture started at sensor ts 200: stale dropped, current wins.
        val delivered = gate.onCaptureSensorTimestamp(200L)
        assertTrue(delivered === current)
        // Later stale frames are dropped, current ones pass.
        assertNull(gate.offer(150L, stale, minTimestampNs = 0L))
        assertTrue(gate.offer(250L, current, minTimestampNs = 0L) === current)
    }

    @Test
    fun staleJpegRealtimeFloorDropsImmediately() {
        val gate = StillCandidateGate()
        assertNull(gate.offer(50L, byteArrayOf(1), minTimestampNs = 100L))
        assertNull(gate.onCaptureSensorTimestamp(200L))
    }

    @Test
    fun registryOverlappingOutOfOrderCompletion() {
        val registry = CaptureOperationRegistry()
        val counts = ConcurrentLinkedQueue<Int>()
        registry.onCountChanged = { counts.add(it) }
        val stacking = registry.begin(CaptureOperationRegistry.Kind.CAMERA2_STILL)
        val secondShot = registry.begin(CaptureOperationRegistry.Kind.CAMERA2_STILL)
        val portrait = registry.begin(CaptureOperationRegistry.Kind.PORTRAIT)
        assertEquals(3, registry.activeCount)
        // Second shot finishes first; stacking still holds the registry.
        secondShot.close()
        assertTrue(registry.isActive)
        portrait.close()
        assertTrue(registry.isActive)
        stacking.close()
        assertFalse(registry.isActive)
        // Double close is a no-op, never unregisters another operation.
        stacking.close()
        assertEquals(0, registry.activeCount)
        assertEquals(listOf(1, 2, 3, 2, 1, 0), counts.toList())
    }

    @Test
    fun registryConcurrentBeginEnd() {
        val registry = CaptureOperationRegistry()
        val threads = (1..8).map {
            Thread {
                repeat(250) {
                    val token = registry.begin(CaptureOperationRegistry.Kind.NIGHT)
                    token.close()
                }
            }.apply { isDaemon = true; start() }
        }
        threads.forEach { it.join(5_000) }
        assertEquals(0, registry.activeCount)
    }

    @Test
    fun companionAudioRapidSequenceAndStaleViewer() {
        val state = CompanionAudioState()
        state.viewerConnected(generation = 1L)
        assertTrue(state.desktopRequest(enabled = true, generation = 1L))
        assertTrue(state.canStart(switchOn = true, permissionGranted = true))
        // Settings switch off/on: request survives, gate follows switch.
        assertFalse(state.canStart(switchOn = false, permissionGranted = true))
        assertTrue(state.canStart(switchOn = true, permissionGranted = true))
        // Disconnect: capture can no longer start, stale commands die.
        assertTrue(state.viewerDisconnected(generation = 1L))
        assertFalse(state.canStart(switchOn = true, permissionGranted = true))
        assertFalse(state.desktopRequest(enabled = true, generation = 1L))
        // New viewer: old generation still stale, new one works.
        state.viewerConnected(generation = 2L)
        assertFalse(state.desktopRequest(enabled = true, generation = 1L))
        assertFalse(state.viewerDisconnected(generation = 1L))
        assertTrue(state.desktopRequest(enabled = true, generation = 2L))
        assertTrue(state.canStart(switchOn = true, permissionGranted = true))
        assertFalse(state.canStart(switchOn = true, permissionGranted = false))
        // Desktop turns it off again.
        assertTrue(state.desktopRequest(enabled = false, generation = 2L))
        assertFalse(state.canStart(switchOn = true, permissionGranted = true))
    }

    @Test
    fun fallbackCloseAfterShutdownIsAwaitedByTeardown() {
        val coordinator = OrderedCloseCoordinator("test-close-fallback")
        val executorBusy = CountDownLatch(1)
        val releaseExecutor = CountDownLatch(1)
        coordinator.enqueue {
            executorBusy.countDown()
            releaseExecutor.await(5, TimeUnit.SECONDS)
        }
        assertTrue(executorBusy.await(5, TimeUnit.SECONDS))
        val teardownDone = AtomicBoolean(false)
        val teardown = Thread {
            assertTrue(coordinator.shutdownAndAwait(emptyList()))
            teardownDone.set(true)
        }.apply { isDaemon = true; start() }
        Thread.sleep(150)
        // Shutdown has started (executor busy): a late close, e.g. an
        // ICE callback that removed its client just before teardown
        // collected the rest, must run on a registered fallback and
        // teardown must wait for it before reporting completion.
        val fallbackStarted = CountDownLatch(1)
        val releaseFallback = CountDownLatch(1)
        val fallbackDone = AtomicBoolean(false)
        val queuedOnExecutor = coordinator.enqueueOrFallback({
            fallbackStarted.countDown()
            releaseFallback.await(5, TimeUnit.SECONDS)
            fallbackDone.set(true)
        }, "test-close-fallback-thread")
        assertFalse(queuedOnExecutor)
        assertTrue(fallbackStarted.await(5, TimeUnit.SECONDS))
        releaseExecutor.countDown()
        Thread.sleep(250)
        // Executor drained, but the fallback close is still running:
        // teardown must not complete (factory release waits).
        assertFalse(teardownDone.get())
        assertFalse(fallbackDone.get())
        releaseFallback.countDown()
        teardown.join(5_000)
        assertFalse(teardown.isAlive)
        assertTrue(teardownDone.get())
        assertTrue(fallbackDone.get())
    }

    @Test
    fun enqueueAfterBeginShutdownNeverQueuesOnExecutor() {
        val coordinator = OrderedCloseCoordinator("test-close-begin")
        assertTrue(coordinator.beginShutdown(emptyList()))
        assertFalse(coordinator.beginShutdown(emptyList()))
        assertFalse(coordinator.enqueue { })
        val ran = CountDownLatch(1)
        assertFalse(coordinator.enqueueOrFallback({ ran.countDown() }, "test-late"))
        assertTrue(coordinator.awaitClosed())
        assertEquals(0L, ran.count)
    }
}
