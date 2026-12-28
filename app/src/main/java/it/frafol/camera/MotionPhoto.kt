package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Motion Photo (Android / Google Photos format): a JPEG with an MP4 appended
 * and an XMP container directory describing Primary (+ GainMap for Ultra HDR)
 * + MotionPhoto items. The video comes from an always-on encoder fed by a
 * second preview stream; encoded samples are kept in a circular buffer, so
 * the shutter itself never waits for the video.
 */
object MotionPhotoContainer {

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.UTF_8)

    data class ExistingItem(val semantic: String, val length: Long)

    /** Items declared by an existing XMP container directory (e.g. Ultra HDR gain map). */
    fun parseExistingItems(xmp: String): List<ExistingItem> {
        val items = mutableListOf<ExistingItem>()
        val liRegex = Regex("<rdf:li[^>]*>(.*?)</rdf:li>", RegexOption.DOT_MATCHES_ALL)
        for (match in liRegex.findAll(xmp)) {
            val body = match.groupValues[1]
            val semantic = Regex("<Item:Semantic>([^<]+)</Item:Semantic>").find(body)?.groupValues?.get(1)
                ?: Regex("Item:Semantic=\"([^\"]+)\"").find(match.value)?.groupValues?.get(1)
                ?: continue
            val length = Regex("<Item:Length>(\\d+)</Item:Length>").find(body)?.groupValues?.get(1)?.toLongOrNull()
                ?: Regex("Item:Length=\"(\\d+)\"").find(match.value)?.groupValues?.get(1)?.toLongOrNull()
                ?: continue
            items += ExistingItem(semantic, length)
        }
        return items
    }

    /** Splits a JPEG into (bytes without XMP APP1 segment, existing XMP text or null). */
    fun stripXmp(jpeg: ByteArray): Pair<ByteArray, String?> {
        require(jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "not a JPEG" }
        var offset = 2
        while (offset + 4 <= jpeg.size) {
            if (jpeg[offset] != 0xFF.toByte()) break
            val marker = jpeg[offset + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break // SOS / EOI: rest is image data
            val segLen = ((jpeg[offset + 2].toInt() and 0xFF) shl 8) or (jpeg[offset + 3].toInt() and 0xFF)
            if (segLen < 2 || offset + 2 + segLen > jpeg.size) break
            if (marker == 0xE1 && segLen - 2 >= XMP_HEADER.size &&
                jpeg.copyOfRange(offset + 4, offset + 4 + XMP_HEADER.size).contentEquals(XMP_HEADER)
            ) {
                val xmp = String(
                    jpeg, offset + 4 + XMP_HEADER.size, segLen - 2 - XMP_HEADER.size, Charsets.UTF_8
                )
                val stripped = jpeg.copyOfRange(0, offset) + jpeg.copyOfRange(offset + 2 + segLen, jpeg.size)
                return stripped to xmp
            }
            offset += 2 + segLen
        }
        return jpeg to null
    }

    private fun itemXml(mime: String, semantic: String, length: Long): String =
        "<rdf:li rdf:parseType=\"Resource\">" +
            "<Item:Mime>$mime</Item:Mime><Item:Semantic>$semantic</Item:Semantic>" +
            "<Item:Length>$length</Item:Length><Item:Padding>0</Item:Padding></rdf:li>"

    private fun directoryXml(primaryLength: Long, gainMapLength: Long?, mp4Length: Long): String =
        "<Container:Directory><rdf:Seq>" +
            itemXml("image/jpeg", "Primary", primaryLength) +
            (gainMapLength?.let { itemXml("image/jpeg", "GainMap", it) } ?: "") +
            itemXml("video/mp4", "MotionPhoto", mp4Length) +
            "</rdf:Seq></Container:Directory>"

    private fun buildXmp(
        existingXmp: String?,
        primaryLength: Long,
        gainMapLength: Long?,
        mp4Length: Long,
        presentationTimestampUs: Long
    ): String {
        val directory = directoryXml(primaryLength, gainMapLength, mp4Length)
        // Ultra HDR XMP already declares xmlns:Container / xmlns:Item on the
        // rdf:Description; redeclaring a namespace on the same element makes
        // the XML invalid, so add only the declarations that are missing.
        val descTag = existingXmp?.let { xmp ->
            val start = xmp.indexOf("<rdf:Description")
            val end = if (start >= 0) xmp.indexOf('>', start) else -1
            if (start >= 0 && end > start) xmp.substring(start, end) else ""
        } ?: ""
        fun ns(prefix: String, uri: String): String =
            if ("xmlns:$prefix=" in descTag) "" else " xmlns:$prefix=\"$uri\""
        val cameraAttrs = ns("Camera", "http://ns.google.com/photos/1.0/camera/") +
            ns("Container", "http://ns.google.com/photos/1.0/container/") +
            ns("Item", "http://ns.google.com/photos/1.0/container/item/") +
            " Camera:MotionPhoto=\"1\" Camera:MotionPhotoVersion=\"1\"" +
            " Camera:MotionPhotoPresentationTimestampUs=\"$presentationTimestampUs\""
        if (existingXmp == null) {
            return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
                "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                "<rdf:Description rdf:about=\"\"$cameraAttrs>$directory</rdf:Description>" +
                "</rdf:RDF></x:xmpmeta>"
        }
        // Keep the existing description (Ultra HDR hdrgm attributes live there),
        // replace only its container directory and add the Motion Photo attributes.
        var xmp = existingXmp.replace(
            Regex("<Container:Directory>.*?</Container:Directory>", RegexOption.DOT_MATCHES_ALL), ""
        )
        xmp = xmp.replace(Regex("\\sCamera:MotionPhoto\\w*=\"[^\"]*\""), "")
        val descStart = xmp.indexOf("<rdf:Description")
        if (descStart < 0) return buildXmp(null, primaryLength, gainMapLength, mp4Length, presentationTimestampUs)
        val descEnd = xmp.indexOf('>', descStart)
        val selfClosing = descEnd > 0 && xmp[descEnd - 1] == '/'
        xmp = if (selfClosing) {
            xmp.substring(0, descEnd - 1) + cameraAttrs + ">" + directory + "</rdf:Description>" +
                xmp.substring(descEnd + 1)
        } else {
            xmp.substring(0, descEnd) + cameraAttrs + xmp.substring(descEnd)
                .replaceFirst("</rdf:Description>", "$directory</rdf:Description>")
        }
        return xmp
    }

    /**
     * Composes the final file: JPEG (with fresh XMP written last, after any
     * EXIF/processing) followed by the MP4. With Ultra HDR the gain map stays
     * between Primary and video: Primary, GainMap, MotionPhoto.
     */
    fun compose(jpeg: ByteArray, mp4: ByteArray, presentationTimestampUs: Long): ByteArray {
        val (stripped, existingXmp) = stripXmp(jpeg)
        val gainMapLength = existingXmp?.let { xmp ->
            parseExistingItems(xmp).firstOrNull { it.semantic == "GainMap" }?.length
        }
        // Primary length counts the JPEG including the new XMP segment; the
        // XMP contains that length, so iterate to a fixed point.
        var primaryLength = stripped.size.toLong() - (gainMapLength ?: 0L)
        var xmpBytes = ByteArray(0)
        repeat(4) {
            val xmp = buildXmp(existingXmp, primaryLength, gainMapLength, mp4.size.toLong(), presentationTimestampUs)
            xmpBytes = xmp.toByteArray(Charsets.UTF_8)
            val segmentSize = 2 + 2 + XMP_HEADER.size + xmpBytes.size // marker + length + header + xmp
            val newPrimary = stripped.size.toLong() - (gainMapLength ?: 0L) + segmentSize
            if (newPrimary == primaryLength) return@repeat
            primaryLength = newPrimary
        }
        val segLen = 2 + XMP_HEADER.size + xmpBytes.size
        val out = ByteArray(stripped.size + 2 + segLen + mp4.size)
        var pos = 0
        stripped.copyInto(out, pos, 0, 2); pos += 2 // SOI
        out[pos++] = 0xFF.toByte(); out[pos++] = 0xE1.toByte()
        out[pos++] = (segLen shr 8).toByte(); out[pos++] = segLen.toByte()
        XMP_HEADER.copyInto(out, pos); pos += XMP_HEADER.size
        xmpBytes.copyInto(out, pos); pos += xmpBytes.size
        stripped.copyInto(out, pos, 2, stripped.size); pos += stripped.size - 2
        mp4.copyInto(out, pos)
        return out
    }
}


/**
 * Appends an extracted Motion Photo MP4 to an already-saved JPEG,
 * whichever path produced it (CameraX direct save, Camera2 still,
 * background processing queue, enhancer, stacking). Composition is
 * always last, after EXIF/processing, because any re-encode would
 * strip the XMP container and orphan the appended video. Atomic: the
 * composed file is written as a new pending MediaStore entry named
 * "<baseName>MP.jpg" and the original is deleted only after it
 * succeeds; on any failure (including OOM) the plain JPEG stays
 * exactly as saved and null is returned.
 */
object MotionPhotoComposer {
    fun composeSavedPhoto(
        context: Context,
        savedUri: Uri,
        baseName: String,
        mp4Bytes: ByteArray,
        presentationTimestampUs: Long
    ): Uri? {
        if (mp4Bytes.isEmpty()) {
            AppLog.w("MotionPhoto", "compose skipped for $baseName: empty MP4")
            return null
        }
        var composedUri: Uri? = null
        return try {
            val jpeg = context.contentResolver.openInputStream(savedUri)
                ?.use { it.readBytes() }
                ?: throw IllegalStateException("saved JPEG unreadable")
            val composed = MotionPhotoContainer.compose(jpeg, mp4Bytes, presentationTimestampUs)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "${baseName}MP.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            composedUri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            )
            val target = composedUri
                ?: throw IllegalStateException("composed insert failed")
            context.contentResolver.openOutputStream(target, "w")
                ?.use { it.write(composed) }
                ?: throw IllegalStateException("composed open failed")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val publish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(target, publish, null, null)
            }
            context.contentResolver.delete(savedUri, null, null)
            AppLog.i(
                "MotionPhoto",
                "composed ${baseName}MP.jpg jpegBytes=${jpeg.size} mp4Bytes=${mp4Bytes.size} " +
                    "presentationUs=$presentationTimestampUs uri=$target"
            )
            target
        } catch (error: OutOfMemoryError) {
            AppLog.w("MotionPhoto", "compose OOM for $baseName; plain JPEG kept", error)
            composedUri?.let {
                try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
            }
            null
        } catch (error: Exception) {
            AppLog.w("MotionPhoto", "compose failed for $baseName; plain JPEG kept", error)
            composedUri?.let {
                try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
            }
            null
        }
    }
}

/** One encoded sample in the circular buffer. */
class MotionSample(val ptsUs: Long, val keyFrame: Boolean, val data: ByteArray)

/**
 * Circular buffer of encoded samples. Pure logic, unit-tested: extraction
 * always starts at a keyframe at or before the requested window start.
 */
class MotionSampleBuffer(private val keepUs: Long = 4_500_000L) {
    private val samples = ArrayDeque<MotionSample>()

    @Synchronized
    fun add(sample: MotionSample) {
        samples.addLast(sample)
        // Drop samples older than the window, but never past the last keyframe
        // that a future extraction could still need.
        val cutoff = sample.ptsUs - keepUs
        // Keep everything from the last keyframe at/before the cutoff on.
        val keepFrom = samples.indexOfLast { it.keyFrame && it.ptsUs <= cutoff }
        if (keepFrom > 0) repeat(keepFrom) { samples.removeFirst() }
    }

    @Synchronized
    fun extract(shutterPtsUs: Long, beforeUs: Long = 1_500_000L, afterUs: Long = 1_500_000L): List<MotionSample> {
        val startUs = shutterPtsUs - beforeUs
        val endUs = shutterPtsUs + afterUs
        val startIndex = samples.indexOfLast { it.keyFrame && it.ptsUs <= startUs }
            .takeIf { it >= 0 } ?: samples.indexOfFirst { it.keyFrame }
        if (startIndex < 0) return emptyList()
        return samples.drop(startIndex).filter { it.ptsUs <= endUs }
    }

    @Synchronized
    fun latestPtsUs(): Long? = samples.lastOrNull()?.ptsUs

    @Synchronized
    fun clear() = samples.clear()

    @Synchronized
    fun size(): Int = samples.size
}

/**
 * Time-base alignment between the shutter instant and encoder PTS.
 *
 * The shutter is stamped with elapsedRealtime (includes deep sleep), but
 * camera/encoder PTS are not guaranteed to share that base: with
 * SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN they follow CLOCK_MONOTONIC, which
 * stops in suspend. After any standby the two bases differ by the slept
 * time, and extracting with the raw shutter stamp finds no window.
 *
 * The last received sample anchors both bases at (almost) the same real
 * instant: its PTS, and the elapsedRealtime when it arrived. The shutter
 * is then expressed in the encoder base by adding the short elapsed delta
 * since that sample, which cannot contain a suspend while the app is in
 * the foreground capturing. Pure logic, unit-tested with different bases.
 */
object MotionTimeBase {
    fun alignShutterUs(
        shutterElapsedUs: Long,
        lastSamplePtsUs: Long?,
        lastSampleElapsedUs: Long?
    ): Long {
        if (lastSamplePtsUs == null || lastSampleElapsedUs == null) return shutterElapsedUs
        val deltaUs = shutterElapsedUs - lastSampleElapsedUs
        // A stale anchor (encoder stalled / app backgrounded) is worse than
        // the raw stamp: only trust deltas around the capture moment.
        if (deltaUs < -2_000_000L || deltaUs > 2_000_000L) return shutterElapsedUs
        return lastSamplePtsUs + deltaUs
    }
}

/**
 * Always-on H.264 encoder (720p/1080p, no audio) fed by a preview surface.
 * Keyframes are requested every 0.5 s so extraction can start close to
 * 1.5 s before the shutter. Closed when the app goes to background.
 */
class MotionPhotoRecorder(val width: Int, val height: Int) {
    private val running = AtomicBoolean(false)
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    @Volatile private var outputFormat: MediaFormat? = null
    @Volatile private var lastSampleElapsedUs: Long? = null
    @Volatile private var loggedTimeBase = false
    val buffer = MotionSampleBuffer()

    lateinit var surface: Surface
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, if (maxOf(width, height) > 1280) 12_000_000 else 8_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec = encoder
        surface = encoder.createInputSurface()
        encoder.start()
        drainThread = Thread({ drain(encoder) }, "motion-photo-encoder").apply {
            isDaemon = true
            start()
        }
    }

    private fun drain(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var lastSyncRequestMs = 0L
        while (running.get()) {
          try {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastSyncRequestMs >= 500L) {
                lastSyncRequestMs = nowMs
                try {
                    encoder.setParameters(Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    })
                } catch (_: Exception) {}
            }
            val index = try {
                encoder.dequeueOutputBuffer(info, 100_000L)
            } catch (_: Exception) {
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = encoder.outputFormat
                index >= 0 -> {
                    val out = encoder.getOutputBuffer(index)
                    if (out != null && info.size > 0 &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    ) {
                        val bytes = ByteArray(info.size)
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        out.get(bytes)
                        val receivedElapsedUs = SystemClock.elapsedRealtimeNanos() / 1_000L
                        buffer.add(
                            MotionSample(
                                ptsUs = info.presentationTimeUs,
                                keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                                data = bytes
                            )
                        )
                        lastSampleElapsedUs = receivedElapsedUs
                        if (!loggedTimeBase) {
                            loggedTimeBase = true
                            AppLog.i(
                                "MotionPhoto",
                                "encoder PTS base: firstSamplePtsUs=${info.presentationTimeUs} " +
                                    "elapsedRealtimeUs=$receivedElapsedUs " +
                                    "offsetUs=${receivedElapsedUs - info.presentationTimeUs}"
                            )
                        }
                    }
                    try { encoder.releaseOutputBuffer(index, false) } catch (_: Exception) {}
                }
            }
          } catch (error: Throwable) {
            // A codec/buffer failure on this daemon thread must never
            // take the whole app down at startup or while shooting.
            AppLog.w("MotionPhoto", "encoder drain stopped", error)
            break
          }
        }
    }

    /**
     * Writes the MP4 around [shutterElapsedUs] (elapsedRealtime stamp taken
     * at the shutter) to [file]. The stamp is aligned onto the encoder PTS
     * base via the last received sample (see [MotionTimeBase]); both bases
     * and the offset are logged, since a device that has been in standby
     * cannot be reproduced on demand. Returns the presentation timestamp
     * of the shutter inside the video, or null when no usable samples exist.
     */
    fun writeMp4(file: File, shutterElapsedUs: Long, orientationHintDegrees: Int = 0): Long? {
        val format = outputFormat ?: return null
        val lastPtsUs = buffer.latestPtsUs()
        val shutterPtsUs = MotionTimeBase.alignShutterUs(
            shutterElapsedUs, lastPtsUs, lastSampleElapsedUs
        )
        AppLog.i(
            "MotionPhoto",
            "shutter alignment: shutterElapsedUs=$shutterElapsedUs " +
                "lastSamplePtsUs=$lastPtsUs lastSampleElapsedUs=$lastSampleElapsedUs " +
                "alignedShutterPtsUs=$shutterPtsUs " +
                "baseOffsetUs=${shutterElapsedUs - shutterPtsUs}"
        )
        val samples = buffer.extract(shutterPtsUs)
        AppLog.i(
            "MotionPhoto",
            "extract samples=${samples.size} bufferSamples=${buffer.size()} " +
                "firstKeyFrame=${samples.firstOrNull()?.keyFrame} " +
                "windowUs=${samples.firstOrNull()?.ptsUs}..${samples.lastOrNull()?.ptsUs}"
        )
        if (samples.isEmpty() || !samples.first().keyFrame) return null
        val firstPts = samples.first().ptsUs
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(format)
            // The preview stream is sensor-oriented; without the hint the
            // appended video plays rotated against the still.
            muxer.setOrientationHint(((orientationHintDegrees % 360) + 360) % 360)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            for (sample in samples) {
                info.set(
                    0, sample.data.size, (sample.ptsUs - firstPts).coerceAtLeast(0L),
                    if (sample.keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
                muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            }
            muxer.stop()
        } finally {
            try { muxer.release() } catch (_: Exception) {}
        }
        return (shutterPtsUs - firstPts).coerceAtLeast(0L)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { drainThread?.join(500L) } catch (_: Exception) {}
        drainThread = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { if (::surface.isInitialized) surface.release() } catch (_: Exception) {}
        buffer.clear()
    }
}
