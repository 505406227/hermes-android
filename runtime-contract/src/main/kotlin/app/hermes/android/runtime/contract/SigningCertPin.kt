package app.hermes.android.runtime.contract

import java.security.MessageDigest
import java.util.Locale

/** Fail-closed SHA-256 signing certificate pin verifier using constant-time byte comparisons. */
object SigningCertPin {
    private const val SHA256_HEX_LENGTH = 64
    private val hexRegex = Regex("^[0-9a-f]{$SHA256_HEX_LENGTH}$")
    private val delimiterRegex = Regex("[,\\s]+")

    fun normalizeDigest(raw: String): String? {
        val normalized = raw.trim().replace(":", "").lowercase(Locale.ROOT)
        return normalized.takeIf { hexRegex.matches(it) }
    }

    /**
     * Parses comma- or whitespace-separated SHA-256 pins.
     * Returns an empty set on blank input or if any token is malformed (fail closed).
     */
    fun parsePinnedDigests(raw: String): Set<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptySet()
        val parsed = linkedSetOf<String>()
        for (token in trimmed.split(delimiterRegex)) {
            val normalized = normalizeDigest(token) ?: return emptySet()
            parsed.add(normalized)
        }
        return parsed
    }

    fun sha256Hex(certBytes: ByteArray): String {
        require(certBytes.isNotEmpty()) { "Certificate bytes must not be empty" }
        val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
        return digest.joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
    }

    /**
     * Returns true only when both sets are non-empty, every digest is valid 64-hex SHA-256,
     * and at least one caller digest matches a pinned digest in constant time.
     */
    fun matchesAnyPinnedCert(
        callerDigests: Set<String>,
        pinnedDigests: Set<String>,
    ): Boolean {
        if (callerDigests.isEmpty() || pinnedDigests.isEmpty()) return false
        val callerBytes = callerDigests.map { decodeDigest(it) ?: return false }
        val pinnedBytes = pinnedDigests.map { decodeDigest(it) ?: return false }
        var matched = false
        for (caller in callerBytes) {
            for (pin in pinnedBytes) {
                if (MessageDigest.isEqual(caller, pin)) {
                    matched = true
                }
            }
        }
        return matched
    }

    private fun decodeDigest(raw: String): ByteArray? {
        val hex = normalizeDigest(raw) ?: return null
        val bytes = ByteArray(SHA256_HEX_LENGTH / 2)
        for (i in bytes.indices) {
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            bytes[i] = ((high shl 4) or low).toByte()
        }
        return bytes
    }
}
