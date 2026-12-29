package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cheap CI guard for the class of bug that shipped in 1.10.10: the main
 * fragment body lost its `void main() {` opener, so every Camera2 special
 * mode failed shader compilation on device while Kotlin compiled fine.
 * Real compile+link still belongs to GlShaderLinkTest on hardware; this
 * test only makes a missing entry point or unbalanced braces fail in CI.
 */
class GlShaderSourceTest {

    private fun assertWellFormed(name: String, source: String) {
        assertTrue("$name has no void main()", source.contains("void main()"))
        assertEquals(
            "$name has unbalanced braces",
            source.count { it == '{' },
            source.count { it == '}' }
        )
    }

    @Test
    fun everyShaderSourceHasMainAndBalancedBraces() {
        val sources = mapOf(
            "gl-vertex" to GlVideoShaders.vertex,
            "gl-8bit-oes" to GlVideoShaders.fragmentOes(false),
            "gl-8bit-2d" to GlVideoShaders.fragment2d(false),
            "gl-10bit-oes" to GlVideoShaders.fragmentOes(true),
            "gl-10bit-2d" to GlVideoShaders.fragment2d(true),
            "gl-fallback-vertex" to GlVideoShaders.fallbackVertex,
            "gl-fallback-oes" to GlVideoShaders.fallbackFragmentOes,
            "gl-fallback-2d" to GlVideoShaders.fallbackFragment2d,
            "cinematic-vertex" to GlVideoShaders.cinematicVertex,
            "cinematic-downsample" to GlVideoShaders.cinematicDownsampleFragment,
            "cinematic-disk-bokeh" to GlVideoShaders.cinematicDiskBokehFragment,
            "cinematic-compose" to GlVideoShaders.cinematicComposeFragment,
            "denoise-vertex" to GlVideoShaders.denoiseVertex,
            "denoise-fragment" to GlVideoShaders.denoiseFragment,
            "dual-vertex" to DualShaders.vertex,
            "dual-fragment" to DualShaders.fragment,
            "dual-fallback-vertex" to DualShaders.fallbackVertex,
            "dual-fallback-fragment" to DualShaders.fallbackFragment
        )
        for ((name, source) in sources) assertWellFormed(name, source)
    }
}
