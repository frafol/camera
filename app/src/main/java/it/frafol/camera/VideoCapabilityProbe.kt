package it.frafol.camera

import android.media.CamcorderProfile
import android.media.MediaCodecList
import android.os.Build
import android.util.Size

/**
 * Encoder/profile evidence for a camera format. Kept separate from the pure
 * [CameraCapabilityPolicy] so the policy stays unit-testable on the JVM.
 */
object VideoCapabilityProbe {
    private val qualities = listOf(
        CamcorderProfile.QUALITY_2160P,
        CamcorderProfile.QUALITY_1080P,
        CamcorderProfile.QUALITY_720P,
        CamcorderProfile.QUALITY_HIGH_SPEED_2160P,
        CamcorderProfile.QUALITY_HIGH_SPEED_1080P,
        CamcorderProfile.QUALITY_HIGH_SPEED_720P
    )

    /**
     * Highest frame rate a CamcorderProfile/EncoderProfiles entry declares
     * for exactly this size (either orientation). API 31+ EncoderProfiles
     * accepts logical and physical camera IDs; the legacy CamcorderProfile
     * API only accepts numeric IDs, so non-numeric physical IDs simply have
     * no profile evidence on older Android versions.
     */
    fun profileMaxFps(cameraId: String, size: Size): Int {
        fun matches(width: Int, height: Int): Boolean =
            (width == size.width && height == size.height) ||
                (width == size.height && height == size.width)
        return try {
            if (Build.VERSION.SDK_INT >= 31) {
                qualities.maxOfOrNull { quality ->
                    CamcorderProfile.getAll(cameraId, quality)?.videoProfiles
                        ?.filter { matches(it.width, it.height) }
                        ?.maxOfOrNull { it.frameRate } ?: 0
                } ?: 0
            } else {
                val numericId = cameraId.toIntOrNull() ?: return 0
                qualities.mapNotNull { quality ->
                    if (CamcorderProfile.hasProfile(numericId, quality)) {
                        CamcorderProfile.get(numericId, quality)
                    } else null
                }.filter { matches(it.videoFrameWidth, it.videoFrameHeight) }
                    .maxOfOrNull { it.videoFrameRate } ?: 0
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * True when an encoder for exactly [mime] (or AVC/HEVC when null)
     * declares this size at this rate. A 60 FPS format proven only for
     * AVC must not enable 60 with HEVC selected, and vice versa.
     */
    fun encoderSupports(size: Size, fps: Int, mime: String? = null): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { type ->
                (if (mime != null) type.equals(mime, true)
                else type.equals("video/avc", true) || type.equals("video/hevc", true)) &&
                    try {
                        info.getCapabilitiesForType(type).videoCapabilities
                            ?.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) == true
                    } catch (_: Exception) { false }
            }
        }
    } catch (_: Exception) {
        // An inconclusive codec query must not hide a camera mode on its
        // own; session negotiation still has to succeed before recording.
        true
    }
}
