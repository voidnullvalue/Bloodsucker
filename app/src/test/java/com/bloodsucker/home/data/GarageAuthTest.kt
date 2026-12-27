package com.bloodsucker.home.data

import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Test

class GarageAuthTest {
    @Test fun signedRequestMatchesBridge() {
        val key = SecretKeySpec(ByteArray(16) { it.toByte() }, "HmacSHA256")
        assertEquals("OPEN aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb e60b570c652b771e163c29682e726fa7ff0389277026f5833043b28fec1a6e75",
            GarageAuth.sign("OPEN", "a".repeat(32), "b".repeat(32), key))
    }
}
