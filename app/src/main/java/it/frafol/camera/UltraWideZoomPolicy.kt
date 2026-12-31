package it.frafol.camera

/**
 * Experimental ultra-wide GL-crop binding policy.
 *
 * Off: native behaviour identical to main. On: the alternative ultra-wide
 * session exists only below 1x; at 1x and above the native logical HAL owns
 * zoom (including its own telephoto switching, never a physical tele path).
 * The only alternative/native transition is crossing 1x, with hysteresis.
 * A direct 0.6x -> 3x/10x request goes straight to native logical zoom.
 * Phones without native lens switching keep their existing physical path
 * unchanged, experimental setting or not.
 */
object UltraWideZoomPolicy {
    enum class Route { NATIVE, ULTRA_WIDE_ALTERNATIVE, EXISTING_PHYSICAL }

    const val ENTER_BELOW = 0.99f
    const val EXIT_ABOVE = 1.01f

    fun route(
        experimentalEnabled: Boolean,
        supported: Boolean,
        nativeSwitching: Boolean,
        displayZoom: Float,
        currentlyAlternative: Boolean
    ): Route {
        if (!nativeSwitching) return Route.EXISTING_PHYSICAL
        if (!experimentalEnabled || !supported) return Route.NATIVE
        return if (currentlyAlternative) {
            if (displayZoom >= EXIT_ABOVE) Route.NATIVE else Route.ULTRA_WIDE_ALTERNATIVE
        } else {
            if (displayZoom < ENTER_BELOW) Route.ULTRA_WIDE_ALTERNATIVE else Route.NATIVE
        }
    }

    /** True only for the 1x crossing between alternative and native. */
    fun isCrossingTransition(from: Route, to: Route): Boolean =
        (from == Route.ULTRA_WIDE_ALTERNATIVE && to == Route.NATIVE) ||
            (from == Route.NATIVE && to == Route.ULTRA_WIDE_ALTERNATIVE)

    /**
     * One exact logical-session output. [kind] is PREVIEW_RECORD (the GL
     * SurfaceTexture/PRIVATE stream) or STILL_JPEG. Sizes are plain ints so
     * candidate ordering is unit-testable without Android stubs.
     */
    data class OutputSpec(
        val kind: String,
        val width: Int,
        val height: Int,
        val format: String
    ) {
        val area: Long get() = width.toLong() * height.toLong()
        fun key(): String = "$kind:${width}x$height:$format"
    }

    data class SessionCandidate(
        val outputs: List<OutputSpec>,
        val sessionParameters: Boolean = false
    ) {
        fun key(logicalId: String, physicalId: String): String =
            "logical=$logicalId|physical=$physicalId|params=$sessionParameters|" +
                outputs.joinToString(",") { it.key() }
        fun describe(): String =
            outputs.joinToString("+") { it.key() } + "|params=$sessionParameters"
    }

    const val SESSION_BUDGET_MS = 3_000L
    const val SESSION_ATTEMPT_MS = 1_200L
    const val SESSION_MIN_ATTEMPT_MS = 350L

    /** Milliseconds allowed for the next configure attempt, 0 = stop. */
    fun attemptTimeoutMs(elapsedMs: Long): Long {
        val remaining = SESSION_BUDGET_MS - elapsedMs
        if (remaining < SESSION_MIN_ATTEMPT_MS) return 0L
        return minOf(SESSION_ATTEMPT_MS, remaining)
    }

    private fun tiers(preferred: OutputSpec, available: List<OutputSpec>): List<OutputSpec> {
        val sameKind = available.filter {
            it.kind == preferred.kind && it.format == preferred.format &&
                it.width > 0 && it.height > 0
        }.distinct()
        if (sameKind.isEmpty()) return listOf(preferred)
        val preferredAspect = preferred.width.toFloat() / preferred.height.toFloat()
        val sameAspect = sameKind.filter {
            kotlin.math.abs(it.width.toFloat() / it.height.toFloat() - preferredAspect) <= 0.03f
        }.ifEmpty { sameKind }
        val ordered = sameAspect.sortedByDescending { it.area }
        val result = mutableListOf<OutputSpec>()
        // Exact preferred first when the physical sensor really exposes it.
        ordered.firstOrNull { it.width == preferred.width && it.height == preferred.height }
            ?.let { result += it }
            ?: ordered.firstOrNull { it.area <= preferred.area }?.let { result += it }
            ?: ordered.lastOrNull()?.let { result += it }
        // Deterministic smaller fallbacks. A HAL that rejects the full
        // PRIVATE+JPEG combination often accepts a smaller still or a
        // smaller preview; trying every advertised size would just lag.
        for (fraction in listOf(0.75, 0.5, 0.25)) {
            val cap = (preferred.area * fraction).toLong()
            ordered.firstOrNull { it.area <= cap && it !in result }?.let { result += it }
        }
        ordered.lastOrNull()?.takeIf { it !in result }?.let { result += it }
        return result
    }

    /**
     * Ordered exact combinations to preflight/try on one already-open
     * logical device. No session parameters first: the Edge failure was a
     * deterministic configure rejection of the parameterized combination,
     * and isSessionConfigurationSupported is not a guarantee. Smaller
     * still/preview combinations follow, then the preferred combination
     * with session parameters as a last variant. [rejectedKeys] contains
     * combinations this HAL already rejected (persisted per build), so a
     * known-bad combination is never retried and cannot lag again.
     */
    fun sessionCandidates(
        logicalId: String,
        physicalId: String,
        preferredPreview: OutputSpec,
        availablePreview: List<OutputSpec>,
        preferredStill: OutputSpec?,
        availableStill: List<OutputSpec>,
        rejectedKeys: Set<String> = emptySet()
    ): List<SessionCandidate> {
        val previews = tiers(preferredPreview, availablePreview)
        val stills = preferredStill?.let { tiers(it, availableStill) }.orEmpty()
        val combos = mutableListOf<SessionCandidate>()
        fun add(preview: OutputSpec, still: OutputSpec?, params: Boolean = false) {
            val candidate = SessionCandidate(
                outputs = listOfNotNull(preview, still),
                sessionParameters = params
            )
            if (candidate !in combos &&
                candidate.key(logicalId, physicalId) !in rejectedKeys
            ) combos += candidate
        }
        if (preferredStill == null) {
            previews.forEach { add(it, null) }
            previews.firstOrNull()?.let { add(it, null, params = true) }
        } else {
            val firstPreview = previews.first()
            val firstStill = stills.firstOrNull() ?: preferredStill
            add(firstPreview, firstStill)
            // Shrink the JPEG first (keeps preview/record quality), then
            // the preview, then both.
            stills.drop(1).forEach { add(firstPreview, it) }
            previews.drop(1).forEach { add(it, firstStill) }
            val smallPreview = previews.last()
            val smallStill = stills.lastOrNull() ?: preferredStill
            add(smallPreview, smallStill)
            add(firstPreview, firstStill, params = true)
        }
        return combos.take(8)
    }
}
