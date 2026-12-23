package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
