package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun previewBuildsAppearBeforeStableReleaseOfTheSameVersion() {
        val choices = listOf(
            "2025-01-03" to update("v1.3.1"),
            "2025-01-04" to update("v1.3.1-build105", prerelease = true),
            "2025-01-05" to update("v1.3.1-build106", prerelease = true),
            "2025-01-06" to update("v1.3.2")
        )

        assertEquals(
            listOf("v1.3.2", "v1.3.1-build106", "v1.3.1-build105", "v1.3.1"),
            UpdateChecker.sortReleaseChoices(choices).map { it.tag }
        )
    }

    @Test
    fun pickerKeepsOlderPrereleaseBuildsAvailableAndOrdersBuildNumbersNumerically() {
        assertEquals(
            true,
            UpdateChecker.shouldShowInReleasePicker(
                remoteVersion = listOf(1, 3, 1),
                installedVersion = listOf(1, 3, 2),
                prerelease = true
            )
        )
        assertEquals(
            false,
            UpdateChecker.shouldShowInReleasePicker(
                remoteVersion = listOf(1, 3, 1),
                installedVersion = listOf(1, 3, 2),
                prerelease = false
            )
        )
        val choices = listOf(
            "2025-01-06" to update("v1.3.1-build100", prerelease = true),
            "2025-01-07" to update("v1.3.1-build99", prerelease = true)
        )
        assertEquals(
            listOf("v1.3.1-build100", "v1.3.1-build99"),
            UpdateChecker.sortReleaseChoices(choices).map { it.tag }
        )
    }

    @Test
    fun apkSizeCapCoversCurrentReleaseAssets() {
        // Release APKs passed 170 MB with the WebRTC native libraries; a smaller cap
        // hides every newer release from the update check and the version picker.
        assertTrue(UpdateChecker.MAX_APK_BYTES > 200L * 1024L * 1024L)
    }

    @Test
    fun parsesSha256SumsForTheChosenVariant() {
        val generic = "a".repeat(64)
        val motorola = "B".repeat(64)
        val text = "$generic  Camera-generic.apk\r\n$motorola *./Camera-motorola.apk\nnot a checksum line\n"
        assertEquals(generic, UpdateChecker.parseSha256Sums(text, "Camera-generic.apk"))
        assertEquals(motorola.lowercase(), UpdateChecker.parseSha256Sums(text, "Camera-motorola.apk"))
        assertNull(UpdateChecker.parseSha256Sums(text, "Camera-samsung.apk"))
        assertNull(UpdateChecker.parseSha256Sums("", "Camera-generic.apk"))
    }

    @Test
    fun verifiesSha256AndRejectsMismatch() {
        val file = File.createTempFile("camera-update", ".apk")
        try {
            file.writeText("abc")
            val abcSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertEquals(abcSha256, UpdateChecker.sha256Hex(file))
            assertTrue(UpdateChecker.verifySha256(file, abcSha256.uppercase()))
            assertFalse(UpdateChecker.verifySha256(file, "0".repeat(64)))
            assertFalse(UpdateChecker.verifySha256(file, "not-a-checksum"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun everyWorkflowVariantHasAnUpdateMapping() {
        // Unit tests run from the app module directory; the workflow is
        // one level up. Parse its matrix so a new variant cannot ship
        // without an update-checker entry (samsung-ruler was stranded).
        val workflow = listOf(
            File("../.github/workflows/release.yml"),
            File(".github/workflows/release.yml")
        ).firstOrNull { it.isFile }
            ?: error("release workflow not found from ${File(".").absolutePath}")
        val matrix = Regex("""\{\s*name:\s*([\w-]+),\s*appId:\s*([\w.]+)\s*\}""")
            .findAll(workflow.readText())
            .associate { it.groupValues[2] to it.groupValues[1] }
        assertTrue("workflow matrix parsed empty", matrix.isNotEmpty())
        assertEquals(matrix, UpdateChecker.RELEASE_VARIANTS)
        assertEquals("samsung-ruler", UpdateChecker.variantForPackage("com.samsung.android.ruler"))
        assertNull(UpdateChecker.variantForPackage("com.example.unknown"))
    }

    @Test
    fun cleanupRemovesStaleApksAndPartialsButKeepsPendingAndTarget() {
        val dir = java.nio.file.Files.createTempDirectory("camera-updates").toFile()
        try {
            val staleApk = File(dir, "v1.0-generic-1.apk").apply { writeText("old") }
            val partial = File(dir, "v1.1-generic-2.apk.download").apply { writeText("part") }
            val pending = File(dir, "v1.2-generic-3.apk").apply { writeText("pending") }
            val target = File(dir, "v1.3-generic-4.apk").apply { writeText("target") }
            val unrelated = File(dir, "notes.txt").apply { writeText("keep") }
            val removed = UpdateChecker.cleanupStaleCache(dir, pending.absolutePath, keep = target)
            assertEquals(2, removed)
            assertFalse(staleApk.exists())
            assertFalse(partial.exists())
            assertTrue(pending.exists())
            assertTrue(target.exists())
            assertTrue(unrelated.exists())
            // Without a pending install, only the target survives.
            assertEquals(1, UpdateChecker.cleanupStaleCache(dir, null, keep = target))
            assertFalse(pending.exists())
            assertTrue(target.exists())
            // Missing directory is a no-op.
            assertEquals(0, UpdateChecker.cleanupStaleCache(File(dir, "missing"), null))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun update(tag: String, prerelease: Boolean = false) =
        UpdateChecker.UpdateInfo(
            tag = tag,
            variant = "generic",
            url = "https://example.invalid/$tag.apk",
            size = 1L,
            notes = "",
            prerelease = prerelease
        )
}
