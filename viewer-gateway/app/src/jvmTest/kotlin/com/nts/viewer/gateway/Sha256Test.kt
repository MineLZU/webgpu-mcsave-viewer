package com.nts.viewer.gateway

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals

class Sha256Test {
    @Test
    fun matchesJcaOnAssortedLengths() {
        for (size in listOf(0, 1, 55, 56, 57, 63, 64, 65, 128, 1000)) {
            val bytes = ByteArray(size) { (it * 31 + 7).toByte() }
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            assertEquals(expected, sha256Hex(bytes), "size $size")
        }
    }
}
