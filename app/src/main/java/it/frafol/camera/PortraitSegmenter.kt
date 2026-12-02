package it.frafol.camera

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.TimeUnit

/**
 * On-device person segmentation (ML Kit, bundled model: works offline).
 * Returns a foreground-confidence map (0..1) at the model's own resolution; callers upsample it.
 * Must be called from a background thread.
 */
object PortraitSegmenter {

    class Mask(val w: Int, val h: Int, val data: FloatArray)

    private val singleClient by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .enableRawSizeMask()
                .build()
        )
    }

    private val streamClient by lazy {
        Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .enableRawSizeMask()
                .build()
        )
    }

    /** [bitmap] must already be upright. [stream] = true for the live preview (temporal smoothing). */
    fun segment(bitmap: Bitmap, stream: Boolean): Mask? {
        return try {
            val client = if (stream) streamClient else singleClient
            val mask = Tasks.await(client.process(InputImage.fromBitmap(bitmap, 0)), 10, TimeUnit.SECONDS)
            val buf = mask.buffer
            buf.rewind()
            val mw = mask.width
            val mh = mask.height
            val data = FloatArray(mw * mh)
            for (i in data.indices) {
                if (buf.remaining() < 4) break
                data[i] = buf.float
            }
            Mask(mw, mh, data)
        } catch (_: Throwable) {
            null
        }
    }
}
