package me.capcom.smsgateway.security

import java.security.MessageDigest

object AdminLockManager {
    // SHA-256 digest of ADMIN_PIN ("778899")
    const val ADMIN_PIN_SHA256 =
        "29624e2e4c4ccee26ed8f3e0ca1012ea57a8f2191be6149f632250f7036119cc"

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun verifyPin(rawInput: String): Boolean {
        val normalized = normalizeDigits(rawInput.trim())
        if (normalized.isEmpty()) return false

        val digestBytes = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        val candidateHex = digestBytes.toHexLower()

        return MessageDigest.isEqual(
            candidateHex.toByteArray(Charsets.UTF_8),
            ADMIN_PIN_SHA256.toByteArray(Charsets.UTF_8)
        )
    }

    private fun normalizeDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun ByteArray.toHexLower(): String {
        val out = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
