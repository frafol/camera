package it.frafol.camera

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-session 6-digit pairing code for the Camera Link desktop app, shown
 * on the phone for both Live transports (USB/ADB and Wi-Fi) and typed in
 * Camera Link, sent as X-Camera-Link-Code (legacy Wi-Fi: X-Pairing-Code).
 * No ADB wireless pairing. Wrong attempts are rate-limited with a lockout
 * (5 wrong attempts lock for 60 s) so nobody can brute force 1,000,000
 * combinations through adb forward or the LAN.
 */
class PairingCode(
    val code: String = generate(),
    private val maxAttempts: Int = 5,
    private val lockoutMs: Long = 60_000,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var failedAttempts = 0
    private var lockedUntilMs = 0L

    enum class Result { OK, WRONG, LOCKED }

    @Synchronized
    fun verify(candidate: String?): Boolean = verifyDetailed(candidate) == Result.OK

    /**
     * Like [verify] but distinguishes a wrong code from the lockout, so
     * the companion handshake can answer pairing_wrong_code vs
     * pairing_locked. The attempt that reaches the limit is WRONG; later
     * attempts (even with the right code) are LOCKED until it expires.
     */
    @Synchronized
    fun verifyDetailed(candidate: String?): Result {
        val now = nowMs()
        if (now < lockedUntilMs) return Result.LOCKED
        val ok = candidate != null && candidate.length == code.length &&
            MessageDigest.isEqual(
                candidate.toByteArray(Charsets.US_ASCII),
                code.toByteArray(Charsets.US_ASCII)
            )
        if (ok) {
            failedAttempts = 0
            return Result.OK
        }
        failedAttempts++
        if (failedAttempts >= maxAttempts) {
            failedAttempts = 0
            lockedUntilMs = now + lockoutMs
        }
        return Result.WRONG
    }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): String =
            "%06d".format(random.nextInt(1_000_000))
    }
}
