package it.frafol.camera

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class NfcLiveShareAvailability {
    SUPPORTED,
    DISABLED,
    UNSUPPORTED
}

/**
 * Short-lived NFC sharing for the Wi-Fi Live viewer URL.
 *
 * The phone emulates a read-only NFC Forum Type 4 Tag containing one NDEF
 * URI record, so the other phone only needs its system NFC/browser handling
 * and does not need this app. Nothing is served unless the share dialog has
 * explicitly armed a link, and the armed link expires with the share token.
 */
object NfcLiveShare {
    private val lock = Any()
    private var armedTag: NfcType4Tag? = null
    private val _readEvents = MutableStateFlow(0)
    val readEvents: StateFlow<Int> = _readEvents.asStateFlow()

    fun availability(context: Context): NfcLiveShareAvailability {
        val adapter = NfcAdapter.getDefaultAdapter(context)
            ?: return NfcLiveShareAvailability.UNSUPPORTED
        val hasHce = context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_NFC_HOST_CARD_EMULATION
        )
        if (!hasHce) return NfcLiveShareAvailability.UNSUPPORTED
        return if (adapter.isEnabled) {
            NfcLiveShareAvailability.SUPPORTED
        } else {
            NfcLiveShareAvailability.DISABLED
        }
    }

    fun arm(url: String, expiresAtElapsedMs: Long) {
        synchronized(lock) {
            armedTag = NfcType4Tag(
                url = url,
                expiresAtElapsedMs = expiresAtElapsedMs,
                nowElapsedMs = { SystemClock.elapsedRealtime() },
                onRead = {
                    _readEvents.value += 1
                    AppLog.i("NfcLiveShare", "live stream link read via NFC")
                }
            )
        }
    }

    fun disarm() {
        synchronized(lock) { armedTag = null }
    }

    internal fun currentTag(): NfcType4Tag? = synchronized(lock) {
        val tag = armedTag
        if (tag != null && tag.isExpired()) {
            armedTag = null
            null
        } else {
            tag
        }
    }

    /**
     * While the share dialog is in the foreground, ask Android to prefer
     * this HCE service for the NDEF AID over other NFC apps.
     */
    fun setPreferredService(activity: Activity, enabled: Boolean) {
        try {
            val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
            val cardEmulation = CardEmulation.getInstance(adapter)
            if (enabled) {
                cardEmulation.setPreferredService(
                    activity,
                    ComponentName(activity, NfcLiveShareService::class.java)
                )
            } else {
                cardEmulation.unsetPreferredService(activity)
            }
        } catch (error: Exception) {
            AppLog.w("NfcLiveShare", "could not update preferred NFC service", error)
        }
    }
}

class NfcLiveShareService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return NfcType4Tag.SW_NOT_FOUND
        return NfcLiveShare.currentTag()?.process(apdu) ?: NfcType4Tag.SW_NOT_FOUND
    }

    override fun onDeactivated(reason: Int) {
        // Keep the link armed until the dialog closes or it expires: a
        // reader may need a second tap, and the read event already fired.
    }
}

/** Pure Type 4 Tag APDU state machine, unit-tested without NFC hardware. */
class NfcType4Tag(
    url: String,
    private val expiresAtElapsedMs: Long,
    private val nowElapsedMs: () -> Long,
    private val onRead: () -> Unit = {}
) {
    private enum class SelectedFile { NONE, CC, NDEF }

    private var selectedFile = SelectedFile.NONE
    private var readNotified = false
    private val ndefFile: ByteArray = buildNdefFile(url)

    fun isExpired(): Boolean = nowElapsedMs() >= expiresAtElapsedMs

    @Synchronized
    fun process(apdu: ByteArray): ByteArray {
        if (isExpired() || apdu.size < 4) return SW_NOT_FOUND
        val cla = apdu[0]
        val ins = apdu[1]
        if (cla != 0x00.toByte()) return SW_CLA_NOT_SUPPORTED
        return when (ins) {
            INS_SELECT -> handleSelect(apdu)
            INS_READ_BINARY -> handleReadBinary(apdu)
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun handleSelect(apdu: ByteArray): ByteArray {
        val p1 = apdu[2]
        val data = apduData(apdu) ?: return SW_WRONG_LENGTH
        return when {
            p1 == SELECT_BY_DF_NAME && data.contentEquals(NDEF_AID) -> {
                selectedFile = SelectedFile.NONE
                SW_OK
            }
            p1 == SELECT_BY_FILE_ID && data.contentEquals(CC_FILE_ID) -> {
                selectedFile = SelectedFile.CC
                SW_OK
            }
            p1 == SELECT_BY_FILE_ID && data.contentEquals(NDEF_FILE_ID) -> {
                selectedFile = SelectedFile.NDEF
                SW_OK
            }
            else -> SW_NOT_FOUND
        }
    }

    private fun handleReadBinary(apdu: ByteArray): ByteArray {
        val file = when (selectedFile) {
            SelectedFile.CC -> CC_FILE
            SelectedFile.NDEF -> ndefFile
            SelectedFile.NONE -> return SW_CONDITIONS_NOT_SATISFIED
        }
        val offset = ((apdu[2].toInt() and 0xFF) shl 8) or (apdu[3].toInt() and 0xFF)
        if (offset > file.size) return SW_WRONG_OFFSET
        val requested = if (apdu.size >= 5) {
            val le = apdu[4].toInt() and 0xFF
            if (le == 0) 256 else le
        } else {
            file.size - offset
        }
        val count = minOf(requested, file.size - offset)
        val response = ByteArray(count + SW_OK.size)
        file.copyInto(response, 0, offset, offset + count)
        SW_OK.copyInto(response, count)
        if (
            selectedFile == SelectedFile.NDEF &&
            !readNotified &&
            offset + count >= file.size &&
            file.size > 2
        ) {
            readNotified = true
            onRead()
        }
        return response
    }

    private fun apduData(apdu: ByteArray): ByteArray? {
        if (apdu.size < 5) return null
        val length = apdu[4].toInt() and 0xFF
        if (length == 0 || apdu.size < 5 + length) return null
        return apdu.copyOfRange(5, 5 + length)
    }

    companion object {
        private val NDEF_AID = byteArrayOf(
            0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01
        )
        private val CC_FILE_ID = byteArrayOf(0xE1.toByte(), 0x03)
        private val NDEF_FILE_ID = byteArrayOf(0xE1.toByte(), 0x04)
        private const val INS_SELECT: Byte = 0xA4.toByte()
        private const val INS_READ_BINARY: Byte = 0xB0.toByte()
        private const val SELECT_BY_DF_NAME: Byte = 0x04
        private const val SELECT_BY_FILE_ID: Byte = 0x00

        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_NOT_FOUND = byteArrayOf(0x6A.toByte(), 0x82.toByte())
        private val SW_CLA_NOT_SUPPORTED = byteArrayOf(0x6E.toByte(), 0x00)
        private val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D.toByte(), 0x00)
        private val SW_WRONG_LENGTH = byteArrayOf(0x67.toByte(), 0x00)
        private val SW_CONDITIONS_NOT_SATISFIED = byteArrayOf(0x69.toByte(), 0x85.toByte())
        private val SW_WRONG_OFFSET = byteArrayOf(0x6B.toByte(), 0x00)

        // Capability Container: mapping 2.0, MLe 255, MLc 52, NDEF file
        // E104 up to 1024 bytes, open read, no write access.
        private val CC_FILE = byteArrayOf(
            0x00, 0x0F,
            0x20,
            0x00, 0xFF.toByte(),
            0x00, 0x34,
            0x04, 0x06,
            0xE1.toByte(), 0x04,
            0x04, 0x00,
            0x00,
            0xFF.toByte()
        )

        internal fun buildNdefFile(url: String): ByteArray {
            val (prefixCode, remainder) = when {
                url.startsWith("http://") -> 0x03.toByte() to url.removePrefix("http://")
                url.startsWith("https://") -> 0x04.toByte() to url.removePrefix("https://")
                else -> 0x00.toByte() to url
            }
            val uriBytes = remainder.toByteArray(Charsets.UTF_8)
            val payloadSize = 1 + uriBytes.size
            require(payloadSize <= 255) { "NFC share URL is too long" }
            // Short NDEF URI record: MB|ME|SR|TNF=well-known, type "U".
            val message = ByteArray(4 + payloadSize)
            message[0] = 0xD1.toByte()
            message[1] = 0x01
            message[2] = payloadSize.toByte()
            message[3] = 0x55 // 'U'
            message[4] = prefixCode
            uriBytes.copyInto(message, 5)
            val file = ByteArray(2 + message.size)
            file[0] = ((message.size shr 8) and 0xFF).toByte()
            file[1] = (message.size and 0xFF).toByte()
            message.copyInto(file, 2)
            return file
        }
    }
}
