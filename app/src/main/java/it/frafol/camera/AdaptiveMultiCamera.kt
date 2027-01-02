package it.frafol.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import kotlin.math.abs

/**
 * Experimental Adaptive Multi-Camera: pure policy plus Android discovery.
 *
 * Goal: keep a stable adjacent rear-lens pair streaming so zooming
 * across optical factors does not pay a close/open/session-configure
 * cycle for every lens. The repeating request targets every sensor
 * in the accepted group from the first frame and never adds/removes
 * targets during use: field logs showed target churn halving frame
 * rate, killing re-added sensors and making switching random. A
 * group is accepted only if every streaming sensor sustains the
 * requested rate with correct colour; otherwise the original route
 * is used. This file only *decides and discovers*; it never opens a
 * camera. The engine that consumes a plan is responsible for opening,
 * session configuration, and falling back when an attempt fails at runtime.
 *
 * Strategy order is fixed and generic (no vendor/model hardcoding, no
 * hidden APIs, no reflection):
 *
 * 1. [AdaptiveStrategy.LOGICAL_PHYSICAL] — one listed logical multi-camera
 *    opened once, with physical-child output streams for adjacent lenses.
 *    This is preferred because the HAL owns sensor synchronisation and the
 *    logical device is guaranteed to be openable when it is listed.
 * 2. [AdaptiveStrategy.CONCURRENT_INDEPENDENT] — several listed cameras
 *    opened independently. Declared combinations
 *    (`CameraManager.getConcurrentCameraIds()`, API 30+) are preferred;
 *    because this whole mode is opt-in experimental, an adjacent listed
 *    rear pair may also be tried as an isolated undeclared experiment
 *    when the logical route cannot sustain the rate, with hidden colour
 *    proof, bounded timeouts and original-route fallback. It is never
 *    claimed supported without simultaneous real frames.
 * 3. [AdaptiveStrategy.ORIGINAL_FALLBACK] — the camera the app would have
 *    used anyway. Always present (when an original id is known) so a failed
 *    experiment degrades to today's behaviour instead of no preview.
 *
 * Within a strategy an adjacent pair is attempted first: Android only
 * guarantees replacing one logical YUV/RAW stream with two physical
 * streams. Larger groups are later attempts and must pass the same
 * every-sensor frame-rate and colour proof.
 *
 * API-level safety (minSdk 28): every API 29/30 surface is behind a literal
 * `Build.VERSION.SDK_INT` guard, so the newer method/field is never even
 * resolved on older runtimes and no `NoSuchMethodError`/`NoSuchFieldError`
 * can occur. Runtime failures from the HAL are caught as [Exception] per
 * camera and recorded as diagnostics notes instead of aborting discovery.
 */

/** How a group of lenses would be driven. Declaration order is attempt order. */
enum class AdaptiveStrategy {
    /** One listed logical camera, physical-child streams per lens. */
    LOGICAL_PHYSICAL,

    /** Independent listed cameras, only in platform-declared concurrent sets. */
    CONCURRENT_INDEPENDENT,

    /** The single original camera; the pre-experiment behaviour. */
    ORIGINAL_FALLBACK
}

enum class AdaptiveFacing { BACK, FRONT, EXTERNAL, UNKNOWN }

/** Stream output kinds considered for adaptive sessions, in preference order. */
enum class AdaptiveOutputType(val formatCode: Int) {
    /** HAL-private SurfaceTexture buffers: zero-copy OES preview path. */
    PRIVATE(ImageFormat.PRIVATE),

    /** Equal-size YUV fallback, uploaded to GL textures by the app. */
    YUV_420_888(ImageFormat.YUV_420_888),

    /** Still capture; last resort for a streaming group. */
    JPEG(ImageFormat.JPEG);

    companion object {
        fun fromFormatCode(code: Int): AdaptiveOutputType? =
            entries.firstOrNull { it.formatCode == code }
    }
}

/**
 * Transport evidence order per strategy.
 *
 * Android guarantees replacing one logical YUV/RAW stream with two
 * equal physical streams; it does not guarantee PRIVATE physical
 * streams. A PRIVATE buffer is implementation-defined, so a HAL may
 * hand the OES consumer a buffer whose format/dataspace description
 * does not match its contents (field signature: saturated chroma-zero
 * green with correct transform/shader). There is no generic producer
 * dataspace setter for a SurfaceTexture that repairs that, so logical
 * physical streams are YUV-only. PRIVATE remains the zero-copy first
 * choice for independent cameras, where SurfaceTexture is the normal
 * preview consumer and each device owns its own session.
 */
object AdaptiveTransportPolicy {
    fun outputTypes(strategy: AdaptiveStrategy): List<AdaptiveOutputType> =
        when (strategy) {
            AdaptiveStrategy.LOGICAL_PHYSICAL -> emptyList()
            AdaptiveStrategy.CONCURRENT_INDEPENDENT ->
                listOf(AdaptiveOutputType.PRIVATE)
            AdaptiveStrategy.ORIGINAL_FALLBACK -> emptyList()
        }
}

/** One mean-colour observation of one streaming sensor. */
data class AdaptiveColourSample(
    val atMs: Long,
    val frameCount: Long,
    val frameAgeMs: Long,
    val red: Float,
    val green: Float,
    val blue: Float
)

enum class AdaptiveColourVerdict { PASS, GREEN, INCOMPLETE }

/**
 * Repeated recent-frame colour proof. A single early sample is not
 * proof: AE/AWB are still settling and a dark first frame can hide a
 * chroma-zero mismatch that appears a few hundred milliseconds later
 * (the 1.12.6 field failure). Every sensor needs several samples, on
 * advancing recent frames, spanning a settling interval, with none
 * showing the green signature. The signature uses ratio plus absolute
 * chroma so a dark mismatch is caught once green is measurable, while
 * a dark neutral scene (R~G~B) still passes.
 */
object AdaptiveColourProofPolicy {
    const val REQUIRED_SAMPLES = 3
    const val REQUIRED_SPAN_MS = 250L
    const val MAX_FRAME_AGE_MS = 250L
    const val RECHECK_INTERVAL_MS = 1_000L

    fun isChromaZeroGreen(red: Float, green: Float, blue: Float): Boolean {
        if (!red.isFinite() || !green.isFinite() || !blue.isFinite()) {
            return false
        }
        val strongestOther = maxOf(red, blue)
        return green > 0.03f &&
            green > strongestOther * 2.2f &&
            green - strongestOther > 0.025f
    }

    fun evaluate(samples: List<AdaptiveColourSample>): AdaptiveColourVerdict {
        val usable = samples.filter {
            it.frameAgeMs in 0..MAX_FRAME_AGE_MS &&
                it.red.isFinite() && it.green.isFinite() && it.blue.isFinite()
        }
        if (usable.any { isChromaZeroGreen(it.red, it.green, it.blue) }) {
            return AdaptiveColourVerdict.GREEN
        }
        if (usable.size < REQUIRED_SAMPLES) {
            return AdaptiveColourVerdict.INCOMPLETE
        }
        val first = usable.first()
        val last = usable.last()
        val advancing = usable.zipWithNext().all { (a, b) ->
            b.frameCount > a.frameCount && b.atMs >= a.atMs
        }
        return if (advancing && last.atMs - first.atMs >= REQUIRED_SPAN_MS) {
            AdaptiveColourVerdict.PASS
        } else {
            AdaptiveColourVerdict.INCOMPLETE
        }
    }
}

/** What a declared concurrent set contains, by lens facing. */
enum class AdaptiveConcurrentKind {
    REAR_REAR,
    FRONT_REAR,
    FRONT_FRONT,
    OTHER
}

data class AdaptiveStreamSize(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height.toLong()
    override fun toString(): String = "${width}x$height"
}

data class AdaptiveRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/** Advertised output sizes for one format on one camera. Pure data. */
data class AdaptiveStreamCapability(
    val outputType: AdaptiveOutputType,
    val formatCode: Int = outputType.formatCode,
    val sizes: List<AdaptiveStreamSize> = emptyList()
)

/** One stream inside a mandatory concurrent stream combination. */
data class AdaptiveMandatoryStream(
    val formatCode: Int,
    val outputType: AdaptiveOutputType?,
    val isInput: Boolean,
    val sizes: List<AdaptiveStreamSize> = emptyList()
)

/**
 * Decoded `SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS` entry (API 30+):
 * a stream combination the HAL guarantees while operating concurrently.
 */
data class AdaptiveMandatoryCombination(
    val description: String,
    val isReprocessable: Boolean,
    val streams: List<AdaptiveMandatoryStream> = emptyList()
)

/**
 * One lens (or logical camera) candidate.
 *
 * [listed] means the id appears in `CameraManager.cameraIdList`; only listed
 * ids may be passed to `openCamera`, so [openable] is exactly [listed] for
 * discovery results. A physical child of a logical camera is usually not
 * listed: it is reached through its [logicalParentId] session, never opened
 * directly. [factor] is the optical factor relative to the reference wide
 * lens (1.0); 0 means unknown (for example a physical child whose
 * characteristics must not be queried on API 28).
 */
data class AdaptiveLensCandidate(
    val id: String,
    val factor: Float = 0f,
    val logicalParentId: String? = null,
    val listed: Boolean = false,
    val openable: Boolean = false,
    val physicalChild: Boolean = false,
    val facing: AdaptiveFacing = AdaptiveFacing.UNKNOWN,
    val isLogicalMultiCamera: Boolean = false,
    val physicalCameraIds: List<String> = emptyList(),
    val focalLengthMm: Float? = null,
    val equivalentFocalMm: Float? = null,
    val sensorPhysicalWidthMm: Float? = null,
    val sensorPhysicalHeightMm: Float? = null,
    val activeArray: AdaptiveRect? = null,
    val pixelArraySize: AdaptiveStreamSize? = null,
    val sensorOrientationDegrees: Int? = null,
    val zoomRatioMin: Float? = null,
    val zoomRatioMax: Float? = null,
    val capabilities: List<Int> = emptyList(),
    /** Names of request keys overridable per physical child (logical cameras). */
    val physicalRequestKeys: List<String> = emptyList(),
    val streamCapabilities: List<AdaptiveStreamCapability> = emptyList(),
    val mandatoryConcurrentCombinations: List<AdaptiveMandatoryCombination> = emptyList(),
    val notes: List<String> = emptyList()
) {
    val isRear: Boolean get() = facing == AdaptiveFacing.BACK
    val hasKnownFactor: Boolean get() = factor > 0f && factor.isFinite()

    fun sizesFor(outputType: AdaptiveOutputType): List<AdaptiveStreamSize> =
        streamCapabilities.firstOrNull { it.outputType == outputType }?.sizes.orEmpty()
}

/**
 * One concrete thing to try, in order. [openCameraIds] are the ids passed to
 * `openCamera` (all listed); [lensIds] are the lenses that would stream
 * (physical children for [AdaptiveStrategy.LOGICAL_PHYSICAL]).
 */
data class AdaptiveAttempt(
    val strategy: AdaptiveStrategy,
    val openCameraIds: List<String>,
    val lensIds: List<String>,
    val logicalParentId: String? = null,
    val reason: String = "",
    val notes: List<String> = emptyList()
) {
    /** Stable identity for cache keys and logging, e.g. `LOGICAL_PHYSICAL:0[2,3]`. */
    val identity: String
        get() = buildString {
            append(strategy.name)
            append(':')
            append(openCameraIds.joinToString(","))
            append('[')
            append(lensIds.joinToString(","))
            append(']')
        }
}

/** A common equal-size output available on every lens of a group. */
data class AdaptiveCommonOutput(
    val outputType: AdaptiveOutputType,
    val sizes: List<AdaptiveStreamSize>
) {
    /** True when at least one identical size exists on every lens. */
    val equalSizeAvailable: Boolean get() = sizes.isNotEmpty()
    val largestSize: AdaptiveStreamSize? get() = sizes.maxByOrNull { it.pixels }
}

/** Ordered attempts plus the lens the current zoom wants. */
data class AdaptivePlan(
    val attempts: List<AdaptiveAttempt> = emptyList(),
    val desiredLensId: String? = null,
    val rearLenses: List<AdaptiveLensCandidate> = emptyList(),
    val notes: List<String> = emptyList()
) {
    val firstAttempt: AdaptiveAttempt? get() = attempts.firstOrNull()
    fun attemptsFor(strategy: AdaptiveStrategy): List<AdaptiveAttempt> =
        attempts.filter { it.strategy == strategy }
}

/** Everything discovery found, before any plan is built. */
data class AdaptiveDiscovery(
    val apiLevel: Int,
    val buildFingerprint: String,
    val listedCameraIds: List<String> = emptyList(),
    val candidates: List<AdaptiveLensCandidate> = emptyList(),
    /** Platform-declared concurrent combinations (API 30+); empty below that. */
    val concurrentSets: List<Set<String>> = emptyList(),
    val notes: List<String> = emptyList()
) {
    fun diagnostics(
        plan: AdaptivePlan? = null,
        generatedAtMs: Long = System.currentTimeMillis(),
        engineStatus: String? = null,
        currentEngineStatus: String? = null,
        performance: List<String> = emptyList()
    ): AdaptiveDiagnostics = AdaptiveDiagnostics(
        apiLevel = apiLevel,
        buildFingerprint = buildFingerprint,
        listedCameraIds = listedCameraIds,
        candidates = candidates,
        concurrentSets = concurrentSets,
        concurrentKinds = concurrentSets.map {
            AdaptiveMultiCamera.classifyConcurrentSet(it, candidates)
        },
        attempts = plan?.attempts.orEmpty(),
        desiredLensId = plan?.desiredLensId,
        notes = notes + plan?.notes.orEmpty(),
        generatedAtMs = generatedAtMs,
        engineStatus = engineStatus,
        currentEngineStatus = currentEngineStatus,
        performance = performance
    )
}

/** Exportable snapshot for bug reports; [toJson] needs no Android JSON APIs. */
data class AdaptiveDiagnostics(
    val apiLevel: Int,
    val buildFingerprint: String,
    val listedCameraIds: List<String> = emptyList(),
    val candidates: List<AdaptiveLensCandidate> = emptyList(),
    val concurrentSets: List<Set<String>> = emptyList(),
    val concurrentKinds: List<AdaptiveConcurrentKind> = emptyList(),
    val attempts: List<AdaptiveAttempt> = emptyList(),
    val desiredLensId: String? = null,
    val notes: List<String> = emptyList(),
    val generatedAtMs: Long = 0L,
    /** Last active engine status, retained after pause/close for export. */
    val engineStatus: String? = null,
    /** Current (possibly inactive/paused) engine status at export time. */
    val currentEngineStatus: String? = null,
    /** Measured adaptive performance lines (FPS, GL ms, age, CPU, thermal). */
    val performance: List<String> = emptyList()
) {
    fun toJson(): String = AdaptiveMultiCamera.diagnosticsToJson(this)
}

/**
 * Whether a failure is worth retrying later.
 *
 * [TEMPORARY] failures (camera busy, disconnected, timeout, no frame) must
 * never be cached permanently: the same attempt may work seconds later.
 * [DETERMINISTIC] failures (unsupported stream combination, illegal
 * argument, security) will fail identically for the same cache key, so they
 * may be remembered until the build fingerprint or configuration changes.
 */
enum class AdaptiveFailureClass { TEMPORARY, DETERMINISTIC }

enum class AdaptiveFailureReason(val failureClass: AdaptiveFailureClass) {
    CAMERA_IN_USE(AdaptiveFailureClass.TEMPORARY),
    MAX_CAMERAS_IN_USE(AdaptiveFailureClass.TEMPORARY),
    CAMERA_DISABLED(AdaptiveFailureClass.TEMPORARY),
    CAMERA_DISCONNECTED(AdaptiveFailureClass.TEMPORARY),
    CAMERA_ERROR(AdaptiveFailureClass.TEMPORARY),
    TIMEOUT(AdaptiveFailureClass.TEMPORARY),
    // A configured group that delivers no frame, or cannot sustain
    // the requested rate with only the visible sensor targeted, is a
    // property of this build/app version/group: remember it until
    // explicit Retry or an app/OS update instead of re-exploring it
    // (and lagging the preview) at every opening.
    NO_FRAME(AdaptiveFailureClass.DETERMINISTIC),
    PERFORMANCE_BELOW_TARGET(AdaptiveFailureClass.DETERMINISTIC),
    // Just below the 90% line (for example 26 fps at a requested 30):
    // a second measurement decides, and even a repeated borderline
    // result is temporary, never a permanent unsupported verdict.
    PERFORMANCE_BORDERLINE(AdaptiveFailureClass.TEMPORARY),
    SESSION_CONFIGURATION_FAILED(AdaptiveFailureClass.DETERMINISTIC),
    STREAM_CONFIGURATION_UNSUPPORTED(AdaptiveFailureClass.DETERMINISTIC),
    ILLEGAL_ARGUMENT(AdaptiveFailureClass.DETERMINISTIC),
    ILLEGAL_STATE(AdaptiveFailureClass.TEMPORARY),
    SECURITY(AdaptiveFailureClass.DETERMINISTIC),
    UNSUPPORTED_OPERATION(AdaptiveFailureClass.DETERMINISTIC),
    UNKNOWN(AdaptiveFailureClass.TEMPORARY)
}

/** A zoom destination the user is heading to, tagged with its generation. */
data class AdaptiveDestination(
    val lensId: String?,
    val displayZoom: Float,
    val generation: Long
)

enum class AdaptiveCoalesceDecision {
    /** Open/configure for the latest destination now. */
    EXECUTE_LATEST,

    /** Wait out the coalesce window; only the latest destination matters. */
    COALESCE_LATEST,

    /** A switch is in flight; keep only this latest pending destination. */
    PENDING_LATEST,

    /** Destination is already the active lens; nothing to do. */
    ALREADY_ACTIVE,

    /** A newer generation exists; this request must be dropped. */
    OBSOLETE
}

enum class AdaptiveCacheOutcome { SUCCESS, FAILURE }

enum class AdaptiveCacheDecision {
    /** No usable entry: attempt it. */
    ATTEMPT,

    /** A previous success is remembered: go straight to it. */
    USE_CACHED_SUCCESS,

    /** Deterministic failure remembered for this exact key: skip it. */
    SKIP_DETERMINISTIC_FAILURE,

    /** Temporary failure still inside its short TTL: skip for now, retry later. */
    SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY
}

/**
 * Force mode retries the destination pair, not a variant already
 * proven deterministically bad: a deterministic failure stays
 * skipped even when forced, so another variant/pair can be tried
 * instead of looping on the same configure/no-frame failure.
 * Temporary failures (busy/timeout/borderline) are retried when
 * forced, because testing through lag is the point of the option.
 */
object AdaptiveCachePolicy {
    fun effectiveDecision(
        decision: AdaptiveCacheDecision,
        forceAdaptiveMode: Boolean
    ): AdaptiveCacheDecision = when {
        decision ==
            AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE ->
            decision
        forceAdaptiveMode -> AdaptiveCacheDecision.ATTEMPT
        else -> decision
    }
}

/**
 * Identity of one attempted configuration. Every field that could change
 * the outcome is part of the key: build [fingerprint] and [apiLevel] (HAL
 * behaviour changes across updates), the camera [cameraIds] (the pair/group
 * being attempted, order-normalised), [mode] (strategy or capture mode),
 * [resolution], [fps] and [outputType].
 */
data class AdaptiveCacheKey(
    val fingerprint: String,
    val appVersion: String = "",
    val apiLevel: Int,
    val cameraIds: List<String>,
    val mode: String,
    val resolution: AdaptiveStreamSize?,
    val fps: Int,
    val outputType: AdaptiveOutputType
) {
    /** Stable single-line encoding, safe as a preferences key/value. */
    fun encode(): String = listOf(
        // v2: visible-target-only schema. v1 entries describe the old
        // all-sensors-streaming experiment and are deliberately not
        // decoded, so its failures cannot block this schema.
        "v2",
        escapeComponent(fingerprint),
        escapeComponent(appVersion),
        apiLevel.toString(),
        cameraIds.joinToString(",") { escapeComponent(it) },
        escapeComponent(mode),
        resolution?.toString() ?: "-",
        fps.toString(),
        outputType.name
    ).joinToString("|")

    companion object {
        fun create(
            fingerprint: String,
            appVersion: String = "",
            apiLevel: Int,
            cameraIds: Collection<String>,
            mode: String,
            resolution: AdaptiveStreamSize?,
            fps: Int,
            outputType: AdaptiveOutputType
        ): AdaptiveCacheKey = AdaptiveCacheKey(
            fingerprint = fingerprint.trim(),
            appVersion = appVersion.trim(),
            apiLevel = apiLevel,
            // Pair/group identity must not depend on caller ordering.
            cameraIds = cameraIds.map { it.trim() }.filter { it.isNotEmpty() }
                .distinct().sorted(),
            mode = mode.trim().uppercase(),
            resolution = resolution,
            fps = fps,
            outputType = outputType
        )

        fun forAttempt(
            fingerprint: String,
            appVersion: String = "",
            apiLevel: Int,
            attempt: AdaptiveAttempt,
            resolution: AdaptiveStreamSize?,
            fps: Int,
            outputType: AdaptiveOutputType
        ): AdaptiveCacheKey = create(
            fingerprint = fingerprint,
            appVersion = appVersion,
            apiLevel = apiLevel,
            // Lens ids distinguish physical groups under one logical parent.
            cameraIds = attempt.openCameraIds + attempt.lensIds,
            mode = attempt.strategy.name,
            resolution = resolution,
            fps = fps,
            outputType = outputType
        )

        internal fun escapeComponent(value: String): String = buildString {
            for (ch in value) {
                when (ch) {
                    '%' -> append("%25")
                    '|' -> append("%7C")
                    ',' -> append("%2C")
                    '\n' -> append("%0A")
                    '\r' -> append("%0D")
                    else -> append(ch)
                }
            }
        }

        internal fun unescapeComponent(value: String): String {
            if (!value.contains('%')) return value
            val out = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val hex = if (value[i] == '%' && i + 2 < value.length) {
                    value.substring(i + 1, i + 3).toIntOrNull(16)
                } else {
                    null
                }
                if (hex != null) {
                    out.append(hex.toChar())
                    i += 3
                } else {
                    out.append(value[i])
                    i++
                }
            }
            return out.toString()
        }
    }
}

data class AdaptiveCacheEntry(
    val key: AdaptiveCacheKey,
    val outcome: AdaptiveCacheOutcome,
    val failureReason: AdaptiveFailureReason? = null,
    val recordedAtMs: Long,
    val expiresAtMs: Long? = null
) {
    val failureClass: AdaptiveFailureClass? get() = failureReason?.failureClass
    val isTemporaryFailure: Boolean
        get() = outcome == AdaptiveCacheOutcome.FAILURE &&
            failureClass == AdaptiveFailureClass.TEMPORARY

    fun isExpired(nowMs: Long): Boolean = expiresAtMs != null && nowMs >= expiresAtMs

    /** Single-line encoding for a prefs-agnostic string store. */
    fun encode(): String = listOf(
        key.encode(),
        outcome.name,
        failureReason?.name ?: "-",
        recordedAtMs.toString(),
        expiresAtMs?.toString() ?: "-"
    ).joinToString("~")

    companion object {
        fun decode(encoded: String): AdaptiveCacheEntry? {
            val parts = encoded.split("~")
            if (parts.size != 5) return null
            val keyParts = parts[0].split("|")
            if (keyParts.size != 9 || keyParts[0] != "v2") return null
            val apiLevel = keyParts[3].toIntOrNull() ?: return null
            val resolution = if (keyParts[6] == "-") {
                null
            } else {
                val wh = keyParts[6].split("x")
                if (wh.size != 2) return null
                val w = wh[0].toIntOrNull() ?: return null
                val h = wh[1].toIntOrNull() ?: return null
                AdaptiveStreamSize(w, h)
            }
            val fps = keyParts[7].toIntOrNull() ?: return null
            val outputType = AdaptiveOutputType.entries
                .firstOrNull { it.name == keyParts[8] } ?: return null
            val outcome = AdaptiveCacheOutcome.entries
                .firstOrNull { it.name == parts[1] } ?: return null
            val reason = if (parts[2] == "-") {
                null
            } else {
                AdaptiveFailureReason.entries.firstOrNull { it.name == parts[2] }
                    ?: return null
            }
            val recordedAt = parts[3].toLongOrNull() ?: return null
            val expiresAt = if (parts[4] == "-") null else parts[4].toLongOrNull()
                ?: return null
            return AdaptiveCacheEntry(
                key = AdaptiveCacheKey(
                    fingerprint = AdaptiveCacheKey.unescapeComponent(keyParts[1]),
                    appVersion = AdaptiveCacheKey.unescapeComponent(keyParts[2]),
                    apiLevel = apiLevel,
                    cameraIds = if (keyParts[4].isEmpty()) {
                        emptyList()
                    } else {
                        keyParts[4].split(",")
                            .map { AdaptiveCacheKey.unescapeComponent(it) }
                    },
                    mode = AdaptiveCacheKey.unescapeComponent(keyParts[5]),
                    resolution = resolution,
                    fps = fps,
                    outputType = outputType
                ),
                outcome = outcome,
                failureReason = reason,
                recordedAtMs = recordedAt,
                expiresAtMs = expiresAt
            )
        }
    }
}

/**
 * In-memory attempt cache with a prefs-agnostic export/import surface.
 *
 * The caller owns persistence (SharedPreferences, file, nothing): it stores
 * [exportPersistent] strings wherever it likes and feeds them back to
 * [importPersistent]. Temporary failures are deliberately excluded from the
 * persistent export, so a busy/disconnected camera can never become a
 * permanent "unsupported" verdict across process restarts. Successes and
 * deterministic failures are exported; the build fingerprint inside every
 * key invalidates them after an OS/HAL update.
 */
class AdaptiveAttemptCache(
    private val maxEntries: Int = 64,
    private val temporaryFailureTtlMs: Long = DEFAULT_TEMPORARY_FAILURE_TTL_MS
) {
    private val entries = LinkedHashMap<String, AdaptiveCacheEntry>()

    @Synchronized
    fun recordSuccess(key: AdaptiveCacheKey, nowMs: Long): AdaptiveCacheEntry {
        val entry = AdaptiveCacheEntry(key, AdaptiveCacheOutcome.SUCCESS, null, nowMs)
        put(entry)
        return entry
    }

    @Synchronized
    fun recordFailure(
        key: AdaptiveCacheKey,
        reason: AdaptiveFailureReason,
        nowMs: Long
    ): AdaptiveCacheEntry {
        val expiresAt = if (reason.failureClass == AdaptiveFailureClass.TEMPORARY) {
            nowMs + temporaryFailureTtlMs
        } else {
            null // Deterministic: remembered until the key itself changes.
        }
        val entry = AdaptiveCacheEntry(
            key, AdaptiveCacheOutcome.FAILURE, reason, nowMs, expiresAt
        )
        put(entry)
        return entry
    }

    @Synchronized
    fun entryFor(key: AdaptiveCacheKey, nowMs: Long): AdaptiveCacheEntry? {
        val entry = entries[key.encode()] ?: return null
        if (entry.isExpired(nowMs)) {
            entries.remove(key.encode())
            return null
        }
        return entry
    }

    fun decisionFor(key: AdaptiveCacheKey, nowMs: Long): AdaptiveCacheDecision =
        AdaptiveMultiCamera.cacheDecision(entryFor(key, nowMs), nowMs)

    /** Encoded entries safe to persist: successes + deterministic failures. */
    @Synchronized
    fun exportPersistent(nowMs: Long): List<String> {
        pruneExpired(nowMs)
        return entries.values
            .filter { !it.isTemporaryFailure }
            .map { it.encode() }
    }

    /** Loads previously exported entries; malformed/expired ones are dropped. */
    @Synchronized
    fun importPersistent(encoded: Collection<String>, nowMs: Long): Int {
        var imported = 0
        for (line in encoded) {
            val entry = AdaptiveCacheEntry.decode(line) ?: continue
            // Defence in depth: even a hand-edited store cannot resurrect a
            // temporary failure as a permanent verdict.
            if (entry.isTemporaryFailure || entry.isExpired(nowMs)) continue
            put(entry)
            imported++
        }
        return imported
    }

    @Synchronized
    fun pruneExpired(nowMs: Long): Int {
        val expired = entries.values.filter { it.isExpired(nowMs) }
            .map { it.key.encode() }
        expired.forEach { entries.remove(it) }
        return expired.size
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    private fun put(entry: AdaptiveCacheEntry) {
        // Re-insert so eviction drops the least recently recorded entry.
        entries.remove(entry.key.encode())
        entries[entry.key.encode()] = entry
        while (entries.size > maxEntries.coerceAtLeast(1)) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    companion object {
        const val DEFAULT_TEMPORARY_FAILURE_TTL_MS = 5 * 60 * 1000L
    }
}

/**
 * Runtime-failure retry gate for the adaptive experiment.
 *
 * A successful bind after a runtime failure does **not** clear the
 * failure count: that was a retry loop (fail -> bind succeeds -> count
 * reset -> fail -> ...). The count clears only on the explicit user
 * Retry, or after the experiment has then run stably for
 * [stableResetMs]. [onBindSuccess] merely starts/continues the stable
 * clock; callers may also call [onStableTick] from status updates so a
 * long stable run clears the count without needing another bind.
 */
class AdaptiveRuntimeRetryGate(
    private val stableResetMs: Long = DEFAULT_STABLE_RESET_MS
) {
    var failureCount: Int = 0
        private set
    private var stableSinceMs: Long = 0L

    enum class Decision { RETRY_ONCE, SUSPEND_SESSION }

    /** A bind succeeded: start the stable clock, never reset outright. */
    @Synchronized
    fun onBindSuccess(nowMs: Long) {
        if (failureCount > 0 && stableSinceMs == 0L) stableSinceMs = nowMs
        onStableTick(nowMs)
    }

    /** Returns true when a long stable run cleared the failure count. */
    @Synchronized
    fun onStableTick(nowMs: Long): Boolean {
        if (failureCount > 0 && stableSinceMs > 0L &&
            nowMs - stableSinceMs >= stableResetMs
        ) {
            failureCount = 0
            stableSinceMs = 0L
            return true
        }
        return false
    }

    /**
     * One runtime failure. The first may retry once; a second one —
     * even with a successful bind in between — suspends the experiment
     * for the session. Recording never retries in place.
     */
    @Synchronized
    fun onRuntimeFailure(nowMs: Long, recording: Boolean): Decision {
        onStableTick(nowMs)
        stableSinceMs = 0L
        failureCount += 1
        return if (failureCount < 2 && !recording) {
            Decision.RETRY_ONCE
        } else {
            Decision.SUSPEND_SESSION
        }
    }

    /** Explicit user Retry: the only immediate reset. */
    @Synchronized
    fun resetExplicit() {
        failureCount = 0
        stableSinceMs = 0L
    }

    companion object {
        const val DEFAULT_STABLE_RESET_MS = 5 * 60 * 1000L
    }
}

/**
 * Bind-in-flight gate for adaptive lens switches.
 *
 * During a long zoom animation the spring keeps publishing frames for
 * the same destination after the coalesce job has fired and the bind
 * is already running. Those frames must not schedule a second bind
 * for the lens already being bound. A different destination while a
 * bind runs becomes the single latest pending request, chained once
 * when the running bind finishes.
 */
class AdaptiveSwitchBindGate {
    private var scheduledLensId: String? = null
    private var runningLensId: String? = null

    /** Scheduled or running destination; both block a second swap. */
    val bindingLensId: String?
        @Synchronized get() = runningLensId ?: scheduledLensId
    var pendingLensId: String? = null
        private set

    enum class RequestDecision {
        /** Schedule the coalesce/bind for this lens. */
        SCHEDULE,

        /** Same lens already binding: update zoom only, bind nothing. */
        IGNORE_ALREADY_BINDING,

        /** Different lens while binding: keep as latest pending only. */
        PENDING_LATEST
    }

    @Synchronized
    fun request(lensId: String): RequestDecision = when {
        bindingLensId == lensId -> RequestDecision.IGNORE_ALREADY_BINDING
        bindingLensId != null -> {
            pendingLensId = lensId
            RequestDecision.PENDING_LATEST
        }
        else -> {
            // Reserve synchronously. The caller schedules the bind
            // in a coroutine; without this reservation every spring
            // frame before that coroutine runs could schedule another
            // partner swap, and concurrent third-camera opens stall
            // the HAL even though each individual swap is sequential.
            scheduledLensId = lensId
            RequestDecision.SCHEDULE
        }
    }

    /**
     * Marks [lensId] as running. A rapid A -> B destination change
     * inside A's coalesce window leaves A scheduled and B as the
     * latest pending target; the coalesce job then reads B as the
     * target to bind. That job must be able to promote B directly,
     * otherwise finishBind(A) silently drops B and the selected
     * lens (for example 0.5x) never actually enters.
     */
    @Synchronized
    fun beginBind(lensId: String): Boolean {
        if (runningLensId != null && runningLensId != lensId) return false
        if (scheduledLensId != null && scheduledLensId != lensId &&
            pendingLensId != lensId
        ) return false
        scheduledLensId = null
        runningLensId = lensId
        if (pendingLensId == lensId) pendingLensId = null
        return true
    }

    fun isRunning(lensId: String): Boolean =
        synchronized(this) { runningLensId == lensId }

    /**
     * Cancels only a scheduled-but-not-started bind. A running
     * partner swap must never be coroutine-cancelled halfway through
     * closing/opening devices; the latest destination is chained
     * after it instead.
     */
    @Synchronized
    fun cancelScheduled(lensId: String?): Boolean {
        if (lensId == null || scheduledLensId != lensId ||
            runningLensId != null
        ) return false
        scheduledLensId = null
        if (pendingLensId == lensId) pendingLensId = null
        return true
    }

    /**
     * Bind for [lensId] finished. Returns the latest different pending
     * lens to chain, or null. A pending request for the lens that just
     * bound is dropped, never rebound.
     */
    @Synchronized
    fun finishBind(lensId: String?): String? {
        if (scheduledLensId == lensId) scheduledLensId = null
        if (runningLensId == lensId) runningLensId = null
        val next = pendingLensId
        pendingLensId = null
        return next?.takeIf { it != lensId }
    }

    @Synchronized
    fun cancelPending() {
        pendingLensId = null
    }

    @Synchronized
    fun reset() {
        scheduledLensId = null
        runningLensId = null
        pendingLensId = null
    }
}



/**
 * Latest-wins coordinator for engine partner swaps.
 *
 * Every swap request gets a monotonically increasing ticket. The
 * caller that owns the swap mutex executes its own destination and
 * then chains only the newest pending destination. Callers queued
 * on the mutex behind it must not execute their intermediate
 * destination afterwards: opening that third sensor after the
 * latest destination already won is exactly the churn that stalls
 * the HAL. Teardown invalidates every ticket issued so far, so a
 * queued swap can never republish adaptive state on closed devices.
 */
class AdaptiveSwapCoordinator {
    data class Ticket(
        val sequence: Long,
        val generation: Long,
        val lensId: String,
        val zoom: Float
    )

    private var nextSequence = 0L
    private var latestSequence = 0L
    private var handledSequence = 0L
    private var generation = 0L
    private var pending: Ticket? = null

    @Synchronized
    fun request(lensId: String, zoom: Float, swapInFlight: Boolean): Ticket {
        val ticket = Ticket(++nextSequence, generation, lensId, zoom)
        latestSequence = ticket.sequence
        if (swapInFlight) pending = ticket
        return ticket
    }

    /**
     * True only for the newest unhandled ticket of the current
     * generation. Superseded queued callers return without swapping.
     */
    @Synchronized
    fun shouldExecute(ticket: Ticket): Boolean =
        ticket.generation == generation &&
            ticket.sequence > handledSequence &&
            ticket.sequence == latestSequence

    @Synchronized
    fun markHandled(ticket: Ticket) {
        if (ticket.sequence > handledSequence) {
            handledSequence = ticket.sequence
        }
        if (pending?.sequence?.let { it <= handledSequence } == true) {
            pending = null
        }
    }

    /** Newest pending destination newer than [handled], if any. */
    @Synchronized
    fun consumePendingAfter(handled: Ticket): Ticket? {
        val next = pending
        pending = null
        return next?.takeIf {
            it.generation == generation &&
                it.sequence > handled.sequence &&
                it.sequence == latestSequence
        }
    }

    /** Teardown: no ticket issued before this point may execute. */
    @Synchronized
    fun invalidate() {
        generation++
        handledSequence = latestSequence
        pending = null
    }

    @Synchronized
    fun isCurrent(ticket: Ticket): Boolean =
        ticket.generation == generation
}

/**
 * Why a partner swap did not complete. Only a true HAL/GL failure
 * earns backoff and an automatic retry: cancellation and teardown
 * (mode change, flip, bind, lifecycle) are the user/app moving on,
 * and recording them as failures would block the next legitimate
 * swap to the same lens.
 */
enum class AdaptiveSwapFailureKind {
    TRUE_FAILURE,
    CANCELLATION,
    TEARDOWN;

    val recordsBackoff: Boolean get() = this == TRUE_FAILURE
}

/**
 * Backoff for a failed partner swap. The spring zoom keeps
 * reporting the same outside-group destination every frame; without
 * this gate a HAL open failure (field log: Camera2 error 2,
 * ERROR_MAX_CAMERAS_IN_USE) was retried 48 times in about 25 s,
 * each attempt closing/recreating GL sources. The same destination
 * is suppressed briefly, a different destination is allowed at
 * once, and success clears the failure.
 *
 * Suppression alone is not enough: at a stationary zoom nobody
 * would retry when the backoff expires, leaving the anchor crop on
 * screen until the user touches zoom. [recordFailure] therefore
 * returns the delay after which the caller schedules one automatic
 * retry, doubling per consecutive failure (2/4/8/16 s) and giving
 * up after [MAX_AUTOMATIC_RETRIES] so a permanently failing HAL is
 * not reopened forever. A manual swap after that still attempts:
 * [shouldAttempt] only enforces the current delay.
 */
class AdaptiveSwapRetryGate(
    private val backoffMs: Long = DEFAULT_BACKOFF_MS
) {
    private var failedLensId: String? = null
    private var failedAtMs = Long.MIN_VALUE
    private var consecutiveFailures = 0
    private var suppressedLogged = false

    private fun currentDelayMs(): Long {
        if (consecutiveFailures <= 0) return 0L
        val shift = (consecutiveFailures - 1)
            .coerceAtMost(MAX_AUTOMATIC_RETRIES)
        return backoffMs shl shift
    }

    /** True when a swap to [lensId] may be attempted at [nowMs]. */
    @Synchronized
    fun shouldAttempt(lensId: String, nowMs: Long): Boolean {
        if (lensId != failedLensId) return true
        return nowMs - failedAtMs >= currentDelayMs()
    }

    /** True once per suppression window, so the log is not spammed. */
    @Synchronized
    fun shouldLogSuppression(lensId: String, nowMs: Long): Boolean {
        if (shouldAttempt(lensId, nowMs) || suppressedLogged) {
            return false
        }
        suppressedLogged = true
        return true
    }

    /**
     * Records a true failure and returns the delay after which one
     * automatic retry should be scheduled, or null when the retry
     * budget for this destination is exhausted.
     */
    @Synchronized
    fun recordFailure(lensId: String, nowMs: Long): Long? {
        consecutiveFailures = if (lensId == failedLensId) {
            consecutiveFailures + 1
        } else {
            1
        }
        failedLensId = lensId
        failedAtMs = nowMs
        suppressedLogged = false
        return if (consecutiveFailures <= MAX_AUTOMATIC_RETRIES) {
            currentDelayMs()
        } else {
            null
        }
    }

    @Synchronized
    fun recordSuccess() {
        failedLensId = null
        failedAtMs = Long.MIN_VALUE
        consecutiveFailures = 0
        suppressedLogged = false
    }

    companion object {
        const val DEFAULT_BACKOFF_MS = 2_000L
        const val MAX_AUTOMATIC_RETRIES = 4
    }
}

/**
 * Dedupe for stale/green recovery. GL status arrives about twice a
 * second; the same bad-sensor signature must be handled once, not
 * looped with a cache rewrite on every tick. If the identical
 * signature returns after a recovery attempt (the group did not
 * change), the caller escalates to the original route instead of
 * retrying forever. A cleared signature resets the attempt count.
 */
class AdaptiveRecoveryDedupe {
    enum class Decision { HANDLE, SUPPRESS, ESCALATE }

    private var signature: String? = null
    private var attempts = 0
    private var handling = false

    @Synchronized
    fun begin(nextSignature: String): Decision {
        if (handling) return Decision.SUPPRESS
        if (nextSignature != signature) {
            signature = nextSignature
            attempts = 0
        }
        attempts++
        handling = true
        return if (attempts > 1) Decision.ESCALATE else Decision.HANDLE
    }

    @Synchronized
    fun finish() {
        handling = false
    }

    @Synchronized
    fun clearIfHealthy(badLensIds: Set<String>) {
        if (badLensIds.isEmpty() && !handling) {
            signature = null
            attempts = 0
        }
    }

    @Synchronized
    fun reset() {
        signature = null
        attempts = 0
        handling = false
    }
}

/** Measured adaptive throughput over one acceptance/monitoring window. */
data class AdaptivePerformanceSample(
    val requestedFps: Int,
    val displayedSourceFps: Float,
    val drawnFps: Float,
    val frameAgeMs: Long,
    val frameAgeStartMs: Long = frameAgeMs,
    val windowMs: Long = 0L,
    val uploadMs: Float = 0f,
    val drawMs: Float = 0f
) {
    val frameAgeTrendMs: Long get() = frameAgeMs - frameAgeStartMs
    fun describe(): String =
        "requestedFps=$requestedFps displayedFps=${"%.1f".format(displayedSourceFps)} " +
            "drawnFps=${"%.1f".format(drawnFps)} frameAgeMs=$frameAgeMs " +
            "frameAgeTrendMs=$frameAgeTrendMs windowMs=$windowMs " +
            "uploadMs=${"%.2f".format(uploadMs)} drawMs=${"%.2f".format(drawMs)}"
}

data class AdaptivePerformanceVerdict(
    val accepted: Boolean,
    val reason: String,
    val requiredFps: Float,
    /** Just below target: measure once more instead of falling back. */
    val borderline: Boolean = false
)

/**
 * Acceptance is throughput, not merely "a frame arrived". A group must
 * sustain about 90% of the requested rate on both the displayed source
 * and the drawn output, without the displayed frame getting older over
 * the measurement window. The age ceiling is deliberately looser than
 * the FPS test (three frame intervals, at least 150 ms) so ordinary HAL
 * jitter does not reject a healthy 30/60 fps group, while the measured
 * Edge failure mode (30 requested, 7-8 delivered, commands lagging) is
 * rejected and the caller tries a smaller preview/group, then original.
 */
object AdaptivePerformancePolicy {
    const val REQUIRED_FRACTION = 0.90f

    /** 26 fps at a requested 30 (27 required) is borderline, not a reject. */
    const val BORDERLINE_TOLERANCE_FPS = 1.5f

    fun evaluate(sample: AdaptivePerformanceSample): AdaptivePerformanceVerdict {
        val requested = sample.requestedFps.coerceAtLeast(1)
        val required = requested * REQUIRED_FRACTION
        val maxAgeMs = maxOf(150L, (3_000L / requested))
        val reasons = mutableListOf<String>()
        if (!sample.displayedSourceFps.isFinite() ||
            sample.displayedSourceFps < required
        ) {
            reasons += "displayed source ${"%.1f".format(sample.displayedSourceFps)} fps " +
                "below ${"%.1f".format(required)} required"
        }
        if (!sample.drawnFps.isFinite() || sample.drawnFps < required) {
            reasons += "drawn ${"%.1f".format(sample.drawnFps)} fps " +
                "below ${"%.1f".format(required)} required"
        }
        if (sample.frameAgeMs < 0L || sample.frameAgeMs > maxAgeMs) {
            reasons += "displayed frame age ${sample.frameAgeMs} ms exceeds $maxAgeMs ms"
        }
        // Age may wobble by about one frame interval; a larger rise over
        // the window means the queue is accumulating delay.
        val maxTrendMs = maxOf(50L, 1_500L / requested)
        if (sample.frameAgeTrendMs > maxTrendMs) {
            reasons += "displayed frame age growing by " +
                "${sample.frameAgeTrendMs} ms over ${sample.windowMs} ms"
        }
        val slowest = minOf(sample.displayedSourceFps, sample.drawnFps)
        val borderline = reasons.isNotEmpty() && slowest.isFinite() &&
            slowest >= required - BORDERLINE_TOLERANCE_FPS &&
            sample.frameAgeMs in 0..maxAgeMs &&
            sample.frameAgeTrendMs <= maxTrendMs
        return AdaptivePerformanceVerdict(
            accepted = reasons.isEmpty(),
            reason = if (reasons.isEmpty()) {
                "performance accepted: ${sample.describe()}"
            } else if (borderline) {
                "performance borderline: ${reasons.joinToString("; ")}; " +
                    sample.describe()
            } else {
                "performance below target: ${reasons.joinToString("; ")}; " +
                    sample.describe()
            },
            requiredFps = required,
            borderline = borderline
        )
    }

    /**
     * Stable-group acceptance: every targeted sensor, not only the
     * displayed one, must sustain about 90% of the requested rate
     * while all of them stream. This is the proof that switching
     * inside the group will not collapse to the two-sensor rate
     * measured in the field (about 12 fps at a requested 30).
     */
    fun evaluateStableGroup(
        sample: AdaptivePerformanceSample,
        sourceFps: Map<String, Float>
    ): AdaptivePerformanceVerdict {
        val base = evaluate(sample)
        val required = sample.requestedFps.coerceAtLeast(1) *
            REQUIRED_FRACTION
        val slow = sourceFps.entries.filter { (_, fps) ->
            !fps.isFinite() || fps < required
        }
        if (slow.isEmpty()) return base
        val detail = slow.joinToString(",") { (id, fps) ->
            "$id=${"%.1f".format(fps)}fps"
        }
        val borderline = (base.accepted || base.borderline) &&
            slow.all { (_, fps) ->
                fps.isFinite() && fps >= required - BORDERLINE_TOLERANCE_FPS
            }
        return AdaptivePerformanceVerdict(
            accepted = false,
            reason = (if (borderline) {
                "performance borderline: stable group source(s) "
            } else {
                "performance below target: stable group source(s) "
            }) + "$detail below ${"%.1f".format(required)} required; " +
                sample.describe(),
            requiredFps = required,
            borderline = borderline
        )
    }

    /**
     * Attempt order rank: the largest concurrent group first (three
     * independent PRIVATE devices were never actually tried before
     * 1.12.8; the earlier three-sensor test was logical-physical YUV).
     * If it sustains the rate no pair swap is ever needed. Pairs then
     * follow in the zoom direction. Lower is tried earlier.
     */
    fun groupRank(
        groupFactors: List<Float>,
        desiredFactor: Float,
        displayZoom: Float
    ): Int {
        // Field evidence: adjacent pairs sustain the rate, while
        // invoking a third concurrent sensor can stall/black the
        // preview and force the original route. A working pair is
        // therefore always preferred; a larger group is only a
        // later candidate and must pass sustained proof on every
        // sensor before it is revealed.
        val sizeRank = when {
            groupFactors.size == 2 -> 0
            groupFactors.size > 2 -> 10
            else -> 100
        }
        val desiredIndex = groupFactors.indexOfFirst {
            kotlin.math.abs(it - desiredFactor) < 0.001f
        }
        val directionRank = when {
            desiredIndex < 0 -> 5
            displayZoom >= desiredFactor ->
                if (desiredIndex == 0) 0 else 1
            else -> if (desiredIndex == groupFactors.lastIndex) 0 else 1
        }
        return sizeRank + directionRank
    }

    /**
     * The single stream variant tried for one group: 1280x720 in
     * Photo, Video and Live alike (still capture keeps its own
     * full-resolution JPEG reader; the Video/Live encoder keeps the
     * negotiated output size and GL scales the pair stream to it).
     * Field evidence is that adjacent concurrent PRIVATE pairs
     * sustain the rate at 720p in Photo, while requiring both Video
     * sensors to stream at the exact negotiated 1080p/4K size let
     * ultra-wide+main open but made main+tele fail and restore the
     * old pair, so zooming to tele stayed a main-sensor crop.
     * Stability first: one adequate variant, no resolution ladder
     * after a rejection. A negotiated size smaller than 720p is
     * kept as-is instead of upscaling the camera stream.
     */
    fun singleVariantSize(
        enableStillCapture: Boolean,
        exact: AdaptiveStreamSize,
        commonSizes: Collection<AdaptiveStreamSize>
    ): AdaptiveStreamSize? {
        val stable = AdaptiveStreamSize(1280, 720)
        val wanted = if (!enableStillCapture &&
            exact.pixels < stable.pixels
        ) {
            exact
        } else {
            stable
        }
        return wanted.takeIf { it in commonSizes }
    }

    val highResolutionPreviewSize = AdaptiveStreamSize(1920, 1080)
    val stablePreviewSize = AdaptiveStreamSize(1280, 720)

    fun isHighResolutionPreviewSize(size: AdaptiveStreamSize?): Boolean =
        size == highResolutionPreviewSize

    /**
     * Ordered pair-stream sizes for one candidate. The experimental
     * high-resolution preview is Photo/Video only: 1920x1080 first,
     * then the stable 1280x720 pair stream for the same pair/mode if
     * 1080p cannot open or sustain the requested fps. Live keeps the
     * stable stream. With the option off this is exactly the previous
     * single stable variant.
     */
    fun previewVariantSizes(
        highResolutionPreview: Boolean,
        modeName: String,
        enableStillCapture: Boolean,
        exact: AdaptiveStreamSize,
        commonSizes: Collection<AdaptiveStreamSize>
    ): List<AdaptiveStreamSize> {
        val stable = singleVariantSize(
            enableStillCapture, exact, commonSizes
        )
        val highEligible = highResolutionPreview &&
            (enableStillCapture || modeName.equals("VIDEO", true)) &&
            highResolutionPreviewSize in commonSizes
        return if (highEligible) {
            listOfNotNull(highResolutionPreviewSize, stable).distinct()
        } else {
            listOfNotNull(stable)
        }
    }

    /**
     * Photo preview sizes, smallest adequate first. Still capture keeps
     * its own full-resolution JPEG reader, so the simultaneous preview
     * streams do not need to be 1920 wide: cap the long edge at 1280
     * (720p-class) and prefer the smallest common size that reaches that
     * target, then progressively smaller/larger fallbacks. Aspect must
     * match the negotiated Photo preview aspect.
     */
    fun photoPreviewSizeOrder(
        commonSizes: Collection<AdaptiveStreamSize>,
        exact: AdaptiveStreamSize,
        maxLongEdge: Int = 1280
    ): List<AdaptiveStreamSize> {
        if (exact.width <= 0 || exact.height <= 0) return emptyList()
        val exactAspect = exact.width.toFloat() / exact.height.toFloat()
        val scale = minOf(1f, maxLongEdge.toFloat() /
            maxOf(exact.width, exact.height).toFloat())
        val targetPixels = exact.pixels * scale * scale
        val matching = commonSizes.distinct().filter {
            it.width > 0 && it.height > 0 &&
                abs(it.width.toFloat() / it.height.toFloat() - exactAspect) < 0.02f
        }
        val adequate = matching.filter { it.pixels >= targetPixels * 0.92 }
            .sortedBy { it.pixels }
        val smaller = matching.filter { it.pixels < targetPixels * 0.92 }
            .sortedByDescending { it.pixels }
        return (adequate + smaller).distinct()
    }
}

/**
 * Perceived opening budget for the experiment. A valid group must be
 * found quickly; otherwise the caller shows the original route instead
 * of leaving the user waiting while every group/variant is explored.
 * The budget covers device open, session configure, frame proof and
 * the 850 ms performance-acceptance window. Recording reconfiguration
 * keeps its existing slightly longer hold budget.
 */
object AdaptiveOpeningPolicy {
    const val NON_RECORDING_BUDGET_MS = 3_500L
    const val RECORDING_BUDGET_MS = 4_000L

    /** Do not start another attempt unless frame/colour proof can fit. */
    const val MIN_ATTEMPT_REMAINING_MS = 900L

    /**
     * Reserve for frame + repeated colour proof before a group is
     * revealed. Performance acceptance itself is measured afterwards
     * in the background (see [AdaptiveAcceptancePolicy]) and never
     * blocks the preview, so it is not part of the opening reserve.
     */
    const val PERFORMANCE_ACCEPTANCE_MS = 700L

    fun budgetMs(preserveRecording: Boolean): Long =
        if (preserveRecording) RECORDING_BUDGET_MS
        else NON_RECORDING_BUDGET_MS

    fun canStartAttempt(remainingMs: Long): Boolean =
        remainingMs >= MIN_ATTEMPT_REMAINING_MS

    /**
     * Timeout for one opening stage, capped by both its normal cap and
     * the time that must remain for later stages (configure / frame
     * proof / acceptance). Zero means the deadline has effectively
     * passed for that stage.
     */
    fun stageTimeoutMs(
        remainingMs: Long,
        capMs: Long,
        reserveMs: Long
    ): Long = minOf(capMs, remainingMs - reserveMs).coerceAtLeast(0L)
}


/**
 * Non-blocking performance acceptance. After warmup the group is
 * already revealed (colour proof passed); throughput is measured for
 * at least [MEASUREMENT_MS] in the background while the preview keeps
 * running. A borderline result earns exactly one second measurement
 * instead of an immediate fallback, and a repeated borderline result
 * is temporary, never a permanent failure.
 */
object AdaptiveAcceptancePolicy {
    const val WARMUP_MS = 250L
    const val MEASUREMENT_MS = 2_000L
    const val MAX_MEASUREMENTS = 2

    enum class Decision { ACCEPT, MEASURE_AGAIN, REJECT }

    fun decide(verdict: AdaptivePerformanceVerdict, measurement: Int): Decision =
        when {
            verdict.accepted -> Decision.ACCEPT
            verdict.borderline && measurement < MAX_MEASUREMENTS ->
                Decision.MEASURE_AGAIN
            else -> Decision.REJECT
        }
}

/**
 * Pair-swap planning: the main (anchor) lens common to the current
 * and destination pairs keeps its device and surface; only the
 * other device is replaced. The anchor session is closed while the
 * new partner device opens and both sessions are then configured,
 * because Android's concurrent sequence is open every device first,
 * configure sessions afterwards: opening a partner beside an
 * already-configured anchor session fails with
 * ERROR_MAX_CAMERAS_IN_USE on field HALs. The anchor is the common
 * lens closest to 1x.
 */
object AdaptiveSwapPolicy {
    fun anchorLensId(
        currentLensIds: List<String>,
        destinationLensIds: List<String>,
        factorById: Map<String, Float>
    ): String? = currentLensIds.intersect(destinationLensIds.toSet())
        .minByOrNull { id ->
            kotlin.math.abs((factorById[id] ?: 1f) - 1f)
        }

    /** Lens to close when swapping [currentLensIds] to [destinationLensIds]. */
    fun partnerToReplace(
        currentLensIds: List<String>,
        destinationLensIds: List<String>,
        factorById: Map<String, Float>
    ): String? {
        val anchor = anchorLensId(currentLensIds, destinationLensIds, factorById)
            ?: return null
        return currentLensIds.firstOrNull { it != anchor }
    }

    /** Lens to open when swapping [currentLensIds] to [destinationLensIds]. */
    fun partnerToOpen(
        currentLensIds: List<String>,
        destinationLensIds: List<String>,
        factorById: Map<String, Float>
    ): String? {
        val anchor = anchorLensId(currentLensIds, destinationLensIds, factorById)
            ?: return null
        return destinationLensIds.firstOrNull { it != anchor }
    }

    /** Already-active group must never be reopened for a lens inside it. */
    fun isSameActiveGroup(
        activeLensIds: List<String>,
        desiredLensId: String
    ): Boolean = desiredLensId in activeLensIds
}

// Partner-switch diagnostic outcome (removed in 1.13.0): on the
// Motorola Edge 60 Pro the third openCamera is refused with
// ERROR_MAX_CAMERAS_IN_USE and an empty-list capture session fails,
// so partner-only sequencing is not a viable pair-change method.
// The adjacent-pair full rebind remains the method; do not retry
// three concurrent sensors or empty-session partner swaps there.

/**
 * Deferred pair-change and source-transition policy (1.13.0).
 *
 * Pair logic and in-pair thresholds are unchanged: this only decides
 * *when* a destination outside the active adjacent pair may start the
 * existing full pair rebind, and how the visible source transition is
 * colour-matched. Going up (for example [ultra-wide, main] -> tele)
 * the live main crop completes the animation/gesture first, so the
 * rebind happens at the requested zoom. Going down (for example
 * [main, tele] -> ultra-wide) an animation first reaches 1x live on
 * the main, then the pair changes and the same spring continues on
 * the ultra-wide; a pinch/slider changes on release, or after the
 * zoom has stayed below 1x for [STILL_BELOW_ONE_MS].
 */
enum class AdaptivePairChangeDirection { UP, DOWN }

enum class AdaptiveZoomInput { ANIMATION, GESTURE }

enum class AdaptiveDeferredDecision {
    /** Destination is inside the active pair: no pair change. */
    IN_PAIR,

    /** Keep the latest outside-pair destination, do not rebind yet. */
    DEFER,

    /** Start the existing full pair rebind now. */
    EXECUTE,

    /** A deferred change existed and the destination returned in-pair. */
    CANCEL
}

object AdaptiveDeferredPairChangePolicy {
    const val STILL_BELOW_ONE_MS = 200L
    const val MAIN_ZOOM = 1f

    fun direction(
        activePairFactors: List<Float>,
        destinationFactor: Float
    ): AdaptivePairChangeDirection? {
        if (activePairFactors.isEmpty() ||
            !destinationFactor.isFinite()
        ) return null
        return when {
            destinationFactor > activePairFactors.max() ->
                AdaptivePairChangeDirection.UP
            destinationFactor < activePairFactors.min() ->
                AdaptivePairChangeDirection.DOWN
            else -> null
        }
    }

    fun shouldExecute(
        direction: AdaptivePairChangeDirection,
        input: AdaptiveZoomInput,
        currentZoom: Float,
        animationFinished: Boolean,
        gestureReleased: Boolean,
        stillBelowOneMs: Long
    ): Boolean = when (direction) {
        AdaptivePairChangeDirection.UP ->
            animationFinished || gestureReleased
        AdaptivePairChangeDirection.DOWN -> when (input) {
            AdaptiveZoomInput.ANIMATION ->
                animationFinished || currentZoom <= MAIN_ZOOM + 0.001f
            AdaptiveZoomInput.GESTURE ->
                gestureReleased ||
                    (currentZoom < MAIN_ZOOM &&
                        stillBelowOneMs >= STILL_BELOW_ONE_MS)
        }
    }

    fun decide(
        activePairFactors: List<Float>,
        destinationFactor: Float,
        input: AdaptiveZoomInput,
        currentZoom: Float,
        animationFinished: Boolean,
        gestureReleased: Boolean,
        stillBelowOneMs: Long,
        hadDeferred: Boolean
    ): AdaptiveDeferredDecision {
        val direction = direction(activePairFactors, destinationFactor)
            ?: return if (hadDeferred) {
                AdaptiveDeferredDecision.CANCEL
            } else {
                AdaptiveDeferredDecision.IN_PAIR
            }
        return if (shouldExecute(
                direction, input, currentZoom, animationFinished,
                gestureReleased, stillBelowOneMs
            )
        ) {
            AdaptiveDeferredDecision.EXECUTE
        } else {
            AdaptiveDeferredDecision.DEFER
        }
    }

    /** Latest destination wins; an in-pair latest cancels the deferred one. */
    fun latestDestination(
        pendingLensId: String?,
        latestLensId: String,
        latestInActivePair: Boolean
    ): String? = if (latestInActivePair) null else latestLensId

    /** A shutter press while deferred/rebinding queues after the change. */
    fun queuePhotoBehindPairChange(
        deferredPending: Boolean,
        pairChangeInFlight: Boolean
    ): Boolean = deferredPending || pairChangeInFlight
}

/**
 * Colour matching for every visible adaptive source change, inside
 * and outside the pair. The old and new means are sampled over the
 * same field of view (each source cropped to the same display zoom);
 * the per-channel gain applied to the new source is clamped and
 * returns to 1.0 over about [GAIN_FADE_MS]. The optional crossfade
 * is separate and off by default.
 */
object AdaptiveSourceTransitionPolicy {
    const val GAIN_MIN = 0.7f
    const val GAIN_MAX = 1.4f
    const val GAIN_FADE_MS = 600L
    const val DEFAULT_CROSSFADE_MS = 120
    const val MIN_CROSSFADE_MS = 40
    const val MAX_CROSSFADE_MS = 500
    const val AE_SETTLE_MAX_EXTRA_MS = 250L

    fun normalizeCrossfadeMs(ms: Int): Int =
        ms.coerceIn(MIN_CROSSFADE_MS, MAX_CROSSFADE_MS)

    fun gains(oldMeanRgb: List<Float>, newMeanRgb: List<Float>): List<Float> {
        if (oldMeanRgb.size < 3 || newMeanRgb.size < 3) {
            return listOf(1f, 1f, 1f)
        }
        return (0..2).map { channel ->
            val old = oldMeanRgb[channel]
            val new = newMeanRgb[channel]
            if (!old.isFinite() || !new.isFinite() ||
                old < 0.03f || new < 0.03f
            ) {
                1f
            } else {
                (old / new).coerceIn(GAIN_MIN, GAIN_MAX)
            }
        }
    }

    /** Gain at [elapsedMs] after the change, easing back to exactly 1. */
    fun gainAt(initialGain: Float, elapsedMs: Long): Float {
        if (elapsedMs <= 0L) return initialGain
        if (elapsedMs >= GAIN_FADE_MS) return 1f
        val p = elapsedMs.toFloat() / GAIN_FADE_MS.toFloat()
        val eased = p * p * (3f - 2f * p)
        return initialGain + (1f - initialGain) * eased
    }

    fun crossfadeAlpha(
        enabled: Boolean,
        durationMs: Int,
        elapsedMs: Long
    ): Float {
        if (!enabled) return 1f
        val duration = normalizeCrossfadeMs(durationMs).toLong()
        if (elapsedMs <= 0L) return 0f
        if (elapsedMs >= duration) return 1f
        val p = elapsedMs.toFloat() / duration.toFloat()
        return p * p * (3f - 2f * p)
    }

    /**
     * Hold reveal gate: a recent frame whose AE is converged/locked,
     * but never wait more than [AE_SETTLE_MAX_EXTRA_MS] extra for it.
     */
    fun revealHold(
        recentFrame: Boolean,
        aeConvergedOrLocked: Boolean,
        waitedExtraMs: Long
    ): Boolean = recentFrame &&
        (aeConvergedOrLocked || waitedExtraMs >= AE_SETTLE_MAX_EXTRA_MS)
}

/**
 * Sustained proof required before a group larger than a pair may be
 * revealed. Frame/colour proof alone is not enough: field devices
 * delivered one frame from a third sensor, then stalled when it was
 * invoked. Every sensor must keep delivering at about 90% of the
 * requested rate for the whole proof window; otherwise the larger
 * group is remembered as failed and the adjacent pair is used.
 */
object AdaptiveLargeGroupProofPolicy {
    const val PROOF_MS = 800L
    const val MIN_PROOF_MS = 500L

    fun evaluate(
        requestedFps: Int,
        windowMs: Long,
        framesByLensId: Map<String, Long>,
        recentLensIds: Set<String>
    ): Boolean {
        if (requestedFps <= 0 || windowMs < MIN_PROOF_MS ||
            framesByLensId.size <= 2
        ) return false
        val requiredFrames =
            requestedFps * AdaptivePerformancePolicy.REQUIRED_FRACTION *
                windowMs / 1_000f
        return framesByLensId.all { (id, frames) ->
            id in recentLensIds && frames >= requiredFrames
        }
    }
}

/**
 * Destination-aware recovery choices. Acceptance/downgrade must not
 * strand the user on a pair that no longer contains the lens their
 * zoom destination selected (the 0.5x chip shown while the ultra-wide
 * had just been removed), and a stale/dead sensor must be detected
 * from frame age long before the 2 s acceptance verdict.
 */
object AdaptiveRecoveryPolicy {
    const val STALE_SENSOR_MS = 900L

    fun staleLensIds(
        frameAgeMsByLensId: Map<String, Long>,
        groupAgeMs: Long
    ): Set<String> =
        if (groupAgeMs < STALE_SENSOR_MS) emptySet()
        else frameAgeMsByLensId.filterValues {
            it < 0L || it > STALE_SENSOR_MS
        }.keys

    /** Adjacent pair containing [destinationLensId], anchor-closest. */
    fun pairContaining(
        effectiveLensIds: List<String>,
        groupLensIds: List<String>,
        destinationLensId: String?,
        factorById: Map<String, Float>
    ): List<String>? {
        if (destinationLensId == null) return null
        return effectiveLensIds.zipWithNext()
            .map { listOf(it.first, it.second) }
            .filter { pair ->
                destinationLensId in pair &&
                    pair.all { it in groupLensIds }
            }
            .minByOrNull { pair ->
                pair.minOf {
                    kotlin.math.abs((factorById[it] ?: 1f) - 1f)
                }
            }
    }

    fun needsChainSwap(
        activeLensIds: List<String>,
        destinationLensId: String?
    ): Boolean =
        destinationLensId != null && destinationLensId !in activeLensIds
}

/**
 * The one place adaptive switch thresholds are configured. A lens
 * threshold defaults to its optical factor: the app, not the HAL,
 * decides which sensor is shown and GL crop provides the zoom between
 * sensors. [thresholdOverrides] exists for a future measured/profile
 * value per lens id; empty means optical everywhere.
 */
data class AdaptiveThresholdConfig(
    val prewarmMarginFraction: Float = 0.10f,
    val hysteresisFraction: Float = 0.03f,
    val oldTargetDwellMs: Long = 800L,
    val sustainedPrewarmMs: Long = 250L,
    val minTargetDwellMs: Long = 650L,
    val desiredCoalesceMs: Long = 180L,
    val thresholdOverrides: Map<String, Float> = emptyMap()
) {
    fun thresholdFor(lensId: String, opticalFactor: Float): Float =
        thresholdOverrides[lensId]?.takeIf { it.isFinite() && it > 0f }
            ?: opticalFactor
}

data class AdaptiveVisibleTargetDecision(
    val desiredIndex: Int,
    val prewarmIndex: Int?,
    val targetIndices: Set<Int>,
    /** Source GL should display once it has a fresh frame. */
    val requestIndex: Int,
    val reason: String
)

/**
 * Visible-target-only repeating-request policy.
 *
 * The session is configured with every lens output, but at most two
 * sensors are ever targeted by the repeating request: the visible one
 * and, briefly, one neighbour. The neighbour is added when zoom
 * approaches its threshold (about 10% margin, direction-aware, with
 * hysteresis on the way back), or immediately when zoom has crossed
 * the threshold (including a fast gesture that skips a sensor: the
 * destination is targeted directly, never the skipped intermediate).
 * GL keeps showing the visible sensor, digitally cropped, until a
 * fresh frame from the destination arrives; only then does the
 * displayed source change. After that switch the old sensor stays
 * targeted only through a short dwell / hysteresis band, then its
 * target is removed. No camera or session is closed or reconfigured
 * for any of this: the caller only calls setRepeatingRequest.
 */
object AdaptiveVisibleTargetPolicy {
    val config = AdaptiveThresholdConfig()

    fun desiredIndex(
        thresholds: List<Float>,
        displayZoom: Float,
        visibleIndex: Int,
        config: AdaptiveThresholdConfig = this.config
    ): Int {
        if (thresholds.isEmpty() || !displayZoom.isFinite()) return -1
        var index = thresholds.indexOfLast { displayZoom >= it }
            .coerceAtLeast(0)
        if (visibleIndex in thresholds.indices && index < visibleIndex &&
            displayZoom >= thresholds[visibleIndex] *
                (1f - config.hysteresisFraction)
        ) {
            index = visibleIndex
        }
        return index
    }

    fun decide(
        thresholds: List<Float>,
        displayZoom: Float,
        previousZoom: Float,
        visibleIndex: Int,
        currentTargetIndices: Set<Int>,
        displayedSwitchAtMs: Long = 0L,
        nowMs: Long = 0L,
        config: AdaptiveThresholdConfig = this.config
    ): AdaptiveVisibleTargetDecision {
        require(thresholds.isNotEmpty()) { "at least one lens threshold" }
        val desired = desiredIndex(thresholds, displayZoom, visibleIndex, config)
        if (visibleIndex !in thresholds.indices) {
            return AdaptiveVisibleTargetDecision(
                desiredIndex = desired,
                prewarmIndex = null,
                targetIndices = setOf(desired),
                requestIndex = desired,
                reason = "initial visible sensor"
            )
        }
        if (desired != visibleIndex) {
            return AdaptiveVisibleTargetDecision(
                desiredIndex = desired,
                prewarmIndex = desired,
                // Fast zoom skipping a sensor goes straight to the
                // destination; the visible sensor stays targeted (and
                // cropped) until the destination frame is fresh.
                targetIndices = setOf(visibleIndex, desired),
                requestIndex = desired,
                reason = if (abs(desired - visibleIndex) > 1) {
                    "fast zoom skips intermediate sensor"
                } else {
                    "zoom crossed threshold"
                }
            )
        }
        val direction = when {
            displayZoom > previousZoom * 1.001f -> 1
            displayZoom < previousZoom * 0.999f -> -1
            else -> 0
        }
        val margin = config.prewarmMarginFraction
        val hysteresis = config.hysteresisFraction
        var candidate: Int? = null
        var reason = "visible sensor only"
        // Approaching the next threshold from below.
        val next = visibleIndex + 1
        if (next in thresholds.indices) {
            val threshold = thresholds[next]
            val addAt = threshold * (1f - margin)
            val keepAt = threshold * (1f - margin - hysteresis)
            val alreadyTargeted = next in currentTargetIndices
            if (displayZoom >= addAt && displayZoom < threshold &&
                (direction > 0 ||
                    (direction == 0 && alreadyTargeted &&
                        displayedSwitchAtMs <= 0L))
            ) {
                candidate = next
                reason = "prewarm next sensor approaching threshold"
            } else if (alreadyTargeted && direction < 0 &&
                displayZoom >= keepAt && displayZoom < threshold &&
                displayedSwitchAtMs <= 0L
            ) {
                // Zoom reversed inside the hysteresis band: keep the
                // prewarm briefly instead of flapping the target.
                candidate = next
                reason = "prewarm kept through hysteresis after reversal"
            }
        }
        // Approaching the switch-down threshold from above.
        val previous = visibleIndex - 1
        if (candidate == null && previous in thresholds.indices) {
            val downThreshold = thresholds[visibleIndex] * (1f - hysteresis)
            val addAt = downThreshold * (1f + margin)
            val keepAt = downThreshold * (1f + margin + hysteresis)
            val alreadyTargeted = previous in currentTargetIndices
            if (displayZoom <= addAt && displayZoom >= downThreshold &&
                (direction < 0 ||
                    (direction == 0 && alreadyTargeted &&
                        displayedSwitchAtMs <= 0L))
            ) {
                candidate = previous
                reason = "prewarm previous sensor approaching threshold"
            } else if (alreadyTargeted && direction > 0 &&
                displayZoom <= keepAt && displayZoom >= downThreshold &&
                displayedSwitchAtMs <= 0L
            ) {
                candidate = previous
                reason = "prewarm kept through hysteresis after reversal"
            }
        }
        if (candidate != null) {
            return AdaptiveVisibleTargetDecision(
                desiredIndex = desired,
                prewarmIndex = candidate,
                targetIndices = setOf(visibleIndex, candidate),
                requestIndex = visibleIndex,
                reason = reason
            )
        }
        // Just switched: retain the old target through the dwell /
        // hysteresis band so an immediate reversal does not need a
        // cold sensor, then remove it. Moving decisively beyond the
        // band removes it at once.
        val old = currentTargetIndices.firstOrNull { it != visibleIndex }
        if (old != null && old in thresholds.indices &&
            displayedSwitchAtMs > 0L &&
            nowMs - displayedSwitchAtMs < config.oldTargetDwellMs
        ) {
            val beyondBand = when {
                old < visibleIndex ->
                    displayZoom >= thresholds[visibleIndex] *
                        (1f + hysteresis)
                old > visibleIndex ->
                    displayZoom <= thresholds[visibleIndex] *
                        (1f - hysteresis) * (1f - hysteresis)
                else -> true
            }
            if (!beyondBand) {
                return AdaptiveVisibleTargetDecision(
                    desiredIndex = desired,
                    prewarmIndex = old,
                    targetIndices = setOf(visibleIndex, old),
                    requestIndex = visibleIndex,
                    reason = "old sensor retained through switch hysteresis"
                )
            }
        }
        return AdaptiveVisibleTargetDecision(
            desiredIndex = desired,
            prewarmIndex = null,
            targetIndices = setOf(visibleIndex),
            requestIndex = visibleIndex,
            reason = reason
        )
    }
}


/**
 * Runtime proof that a targeted neighbour actually delivers frames.
 *
 * Field evidence (Edge 60 Pro, 1.12.3): a group can be accepted on the
 * visible sensor, prewarm targets can be added correctly, and the HAL
 * can still deliver zero frames from the neighbour while reporting a
 * capture failure for it on every frame. The old code then stayed on
 * the visible sensor with ever-deeper GL crop forever (0.6x framed
 * like 1x, 3x never reached). This policy bounds that state: one
 * fresh-builder reissue, then — if the sensor the user actually asked
 * for still has not delivered — fallback to the original route, which
 * is remembered as unsupported for this build + app version. A mere
 * prewarm that never delivers is dropped instead of failing the group
 * while the visible sensor is still the desired one.
 */
object AdaptiveTargetWatchdogPolicy {
    enum class Action { NONE, REISSUE, DROP_PREWARM, FALLBACK }

    const val DESIRED_REISSUE_MS = 600L
    const val DESIRED_FALLBACK_MS = 1_500L
    const val PREWARM_REISSUE_MS = 900L
    const val PREWARM_DROP_MS = 2_000L

    fun decide(
        targetedAgeMs: Long,
        framesSinceTargeted: Long,
        isDesiredSensor: Boolean,
        reissueCount: Int,
        lastFrameAgeMs: Long = -1L
    ): Action {
        if (targetedAgeMs < 0L) return Action.NONE
        // Silence is measured from targeting when nothing arrived, or
        // from the last delivered frame when a sensor delivered a few
        // frames and then died (tele in the field log).
        val silenceMs = if (framesSinceTargeted > 0L) {
            if (lastFrameAgeMs in 0..250L) return Action.NONE
            lastFrameAgeMs
        } else targetedAgeMs
        if (silenceMs < 0L) return Action.NONE
        return if (isDesiredSensor) {
            when {
                silenceMs >= DESIRED_FALLBACK_MS -> Action.FALLBACK
                silenceMs >= DESIRED_REISSUE_MS &&
                    reissueCount == 0 -> Action.REISSUE
                else -> Action.NONE
            }
        } else {
            when {
                silenceMs >= PREWARM_DROP_MS -> Action.DROP_PREWARM
                silenceMs >= PREWARM_REISSUE_MS &&
                    reissueCount == 0 -> Action.REISSUE
                else -> Action.NONE
            }
        }
    }
}

/**
 * Aggregates per-frame physical capture failures.
 *
 * A logical multi-camera can report a failure for an inactive
 * physical camera on every frame while the logical result completes
 * normally. Logging (and synchronously querying GL status) for each
 * one flooded the camera handler in 1.12.3 — 1,726 lines in one
 * session — delaying target changes behind failure handling. Count
 * instead, log at most one summary per second, and never let a
 * completed logical result reset the physical-failure evidence.
 */
class AdaptiveCaptureFailureAggregator(
    private val logIntervalMs: Long = 1_000L
) {
    data class Summary(
        val total: Long,
        val sinceLastLog: Long,
        val byPhysicalId: Map<String, Long>,
        val lastReason: Int,
        val lastPhysicalId: String?,
        val lastWasImageCaptured: Boolean
    )

    private var total = 0L
    private var sinceLastLog = 0L
    private var lastLogMs = 0L
    private val byPhysicalId = mutableMapOf<String, Long>()

    /** Returns a summary to log, or null when throttled. */
    fun record(
        nowMs: Long,
        reason: Int,
        physicalId: String?,
        wasImageCaptured: Boolean
    ): Summary? {
        total++
        sinceLastLog++
        val key = physicalId ?: "logical"
        byPhysicalId[key] = (byPhysicalId[key] ?: 0L) + 1L
        if (lastLogMs > 0L && nowMs - lastLogMs < logIntervalMs) {
            return null
        }
        lastLogMs = nowMs
        val summary = Summary(
            total = total,
            sinceLastLog = sinceLastLog,
            byPhysicalId = byPhysicalId.toMap(),
            lastReason = reason,
            lastPhysicalId = physicalId,
            lastWasImageCaptured = wasImageCaptured
        )
        sinceLastLog = 0L
        return summary
    }

    fun countFor(physicalId: String?): Long =
        byPhysicalId[physicalId ?: "logical"] ?: 0L

    fun resetFor(physicalId: String?) {
        byPhysicalId.remove(physicalId ?: "logical")
    }

    fun reset() {
        total = 0L
        sinceLastLog = 0L
        lastLogMs = 0L
        byPhysicalId.clear()
    }
}

/**
 * Coalesces rapid repeating-request target changes: only the latest
 * pending target set may be applied. Applying every intermediate set
 * queued on the camera handler (chip tap: [0] -> [0,3] -> [0,2] ->
 * [0] within 66 ms in the field log) churns HAL physical streams and
 * can leave the builder targeting a stale set.
 */
class AdaptiveTargetCoalescer {
    private var sequence = 0L

    /** Token for a newly requested target set; invalidates older ones. */
    fun next(): Long = ++sequence

    fun isLatest(token: Long): Boolean = token == sequence

    fun invalidate() {
        sequence++
    }
}



/**
 * Field-of-view mapping for logical-physical streams.
 *
 * Android requires non-RAW physical streams to have the same FOV as
 * the logical stream, clamped to the physical camera's own maximum /
 * minimum FOV. With CONTROL_ZOOM_RATIO=1 the ultra-wide physical
 * stream is therefore cropped to the main (1x) FOV: showing it with
 * a GL crop of displayZoom/0.5 made 0.6x look like ~1x, and switching
 * back to main at 1x appeared to de-zoom. Requesting the logical
 * zoom ratio at the widest lens factor in the group gives the
 * ultra-wide its full FOV while main/tele clamp to their native
 * full FOV, which is exactly the per-sensor framing GL crop assumes.
 *
 * [effectiveFactor] verifies that from capture-result metadata
 * (physical crop region + physical zoom ratio + focal length +
 * sensor size + active array, per the Android FOV equation), with
 * the stream aspect applied to the crop region, so a HAL that crops
 * differently is mapped by its real FOV instead of the optical
 * estimate and switches do not jump.
 */
data class AdaptiveSensorFov(
    val lensId: String,
    val focalMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val activeWidth: Int,
    val activeHeight: Int
)

object AdaptiveFovPolicy {
    /** Logical zoom ratio that leaves every group lens at native FOV. */
    fun logicalZoomRatioForGroup(
        lensFactors: List<Float>,
        logicalMinZoom: Float,
        logicalMaxZoom: Float
    ): Float {
        val widest = lensFactors.filter { it.isFinite() && it > 0f }
            .minOrNull() ?: 1f
        val low = if (logicalMinZoom.isFinite() && logicalMinZoom > 0f) {
            logicalMinZoom
        } else {
            widest
        }
        val high = if (logicalMaxZoom.isFinite() &&
            logicalMaxZoom >= low
        ) {
            logicalMaxZoom
        } else {
            maxOf(low, widest)
        }
        return widest.coerceIn(low, high)
    }

    private fun tanHalfFov(
        sensor: AdaptiveSensorFov,
        cropWidth: Int,
        cropHeight: Int,
        physicalZoomRatio: Float,
        streamWidth: Int,
        streamHeight: Int
    ): Pair<Double, Double>? {
        if (sensor.focalMm <= 0f || sensor.sensorWidthMm <= 0f ||
            sensor.sensorHeightMm <= 0f || sensor.activeWidth <= 0 ||
            sensor.activeHeight <= 0 || cropWidth <= 0 ||
            cropHeight <= 0 || streamWidth <= 0 || streamHeight <= 0
        ) return null
        val zoom = if (physicalZoomRatio.isFinite() &&
            physicalZoomRatio > 0f
        ) physicalZoomRatio.toDouble() else 1.0
        // The stream further crops the crop region to its aspect.
        val streamAspect = streamWidth.toDouble() / streamHeight
        val cropAspect = cropWidth.toDouble() / cropHeight
        val visibleW: Double
        val visibleH: Double
        if (cropAspect > streamAspect) {
            visibleH = cropHeight.toDouble()
            visibleW = visibleH * streamAspect
        } else {
            visibleW = cropWidth.toDouble()
            visibleH = visibleW / streamAspect
        }
        val tanH = visibleW * sensor.sensorWidthMm /
            (2.0 * zoom * sensor.activeWidth * sensor.focalMm)
        val tanV = visibleH * sensor.sensorHeightMm /
            (2.0 * zoom * sensor.activeHeight * sensor.focalMm)
        if (tanH <= 0.0 || tanV <= 0.0) return null
        return tanH to tanV
    }

    /**
     * Effective magnification of [sensor]'s stream relative to the
     * [reference] lens at full FOV (the 1x main), from its physical
     * capture-result crop region and zoom ratio. Null when metadata
     * is incomplete; caller keeps the optical factor then.
     */
    fun effectiveFactor(
        sensor: AdaptiveSensorFov,
        reference: AdaptiveSensorFov,
        cropWidth: Int,
        cropHeight: Int,
        physicalZoomRatio: Float,
        streamWidth: Int,
        streamHeight: Int
    ): Float? {
        val actual = tanHalfFov(
            sensor, cropWidth, cropHeight, physicalZoomRatio,
            streamWidth, streamHeight
        ) ?: return null
        val ref = tanHalfFov(
            reference, reference.activeWidth, reference.activeHeight,
            1f, streamWidth, streamHeight
        ) ?: return null
        val factor = kotlin.math.sqrt(
            (ref.first / actual.first) * (ref.second / actual.second)
        )
        return factor.toFloat().takeIf {
            it.isFinite() && it in 0.05f..100f
        }
    }
}

/**
 * Anti-churn gate for repeating-request target sets.
 *
 * Field evidence (Edge 60 Pro, 1.12.4): target sets changed every
 * 20-300 ms while the zoom spring animated through intermediate
 * values. A physical sensor that was removed from the repeating
 * request and later re-added in the same session then reported
 * capture failures and delivered no frames. This gate therefore
 * coalesces on the final destination: a crossed-threshold desired
 * sensor is added promptly (only a short coalesce after the previous
 * change), while a mere prewarm add/remove must be sustained and must
 * respect a minimum dwell between target-set changes. Intermediate
 * animation values can replace the pending set, never reach the HAL.
 */
class AdaptiveTargetChurnGate(
    private val config: AdaptiveThresholdConfig =
        AdaptiveThresholdConfig()
) {
    enum class Action { APPLY, DEFER, NOOP }
    data class Decision(val action: Action, val delayMs: Long = 0L)

    private var lastAppliedAtMs: Long = -1L
    private var pendingTargets: Set<String>? = null
    private var pendingSinceMs: Long = 0L

    fun markApplied(nowMs: Long) {
        lastAppliedAtMs = nowMs
        pendingTargets = null
    }

    fun cancelPending() {
        pendingTargets = null
    }

    fun reset(nowMs: Long = -1L) {
        lastAppliedAtMs = nowMs
        pendingTargets = null
    }

    fun request(
        nowMs: Long,
        currentTargets: Set<String>,
        proposedTargets: Set<String>,
        visibleLensId: String?,
        desiredLensId: String?
    ): Decision {
        if (proposedTargets == currentTargets) {
            pendingTargets = null
            return Decision(Action.NOOP)
        }
        if (pendingTargets != proposedTargets) {
            pendingTargets = proposedTargets
            pendingSinceMs = nowMs
        }
        val sinceApplied = if (lastAppliedAtMs < 0L) Long.MAX_VALUE
            else nowMs - lastAppliedAtMs
        val sustainedMs = nowMs - pendingSinceMs
        val desiredCrossed = desiredLensId != null &&
            desiredLensId != visibleLensId &&
            desiredLensId in proposedTargets
        val delay = if (desiredCrossed) {
            // Final destination wins promptly; only coalesce a burst
            // of destination reversals right after a target change.
            (config.desiredCoalesceMs - sinceApplied).coerceAtLeast(0L)
        } else {
            maxOf(
                config.sustainedPrewarmMs - sustainedMs,
                config.minTargetDwellMs - sinceApplied
            ).coerceAtLeast(0L)
        }
        return if (delay <= 0L) Decision(Action.APPLY)
            else Decision(Action.DEFER, delay)
    }
}

/**
 * A sensor removed from the repeating request is "spent" for the
 * rest of that adaptive session: re-adding it in the same session is
 * exactly what killed it on Edge (capture failures, then silence).
 * It may only return as the initial sensor of a cleanly restarted
 * group, or the original route takes over.
 */
object AdaptiveSpentSensorPolicy {
    enum class Action { NONE, RESTART_GROUP }
    fun decide(
        desiredLensId: String?,
        visibleLensId: String?,
        spentLensIds: Set<String>
    ): Action = if (desiredLensId != null &&
        desiredLensId != visibleLensId &&
        desiredLensId in spentLensIds
    ) Action.RESTART_GROUP else Action.NONE

    /** Prewarm may never resurrect a spent sensor in this session. */
    fun stripSpentPrewarm(
        proposedTargets: Set<String>,
        visibleLensId: String?,
        spentLensIds: Set<String>
    ): Set<String> = proposedTargets.filter {
        it == visibleLensId || it !in spentLensIds
    }.toSet().ifEmpty { setOfNotNull(visibleLensId) }
}

/**
 * Recovery after a targeted sensor dies (repeated capture failures
 * with no delivered frames, or watchdog silence). The first death
 * gets one clean group restart with the desired sensor initial; a
 * second death shortly after that restart is a repeated failure and
 * only then becomes the persistent unsupported verdict. A spent
 * sensor returning is not a death and always restarts cleanly.
 */
object AdaptiveSensorRecoveryPolicy {
    enum class Action { RESTART_GROUP, FALLBACK_UNSUPPORTED }
    const val REPEATED_DEATH_WINDOW_MS = 120_000L
    const val CAPTURE_FAILURE_RECOVERY_COUNT = 8L

    fun decide(
        nowMs: Long,
        sensorDied: Boolean,
        previousDeathAtMs: Long
    ): Action = if (sensorDied && previousDeathAtMs > 0L &&
        nowMs - previousDeathAtMs < REPEATED_DEATH_WINDOW_MS
    ) Action.FALLBACK_UNSUPPORTED else Action.RESTART_GROUP

    /** Repeated failures only prove death when frames are not flowing. */
    fun captureFailuresProveDeath(
        failureCount: Long,
        framesSinceTargeted: Long
    ): Boolean = failureCount >= CAPTURE_FAILURE_RECOVERY_COUNT &&
        framesSinceTargeted <= 2L
}

/**
 * Persistent "this device/group does not work" marker identity. The
 * build fingerprint and app version are part of the key, so an OS or
 * app update retries the experiment; until then (or explicit Retry)
 * opening goes straight to the original route with no attempts.
 */
object AdaptiveUnsupportedPolicy {
    fun key(
        fingerprint: String,
        appVersion: String,
        modeName: String,
        resolution: AdaptiveStreamSize?,
        fps: Int,
        stillCapture: Boolean
    ): String = listOf(
        "unsupported-v4-colour-proof",
        AdaptiveCacheKey.escapeComponent(fingerprint),
        AdaptiveCacheKey.escapeComponent(appVersion),
        AdaptiveCacheKey.escapeComponent(modeName.uppercase()),
        resolution?.toString() ?: "-",
        fps.toString(),
        if (stillCapture) "still" else "stream"
    ).joinToString("|")
}

/**
 * Whether a YUV_420_888 image can be uploaded without a per-pixel CPU
 * repack. Direct means: Y is one byte per sample (texture width is the
 * row stride, shader scales x by [yScaleX]) and chroma is semi-planar
 * with two bytes per sample starting at the U plane (one
 * LUMINANCE_ALPHA texture whose width is rowStride/2, shader scales x
 * by [uvScaleX]). Anything else falls back to the bounded repack.
 */
data class AdaptiveYuvUploadLayout(
    val direct: Boolean,
    val yTextureWidth: Int,
    val uvTextureWidth: Int,
    val yScaleX: Float,
    val uvScaleX: Float,
    val yOffsetX: Float = 0f,
    val uvOffsetX: Float = 0f,
    val reason: String
)

object AdaptiveYuvLayoutPolicy {
    fun decide(
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uRowStride: Int,
        uPixelStride: Int,
        vRowStride: Int,
        vPixelStride: Int
    ): AdaptiveYuvUploadLayout {
        val chromaW = (width + 1) / 2
        val yDirect = width > 0 && height > 0 && yPixelStride == 1 &&
            yRowStride >= width
        val uvDirect = chromaW > 0 && uPixelStride == 2 &&
            vPixelStride == 2 && uRowStride == vRowStride &&
            uRowStride >= chromaW * 2 && uRowStride % 2 == 0
        return if (yDirect && uvDirect) {
            AdaptiveYuvUploadLayout(
                direct = true,
                yTextureWidth = yRowStride,
                uvTextureWidth = uRowStride / 2,
                // Texel-centre mapping into the padded texture.
                yScaleX = (width - 1).coerceAtLeast(0).toFloat() /
                    yRowStride.toFloat(),
                uvScaleX = (chromaW - 1).coerceAtLeast(0).toFloat() /
                    (uRowStride / 2).toFloat(),
                yOffsetX = 0.5f / yRowStride.toFloat(),
                uvOffsetX = 0.5f / (uRowStride / 2).toFloat(),
                reason = "direct planes yRowStride=$yRowStride " +
                    "uvRowStride=$uRowStride"
            )
        } else {
            AdaptiveYuvUploadLayout(
                direct = false,
                yTextureWidth = width,
                uvTextureWidth = chromaW,
                yScaleX = 1f,
                uvScaleX = 1f,
                reason = "repack fallback yStride=$yRowStride/$yPixelStride " +
                    "uStride=$uRowStride/$uPixelStride " +
                    "vStride=$vRowStride/$vPixelStride"
            )
        }
    }
}

object AdaptiveMultiCamera {

    /** Crossing back down needs zoom below active factor times this ratio. */
    const val DEFAULT_HYSTERESIS = 0.97f

    /** Cap on advertised sizes kept per format, largest first. */
    const val MAX_STREAM_SIZES_PER_FORMAT = 80

    // ------------------------------------------------------------------
    // Lens ordering and grouping (pure)
    // ------------------------------------------------------------------

    /**
     * Rear lenses with a known factor, ascending by factor, one entry per
     * id. When the same id appears both as a standalone listed camera and
     * as a physical child, the physical-child entry wins because it carries
     * the logical parent needed for [AdaptiveStrategy.LOGICAL_PHYSICAL];
     * listed/openable flags are merged from both sightings.
     */
    fun sortedRearLenses(candidates: List<AdaptiveLensCandidate>): List<AdaptiveLensCandidate> {
        val byId = LinkedHashMap<String, AdaptiveLensCandidate>()
        for (candidate in candidates) {
            if (!candidate.isRear || candidate.isLogicalMultiCamera) continue
            if (!candidate.hasKnownFactor) continue
            val existing = byId[candidate.id]
            byId[candidate.id] = when {
                existing == null -> candidate
                candidate.physicalChild && !existing.physicalChild -> candidate.copy(
                    listed = candidate.listed || existing.listed,
                    openable = candidate.openable || existing.openable
                )
                else -> existing.copy(
                    listed = existing.listed || candidate.listed,
                    openable = existing.openable || candidate.openable
                )
            }
        }
        return byId.values.sortedWith(
            compareBy<AdaptiveLensCandidate> { it.factor }.thenBy { it.id }
        )
    }

    /**
     * Groups to attempt for factor-sorted [lenses]: the all-lenses group
     * first (when there are more than two), then adjacent triples, then
     * every adjacent pair in factor order. Recording prefers the
     * largest group, but partial groups are allowed: a switch outside
     * the group reconfigures the sessions under a GL hold frame while
     * encoder/muxer/audio/file continue, so a tele never becomes a
     * crop of the previous lens. A two-lens list yields
     * just that pair; fewer than two yields nothing.
     */
    fun adjacentGroups(
        lenses: List<AdaptiveLensCandidate>
    ): List<List<AdaptiveLensCandidate>> {
        val sorted = lenses.sortedWith(
            compareBy<AdaptiveLensCandidate> { it.factor }.thenBy { it.id }
        )
        if (sorted.size < 2) return emptyList()
        val groups = mutableListOf<List<AdaptiveLensCandidate>>()
        // Stability first: field evidence is that concurrent PRIVATE
        // adjacent pairs sustain ~30 fps, while invoking a third
        // sensor blacks/stalls the preview. Never plan triples or
        // larger groups; crossing pairs uses a full pair rebind.
        for (i in 0 until sorted.size - 1) {
            groups += listOf(sorted[i], sorted[i + 1])
        }
        return groups
    }

    /**
     * Lens wanted at [displayZoom], with hysteresis around the active lens:
     * crossing up switches exactly at the next lens factor; crossing back
     * down requires dropping below `activeFactor * hysteresis`, so hovering
     * on a threshold cannot flap between lenses. Returns null when there is
     * no rear lens with a known factor.
     */
    fun desiredLens(
        candidates: List<AdaptiveLensCandidate>,
        displayZoom: Float,
        activeLensId: String? = null,
        hysteresis: Float = DEFAULT_HYSTERESIS
    ): AdaptiveLensCandidate? {
        val lenses = sortedRearLenses(candidates)
        if (lenses.isEmpty() || !displayZoom.isFinite()) return null
        var index = lenses.indexOfLast { displayZoom >= it.factor }.coerceAtLeast(0)
        val activeIndex = lenses.indexOfFirst { it.id == activeLensId }
        if (activeIndex >= 0 && index < activeIndex &&
            displayZoom >= lenses[activeIndex].factor * hysteresis
        ) {
            index = activeIndex
        }
        return lenses[index]
    }

    /** Factor-list form of [desiredLens]; -1 when [factors] is empty. */
    fun desiredLensIndex(
        factors: List<Float>,
        displayZoom: Float,
        activeIndex: Int,
        hysteresis: Float = DEFAULT_HYSTERESIS
    ): Int {
        if (factors.isEmpty() || !displayZoom.isFinite()) return -1
        var index = factors.indexOfLast { displayZoom >= it }.coerceAtLeast(0)
        if (index < activeIndex && activeIndex in factors.indices &&
            displayZoom >= factors[activeIndex] * hysteresis
        ) {
            index = activeIndex
        }
        return index
    }

    /** Identical sizes advertised by every lens in [group] for [outputType]. */
    fun commonOutput(
        group: List<AdaptiveLensCandidate>,
        outputType: AdaptiveOutputType
    ): AdaptiveCommonOutput {
        if (group.isEmpty()) return AdaptiveCommonOutput(outputType, emptyList())
        var common: Set<AdaptiveStreamSize>? = null
        for (lens in group) {
            val sizes = lens.sizesFor(outputType).toSet()
            common = common?.intersect(sizes) ?: sizes
            if (common.isEmpty()) break
        }
        return AdaptiveCommonOutput(
            outputType,
            common.orEmpty().sortedByDescending { it.pixels }
        )
    }

    /**
     * Best common output for a group, preferring equal-size YUV, then
     * PRIVATE, then JPEG. Null when no format has a size shared by all
     * lenses (the group may still work with per-lens sizes, but nothing is
     * guaranteed by the advertised data).
     */
    fun preferredCommonOutput(
        group: List<AdaptiveLensCandidate>
    ): AdaptiveCommonOutput? {
        for (outputType in AdaptiveOutputType.entries) {
            val common = commonOutput(group, outputType)
            if (common.equalSizeAvailable) return common
        }
        return null
    }

    private fun commonOutputNote(group: List<AdaptiveLensCandidate>): String {
        val preferred = preferredCommonOutput(group)
        return if (preferred != null) {
            val largest = preferred.largestSize
            "common ${preferred.outputType.name} size on all lenses" +
                (largest?.let { " (largest $it)" } ?: "") +
                "; equal-size stream candidate, session support still to verify"
        } else {
            "no equal size advertised on all lenses for YUV/PRIVATE/JPEG; " +
                "per-lens sizes would be required"
        }
    }

    // ------------------------------------------------------------------
    // Concurrent sets (pure)
    // ------------------------------------------------------------------

    /**
     * Rear+rear vs front+rear (etc.) for one declared concurrent set.
     * Unknown ids or external cameras make the set [AdaptiveConcurrentKind.OTHER]
     * rather than guessing.
     */
    fun classifyConcurrentSet(
        cameraIds: Set<String>,
        candidates: List<AdaptiveLensCandidate>
    ): AdaptiveConcurrentKind {
        if (cameraIds.isEmpty()) return AdaptiveConcurrentKind.OTHER
        val byId = candidates.associateBy { it.id }
        val facings = cameraIds.map { byId[it]?.facing ?: AdaptiveFacing.UNKNOWN }
        val rear = facings.count { it == AdaptiveFacing.BACK }
        val front = facings.count { it == AdaptiveFacing.FRONT }
        return when {
            rear == facings.size && rear >= 2 -> AdaptiveConcurrentKind.REAR_REAR
            front == facings.size && front >= 2 -> AdaptiveConcurrentKind.FRONT_FRONT
            rear >= 1 && front >= 1 && rear + front == facings.size ->
                AdaptiveConcurrentKind.FRONT_REAR
            else -> AdaptiveConcurrentKind.OTHER
        }
    }

    /**
     * True only when [cameraIds] is covered by a platform-declared
     * concurrent set. Undeclared combinations are never concurrent
     * candidates, however plausible they look.
     */
    fun isDeclaredConcurrent(
        cameraIds: Collection<String>,
        concurrentSets: List<Set<String>>
    ): Boolean {
        val wanted = cameraIds.toSet()
        if (wanted.size < 2) return false
        return concurrentSets.any { declared -> declared.containsAll(wanted) }
    }

    // ------------------------------------------------------------------
    // Plan building (pure)
    // ------------------------------------------------------------------

    /**
     * Builds the ordered attempt list. Concurrent-independent groups
     * come first, largest first (three PRIVATE devices before pairs),
     * then logical-physical attempts, then the original fallback.
     */
    fun plan(
        candidates: List<AdaptiveLensCandidate>,
        concurrentSets: List<Set<String>> = emptyList(),
        originalCameraId: String? = null,
        displayZoom: Float? = null,
        activeLensId: String? = null,
        allowUndeclaredConcurrentExperiment: Boolean = false
    ): AdaptivePlan {
        val notes = mutableListOf<String>()
        val rearLenses = sortedRearLenses(candidates)
        val attempts = mutableListOf<AdaptiveAttempt>()

        // 1. Logical physical: listed logical parent + physical children.
        val logicalParents = candidates
            .filter { it.isLogicalMultiCamera && it.listed && it.openable }
            .distinctBy { it.id }
        val logicalAttempts = mutableListOf<AdaptiveAttempt>()
        for (parent in logicalParents) {
            val children = candidates
                .filter {
                    it.physicalChild && it.logicalParentId == parent.id &&
                        it.isRear && it.hasKnownFactor && !it.isLogicalMultiCamera
                }
                .distinctBy { it.id }
                .sortedWith(compareBy<AdaptiveLensCandidate> { it.factor }.thenBy { it.id })
            if (children.size < 2) {
                notes += "logical camera ${parent.id}: fewer than two rear physical " +
                    "children with known factor (${children.size}); skipped"
                continue
            }
            for (group in adjacentGroups(children)) {
                logicalAttempts += AdaptiveAttempt(
                    strategy = AdaptiveStrategy.LOGICAL_PHYSICAL,
                    openCameraIds = listOf(parent.id),
                    lensIds = group.map { it.id },
                    logicalParentId = parent.id,
                    reason = if (group.size == children.size && group.size > 2) {
                        "all ${group.size} physical lenses of logical camera ${parent.id}"
                    } else {
                        "adjacent physical pair of logical camera ${parent.id}"
                    },
                    notes = listOf(commonOutputNote(group))
                )
            }
        }
        val orderedLogicalAttempts = logicalAttempts.sortedWith(
            compareByDescending<AdaptiveAttempt> { it.lensIds.size }
                .thenBy { it.logicalParentId ?: "" }
        ).distinctBy { it.identity }

        // 2. Concurrent independent first: field evidence (1.12.7) is
        // that independent PRIVATE pairs sustain ~30 fps while
        // logical-physical YUV delivers chroma-zero green on the same
        // phone, so a cached-green logical group must not be retried
        // before (or instead of) the concurrent experiment. Logical
        // attempts remain as a later fallback for phones where
        // concurrent opening is impossible.
        val concurrentPlanAttempts = mutableListOf<AdaptiveAttempt>()
        val openableRear = rearLenses.filter { it.listed && it.openable }
        if (concurrentSets.isEmpty() &&
            !allowUndeclaredConcurrentExperiment
        ) {
            notes += "no declared concurrent camera sets; " +
                "concurrent-independent strategy unavailable"
        } else {
            if (concurrentSets.isEmpty()) {
                notes += "no declared concurrent camera sets; " +
                    "undeclared adjacent-pair experiment only"
            }
            val concurrentAttempts = mutableListOf<AdaptiveAttempt>()
            for (group in adjacentGroups(openableRear)) {
                val ids = group.map { it.id }
                if (!isDeclaredConcurrent(ids, concurrentSets)) continue
                concurrentAttempts += AdaptiveAttempt(
                    strategy = AdaptiveStrategy.CONCURRENT_INDEPENDENT,
                    openCameraIds = ids,
                    lensIds = ids,
                    reason = if (group.size > 2) {
                        "all ${group.size} rear lenses in a declared concurrent set"
                    } else {
                        "adjacent rear pair in a declared concurrent set"
                    },
                    notes = listOf(commonOutputNote(group))
                )
            }
            if (concurrentAttempts.isEmpty()) {
                notes += "declared concurrent sets contain no adjacent rear+rear " +
                    "lens group; front+rear sets are not used for rear zoom"
            }
            concurrentPlanAttempts += concurrentAttempts.distinctBy { it.identity }
            if (allowUndeclaredConcurrentExperiment) {
                // Isolated experiment (adaptive opt-in only): adjacent
                // listed rear groups, largest first. Three independent
                // PRIVATE devices are tried before any pair: that
                // combination was never tested before 1.12.8 (the old
                // three-sensor test was logical-physical YUV). A clear
                // failure is remembered and pair swapping takes over;
                // success is only claimed from simultaneous frames
                // with correct colour at the requested rate.
                val declaredIds = concurrentPlanAttempts
                    .map { it.lensIds.toSet() }.toSet()
                val undeclared = adjacentGroups(openableRear)
                    .filter { group ->
                        group.map { it.id }.toSet() !in declaredIds
                    }
                    .map { group ->
                        AdaptiveAttempt(
                            strategy =
                                AdaptiveStrategy.CONCURRENT_INDEPENDENT,
                            openCameraIds = group.map { it.id },
                            lensIds = group.map { it.id },
                            reason = "undeclared concurrent experiment: " +
                                "adjacent rear group, real-frame proof " +
                                "required, original fallback on failure",
                            notes = listOf(
                                "undeclared",
                                commonOutputNote(group)
                            )
                        )
                    }
                if (undeclared.isNotEmpty()) {
                    notes += "trying undeclared concurrent groups " +
                        "(largest first) as an isolated experiment " +
                        "with frame proof"
                    concurrentPlanAttempts +=
                        undeclared.distinctBy { it.identity }
                }
            }
        }

        attempts += concurrentPlanAttempts
            .sortedByDescending { it.lensIds.size }
            .distinctBy { it.identity }
        // Logical-physical YUV is not planned: green/lag in field.
        notes += "logical-physical attempts disabled (${orderedLogicalAttempts.size} not planned)"

        // 2b. Hidden experiments (adaptive opt-in only): a hidden logical
        // camera that actually opens can serve physical outputs; hidden
        // rear lens pairs may run as isolated concurrent experiments.
        // Both require real-frame proof and fall back to the original
        // route; neither is ever the default behaviour.
        if (allowUndeclaredConcurrentExperiment) {
            val hiddenLogical = emptyList<AdaptiveLensCandidate>() // logical hidden disabled
            val unusedHiddenLogical = candidates.filter {
                it.isLogicalMultiCamera && !it.listed
            }.distinctBy { it.id }
            for (parent in hiddenLogical) {
                val children = candidates.filter {
                    it.physicalChild && it.logicalParentId == parent.id &&
                        it.isRear && it.hasKnownFactor &&
                        !it.isLogicalMultiCamera
                }.distinctBy { it.id }
                    .sortedWith(
                        compareBy<AdaptiveLensCandidate> { it.factor }
                            .thenBy { it.id }
                    )
                if (children.size < 2) continue
                for (group in adjacentGroups(children)) {
                    attempts += AdaptiveAttempt(
                        strategy = AdaptiveStrategy.LOGICAL_PHYSICAL,
                        openCameraIds = listOf(parent.id),
                        lensIds = group.map { it.id },
                        logicalParentId = parent.id,
                        reason = "hidden logical camera ${parent.id} " +
                            "experiment: physical outputs if it opens, " +
                            "real-frame proof required",
                        notes = listOf("hidden", commonOutputNote(group))
                    )
                }
            }
            val hiddenRear = rearLenses.filter { !it.listed }
            val listedRear = rearLenses.filter { it.listed && it.openable }
            val hiddenPairs = mutableListOf<List<AdaptiveLensCandidate>>()
            // Hidden+hidden adjacent and hidden+listed adjacent pairs.
            val mixed = (hiddenRear + listedRear)
                .sortedWith(
                    compareBy<AdaptiveLensCandidate> { it.factor }
                        .thenBy { it.id }
                )
            for (i in 0 until mixed.size - 1) {
                val pair = listOf(mixed[i], mixed[i + 1])
                if (pair.any { !it.listed }) hiddenPairs += pair
            }
            for (group in hiddenPairs.distinctBy { g -> g.map { it.id } }) {
                val ids = group.map { it.id }
                if (attempts.any {
                        it.strategy ==
                            AdaptiveStrategy.CONCURRENT_INDEPENDENT &&
                            it.lensIds == ids
                    }
                ) continue
                attempts += AdaptiveAttempt(
                    strategy = AdaptiveStrategy.CONCURRENT_INDEPENDENT,
                    openCameraIds = ids,
                    lensIds = ids,
                    reason = "hidden lens pair isolated concurrent " +
                        "experiment: real-frame proof required, " +
                        "original fallback on failure",
                    notes = listOf(
                        "undeclared", "hidden", commonOutputNote(group)
                    )
                )
            }
            if (hiddenLogical.isNotEmpty() || hiddenPairs.isNotEmpty()) {
                notes += "hidden logical/lens experiments appended " +
                    "after declared strategies"
            }
        }

        // 3. Original fallback: always last, always available to degrade to.
        if (!originalCameraId.isNullOrBlank()) {
            attempts += AdaptiveAttempt(
                strategy = AdaptiveStrategy.ORIGINAL_FALLBACK,
                openCameraIds = listOf(originalCameraId),
                lensIds = listOf(originalCameraId),
                reason = "original single-camera behaviour"
            )
        } else {
            notes += "no original camera id supplied; no fallback attempt"
        }

        val desired = displayZoom?.let { desiredLens(candidates, it, activeLensId) }
        return AdaptivePlan(
            attempts = attempts,
            desiredLensId = desired?.id,
            rearLenses = rearLenses,
            notes = notes
        )
    }

    // ------------------------------------------------------------------
    // Coalescing (pure)
    // ------------------------------------------------------------------

    /** Latest destination wins; ties on generation resolve to the last request. */
    fun latestDestination(
        requests: List<AdaptiveDestination>
    ): AdaptiveDestination? {
        var latest: AdaptiveDestination? = null
        for (request in requests) {
            val current = latest
            if (current == null || request.generation >= current.generation) {
                latest = request
            }
        }
        return latest
    }

    fun isObsolete(generation: Long, latestGeneration: Long): Boolean =
        generation < latestGeneration

    /**
     * Switch generation advances only when the requested lens changes.
     * Repeated requests for the same pending lens keep the generation
     * (and the already-scheduled coalesce job), so a burst of identical
     * destinations inside the window produces exactly one bind.
     */
    fun nextSwitchGeneration(
        currentGeneration: Long,
        pendingLensId: String?,
        requestedLensId: String?
    ): Long =
        if (pendingLensId != null && pendingLensId == requestedLensId) {
            currentGeneration
        } else {
            currentGeneration + 1L
        }

    fun isCurrentGeneration(generation: Long, latestGeneration: Long): Boolean =
        generation == latestGeneration

    /**
     * Decision for one destination request. An obsolete generation is
     * dropped even if it names the active lens; only the latest destination
     * may execute, coalesce, or become the pending target.
     */
    fun coalesceDecision(
        activeLensId: String?,
        request: AdaptiveDestination,
        latestGeneration: Long,
        switchInFlight: Boolean,
        immediate: Boolean
    ): AdaptiveCoalesceDecision = when {
        isObsolete(request.generation, latestGeneration) ->
            AdaptiveCoalesceDecision.OBSOLETE
        request.lensId != null && request.lensId == activeLensId && !switchInFlight ->
            AdaptiveCoalesceDecision.ALREADY_ACTIVE
        switchInFlight -> AdaptiveCoalesceDecision.PENDING_LATEST
        immediate -> AdaptiveCoalesceDecision.EXECUTE_LATEST
        else -> AdaptiveCoalesceDecision.COALESCE_LATEST
    }

    /**
     * After the coalesce window, open only the latest destination — unless
     * the gesture returned to the active lens, in which case open nothing.
     */
    fun destinationAfterWindow(
        activeLensId: String?,
        latest: AdaptiveDestination?
    ): AdaptiveDestination? =
        latest?.takeIf { it.lensId == null || it.lensId != activeLensId }

    /** Restart the coalesce window only when the desired lens changes. */
    fun shouldRestartCoalesceWindow(
        coalescing: Boolean,
        pendingLensId: String?,
        desiredLensId: String?
    ): Boolean = coalescing && desiredLensId != null && desiredLensId != pendingLensId

    // ------------------------------------------------------------------
    // Failure classification (pure)
    // ------------------------------------------------------------------

    /**
     * Maps a `CameraAccessException` reason code to a failure reason.
     * Codes are the platform constants (CAMERA_DISABLED=1,
     * CAMERA_DISCONNECTED=2, CAMERA_ERROR=3, CAMERA_IN_USE=4,
     * MAX_CAMERAS_IN_USE=5); unknown codes stay temporary so an unfamiliar
     * HAL error is retried rather than remembered as unsupported.
     */
    fun failureReasonForCameraAccessCode(code: Int): AdaptiveFailureReason = when (code) {
        1 -> AdaptiveFailureReason.CAMERA_DISABLED
        2 -> AdaptiveFailureReason.CAMERA_DISCONNECTED
        3 -> AdaptiveFailureReason.CAMERA_ERROR
        4 -> AdaptiveFailureReason.CAMERA_IN_USE
        5 -> AdaptiveFailureReason.MAX_CAMERAS_IN_USE
        else -> AdaptiveFailureReason.UNKNOWN
    }

    /**
     * Classifies a throwable without depending on Android exception types
     * in the policy layer: deterministic programming/configuration errors
     * are recognised by type, everything else is temporary.
     */
    fun failureReasonForThrowable(error: Throwable): AdaptiveFailureReason = when (error) {
        is IllegalArgumentException -> AdaptiveFailureReason.ILLEGAL_ARGUMENT
        is SecurityException -> AdaptiveFailureReason.SECURITY
        is UnsupportedOperationException -> AdaptiveFailureReason.UNSUPPORTED_OPERATION
        is IllegalStateException -> AdaptiveFailureReason.ILLEGAL_STATE
        else -> when (error.javaClass.simpleName) {
            "CameraAccessException" -> AdaptiveFailureReason.CAMERA_ERROR
            else -> AdaptiveFailureReason.UNKNOWN
        }
    }

    fun classifyFailure(reason: AdaptiveFailureReason): AdaptiveFailureClass =
        reason.failureClass

    // ------------------------------------------------------------------
    // Cache policy (pure)
    // ------------------------------------------------------------------

    fun cacheDecision(
        entry: AdaptiveCacheEntry?,
        nowMs: Long
    ): AdaptiveCacheDecision = when {
        entry == null || entry.isExpired(nowMs) -> AdaptiveCacheDecision.ATTEMPT
        entry.outcome == AdaptiveCacheOutcome.SUCCESS ->
            AdaptiveCacheDecision.USE_CACHED_SUCCESS
        entry.failureClass == AdaptiveFailureClass.DETERMINISTIC ->
            AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE
        else -> AdaptiveCacheDecision.SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY
    }

    /** Temporary failures may be held in memory but never persisted. */
    fun shouldPersist(entry: AdaptiveCacheEntry): Boolean = !entry.isTemporaryFailure

    // ------------------------------------------------------------------
    // Diagnostics JSON (pure, no Android JSON dependency)
    // ------------------------------------------------------------------

    /**
     * Escapes a string for inclusion inside JSON double quotes (the quotes
     * themselves are not added). Control characters become `\u00XX`.
     */
    fun jsonEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') {
                    append("\\u")
                    append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
    }

    private fun jsonString(value: String?): String =
        if (value == null) "null" else "\"${jsonEscape(value)}\""

    private fun jsonNumber(value: Float?): String =
        if (value == null || !value.isFinite()) "null" else value.toString()

    private fun jsonStringArray(values: Collection<String>): String =
        values.joinToString(",", "[", "]") { jsonString(it) }

    fun diagnosticsToJson(diagnostics: AdaptiveDiagnostics): String {
        val out = StringBuilder()
        out.append('{')
        out.append("\"apiLevel\":").append(diagnostics.apiLevel)
        out.append(",\"buildFingerprint\":").append(jsonString(diagnostics.buildFingerprint))
        out.append(",\"generatedAtMs\":").append(diagnostics.generatedAtMs)
        out.append(",\"listedCameraIds\":").append(jsonStringArray(diagnostics.listedCameraIds))
        out.append(",\"desiredLensId\":").append(jsonString(diagnostics.desiredLensId))

        out.append(",\"candidates\":[")
        diagnostics.candidates.forEachIndexed { index, candidate ->
            if (index > 0) out.append(',')
            out.append(candidateToJson(candidate))
        }
        out.append(']')

        out.append(",\"concurrentSets\":[")
        diagnostics.concurrentSets.forEachIndexed { index, set ->
            if (index > 0) out.append(',')
            val kind = diagnostics.concurrentKinds.getOrNull(index)
            out.append("{\"cameraIds\":").append(jsonStringArray(set.sorted()))
            out.append(",\"kind\":").append(jsonString(kind?.name))
            out.append('}')
        }
        out.append(']')

        out.append(",\"attempts\":[")
        diagnostics.attempts.forEachIndexed { index, attempt ->
            if (index > 0) out.append(',')
            out.append('{')
            out.append("\"strategy\":").append(jsonString(attempt.strategy.name))
            out.append(",\"identity\":").append(jsonString(attempt.identity))
            out.append(",\"openCameraIds\":").append(jsonStringArray(attempt.openCameraIds))
            out.append(",\"lensIds\":").append(jsonStringArray(attempt.lensIds))
            out.append(",\"logicalParentId\":").append(jsonString(attempt.logicalParentId))
            out.append(",\"reason\":").append(jsonString(attempt.reason))
            out.append(",\"notes\":").append(jsonStringArray(attempt.notes))
            out.append('}')
        }
        out.append(']')

        out.append(",\"engineStatus\":").append(jsonString(diagnostics.engineStatus))
        out.append(",\"currentEngineStatus\":")
            .append(jsonString(diagnostics.currentEngineStatus))
        out.append(",\"performance\":")
            .append(jsonStringArray(diagnostics.performance))
        out.append(",\"notes\":").append(jsonStringArray(diagnostics.notes))
        out.append('}')
        return out.toString()
    }

    private fun candidateToJson(candidate: AdaptiveLensCandidate): String {
        val out = StringBuilder()
        out.append('{')
        out.append("\"id\":").append(jsonString(candidate.id))
        out.append(",\"factor\":").append(jsonNumber(candidate.factor))
        out.append(",\"logicalParentId\":").append(jsonString(candidate.logicalParentId))
        out.append(",\"listed\":").append(candidate.listed)
        out.append(",\"openable\":").append(candidate.openable)
        out.append(",\"physicalChild\":").append(candidate.physicalChild)
        out.append(",\"facing\":").append(jsonString(candidate.facing.name))
        out.append(",\"isLogicalMultiCamera\":").append(candidate.isLogicalMultiCamera)
        out.append(",\"physicalCameraIds\":")
            .append(jsonStringArray(candidate.physicalCameraIds))
        out.append(",\"focalLengthMm\":").append(jsonNumber(candidate.focalLengthMm))
        out.append(",\"equivalentFocalMm\":").append(jsonNumber(candidate.equivalentFocalMm))
        out.append(",\"sensorPhysicalWidthMm\":")
            .append(jsonNumber(candidate.sensorPhysicalWidthMm))
        out.append(",\"sensorPhysicalHeightMm\":")
            .append(jsonNumber(candidate.sensorPhysicalHeightMm))
        out.append(",\"activeArray\":")
        val active = candidate.activeArray
        if (active == null) {
            out.append("null")
        } else {
            out.append("{\"left\":").append(active.left)
                .append(",\"top\":").append(active.top)
                .append(",\"right\":").append(active.right)
                .append(",\"bottom\":").append(active.bottom)
                .append('}')
        }
        out.append(",\"pixelArraySize\":")
            .append(jsonString(candidate.pixelArraySize?.toString()))
        out.append(",\"sensorOrientationDegrees\":")
            .append(candidate.sensorOrientationDegrees?.toString() ?: "null")
        out.append(",\"zoomRatioMin\":").append(jsonNumber(candidate.zoomRatioMin))
        out.append(",\"zoomRatioMax\":").append(jsonNumber(candidate.zoomRatioMax))
        out.append(",\"capabilities\":")
            .append(candidate.capabilities.joinToString(",", "[", "]"))
        out.append(",\"physicalRequestKeys\":")
            .append(jsonStringArray(candidate.physicalRequestKeys))
        out.append(",\"streamCapabilities\":[")
        candidate.streamCapabilities.forEachIndexed { index, capability ->
            if (index > 0) out.append(',')
            out.append("{\"outputType\":").append(jsonString(capability.outputType.name))
            out.append(",\"formatCode\":").append(capability.formatCode)
            out.append(",\"sizes\":")
                .append(jsonStringArray(capability.sizes.map { it.toString() }))
            out.append('}')
        }
        out.append(']')
        out.append(",\"mandatoryConcurrentCombinations\":[")
        candidate.mandatoryConcurrentCombinations.forEachIndexed { index, combination ->
            if (index > 0) out.append(',')
            out.append("{\"description\":").append(jsonString(combination.description))
            out.append(",\"isReprocessable\":").append(combination.isReprocessable)
            out.append(",\"streams\":[")
            combination.streams.forEachIndexed { streamIndex, stream ->
                if (streamIndex > 0) out.append(',')
                out.append("{\"formatCode\":").append(stream.formatCode)
                out.append(",\"outputType\":").append(jsonString(stream.outputType?.name))
                out.append(",\"isInput\":").append(stream.isInput)
                out.append(",\"sizes\":")
                    .append(jsonStringArray(stream.sizes.map { it.toString() }))
                out.append('}')
            }
            out.append("]}")
        }
        out.append(']')
        out.append(",\"notes\":").append(jsonStringArray(candidate.notes))
        out.append('}')
        return out.toString()
    }

    // ------------------------------------------------------------------
    // Android discovery
    // ------------------------------------------------------------------

    /**
     * Discovers candidates from [manager]. Only ids in `cameraIdList` are
     * marked listed/openable; physical children are added as non-openable
     * candidates under their logical parent. Physical-only characteristics
     * are queried only on API 29+ (the platform contract for querying a
     * physical camera that cannot be opened directly); on API 28 an
     * unlisted physical child becomes a stub with unknown factor instead
     * of being queried. Declared concurrent sets and mandatory concurrent
     * stream combinations are read only on API 30+.
     *
     * [sdkInt] may lower the effective API level for testing, but literal
     * `Build.VERSION.SDK_INT` guards are always applied as well, so newer
     * APIs are never resolved on an older runtime.
     */
    fun discover(
        manager: CameraManager,
        buildFingerprint: String = Build.FINGERPRINT ?: "",
        sdkInt: Int = Build.VERSION.SDK_INT,
        supplementalIds: Set<String> = emptySet()
    ): AdaptiveDiscovery {
        val effectiveSdk = minOf(sdkInt, Build.VERSION.SDK_INT)
        val notes = mutableListOf<String>()

        val listedIds = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            notes += "cameraIdList failed: ${e.javaClass.simpleName}: ${e.message}"
            emptyList()
        }
        val listedSet = listedIds.toSet()

        val listedCharacteristics = LinkedHashMap<String, CameraCharacteristics>()
        for (id in listedIds) {
            try {
                listedCharacteristics[id] = manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                notes += "characteristics for listed camera $id failed: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            }
        }

        val candidates = mutableListOf<AdaptiveLensCandidate>()
        for ((id, characteristics) in listedCharacteristics) {
            candidates += buildCandidate(
                id = id,
                characteristics = characteristics,
                listed = true,
                physicalChild = false,
                logicalParentId = null,
                effectiveSdk = effectiveSdk
            )
        }

        // Physical children of listed logical cameras.
        val logicalParents = candidates.filter {
            it.listed && it.physicalCameraIds.isNotEmpty()
        }
        for (parent in logicalParents) {
            for (physicalId in parent.physicalCameraIds) {
                val listedChars = listedCharacteristics[physicalId]
                when {
                    listedChars != null -> candidates += buildCandidate(
                        id = physicalId,
                        characteristics = listedChars,
                        listed = true,
                        physicalChild = true,
                        logicalParentId = parent.id,
                        effectiveSdk = effectiveSdk
                    )
                    // API 29+: physical-only characteristics may be queried.
                    // The literal SDK guard keeps the call unreachable on
                    // API 28, where it is not part of the platform contract.
                    effectiveSdk >= Build.VERSION_CODES.Q &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                        try {
                            val physicalChars =
                                manager.getCameraCharacteristics(physicalId)
                            candidates += buildCandidate(
                                id = physicalId,
                                characteristics = physicalChars,
                                listed = false,
                                physicalChild = true,
                                logicalParentId = parent.id,
                                effectiveSdk = effectiveSdk
                            )
                        } catch (e: Exception) {
                            candidates += stubPhysicalChild(
                                physicalId, parent,
                                "physical characteristics query failed: " +
                                    "${e.javaClass.simpleName}: ${e.message}"
                            )
                        }
                    }
                    else -> candidates += stubPhysicalChild(
                        physicalId, parent,
                        "physical characteristics not queried on API " +
                            "$effectiveSdk (physical-only query requires API 29); " +
                            "factor unknown"
                    )
                }
            }
        }

        // Hidden lenses / hidden logical cameras known to the app's own
        // scan but absent from cameraIdList: query characteristics so
        // they appear in discovery/diagnostics and can serve as physical
        // children of a listed logical parent. They are never opened
        // directly (openable=false unless listed).
        val knownIds = candidates.map { it.id }.toSet()
        for (id in supplementalIds) {
            if (id in knownIds || id in listedSet) continue
            try {
                val chars = manager.getCameraCharacteristics(id)
                val candidate = buildCandidate(
                    id = id,
                    characteristics = chars,
                    listed = false,
                    physicalChild = false,
                    logicalParentId = null,
                    effectiveSdk = effectiveSdk
                )
                candidates += candidate.copy(
                    notes = candidate.notes +
                        "hidden id not in cameraIdList; characteristics " +
                        "only, never opened directly"
                )
                // A hidden logical camera's physical children are
                // recorded for diagnostics; the parent itself is not
                // openable, so no logical attempt is built on it.
                for (physicalId in candidate.physicalCameraIds) {
                    if (physicalId in knownIds) continue
                    candidates += stubPhysicalChild(
                        physicalId, candidate,
                        "physical child of hidden logical camera $id; " +
                            "parent not openable"
                    )
                }
            } catch (e: Exception) {
                notes += "hidden camera $id characteristics failed: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            }
        }

        val concurrentSets = discoverConcurrentSets(manager, effectiveSdk, notes)

        return AdaptiveDiscovery(
            apiLevel = effectiveSdk,
            buildFingerprint = buildFingerprint,
            listedCameraIds = listedIds,
            candidates = withComputedFactors(candidates),
            concurrentSets = concurrentSets,
            notes = notes
        )
    }

    private fun stubPhysicalChild(
        physicalId: String,
        parent: AdaptiveLensCandidate,
        note: String
    ): AdaptiveLensCandidate = AdaptiveLensCandidate(
        id = physicalId,
        factor = 0f,
        logicalParentId = parent.id,
        listed = false,
        openable = false,
        physicalChild = true,
        facing = parent.facing,
        notes = listOf(note)
    )

    private fun discoverConcurrentSets(
        manager: CameraManager,
        effectiveSdk: Int,
        notes: MutableList<String>
    ): List<Set<String>> {
        // getConcurrentCameraIds() exists only on API 30+; the literal
        // guard means the method is never resolved below that.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            notes += "concurrent camera declaration API requires API 30; " +
                "effective API $effectiveSdk"
            return emptyList()
        }
        if (effectiveSdk < Build.VERSION_CODES.R) {
            notes += "concurrent camera declaration API requires API 30; " +
                "effective API $effectiveSdk"
            return emptyList()
        }
        return try {
            manager.concurrentCameraIds.map { it.toSet() }
        } catch (e: Exception) {
            notes += "getConcurrentCameraIds failed: " +
                "${e.javaClass.simpleName}: ${e.message}"
            emptyList()
        }
    }

    private fun buildCandidate(
        id: String,
        characteristics: CameraCharacteristics,
        listed: Boolean,
        physicalChild: Boolean,
        logicalParentId: String?,
        effectiveSdk: Int
    ): AdaptiveLensCandidate {
        val notes = mutableListOf<String>()

        val facing = when (characteristics.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> AdaptiveFacing.BACK
            CameraCharacteristics.LENS_FACING_FRONT -> AdaptiveFacing.FRONT
            // LENS_FACING_EXTERNAL is an API 29 constant; the raw value
            // keeps this minSdk 28 code free of InlinedApi findings.
            2 -> AdaptiveFacing.EXTERNAL
            else -> AdaptiveFacing.UNKNOWN
        }

        val capabilities = try {
            characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.toList().orEmpty()
        } catch (e: Exception) {
            notes += "capabilities unavailable: ${e.javaClass.simpleName}"
            emptyList()
        }

        // getPhysicalCameraIds() is API 28, the minSdk, so no guard needed.
        val physicalIds = try {
            characteristics.physicalCameraIds.toList().sorted()
        } catch (e: Exception) {
            notes += "physicalCameraIds unavailable: ${e.javaClass.simpleName}"
            emptyList()
        }

        val hasLogicalCapability = capabilities.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
        )
        val isLogical = hasLogicalCapability || physicalIds.size >= 2
        if (isLogical && !hasLogicalCapability) {
            notes += "logical multi-camera inferred from ${physicalIds.size} " +
                "physical ids; capability flag absent"
        }

        // getAvailablePhysicalCameraRequestKeys() is API 28 (minSdk).
        val physicalRequestKeys = if (isLogical || physicalIds.isNotEmpty()) {
            try {
                characteristics.availablePhysicalCameraRequestKeys
                    ?.map { it.name }?.sorted().orEmpty()
            } catch (e: Exception) {
                notes += "physical request keys unavailable: ${e.javaClass.simpleName}"
                emptyList()
            }
        } else {
            emptyList()
        }

        val focalLength = characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.filter { it > 0f }?.minOrNull()
        val sensorSize = characteristics
            .get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val equivalentFocal = if (focalLength != null && sensorSize != null) {
            val diagonal = Math.hypot(
                sensorSize.width.toDouble(), sensorSize.height.toDouble()
            ).toFloat()
            if (diagonal > 0.5f) focalLength * 43.27f / diagonal else null
        } else {
            null
        }

        val activeArray = characteristics
            .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?.let { rect: Rect -> AdaptiveRect(rect.left, rect.top, rect.right, rect.bottom) }
        val pixelArray = characteristics
            .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            ?.let { AdaptiveStreamSize(it.width, it.height) }
        val orientation = characteristics
            .get(CameraCharacteristics.SENSOR_ORIENTATION)

        var zoomMin: Float? = null
        var zoomMax: Float? = null
        // CONTROL_ZOOM_RATIO_RANGE is API 30; literal guard for lint/runtime.
        if (effectiveSdk >= Build.VERSION_CODES.R &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        ) {
            try {
                val range = characteristics
                    .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    zoomMin = range.lower
                    zoomMax = range.upper
                }
            } catch (e: Exception) {
                notes += "zoom ratio range unavailable: ${e.javaClass.simpleName}"
            }
        }
        if (zoomMax == null) {
            zoomMin = 1f
            zoomMax = characteristics
                .get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
        }

        val streamCapabilities = mutableListOf<AdaptiveStreamCapability>()
        val streamMap = try {
            characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        } catch (e: Exception) {
            notes += "stream configuration map unavailable: ${e.javaClass.simpleName}"
            null
        }
        if (streamMap != null) {
            for (outputType in AdaptiveOutputType.entries) {
                try {
                    val sizes = streamMap.getOutputSizes(outputType.formatCode)
                        ?.map { AdaptiveStreamSize(it.width, it.height) }
                        ?.distinct()
                        ?.sortedByDescending { it.pixels }
                        ?.take(MAX_STREAM_SIZES_PER_FORMAT)
                        .orEmpty()
                    streamCapabilities += AdaptiveStreamCapability(outputType, sizes = sizes)
                } catch (e: Exception) {
                    // Unsupported format on this camera: record, do not abort.
                    notes += "${outputType.name} sizes unavailable: " +
                        e.javaClass.simpleName
                    streamCapabilities += AdaptiveStreamCapability(outputType)
                }
            }
        }

        return AdaptiveLensCandidate(
            id = id,
            factor = 0f, // Computed in a second pass against the reference lens.
            logicalParentId = logicalParentId,
            listed = listed,
            openable = listed,
            physicalChild = physicalChild,
            facing = facing,
            isLogicalMultiCamera = isLogical,
            physicalCameraIds = physicalIds,
            focalLengthMm = focalLength,
            equivalentFocalMm = equivalentFocal,
            sensorPhysicalWidthMm = sensorSize?.width,
            sensorPhysicalHeightMm = sensorSize?.height,
            activeArray = activeArray,
            pixelArraySize = pixelArray,
            sensorOrientationDegrees = orientation,
            zoomRatioMin = zoomMin,
            zoomRatioMax = zoomMax,
            capabilities = capabilities,
            physicalRequestKeys = physicalRequestKeys,
            streamCapabilities = streamCapabilities,
            mandatoryConcurrentCombinations =
                decodeMandatoryConcurrentCombinations(characteristics, effectiveSdk),
            notes = notes
        )
    }

    /**
     * Decodes `SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS` (API 30+).
     * The key constant and the combination types are only referenced after
     * the literal SDK guard, so nothing API-30 is resolved on API 28/29.
     */
    private fun decodeMandatoryConcurrentCombinations(
        characteristics: CameraCharacteristics,
        effectiveSdk: Int
    ): List<AdaptiveMandatoryCombination> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        if (effectiveSdk < Build.VERSION_CODES.R) return emptyList()
        return try {
            val combinations = characteristics.get(
                CameraCharacteristics.SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS
            ) ?: return emptyList()
            combinations.map { combination ->
                AdaptiveMandatoryCombination(
                    description = combination.description.toString(),
                    isReprocessable = combination.isReprocessable,
                    streams = combination.streamsInformation.map { stream ->
                        AdaptiveMandatoryStream(
                            formatCode = stream.format,
                            outputType = AdaptiveOutputType
                                .fromFormatCode(stream.format),
                            isInput = stream.isInput,
                            sizes = stream.availableSizes.map {
                                AdaptiveStreamSize(it.width, it.height)
                            }
                        )
                    }
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Assigns optical factors relative to the reference wide lens: the rear
     * non-logical candidate whose 35mm-equivalent focal length is in the
     * usual wide range (largest sensor wins), else the closest to 24mm.
     * Equivalent focal length is used because raw millimetres are not
     * comparable across different sensor sizes; raw focal ratio is only a
     * fallback when sensor size is unknown.
     */
    private fun withComputedFactors(
        candidates: List<AdaptiveLensCandidate>
    ): List<AdaptiveLensCandidate> {
        val rearLenses = candidates.filter {
            it.isRear && !it.isLogicalMultiCamera &&
                (it.equivalentFocalMm ?: 0f) > 0f
        }
        val reference = rearLenses
            .filter { (it.equivalentFocalMm ?: 0f) in 20f..36f }
            .maxByOrNull { it.pixelArraySize?.pixels ?: 0L }
            ?: rearLenses.minByOrNull { abs((it.equivalentFocalMm ?: 24f) - 24f) }
        val referenceEquiv = reference?.equivalentFocalMm
        val referenceFocal = reference?.focalLengthMm

        return candidates.map { candidate ->
            val factor = when {
                candidate.isLogicalMultiCamera -> 0f
                candidate.isRear &&
                    referenceEquiv != null && referenceEquiv > 0f &&
                    (candidate.equivalentFocalMm ?: 0f) > 0f ->
                    (candidate.equivalentFocalMm ?: 0f) / referenceEquiv
                candidate.isRear &&
                    referenceFocal != null && referenceFocal > 0f &&
                    (candidate.focalLengthMm ?: 0f) > 0f ->
                    (candidate.focalLengthMm ?: 0f) / referenceFocal
                candidate.facing == AdaptiveFacing.FRONT &&
                    ((candidate.equivalentFocalMm ?: 0f) > 0f ||
                        (candidate.focalLengthMm ?: 0f) > 0f) -> 1f
                else -> 0f
            }
            val rounded = if (factor > 0f && factor.isFinite()) {
                Math.round(factor * 1000f) / 1000f
            } else {
                0f
            }
            candidate.copy(factor = rounded)
        }
    }
}
