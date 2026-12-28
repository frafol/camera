package it.frafol.camera

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Registry of still-capture operations that are actually in flight:
 * frame grabbing, stacking on background dispatchers, portrait/motion
 * processing and Photosphere capture/stitch. Unlike a single boolean
 * flag, overlapping operations (a second Camera2 shot while the first
 * is still stacking, out-of-order completion) each hold their own
 * token, and the registry only empties when the last one finishes.
 * Camera rebinds defer while it is non-empty.
 */
class CaptureOperationRegistry {
    enum class Kind {
        EXTRA_MODE,
        CAMERA2_STILL,
        NIGHT,
        PORTRAIT,
        CAMERAX_STILL,
        CAMERAX_MULTI,
        PHOTOSPHERE_CAPTURE,
        PHOTOSPHERE_STITCH,
        MOTION_COMPOSE
    }

    inner class Token internal constructor(
        val id: Long,
        val kind: Kind
    ) {
        private val closed = AtomicBoolean(false)

        /** Idempotent: finishing twice never unregisters another op. */
        fun close() {
            if (closed.compareAndSet(false, true)) unregister(id)
        }
    }

    private val nextId = AtomicLong(0L)
    private val active = ConcurrentHashMap<Long, Kind>()

    /** Invoked with the new active count after every change. */
    @Volatile var onCountChanged: ((Int) -> Unit)? = null

    fun begin(kind: Kind): Token {
        val id = nextId.incrementAndGet()
        active[id] = kind
        onCountChanged?.invoke(active.size)
        return Token(id, kind)
    }

    private fun unregister(id: Long) {
        if (active.remove(id) != null) {
            onCountChanged?.invoke(active.size)
        }
    }

    val activeCount: Int get() = active.size
    val isActive: Boolean get() = active.isNotEmpty()
    fun activeKinds(): Set<Kind> = active.values.toSet()
}
