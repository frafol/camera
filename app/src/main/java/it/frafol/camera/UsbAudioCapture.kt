package it.frafol.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Microphone audio for the USB (ADB) LIVE mode, shared wire protocol with the
 * Camera Link desktop companion. Audio travels as binary WebSocket payloads on
 * the same companion connection as the H.264 video packets:
 *  - AudioConfig: [19][sample_rate u32 BE][channels u8]
 *  - AudioFrame:  [20][pts_us i64 BE][PCM s16le interleaved], 48 kHz
 *  - SetAudioEnabled (desktop -> phone): [21][0|1]
 *
 * Capture only runs after the desktop sends SetAudioEnabled(true); the config
 * packet is emitted at activation, before the first frame. Without the
 * RECORD_AUDIO permission (or if the recorder fails to start) [start] returns
 * false and the video stream carries on without audio.
 */
class UsbAudioCapture(
    private val context: Context,
    private val onPacket: (ByteArray) -> Unit
) {
    private val running = AtomicBoolean(false)
    @Volatile private var record: AudioRecord? = null
    @Volatile private var thread: Thread? = null
    // Reaper owning a recorder whose capture thread outlived stop()'s
    // join timeout: it releases only after the thread terminates, and
    // start() refuses a second recorder until that release happened.
    @Volatile private var releasingThread: Thread? = null

    fun isRunning(): Boolean = running.get()

    @SuppressLint("MissingPermission") // Checked explicitly below before constructing AudioRecord.
    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        releasingThread?.let { reaper ->
            try { reaper.join(300) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (reaper.isAlive) {
                AppLog.w(TAG, "Previous microphone capture still releasing; staying off")
                return false
            }
            releasingThread = null
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.w(TAG, "Microphone permission not granted; USB audio stays off")
            return false
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            AppLog.w(TAG, "AudioRecord buffer size unavailable: $minBuffer")
            return false
        }
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, CHUNK_BYTES * 4)
            )
        } catch (error: Exception) {
            AppLog.w(TAG, "Could not create AudioRecord", error)
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.w(TAG, "AudioRecord did not initialize")
            try { recorder.release() } catch (_: Exception) {}
            return false
        }
        return try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord did not enter recording state")
            }
            record = recorder
            running.set(true)
            // Config first: the desktop must know rate/channels before any frame.
            onPacket(usbAudioConfigPacket(SAMPLE_RATE_HZ, CHANNELS))
            thread = Thread({ captureLoop(recorder) }, "LiveUsbAudio").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            AppLog.w(TAG, "Could not start microphone capture", error)
            running.set(false)
            record = null
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
            false
        }
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) {
            // No capture thread owns the recorder in this state.
            if (thread?.isAlive != true) {
                record?.let { try { it.release() } catch (_: Exception) {} }
                record = null
            }
            return
        }
        val recorder = record
        record = null
        try { recorder?.stop() } catch (_: Exception) {}
        val captureThread = thread
        thread = null
        if (captureThread != null && captureThread !== Thread.currentThread()) {
            try { captureThread.join(300) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (captureThread == null || !captureThread.isAlive ||
            captureThread === Thread.currentThread()
        ) {
            try { recorder?.release() } catch (_: Exception) {}
        } else {
            // Never release the AudioRecord under its still-running
            // capture thread: a reaper joins it first, then releases.
            AppLog.w(TAG, "Capture thread still alive; deferring AudioRecord release")
            releasingThread = Thread({
                var interrupted = false
                while (captureThread.isAlive) {
                    try {
                        captureThread.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
                try { recorder?.release() } catch (_: Exception) {}
            }, "LiveUsbAudioReaper").apply { isDaemon = true; start() }
        }
    }

    private fun captureLoop(recorder: AudioRecord) {
        val buffer = ByteArray(CHUNK_BYTES)
        while (running.get()) {
            val read = try {
                recorder.read(buffer, 0, buffer.size)
            } catch (error: Exception) {
                if (running.get()) AppLog.w(TAG, "Microphone read failed", error)
                break
            }
            when {
                read > 0 -> {
                    // Timestamp the start of this chunk on the monotonic clock,
                    // the same domain the encoder presentation times live in.
                    val chunkUs = read.toLong() * 1_000_000L /
                        (SAMPLE_RATE_HZ.toLong() * CHANNELS * BYTES_PER_SAMPLE)
                    val ptsUs = System.nanoTime() / 1_000L - chunkUs
                    try {
                        onPacket(usbAudioFramePacket(ptsUs, buffer.copyOf(read)))
                    } catch (error: Exception) {
                        AppLog.w(TAG, "Could not hand audio frame to the streamer", error)
                    }
                }
                read == AudioRecord.ERROR_INVALID_OPERATION ||
                    read == AudioRecord.ERROR_BAD_VALUE ||
                    read == AudioRecord.ERROR_DEAD_OBJECT -> {
                    if (running.get()) AppLog.w(TAG, "Microphone read error: $read")
                    break
                }
                // ERROR (generic) / 0: transient on some devices, keep going
                // unless stop() flipped the flag meanwhile.
            }
        }
    }

    companion object {
        private const val TAG = "UsbAudioCapture"
        const val SAMPLE_RATE_HZ = 48_000
        const val CHANNELS = 1
        private const val BYTES_PER_SAMPLE = 2
        // 10 ms of mono s16le at 48 kHz: small enough for low latency and for
        // the shared viewer queue to drop cheaply under backpressure.
        private const val CHUNK_BYTES = SAMPLE_RATE_HZ / 100 * CHANNELS * BYTES_PER_SAMPLE
    }
}

internal const val USB_AUDIO_CONFIG_PACKET_ID = 19
internal const val USB_AUDIO_FRAME_PACKET_ID = 20
internal const val USB_SET_AUDIO_ENABLED_PACKET_ID = 21

/** AudioConfig: [19][sample_rate u32 BE][channels u8]. */
internal fun usbAudioConfigPacket(sampleRateHz: Int, channels: Int): ByteArray {
    val packet = ByteArray(6)
    packet[0] = USB_AUDIO_CONFIG_PACKET_ID.toByte()
    for (i in 0 until 4) {
        packet[1 + i] = (sampleRateHz shr (24 - i * 8)).toByte()
    }
    packet[5] = channels.toByte()
    return packet
}

/** AudioFrame: [20][pts_us i64 BE][PCM s16le interleaved]. */
internal fun usbAudioFramePacket(ptsUs: Long, pcmS16le: ByteArray): ByteArray {
    val packet = ByteArray(9 + pcmS16le.size)
    packet[0] = USB_AUDIO_FRAME_PACKET_ID.toByte()
    for (i in 0 until 8) {
        packet[1 + i] = (ptsUs shr (56 - i * 8)).toByte()
    }
    pcmS16le.copyInto(packet, destinationOffset = 9)
    return packet
}

/** Parses SetAudioEnabled [21][0|1]; null for anything else. */
internal fun parseSetAudioEnabled(payload: ByteArray): Boolean? {
    if (payload.size < 2) return null
    if ((payload[0].toInt() and 0xFF) != USB_SET_AUDIO_ENABLED_PACKET_ID) return null
    return when (payload[1].toInt() and 0xFF) {
        0 -> false
        1 -> true
        else -> null
    }
}
