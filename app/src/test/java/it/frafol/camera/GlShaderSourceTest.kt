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
 *
 * It also scans for GLSL ES reserved words used as identifiers. That
 * class shipped in 1.10.19: `vec4 packed` is rejected by strict drivers
 * (`Keyword 'packed' is reserved`), so the Cinematic downsample/compose
 * programs never compiled, preview stayed sharp, debug views could not
 * appear, and the offline renderer failed at the same shader.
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

    private fun shaderSources(): Map<String, String> = mapOf(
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
            "dual-fallback-fragment" to DualShaders.fallbackFragment,
            "cinematic-offline-oes-vertex" to
                CinematicOfflineShaders.oesVertex,
            "cinematic-offline-oes-fragment" to
                CinematicOfflineShaders.oesFragment,
            "cinematic-offline-copy" to
                CinematicOfflineShaders.copyFragment
        )

    @Test
    fun everyShaderSourceHasMainAndBalancedBraces() {
        for ((name, source) in shaderSources()) {
            assertWellFormed(name, source)
        }
    }

    @Test
    fun noShaderUsesReservedWordsAsIdentifiers() {
        // GLSL ES 1.00/3.00 future/reserved keywords. Valid qualifiers
        // and types the shaders legitimately use (precision, uniform,
        // varying, attribute, sampler2D, ...) are not in this set.
        val reserved = setOf(
            "active", "asm", "atomic_uint", "buffer", "cast", "centroid",
            "class", "coherent", "common", "enum", "extern", "external",
            "filter", "fixed", "flat", "goto", "half", "image", "inline",
            "input", "interface", "invariant", "long", "namespace",
            "noinline", "output", "packed", "partition", "patch",
            "precise", "public", "readonly", "resource", "restrict",
            "row_major", "sample", "sampler3DRect", "shared", "short",
            "signed", "sizeof", "smooth", "static", "subroutine",
            "superp", "template", "this", "typedef", "union", "unsigned",
            "using", "volatile", "writeonly"
        )
        val blockComment = Regex("/\\*[\\s\\S]*?\\*/")
        val lineComment = Regex("//.*")
        val preprocessor = Regex("(?m)^\\s*#.*$")
        val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
        for ((name, source) in shaderSources()) {
            val code = source
                .replace(blockComment, " ")
                .replace(lineComment, " ")
                .replace(preprocessor, " ")
            val hits = identifier.findAll(code)
                .map { it.value }
                .filter { it in reserved }
                .toSet()
            assertTrue(
                "$name uses GLSL reserved words as identifiers: $hits",
                hits.isEmpty()
            )
        }
    }
}
