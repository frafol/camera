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
 * `adb reverse tcp:<port> tcp:<port>`, so the stream travels over the USB cable without
 * USB tethering: no network interface is created on the computer, its default route and
 * internet connection are untouched, and the server is never exposed to the LAN.
 *
 * Wire format (one binary WebSocket message per packet):
 *  - config: [1][width u16][height u16][fps u8][SPS/PPS in Annex B]
 *  - frame:  [2 = key / 3 = delta][presentation time us i64][Annex B access unit]
 * The viewer page decodes with WebCodecs (`avc.format = "annexb"`).
 */
class UsbH264Streamer(
    private val settings: LiveStreamSettings,
    width: Int,
    height: Int,
    private val onViewerCountChanged: (Int) -> Unit
) {
    val width: Int = width.coerceAtLeast(2) / 2 * 2
    val height: Int = height.coerceAtLeast(2) / 2 * 2

    private val running = AtomicBoolean(false)
    @Volatile private var encoder: MediaCodec? = null
    @Volatile var inputSurface: Surface? = null
        private set
    @Volatile private var drainThread: Thread? = null
    @Volatile private var configBytes: ByteArray? = null
    @Volatile private var viewer: Viewer? = null

    /**
     * Optional second consumer for encoded packets (the AOA transport).
     * Receives config/frame packets exactly as the WebSocket viewer does;
     * [force] marks packets that must not be dropped silently.
     */
    @Volatile var packetSink: ((packet: ByteArray, force: Boolean) -> Unit)? = null

    fun start() {
        check(running.compareAndSet(false, true)) { "USB encoder is already running" }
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
            inputSurface = codec.createInputSurface()
            codec.start()
            encoder = codec
            drainThread = Thread({ drainEncoder(codec) }, "LiveUsbEncoder").apply {
                isDaemon = true
                start()
            }
        } catch (error: Exception) {
            running.set(false)
            releaseEncoder()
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
        viewer?.close()
        viewer = null
        onViewerCountChanged(0)
        val thread = drainThread
        drainThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            try { thread.join(500) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseEncoder()
    }

    /** Hands the last codec config to [packetSink], if one was already produced. */
    fun replayConfig() {
        val config = configBytes ?: return
        packetSink?.invoke(usbConfigPacket(width, height, settings.fps, config), true)
        requestKeyFrame()
    }

    fun viewerCount(): Int = if (viewer?.isOpen() == true) 1 else 0

    fun updateBitrate(bitrateBps: Int) {
        try {
            encoder?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps)
            })
        } catch (error: Exception) {
            AppLog.w("UsbH264Streamer", "Could not update encoder bitrate", error)
        }
    }

    /**
     * Takes over [socket] after the WebSocket handshake response has been written.
     * Only one viewer is served; a second connection is rejected by the caller.
     */
    @Synchronized
    fun attachViewer(socket: Socket, input: BufferedInputStream): Boolean {
        if (!running.get() || viewer?.isOpen() == true) return false
        val newViewer = Viewer(socket, input) {
            if (viewer === it) {
                viewer = null
                onViewerCountChanged(0)
            }
        }
        viewer = newViewer
        newViewer.start()
        configBytes?.let { newViewer.enqueueConfig(it) }
        requestKeyFrame()
        onViewerCountChanged(1)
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

    private fun releaseEncoder() {
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
    }

    private fun drainEncoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (error: Exception) {
                if (running.get()) AppLog.w("UsbH264Streamer", "Encoder output failed", error)
                break
            }
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    val csd0 = format.getByteBuffer("csd-0")?.toByteArray()
                    val csd1 = format.getByteBuffer("csd-1")?.toByteArray()
                    if (csd0 != null) {
                        val config = if (csd1 != null) csd0 + csd1 else csd0
                        configBytes = config
                        viewer?.enqueueConfig(config)
                        packetSink?.invoke(usbConfigPacket(width, height, settings.fps, config), true)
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
                                    packetSink?.invoke(
                                        usbConfigPacket(width, height, settings.fps, data), true
                                    )
                                } else {
                                    val keyFrame =
                                        info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                    viewer?.enqueueFrame(keyFrame, info.presentationTimeUs, data)
                                    packetSink?.invoke(
                                        usbFramePacket(keyFrame, info.presentationTimeUs, data),
                                        keyFrame
                                    )
                                }
                            }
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
        private val onClosed: (Viewer) -> Unit
    ) {
        private val open = AtomicBoolean(true)
        private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_MESSAGES)
        @Volatile private var awaitingKeyFrame = true

        fun isOpen(): Boolean = open.get() && !socket.isClosed

        fun start() {
            try { socket.tcpNoDelay = true } catch (_: Exception) {}
            try { socket.soTimeout = 0 } catch (_: Exception) {}
            Thread({ writeLoop() }, "LiveUsbViewerWriter").apply { isDaemon = true; start() }
            Thread({ readLoop() }, "LiveUsbViewerReader").apply { isDaemon = true; start() }
        }

        fun enqueueConfig(config: ByteArray) {
            awaitingKeyFrame = true
            offer(usbConfigPacket(width, height, settings.fps, config), force = true)
        }

        fun enqueueFrame(keyFrame: Boolean, presentationTimeUs: Long, data: ByteArray) {
            if (awaitingKeyFrame && !keyFrame) return
            if (keyFrame) awaitingKeyFrame = false
            val packet = usbFramePacket(keyFrame, presentationTimeUs, data)
            if (!offer(packet, force = keyFrame) && !keyFrame) {
                // The viewer cannot keep up: drop deltas until the next keyframe instead of
                // building up latency in the queue.
                awaitingKeyFrame = true
            }
        }

        private fun offer(packet: ByteArray, force: Boolean): Boolean {
            val frame = webSocketFrame(0x2, packet)
            if (queue.offer(frame)) return true
            if (!force) return false
            queue.clear()
            return queue.offer(frame)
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
                val frame = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                try {
                    output.write(frame)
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
                        0x9 -> queue.offer(webSocketFrame(0xA, payload)) // ping -> pong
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

    companion object {
        private const val MAX_QUEUED_MESSAGES = 8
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
