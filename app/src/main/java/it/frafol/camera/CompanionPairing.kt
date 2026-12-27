package it.frafol.camera

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pairing for the Camera Link companion WebSocket (`/companion`), shared by
 * the USB (ADB, loopback through `adb forward`) and Wi-Fi transports.
 *
 * Handshake headers sent by Camera Link:
 *  - `X-Camera-Link-Code: 123456` (the 6-digit per-session code shown on the
 *    phone; the legacy Wi-Fi header `X-Pairing-Code` is still accepted), or
 *  - `X-Camera-Link-Token: <base64url token>` (trusted token issued after a
 *    successful code pairing),
 *  - plus `X-Camera-Link-Device: <stable uuid>` and optionally
 *    `X-Camera-Link-Device-Name: <hostname>`.
 *
 * On a successful code pairing the phone issues a trusted token as the
 * first server -> client binary packet, type 22: `[22][token UTF-8]`.
 * The phone stores only the SHA-256 hash of the token, with the device id,
 * name and pairing date, in private preferences; Settings can revoke all
 * trusted computers. Codes and tokens are never logged.
 */
object CompanionPairing {
    const val CODE_HEADER = "x-camera-link-code"
    const val LEGACY_CODE_HEADER = "x-pairing-code"
    const val TOKEN_HEADER = "x-camera-link-token"
    const val DEVICE_HEADER = "x-camera-link-device"
    const val DEVICE_NAME_HEADER = "x-camera-link-device-name"

    /** First server -> client packet after a code pairing: [22][token]. */
    const val TRUSTED_TOKEN_PACKET_ID = 22

    const val REASON_REQUIRED = "pairing_required"
    const val REASON_WRONG_CODE = "pairing_wrong_code"
    const val REASON_LOCKED = "pairing_locked"
    const val REASON_ORIGIN = "pairing_origin_forbidden"

    fun trustedTokenPacket(token: String): ByteArray {
        val bytes = token.toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + bytes.size)
        packet[0] = TRUSTED_TOKEN_PACKET_ID.toByte()
        bytes.copyInto(packet, destinationOffset = 1)
        return packet
    }

    /** 32 random bytes as unpadded base64url (43 chars). */
    fun generateToken(randomBytes: () -> ByteArray = {
        ByteArray(32).also { SecureRandom().nextBytes(it) }
    }): String {
        val bytes = randomBytes()
        require(bytes.size == 32) { "Trusted token needs 32 random bytes" }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun tokenHashHex(token: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Stable device ids are UUIDs; anything else is not trusted/issued. */
    fun sanitizeDeviceId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 128) return null
        return value.takeIf { id -> id.all { it.isLetterOrDigit() || it in "._-" } }
    }

    fun sanitizeDeviceName(raw: String?): String =
        raw.orEmpty().filter { !it.isISOControl() }.trim().take(64)
}

/** A computer trusted after a code pairing. Only the token hash is kept. */
data class TrustedCameraLinkDevice(
    val deviceId: String,
    val deviceName: String,
    val tokenHashHex: String,
    val pairedAtMs: Long
)

interface TrustedDeviceStore {
    fun devices(): List<TrustedCameraLinkDevice>
    fun verifyToken(deviceId: String, token: String): Boolean
    /** Stores the hash for [deviceId] (replacing any older token) and returns the token. */
    fun issueToken(deviceId: String, deviceName: String, pairedAtMs: Long): String
    fun revokeAll()
}

/** Pure in-memory store; also the logic the preferences store persists. */
class InMemoryTrustedDeviceStore(
    initial: List<TrustedCameraLinkDevice> = emptyList(),
    private val randomBytes: () -> ByteArray = {
        ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
) : TrustedDeviceStore {
    private val byId = LinkedHashMap<String, TrustedCameraLinkDevice>()

    init {
        initial.forEach { byId[it.deviceId] = it }
    }

    @Synchronized
    override fun devices(): List<TrustedCameraLinkDevice> = byId.values.toList()

    @Synchronized
    override fun verifyToken(deviceId: String, token: String): Boolean {
        if (token.isBlank()) return false
        val stored = byId[deviceId] ?: return false
        return MessageDigest.isEqual(
            CompanionPairing.tokenHashHex(token).toByteArray(Charsets.US_ASCII),
            stored.tokenHashHex.toByteArray(Charsets.US_ASCII)
        )
    }

    @Synchronized
    override fun issueToken(deviceId: String, deviceName: String, pairedAtMs: Long): String {
        val token = CompanionPairing.generateToken(randomBytes)
        byId[deviceId] = TrustedCameraLinkDevice(
            deviceId = deviceId,
            deviceName = deviceName,
            tokenHashHex = CompanionPairing.tokenHashHex(token),
            pairedAtMs = pairedAtMs
        )
        return token
    }

    @Synchronized
    override fun revokeAll() = byId.clear()

    /** One device per line: id, token hash, date, hex-encoded name. */
    @Synchronized
    fun serialize(): String = byId.values.joinToString("\n") { device ->
        listOf(
            device.deviceId,
            device.tokenHashHex,
            device.pairedAtMs.toString(),
            device.deviceName.toByteArray(Charsets.UTF_8)
                .joinToString("") { "%02x".format(it) }
        ).joinToString("\t")
    }

    companion object {
        fun deserialize(text: String?): InMemoryTrustedDeviceStore {
            val devices = text.orEmpty().lineSequence().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size != 4) return@mapNotNull null
                val deviceId = CompanionPairing.sanitizeDeviceId(parts[0])
                    ?: return@mapNotNull null
                val hash = parts[1].takeIf { it.length == 64 && it.all { c -> c in "0123456789abcdef" } }
                    ?: return@mapNotNull null
                val pairedAt = parts[2].toLongOrNull() ?: return@mapNotNull null
                val nameBytes = parts[3].takeIf { it.length % 2 == 0 }?.chunked(2)
                    ?.mapNotNull { it.toIntOrNull(16)?.toByte() }
                    ?.takeIf { it.size * 2 == parts[3].length }
                    ?: return@mapNotNull null
                TrustedCameraLinkDevice(
                    deviceId,
                    CompanionPairing.sanitizeDeviceName(
                        String(nameBytes.toByteArray(), Charsets.UTF_8)
                    ),
                    hash,
                    pairedAt
                )
            }.toList()
            return InMemoryTrustedDeviceStore(devices)
        }
    }
}

/**
 * Trusted devices in private preferences. Reads fresh on every use so a
 * revoke from Settings applies to an already running Live session too.
 */
class PrefsTrustedDeviceStore(context: Context) : TrustedDeviceStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun load(): InMemoryTrustedDeviceStore =
        InMemoryTrustedDeviceStore.deserialize(prefs.getString(KEY_DEVICES, null))

    private fun save(store: InMemoryTrustedDeviceStore) {
        prefs.edit().putString(KEY_DEVICES, store.serialize()).apply()
    }

    @Synchronized
    override fun devices(): List<TrustedCameraLinkDevice> = load().devices()

    @Synchronized
    override fun verifyToken(deviceId: String, token: String): Boolean =
        load().verifyToken(deviceId, token)

    @Synchronized
    override fun issueToken(deviceId: String, deviceName: String, pairedAtMs: Long): String {
        val store = load()
        val token = store.issueToken(deviceId, deviceName, pairedAtMs)
        save(store)
        return token
    }

    @Synchronized
    override fun revokeAll() {
        prefs.edit().remove(KEY_DEVICES).apply()
    }

    companion object {
        private const val PREFS_NAME = "camera_link_trusted"
        private const val KEY_DEVICES = "devices_v1"

        fun trustedDevices(context: Context): List<TrustedCameraLinkDevice> =
            PrefsTrustedDeviceStore(context).devices()

        fun revokeAll(context: Context) = PrefsTrustedDeviceStore(context).revokeAll()
    }
}

enum class CompanionAuthOutcome {
    /** Code verified; a trusted token may be issued for the device. */
    CODE_OK,
    /** Trusted token verified; no new token is issued. */
    TOKEN_OK,
    /** No usable code/token: desktop must ask for the session code. */
    REQUIRED,
    WRONG_CODE,
    LOCKED,
    ORIGIN_FORBIDDEN
}

data class CompanionAuthDecision(
    val outcome: CompanionAuthOutcome,
    val deviceId: String? = null,
    val deviceName: String = ""
) {
    val allowed: Boolean
        get() = outcome == CompanionAuthOutcome.CODE_OK ||
            outcome == CompanionAuthOutcome.TOKEN_OK

    /** HTTP status for a rejected handshake, before any upgrade. */
    val httpStatus: Int
        get() = when (outcome) {
            CompanionAuthOutcome.LOCKED -> 429
            CompanionAuthOutcome.ORIGIN_FORBIDDEN -> 403
            else -> 401
        }

    /** Plain-text body reason so the desktop can show a clear error. */
    val reason: String
        get() = when (outcome) {
            CompanionAuthOutcome.REQUIRED -> CompanionPairing.REASON_REQUIRED
            CompanionAuthOutcome.WRONG_CODE -> CompanionPairing.REASON_WRONG_CODE
            CompanionAuthOutcome.LOCKED -> CompanionPairing.REASON_LOCKED
            CompanionAuthOutcome.ORIGIN_FORBIDDEN -> CompanionPairing.REASON_ORIGIN
            else -> ""
        }
}

/**
 * Auth decision for one `/companion` handshake. [evaluate] never issues a
 * token: the server first checks the upgrade/viewer limit, then calls
 * [issueTrustedToken] so the type-22 packet can be the very first packet
 * on the upgraded connection.
 */
class CompanionAuth(
    private val pairingCode: PairingCode,
    private val trustedDevices: TrustedDeviceStore,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    fun evaluate(headers: Map<String, String>): CompanionAuthDecision {
        // Browsers always send Origin on WebSocket handshakes; Camera Link
        // never does. Any Origin is a web page reaching the stream through
        // adb forward / LAN: reject even with a valid code or token.
        if (!headers["origin"].isNullOrBlank()) {
            return CompanionAuthDecision(CompanionAuthOutcome.ORIGIN_FORBIDDEN)
        }
        val deviceId = CompanionPairing.sanitizeDeviceId(
            headers[CompanionPairing.DEVICE_HEADER]
        )
        val deviceName = CompanionPairing.sanitizeDeviceName(
            headers[CompanionPairing.DEVICE_NAME_HEADER]
        )
        val token = headers[CompanionPairing.TOKEN_HEADER]?.trim().orEmpty()
        if (token.isNotEmpty() && deviceId != null &&
            trustedDevices.verifyToken(deviceId, token)
        ) {
            return CompanionAuthDecision(
                CompanionAuthOutcome.TOKEN_OK, deviceId, deviceName
            )
        }
        val code = headers[CompanionPairing.CODE_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
            ?: headers[CompanionPairing.LEGACY_CODE_HEADER]?.trim()?.takeIf { it.isNotEmpty() }
            ?: return CompanionAuthDecision(
                // Missing credentials (old desktop, or a revoked/unknown
                // token with no code) must not burn a rate-limit attempt.
                CompanionAuthOutcome.REQUIRED, deviceId, deviceName
            )
        return when (pairingCode.verifyDetailed(code)) {
            PairingCode.Result.OK -> CompanionAuthDecision(
                CompanionAuthOutcome.CODE_OK, deviceId, deviceName
            )
            PairingCode.Result.WRONG -> CompanionAuthDecision(
                CompanionAuthOutcome.WRONG_CODE, deviceId, deviceName
            )
            PairingCode.Result.LOCKED -> CompanionAuthDecision(
                CompanionAuthOutcome.LOCKED, deviceId, deviceName
            )
        }
    }

    /**
     * Issues and stores (hash only) a trusted token after a CODE_OK
     * decision with a device id. Null for token auth and for legacy
     * clients that send no device id (old Wi-Fi desktop): they connect
     * with the code as before and simply get no token packet.
     */
    fun issueTrustedToken(decision: CompanionAuthDecision): String? {
        if (decision.outcome != CompanionAuthOutcome.CODE_OK) return null
        val deviceId = decision.deviceId ?: return null
        return trustedDevices.issueToken(deviceId, decision.deviceName, nowMs())
    }
}
