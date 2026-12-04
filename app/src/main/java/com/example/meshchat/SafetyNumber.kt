package com.example.meshchat

import java.security.MessageDigest

/**
 * Safety number for out-of-band identity verification (compare in person, then mark the contact
 * verified). Derived from both public keys in sorted order, so the two phones show the same number.
 * 60 digits in 12 groups of 5, the Signal-style format people can read aloud.
 */
object SafetyNumber {
    fun between(a: ByteArray, b: ByteArray): String {
        val (x, y) = if (compare(a, b) <= 0) a to b else b to a
        val digest = MessageDigest.getInstance("SHA-256")
        val h1 = digest.digest(concat(byteArrayOf(1), x, y))
        val h2 = digest.digest(concat(byteArrayOf(2), y, x))
        val all = concat(h1, h2)
        val sb = StringBuilder()
        var i = 0
        while (sb.length < 60 && i + 4 <= all.size) {
            var n = 0
            for (j in 0 until 4) n = (n shl 8) or (all[i + j].toInt() and 0xFF)
            sb.append((n % 100000).toString().padStart(5, '0'))
            i += 4
        }
        return sb.toString().chunked(5).chunked(4).joinToString("\n") { it.joinToString(" ") }
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var n = 0
        for (p in parts) n += p.size
        val out = ByteArray(n)
        var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }
}
