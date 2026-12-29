package it.frafol.camera

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PhotoProcessingSnapshot(
    val pendingPhotos: Int = 0,
    val active: Boolean = false,
    val neural: Boolean = false,
    val stage: String = "",
    val completedUnits: Int = 0,
    val totalUnits: Int = 0,
    /** Slow-motion interpolation running in its foreground service. */
    val slowMotionJobs: Int = 0,
    val slowMotionPercent: Int = 0,
    /** Cinematic offline render running in its foreground service. */
    val cinematicJobs: Int = 0,
    val cinematicPercent: Int = 0,
    /** Last Cinematic render failure, shown in the pill until retried. */
    val cinematicError: String? = null
) {
    val progress: Float?
        get() = if (totalUnits > 0) (completedUnits.toFloat() / totalUnits).coerceIn(0f, 1f) else null
}

/** Small UI-facing status for queued still-photo processing. */
object PhotoProcessingMonitor {
    private val lock = Any()
    private val _snapshot = MutableStateFlow(PhotoProcessingSnapshot())
    val snapshot: StateFlow<PhotoProcessingSnapshot> = _snapshot.asStateFlow()

    fun queued(neural: Boolean) = synchronized(lock) {
        val current = _snapshot.value
        _snapshot.value = current.copy(
            pendingPhotos = current.pendingPhotos + 1,
            neural = if (current.active) current.neural else neural,
            stage = if (current.active) current.stage else "Photo queued"
        )
    }

    fun started(neural: Boolean) = synchronized(lock) {
        _snapshot.value = _snapshot.value.copy(
            active = true,
            neural = neural,
            stage = "Preparing photo",
            completedUnits = 0,
            totalUnits = 0
        )
    }

    fun stage(name: String) = synchronized(lock) {
        val current = _snapshot.value
        if (current.active) {
            _snapshot.value = current.copy(stage = name, completedUnits = 0, totalUnits = 0)
        }
    }

    fun tileProgress(completed: Int, total: Int) = synchronized(lock) {
        progress("AI denoising", completed, total)
    }

    fun progress(name: String, completed: Int, total: Int) = synchronized(lock) {
        val current = _snapshot.value
        if (current.active) {
            _snapshot.value = current.copy(
                stage = name,
                completedUnits = completed.coerceIn(0, total.coerceAtLeast(0)),
                totalUnits = total.coerceAtLeast(0)
            )
        }
    }

    fun finishQueued() = synchronized(lock) {
        val current = _snapshot.value
        val remaining = (current.pendingPhotos - 1).coerceAtLeast(0)
        _snapshot.value = when {
            current.active -> current.copy(pendingPhotos = remaining)
            remaining > 0 -> current.copy(pendingPhotos = remaining, stage = "Photo queued")
            else -> PhotoProcessingSnapshot(
                slowMotionJobs = current.slowMotionJobs,
                slowMotionPercent = current.slowMotionPercent,
                cinematicJobs = current.cinematicJobs,
                cinematicPercent = current.cinematicPercent,
                cinematicError = current.cinematicError
            )
        }
    }

    /**
     * Slow-motion interpolation shares the in-app processing pill
     * (dynamic island) with photo processing: it runs in a foreground
     * service, but inside the app there was no progress surface at all.
     */
    fun slowMotionStarted() = synchronized(lock) {
        _snapshot.value = _snapshot.value.copy(
            slowMotionJobs = _snapshot.value.slowMotionJobs + 1,
            slowMotionPercent = 0
        )
    }

    fun slowMotionProgress(percent: Int) = synchronized(lock) {
        if (_snapshot.value.slowMotionJobs > 0) {
            _snapshot.value = _snapshot.value.copy(
                slowMotionPercent = percent.coerceIn(0, 100)
            )
        }
    }

    fun slowMotionFinished() = synchronized(lock) {
        val remaining = (_snapshot.value.slowMotionJobs - 1).coerceAtLeast(0)
        _snapshot.value = _snapshot.value.copy(
            slowMotionJobs = remaining,
            slowMotionPercent = if (remaining > 0) _snapshot.value.slowMotionPercent else 0
        )
    }

    fun cinematicStarted() = synchronized(lock) {
        _snapshot.value = _snapshot.value.copy(
            cinematicJobs = _snapshot.value.cinematicJobs + 1,
            cinematicPercent = 0,
            cinematicError = null
        )
    }

    fun cinematicFailed(error: String?) = synchronized(lock) {
        _snapshot.value = _snapshot.value.copy(
            cinematicError = error ?: "Cinematic render failed"
        )
    }

    fun cinematicErrorCleared() = synchronized(lock) {
        _snapshot.value = _snapshot.value.copy(cinematicError = null)
    }

    fun cinematicProgress(percent: Int) = synchronized(lock) {
        if (_snapshot.value.cinematicJobs > 0) {
            _snapshot.value = _snapshot.value.copy(
                cinematicPercent = percent.coerceIn(0, 100)
            )
        }
    }

    fun cinematicFinished() = synchronized(lock) {
        val remaining = (_snapshot.value.cinematicJobs - 1).coerceAtLeast(0)
        _snapshot.value = _snapshot.value.copy(
            cinematicJobs = remaining,
            cinematicPercent = if (remaining > 0) _snapshot.value.cinematicPercent else 0
        )
    }

    fun finishActive() = synchronized(lock) {
        val current = _snapshot.value
        val remaining = (current.pendingPhotos - 1).coerceAtLeast(0)
        _snapshot.value = if (remaining > 0) {
            PhotoProcessingSnapshot(
                pendingPhotos = remaining,
                stage = "Photo queued",
                slowMotionJobs = current.slowMotionJobs,
                slowMotionPercent = current.slowMotionPercent,
                cinematicJobs = current.cinematicJobs,
                cinematicPercent = current.cinematicPercent,
                cinematicError = current.cinematicError
            )
        } else {
            PhotoProcessingSnapshot(
                slowMotionJobs = current.slowMotionJobs,
                slowMotionPercent = current.slowMotionPercent,
                cinematicJobs = current.cinematicJobs,
                cinematicPercent = current.cinematicPercent,
                cinematicError = current.cinematicError
            )
        }
    }
}
