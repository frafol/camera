package it.frafol.camera

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-session 6-digit pairing code for the Camera Link desktop app over
 * the integrated Live Wi-Fi server. No ADB wireless pairing: the code is
 * shown on the phone and typed in Camera Link, sent as X-Pairing-Code.
 * Wrong attempts are rate-limited with a lockout so the LAN cannot brute
 * force 1,000,000 combinations.
 */
class PairingCode(
    val code: String = generate(),
    private val maxAttempts: Int = 5,
    private val lockoutMs: Long = 60_000,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var failedAttempts = 0
    private var lockedUntilMs = 0L

    @Synchronized
    fun verify(candidate: String?): Boolean {
        val now = nowMs()
        if (now < lockedUntilMs) return false
        val ok = candidate != null && candidate.length == code.length &&
            MessageDigest.isEqual(
                candidate.toByteArray(Charsets.US_ASCII),
                code.toByteArray(Charsets.US_ASCII)
            )
        if (ok) {
            failedAttempts = 0
            return true
        }
        failedAttempts++
        if (failedAttempts >= maxAttempts) {
            failedAttempts = 0
            lockedUntilMs = now + lockoutMs
        }
        return false
    }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): String =
            "%06d".format(random.nextInt(1_000_000))
    }
}
