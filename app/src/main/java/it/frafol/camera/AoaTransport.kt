package it.frafol.camera

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android Open Accessory transport for the Camera Link desktop app.
 *
 * The computer switches the phone into accessory mode (the protocol Android
 * Auto uses); Android then offers this app the accessory stream. No USB
 * debugging, no tethering, no network: H.264 packets travel over the cable
 * as length-prefixed messages, with small control packets coming back
 * (hello / request keyframe / set bitrate). See the camera-link repository
 * for the desktop side and the wire protocol.
 */
class AoaTransport(
    context: Context,
    private val onViewerCountChanged: (Int) -> Unit,
    private val onRequestKeyframe: () -> Unit,
    private val onSetBitrate: (Int) -> Unit
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(UsbManager::class.java)
    private val running = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_MESSAGES)
    @Volatile private var descriptor: ParcelFileDescriptor? = null
    @Volatile private var awaitingKeyFrame = true
    @Volatile private var configPacket: ByteArray? = null

    @Volatile private var permissionRequested = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // The desktop may switch the phone into accessory mode while
                // LIVE is already running: pick the accessory up right away
                // instead of forcing the user to restart the transmission.
                UsbManager.ACTION_USB_ACCESSORY_ATTACHED -> {
                    val accessory = accessoryExtra(intent) ?: findAccessory() ?: return
                    if (isCameraLinkAccessory(accessory)) tryOpen(accessory)
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    permissionRequested = false
                    if (descriptor != null) {
                        closeAccessory()
                        onViewerCountChanged(0)
                    }
                }
                ACTION_USB_PERMISSION -> onPermissionResult(intent)
            }
        }
    }

    private fun accessoryExtra(intent: Intent): UsbAccessory? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }

    private fun isCameraLinkAccessory(accessory: UsbAccessory): Boolean =
        accessory.manufacturer == MANUFACTURER && accessory.model == MODEL

    private fun tryOpen(accessory: UsbAccessory) {
        if (!running.get() || descriptor != null) return
        if (usbManager.hasPermission(accessory)) {
            permissionRequested = false
            openAccessory(accessory)
        } else if (!permissionRequested) {
            permissionRequested = true
            requestPermission(accessory)
        }
    }

    private fun onPermissionResult(intent: Intent) {
        permissionRequested = false
        val accessory = accessoryExtra(intent)
        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
        if (granted && accessory != null) {
            openAccessory(accessory)
        } else {
            AppLog.w(TAG, "USB accessory permission denied")
        }
    }

    /** Starts listening for the Camera Link accessory. Safe to call once per stream. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(usbReceiver, filter)
        }
        // The desktop may have switched the phone into accessory mode before
        // the stream started; pick the accessory up immediately in that case.
        findAccessory()?.let { tryOpen(it) }
        // Robust fallback: some OEM builds swallow the attach broadcast when
        // the accessory intent launches the activity instead. Poll while
        // waiting so Connect on the PC works with LIVE already running.
        Thread({
            while (running.get()) {
                try { Thread.sleep(2_000) } catch (_: InterruptedException) { break }
                if (running.get() && descriptor == null) {
                    findAccessory()?.let { tryOpen(it) }
                }
            }
        }, "LiveAoaAttachWatch").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { appContext.unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        closeAccessory()
        onViewerCountChanged(0)
    }

    fun isConnected(): Boolean = descriptor != null

    /** Packet sink fed by [UsbH264Streamer]: config and frame packets. */
    fun onPacket(packet: ByteArray, force: Boolean) {
        if (packet.firstOrNull() == PACKET_CONFIG) {
            configPacket = packet
            awaitingKeyFrame = true
        }
        if (!isConnected()) return
        offer(packet, force)
    }

    private fun offer(packet: ByteArray, force: Boolean) {
        val keyFrame = packet.firstOrNull() == PACKET_KEY_FRAME
        if (awaitingKeyFrame && !keyFrame && packet.firstOrNull() != PACKET_CONFIG) return
        if (keyFrame) awaitingKeyFrame = false
        val message = frame(packet)
        if (queue.offer(message)) return
        if (!force) {
            // Desktop cannot keep up: drop deltas until the next keyframe.
            awaitingKeyFrame = true
            return
        }
        queue.clear()
        // The config must survive the flush, or the desktop cannot decode.
        if (packet.firstOrNull() != PACKET_CONFIG) configPacket?.let { queue.offer(frame(it)) }
        queue.offer(message)
    }

    private fun frame(packet: ByteArray): ByteArray {
        val message = ByteArray(4 + packet.size)
        message[0] = (packet.size ushr 24).toByte()
        message[1] = (packet.size ushr 16).toByte()
        message[2] = (packet.size ushr 8).toByte()
        message[3] = packet.size.toByte()
        packet.copyInto(message, destinationOffset = 4)
        return message
    }

    private fun findAccessory(): UsbAccessory? =
        usbManager.accessoryList?.firstOrNull {
            it.manufacturer == MANUFACTURER && it.model == MODEL
        } ?: usbManager.accessoryList?.firstOrNull()

    private fun requestPermission(accessory: UsbAccessory) {
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        val pending = PendingIntent.getBroadcast(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        usbManager.requestPermission(accessory, pending)
    }

    @Synchronized
    private fun openAccessory(accessory: UsbAccessory) {
        if (!running.get() || descriptor != null) return
        val opened = try {
            usbManager.openAccessory(accessory)
        } catch (error: Exception) {
            AppLog.w(TAG, "Could not open USB accessory", error)
            null
        } ?: return
        descriptor = opened
        awaitingKeyFrame = true
        configPacket?.let { offer(it, force = true) }
        onRequestKeyframe()
        onViewerCountChanged(1)
        Thread({ writeLoop(opened) }, "LiveAoaWriter").apply { isDaemon = true; start() }
        Thread({ readLoop(opened) }, "LiveAoaReader").apply { isDaemon = true; start() }
    }

    private fun closeAccessory() {
        val opened = descriptor ?: return
        descriptor = null
        queue.clear()
        try { opened.close() } catch (_: Exception) {}
    }

    private fun writeLoop(opened: ParcelFileDescriptor) {
        val output = FileOutputStream(opened.fileDescriptor)
        try {
            while (running.get() && descriptor === opened) {
                val message = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                if (descriptor !== opened) {
                    // A newer connection owns the queue now.
                    queue.offer(message)
                    break
                }
                output.write(message)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            if (descriptor === opened) {
                closeAccessory()
                onViewerCountChanged(0)
            }
        }
    }

    /**
     * Control packets from the desktop: hello, request keyframe, set bitrate.
     *
     * The accessory driver discards whatever does not fit in the buffer passed
     * to read(), so always read into a large buffer and split messages here;
     * reading the 4-byte header on its own loses the rest of the transfer.
     */
    private fun readLoop(opened: ParcelFileDescriptor) {
        val input = FileInputStream(opened.fileDescriptor)
        val chunk = ByteArray(READ_BUFFER_BYTES)
        var pending = ByteArray(0)
        try {
            while (running.get() && descriptor === opened) {
                val count = input.read(chunk)
                if (count < 0) break
                pending += chunk.copyOf(count)
                var offset = 0
                while (pending.size - offset >= 4) {
                    val length = ((pending[offset].toInt() and 0xFF) shl 24) or
                        ((pending[offset + 1].toInt() and 0xFF) shl 16) or
                        ((pending[offset + 2].toInt() and 0xFF) shl 8) or
                        (pending[offset + 3].toInt() and 0xFF)
                    if (length !in 1..MAX_CONTROL_BYTES) {
                        offset = pending.size
                        break
                    }
                    if (pending.size - offset - 4 < length) break
                    onControl(pending.copyOfRange(offset + 4, offset + 4 + length))
                    offset += 4 + length
                }
                pending = pending.copyOfRange(offset, pending.size)
            }
        } catch (_: Exception) {
        } finally {
            if (descriptor === opened) {
                closeAccessory()
                onViewerCountChanged(0)
            }
        }
    }

    private fun onControl(payload: ByteArray) {
        when (payload[0].toInt() and 0xFF) {
            // A desktop app (re)started on an accessory that is already open:
            // it needs the config again before it can decode anything.
            PACKET_HELLO -> {
                queue.clear()
                awaitingKeyFrame = true
                configPacket?.let { offer(it, force = true) }
                onRequestKeyframe()
            }
            PACKET_REQUEST_KEYFRAME -> onRequestKeyframe()
            PACKET_SET_BITRATE -> if (payload.size >= 5) {
                val bitrate = ((payload[1].toInt() and 0xFF) shl 24) or
                    ((payload[2].toInt() and 0xFF) shl 16) or
                    ((payload[3].toInt() and 0xFF) shl 8) or
                    (payload[4].toInt() and 0xFF)
                if (bitrate in 1_000_000..50_000_000) onSetBitrate(bitrate)
            }
            else -> Unit
        }
    }

    companion object {
        private const val TAG = "AoaTransport"
        private const val ACTION_USB_PERMISSION = "it.frafol.camera.USB_PERMISSION"
        const val MANUFACTURER = "frafol"
        const val MODEL = "Camera Link"
        private const val MAX_QUEUED_MESSAGES = 8
        private const val MAX_CONTROL_BYTES = 64 * 1024
        private const val READ_BUFFER_BYTES = 16 * 1024
        private const val PACKET_CONFIG: Byte = 1
        private const val PACKET_KEY_FRAME: Byte = 2
        private const val PACKET_HELLO = 16
        private const val PACKET_REQUEST_KEYFRAME = 17
        private const val PACKET_SET_BITRATE = 18
    }
}
