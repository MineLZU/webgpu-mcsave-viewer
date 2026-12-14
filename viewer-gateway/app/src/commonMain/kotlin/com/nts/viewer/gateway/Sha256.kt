package com.nts.viewer.gateway

/**
 * SHA-256 of [bytes] as lowercase hex. The gateway needs it for dictionaries that arrive from a running mod, which
 * has no manifest to take the hash from; it is pure Kotlin so both the JVM and the native target can use it.
 */
fun sha256Hex(bytes: ByteArray): String {
    val k = intArrayOf(
        0x428a2f98.toInt(), 0x71374491.toInt(), 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(), 0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(), 0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(), 0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(), 0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )
    val h = intArrayOf(0x6a09e667, 0xbb67ae85.toInt(), 0x3c6ef372, 0xa54ff53a.toInt(), 0x510e527f, 0x9b05688c.toInt(), 0x1f83d9ab, 0x5be0cd19)
    val padded = bytes.size + 1 + 8
    val total = (padded + 63) / 64 * 64
    val data = ByteArray(total).also { bytes.copyInto(it) }
    data[bytes.size] = 0x80.toByte()
    val bitLength = bytes.size.toLong() * 8
    for (i in 0 until 8) data[total - 1 - i] = (bitLength ushr (8 * i)).toByte()
    fun rotl(value: Int, count: Int) = (value shl count) or (value ushr (32 - count))
    val w = IntArray(64)
    var offset = 0
    while (offset < total) {
        for (i in 0 until 16) {
            val j = offset + i * 4
            w[i] = ((data[j].toInt() and 0xff) shl 24) or
                ((data[j + 1].toInt() and 0xff) shl 16) or
                ((data[j + 2].toInt() and 0xff) shl 8) or
                (data[j + 3].toInt() and 0xff)
        }
        for (i in 16 until 64) {
            val s0 = rotl(w[i - 15], 25) xor rotl(w[i - 15], 14) xor (w[i - 15] ushr 3)
            val s1 = rotl(w[i - 2], 15) xor rotl(w[i - 2], 13) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]
        var f = h[5]
        var g = h[6]
        var hh = h[7]
        for (i in 0 until 64) {
            val s1 = rotl(e, 26) xor rotl(e, 21) xor rotl(e, 7)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = hh + s1 + ch + k[i] + w[i]
            val s0 = rotl(a, 30) xor rotl(a, 19) xor rotl(a, 10)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj
            hh = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
        h[5] += f
        h[6] += g
        h[7] += hh
        offset += 64
    }
    return buildString(64) {
        for (value in h) append((value.toLong() and 0xffffffffL).toString(16).padStart(8, '0'))
    }
}
