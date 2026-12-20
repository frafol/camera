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
    val totalUnits: Int = 0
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
            else -> PhotoProcessingSnapshot()
        }
    }

    fun finishActive() = synchronized(lock) {
        val current = _snapshot.value
        val remaining = (current.pendingPhotos - 1).coerceAtLeast(0)
        _snapshot.value = if (remaining > 0) {
            PhotoProcessingSnapshot(pendingPhotos = remaining, stage = "Photo queued")
        } else {
            PhotoProcessingSnapshot()
        }
    }
}
