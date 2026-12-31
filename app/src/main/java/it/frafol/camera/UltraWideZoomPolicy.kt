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
}
