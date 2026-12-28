package it.frafol.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * H.264-over-WebSocket transport for the USB LIVE mode.
 *
 * The phone only listens on 127.0.0.1. The computer reaches it through
 * `adb forward tcp:<port> tcp:<port>`, so the stream travels over the USB cable without
 * USB tethering: no network interface is created on the computer, its default route and
 * internet connection are untouched, and the server is never exposed to the LAN.
 *
 * Wire format (one binary WebSocket message per packet):
 *  - config: [1][width u16][height u16][fps u8][SPS/PPS in Annex B]
 *  - frame:  [2 = key / 3 = delta][presentation time us i64][Annex B access unit]
 *  - audio config: [19][sample_rate u32 BE][channels u8]
 *  - audio frame:  [20][pts_us i64 BE][PCM s16le interleaved] (48 kHz)
 *  - RequestKeyframe, desktop -> phone: [17]
 *  - SetBitrate, desktop -> phone: [18][bitrate bps u32 BE]
 *  - SetAudioEnabled, desktop -> phone: [21][0|1]
 *  - trusted token, phone -> desktop, first packet after a code pairing
 *    only: [22][base64url token UTF-8] (see CompanionPairing)
 * The viewer page decodes with WebCodecs (`avc.format = "annexb"`); the Camera
 * Link desktop companion uses the same connection for video and microphone audio.
 */
class UsbH264Streamer(
    initialSettings: LiveStreamSettings,
    width: Int,
    height: Int,
    private val onViewerCountChanged: (Int, Long) -> Unit
) {
    /**
     * Active encoder settings. Mutable: a format change restarts the
     * encoder with new settings on the same streamer, and the desktop
     * can retune the bitrate with SetBitrate. Keeping the constructor
     * value forever (the old behaviour) meant a 30 -> 60 FPS switch
     * restarted the encoder still configured for 30 FPS and the old
     * bitrate, and the Config packet kept announcing 30 FPS.
     */
    @Volatile var settings: LiveStreamSettings = initialSettings
        private set

    var width: Int = width.coerceAtLeast(2) / 2 * 2
        private set
    var height: Int = height.coerceAtLeast(2) / 2 * 2
        private set

    private val running = AtomicBoolean(false)
    @Volatile private var encoder: MediaCodec? = null
    @Volatile var inputSurface: Surface? = null
        private set
    @Volatile private var drainThread: Thread? = null
    /** Per-drain-thread stop signal: restart keeps [running] true. */
    @Volatile private var drainStop: AtomicBoolean? = null
    @Volatile private var configBytes: ByteArray? = null
    @Volatile private var viewer: Viewer? = null
    private val nextViewerGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Desktop SetAudioEnabled control ([21][0|1]) received on the companion
     * WebSocket. The controller starts/stops microphone capture accordingly;
     * audio is off until the desktop explicitly enables it.
     */
    @Volatile var onSetAudioEnabled: ((Boolean, Long) -> Unit)? = null

    // Last AudioConfig emitted by the capture, replayed to a viewer that
    // (re)connects while audio is already running. Cleared when audio stops.
    @Volatile private var audioConfigPacket: ByteArray? = null

    fun start() {
        check(running.compareAndSet(false, true)) { "USB encoder is already running" }
        try {
            startEncoder()
        } catch (error: Exception) {
            running.set(false)
            releaseEncoderOwned(drainThread)
            drainThread = null
            drainStop = null
            throw error
        }
    }

    /**
     * Recreates only the encoder at new dimensions (phone rotation) while
     * keeping the same viewer socket and audio state: the companion stays
     * connected and simply receives a fresh Config + keyframe at the new
     * aspect ratio. Recreating the whole streamer used to close the viewer
     * socket, forcing a manual reconnect on every rotation.
     */
    @Synchronized
    fun restartEncoder(
        newWidth: Int,
        newHeight: Int,
        newSettings: LiveStreamSettings = settings
    ) {
        check(running.get()) { "USB encoder is not running" }
        settings = newSettings
        val thread = drainThread
        drainThread = null
        // Signal this drain thread to stop and JOIN it before releasing the
        // codec: releasing first raced dequeue/outputFormat/getOutputBuffer
        // on the still-running drain loop. [running] stays true throughout,
        // the viewer and its queue (including audio) are left untouched.
        drainStop?.set(true)
        drainStop = null
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join(500) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // Still alive after the join timeout: ownership of the old codec
        // moves to a reaper that releases it once the thread terminates.
        releaseEncoderOwned(thread)
        width = newWidth.coerceAtLeast(2) / 2 * 2
        height = newHeight.coerceAtLeast(2) / 2 * 2
        configBytes = null
        startEncoder()
        requestKeyFrame()
    }

    private fun startEncoder() {
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
                // A keyframe every second at 4K bitrates pulses visibly; viewers that
                // join or fall behind request a sync frame explicitly instead.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                // Without an explicit level some encoders cap the format below what
                // 1080p60/4K needs and quietly deliver a softer picture.
                setInteger(MediaFormat.KEY_LEVEL, avcLevelFor(width, height, settings.fps))
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                )
                // Realtime priority and no B-frames keep glass-to-glass latency low.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, settings.fps)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                // Vendor low-latency mode where the encoder exposes it; ignored elsewhere.
                setInteger("latency", 0)
            }
            val codec = try {
                createConfiguredEncoder(format)
            } catch (error: Exception) {
                // Some encoders reject the low-latency/profile extras: retry with the
                // minimal surface format every H.264 encoder must accept.
                AppLog.w("UsbH264Streamer", "Encoder rejected low-latency format, retrying minimal", error)
                val minimal = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height
                ).apply {
                    setInteger(
                        MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, settings.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
                createConfiguredEncoder(minimal)
            }
            encoder = codec
            inputSurface = codec.createInputSurface()
            codec.start()
            val stopSignal = AtomicBoolean(false)
            drainStop = stopSignal
            drainThread = Thread({ drainEncoder(codec, stopSignal) }, "LiveUsbEncoder").apply {
                isDaemon = true
                start()
            }
        } catch (error: Exception) {
            releaseEncoderOwned(drainThread)
            drainThread = null
            drainStop = null
            throw error
        }
    }

    private fun createConfiguredEncoder(format: MediaFormat): MediaCodec {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return codec
        } catch (error: Exception) {
            try { codec.release() } catch (_: Exception) {}
            throw error
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val closingGeneration = viewer?.generation ?: 0L
        viewer?.close()
        viewer = null
        onViewerCountChanged(0, closingGeneration)
        val thread = drainThread
        drainThread = null
        drainStop?.set(true)
        drainStop = null
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join(500) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseEncoderOwned(thread)
    }

    /**
     * Queues a microphone packet (AudioConfig id 19 / AudioFrame id 20) on the
     * companion viewer's existing send queue. Audio frames are the first thing
     * dropped under backpressure, ahead of any video packet.
     */
    fun enqueueAudioPacket(packet: ByteArray) {
        if (packet.isEmpty()) return
        when (packet[0].toInt() and 0xFF) {
            USB_AUDIO_CONFIG_PACKET_ID -> {
                audioConfigPacket = packet
                viewer?.enqueueAudioConfig(packet)
            }
            USB_AUDIO_FRAME_PACKET_ID -> viewer?.enqueueAudioFrame(packet)
        }
    }

    /** Forgets the audio config and drops queued audio (capture stopped). */
    fun clearAudio() {
        audioConfigPacket = null
        viewer?.dropQueuedAudio()
    }

    fun viewerCount(): Int = if (viewer?.isOpen() == true) 1 else 0

    fun updateBitrate(bitrateBps: Int) {
        val clamped = bitrateBps.coerceIn(1_000_000, 50_000_000)
        // Remember it so an encoder restart (rotation, format change)
        // keeps the bitrate the desktop asked for.
        settings = settings.copy(bitrateBps = clamped)
        try {
            encoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            })
        } catch (error: Exception) {
            AppLog.w("UsbH264Streamer", "Could not update encoder bitrate", error)
        }
    }

    /**
     * Takes over [socket] after the WebSocket handshake response has been written.
     * Only one viewer is served; a second connection is rejected by the caller.
     * [initialPacket] (the type-22 trusted token after a code pairing) is
     * queued before the viewer is published or started, so it is always the
     * first packet on the connection, ahead of Config and any frame.
     */
    @Synchronized
    fun attachViewer(
        socket: Socket,
        input: BufferedInputStream,
        initialPacket: ByteArray? = null
    ): Boolean {
        if (!running.get() || viewer?.isOpen() == true) return false
        val generation = nextViewerGeneration.incrementAndGet()
        val newViewer = Viewer(socket, input, generation) {
            if (viewer === it) {
                viewer = null
                onViewerCountChanged(0, it.generation)
            }
        }
        initialPacket?.let { newViewer.enqueueFirst(it) }
        viewer = newViewer
        // Register the viewer generation BEFORE starting the reader
        // thread: the desktop may send SetAudioEnabled immediately on
        // connect, and if the reader delivered it before the
        // generation was registered, the command was rejected as
        // belonging to a not-yet-connected viewer and lost.
        onViewerCountChanged(1, generation)
        configBytes?.let { newViewer.enqueueConfig(it) }
        // Audio already running (reconnect): config precedes any audio frame.
        audioConfigPacket?.let { newViewer.enqueueAudioConfig(it) }
        newViewer.start()
        requestKeyFrame()
        return true
    }

    fun requestKeyFrame() {
        try {
            encoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (_: Exception) {
        }
    }

    @Volatile private var lastThrottledKeyFrameRequestMs = 0L

    /**
     * Keyframe request for drop recovery (viewer queue overflow,
     * desktop RequestKeyframe): at most one every 300 ms, so a burst
     * of drops cannot turn into a stream of huge keyframes that
     * starves the queue further.
     */
    fun requestKeyFrameThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastThrottledKeyFrameRequestMs < 300) return
        lastThrottledKeyFrameRequestMs = now
        requestKeyFrame()
    }

    /**
     * Releases the current encoder/surface, but never while [thread]
     * (its drain thread) is still using the codec: if the thread has
     * not terminated, ownership transfers to a reaper thread that joins
     * it first and only then stops/releases. Fields are cleared up
     * front so a replacement encoder can start meanwhile.
     */
    private fun releaseEncoderOwned(thread: Thread?) {
        val codec = encoder
        val surface = inputSurface
        if (encoder === codec) encoder = null
        if (inputSurface === surface) inputSurface = null
        if (codec == null && surface == null) return
        val deferred = releaseAfterThreadEnds(thread, "LiveUsbEncoderReaper") {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { surface?.release() } catch (_: Exception) {}
        } != null
        if (deferred) {
            AppLog.w(
                "UsbH264Streamer",
                "Encoder drain thread still alive; deferring codec release"
            )
        }
    }

    private fun drainEncoder(codec: MediaCodec, stopSignal: AtomicBoolean) {
        val info = MediaCodec.BufferInfo()
        while (running.get() && !stopSignal.get()) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (error: Exception) {
                if (running.get() && !stopSignal.get()) {
                    AppLog.w("UsbH264Streamer", "Encoder output failed", error)
                }
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    try {
                        val format = codec.outputFormat
                        val csd0 = format.getByteBuffer("csd-0")?.toByteArray()
                        val csd1 = format.getByteBuffer("csd-1")?.toByteArray()
                        if (csd0 != null) {
                            val config = if (csd1 != null) csd0 + csd1 else csd0
                            configBytes = config
                            viewer?.enqueueConfig(config)
                        }
                    } catch (error: Exception) {
                        // Codec released/stopped under us during restart.
                        if (!stopSignal.get()) {
                            AppLog.w("UsbH264Streamer", "Encoder format failed", error)
                        }
                        break
                    }
                }
                index >= 0 -> {
                    try {
                        if (info.size > 0) {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buffer.get(data)
                                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                    configBytes = data
                                    viewer?.enqueueConfig(data)
                                } else {
                                    val keyFrame =
                                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                    viewer?.enqueueFrame(keyFrame, info.presentationTimeUs, data)
                                }
                            }
                        }
                    } catch (error: Exception) {
                        if (!stopSignal.get()) {
                            AppLog.w("UsbH264Streamer", "Encoder buffer failed", error)
                        }
                    } finally {
                        try { codec.releaseOutputBuffer(index, false) } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val copy = duplicate()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        return bytes
    }

    private inner class Viewer(
        private val socket: Socket,
        private val input: BufferedInputStream,
        val generation: Long,
        private val onClosed: (Viewer) -> Unit
    ) {
        private val open = AtomicBoolean(true)
        private val queue = ArrayBlockingQueue<QueuedMessage>(MAX_QUEUED_MESSAGES)
        private val queueLock = Any()
        @Volatile private var awaitingKeyFrame = true
        @Volatile private var audioConfigSent = false

        fun isOpen(): Boolean = open.get() && !socket.isClosed

        fun start() {
            try { socket.tcpNoDelay = true } catch (_: Exception) {}
            try { socket.soTimeout = 0 } catch (_: Exception) {}
            Thread({ writeLoop() }, "LiveUsbViewerWriter").apply { isDaemon = true; start() }
            Thread({ readLoop() }, "LiveUsbViewerReader").apply { isDaemon = true; start() }
        }

        /** Queues [packet] ahead of everything else (trusted token, type 22). */
        fun enqueueFirst(packet: ByteArray) {
            offer(packet, force = true, kind = Kind.CONTROL)
        }

        fun enqueueConfig(config: ByteArray) {
            awaitingKeyFrame = true
            offer(usbConfigPacket(width, height, settings.fps, config), force = true, kind = Kind.VIDEO)
        }

        fun enqueueFrame(keyFrame: Boolean, presentationTimeUs: Long, data: ByteArray) {
            if (awaitingKeyFrame && !keyFrame) return
            if (keyFrame) awaitingKeyFrame = false
            val packet = usbFramePacket(keyFrame, presentationTimeUs, data)
            if (!offer(packet, force = keyFrame, kind = Kind.VIDEO) && !keyFrame) {
                // The viewer cannot keep up: drop deltas until the next
                // keyframe instead of building up latency in the queue,
                // and ask the encoder for that keyframe right away.
                // Waiting for the natural GOP froze the picture for up
                // to 2 seconds after every overflow.
                awaitingKeyFrame = true
                requestKeyFrameThrottled()
            }
        }

        fun enqueueAudioConfig(packet: ByteArray): Boolean {
            // Never evict video for the 6-byte config: if the queue is full of
            // video, the next audio frame retries the config before itself.
            val queued = offer(packet, force = true, kind = Kind.AUDIO_CONFIG)
            if (queued) audioConfigSent = true
            return queued
        }

        fun enqueueAudioFrame(packet: ByteArray) {
            if (!audioConfigSent) {
                val config = audioConfigPacket ?: return
                if (!enqueueAudioConfig(config)) return // drop frame, retry config next chunk
            }
            // Backpressure drops audio first: offer() refuses audio frames when
            // the queue is full instead of displacing video.
            offer(packet, force = false, kind = Kind.AUDIO_FRAME)
        }

        fun dropQueuedAudio() {
            synchronized(queueLock) {
                queue.removeIf { it.kind == Kind.AUDIO_FRAME || it.kind == Kind.AUDIO_CONFIG }
            }
            audioConfigSent = false
        }

        private fun offer(packet: ByteArray, force: Boolean, kind: Kind): Boolean {
            val message = QueuedMessage(webSocketFrame(0x2, packet), kind)
            synchronized(queueLock) {
                if (queue.offer(message)) return true
                // Queue full. Audio frames yield to everything already queued.
                if (kind == Kind.AUDIO_FRAME) return false
                // Video (and the audio config) evict queued audio frames first,
                // so backpressure drops audio before any video packet.
                queue.removeIf { it.kind == Kind.AUDIO_FRAME }
                if (queue.offer(message)) return true
                // The audio config must not clear queued video; it is retried
                // ahead of the next audio frame instead.
                if (kind == Kind.AUDIO_CONFIG) return false
                // Stale queued frames only add latency now: clear them
                // so the resync keyframe is not stuck behind deltas the
                // viewer can no longer use. Control packets (the type-22
                // trusted token, pongs) are never evicted. For a dropped
                // delta this still returns false; the caller marks the
                // viewer as awaiting a keyframe and requests one.
                queue.removeIf { it.kind != Kind.CONTROL }
                audioConfigSent = false
                return if (force) queue.offer(message) else false
            }
        }

        fun close() {
            if (!open.compareAndSet(true, false)) return
            try { socket.close() } catch (_: Exception) {}
            onClosed(this)
        }

        private fun writeLoop() {
            val output: OutputStream = try {
                socket.getOutputStream()
            } catch (_: Exception) {
                close()
                return
            }
            while (open.get()) {
                val message = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                try {
                    output.write(message.frame)
                    output.flush()
                } catch (_: Exception) {
                    break
                }
            }
            close()
        }

        /** Consumes client frames so ping/close are handled and a dead viewer is detected. */
        private fun readLoop() {
            try {
                while (open.get()) {
                    val first = input.read()
                    if (first < 0) break
                    val second = input.read()
                    if (second < 0) break
                    val opcode = first and 0x0F
                    val masked = second and 0x80 != 0
                    var length = (second and 0x7F).toLong()
                    if (length == 126L) {
                        length = ((readByte() shl 8) or readByte()).toLong()
                    } else if (length == 127L) {
                        length = 0
                        repeat(8) { length = (length shl 8) or readByte().toLong() }
                    }
                    require(length in 0..MAX_CLIENT_FRAME_BYTES) { "WebSocket frame too large" }
                    val mask = if (masked) ByteArray(4).also { readFully(it) } else null
                    val payload = ByteArray(length.toInt()).also { readFully(it) }
                    if (mask != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                        }
                    }
                    when (opcode) {
                        0x8 -> break // close
                        0x9 -> synchronized(queueLock) { // ping -> pong
                            queue.offer(QueuedMessage(webSocketFrame(0xA, payload), Kind.CONTROL))
                        }
                        // Companion control packets. RequestKeyframe and
                        // SetBitrate used to be silently ignored here,
                        // so the desktop could neither resync after a
                        // drop (it waited out the 2 s GOP) nor set the
                        // encoder bitrate for the format.
                        0x2 -> when {
                            parseRequestKeyframe(payload) -> requestKeyFrameThrottled()
                            parseSetBitrate(payload) != null ->
                                updateBitrate(parseSetBitrate(payload)!!)
                            else -> parseSetAudioEnabled(payload)?.let { enabled ->
                                try { onSetAudioEnabled?.invoke(enabled, generation) } catch (_: Exception) {}
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            close()
        }

        private fun readByte(): Int {
            val value = input.read()
            require(value >= 0) { "Unexpected end of WebSocket stream" }
            return value
        }

        private fun readFully(target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val count = input.read(target, offset, target.size - offset)
                require(count >= 0) { "Unexpected end of WebSocket stream" }
                offset += count
            }
        }
    }

    private enum class Kind { VIDEO, AUDIO_CONFIG, AUDIO_FRAME, CONTROL }

    private class QueuedMessage(val frame: ByteArray, val kind: Kind)

    companion object {
        // Half a second of 60 FPS video plus audio: absorbs writer
        // stalls and keyframe spikes without dropping deltas. The old
        // depth of 8 overflowed on any hiccup and froze the picture
        // until the next keyframe.
        private const val MAX_QUEUED_MESSAGES = 30
        private const val MAX_CLIENT_FRAME_BYTES = 64 * 1024
    }
}

/** H.264 level that covers the format: 4K60 needs 5.2, 4K30/1080p60 need 4.2. */
internal fun avcLevelFor(width: Int, height: Int, fps: Int): Int {
    val pixelsPerSecond = width.toLong() * height.toLong() * fps.coerceAtLeast(1)
    return when {
        pixelsPerSecond > 3840L * 2160L * 30L -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
        pixelsPerSecond > 1920L * 1080L * 30L -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
        else -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
    }
}

internal fun usbConfigPacket(width: Int, height: Int, fps: Int, config: ByteArray): ByteArray {
    val packet = ByteArray(6 + config.size)
    packet[0] = 1
    packet[1] = (width shr 8).toByte()
    packet[2] = width.toByte()
    packet[3] = (height shr 8).toByte()
    packet[4] = height.toByte()
    packet[5] = fps.toByte()
    config.copyInto(packet, destinationOffset = 6)
    return packet
}

internal fun usbFramePacket(keyFrame: Boolean, presentationTimeUs: Long, data: ByteArray): ByteArray {
    val packet = ByteArray(9 + data.size)
    packet[0] = if (keyFrame) 2 else 3
    for (i in 0 until 8) {
        packet[1 + i] = (presentationTimeUs shr (56 - i * 8)).toByte()
    }
    data.copyInto(packet, destinationOffset = 9)
    return packet
}

internal fun webSocketAcceptKey(clientKey: String): String {
    val digest = MessageDigest.getInstance("SHA-1")
        .digest((clientKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
    return java.util.Base64.getEncoder().encodeToString(digest)
}

internal fun webSocketFrame(opcode: Int, payload: ByteArray): ByteArray {
    val headerSize = when {
        payload.size < 126 -> 2
        payload.size <= 0xFFFF -> 4
        else -> 10
    }
    val frame = ByteArray(headerSize + payload.size)
    frame[0] = (0x80 or opcode).toByte()
    when (headerSize) {
        2 -> frame[1] = payload.size.toByte()
        4 -> {
            frame[1] = 126
            frame[2] = (payload.size shr 8).toByte()
            frame[3] = payload.size.toByte()
        }
        else -> {
            frame[1] = 127
            val length = payload.size.toLong()
            for (i in 0 until 8) {
                frame[2 + i] = (length shr (56 - i * 8)).toByte()
            }
        }
    }
    payload.copyInto(frame, destinationOffset = headerSize)
    return frame
}

/** RequestKeyframe: [17]. True only for that exact control packet. */
internal fun parseRequestKeyframe(payload: ByteArray): Boolean =
    payload.size == 1 && (payload[0].toInt() and 0xFF) == 17

/** SetBitrate: [18][bitrate bps u32 BE]. Null for anything else. */
internal fun parseSetBitrate(payload: ByteArray): Int? {
    if (payload.size < 5) return null
    if ((payload[0].toInt() and 0xFF) != 18) return null
    var value = 0L
    for (i in 1..4) value = (value shl 8) or (payload[i].toLong() and 0xFF)
    return value.coerceIn(1_000_000L, 50_000_000L).toInt()
}
