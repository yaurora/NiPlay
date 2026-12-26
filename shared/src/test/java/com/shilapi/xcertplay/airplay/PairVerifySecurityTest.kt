package com.shilapi.xcertplay.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairVerifySecurityTest {
    @Test
    fun rejectsInvalidPublicKeyLengthAndAllZeroSharedSecret() {
        val verify = PairVerify(AirPlayIdentity.generate(), PairingStore())
        for (badKey in listOf(ByteArray(31) { 1 }, ByteArray(33) { 1 }, ByteArray(32))) {
            val m1 = Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, badKey)))
            val m2 = Tlv8Codec.decode(verify.handle(m1))
            assertEquals("expected auth error for key size=${badKey.size}", 2, m2[0x07]?.single()?.toInt())
            assertNull(verify.shared)
            assertNull(verify.controlKeys)
            assertFalse(verify.isVerified)
        }
    }

    @Test
    fun hidesSharedSecretBeforeM4AndResetsPreviousStateOnM1Replay() {
        val identity = AirPlayIdentity.generate()
        val controller = AirPlayCrypto.ed25519Generate()
        val controllerId = "iphone-1".toByteArray(Charsets.UTF_8)
        val pairings = PairingStore().apply { save("iphone-1", controller.publicKey) }
        val verify = PairVerify(identity, pairings)

        val eph = AirPlayCrypto.x25519Generate()
        val m1 = Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, eph.publicKey)))
        val m2 = Tlv8Codec.decode(verify.handle(m1))
        assertNull(m2[0x07])
        assertNull("shared must not be exposed before M4 verification", verify.shared)
        assertFalse(verify.isVerified)

        val serverPub = m2[0x03]!!
        val shared = AirPlayCrypto.x25519Shared(eph.privateKey, serverPub)
        val encKey = AirPlayCrypto.hkdfSha512(
            shared,
            "Pair-Verify-Encrypt-Salt".toByteArray(Charsets.US_ASCII),
            "Pair-Verify-Encrypt-Info".toByteArray(Charsets.US_ASCII),
        )
        val sig = AirPlayCrypto.ed25519Sign(controller.privateKey, eph.publicKey + controllerId + serverPub)
        val sub = Tlv8Codec.encode(listOf(Tlv8Item(0x01, controllerId), Tlv8Item(0x0a, sig)))
        val m3 = Tlv8Codec.encode(
            listOf(
                Tlv8Item(0x06, byteArrayOf(3)),
                Tlv8Item(0x05, AirPlayCrypto.chachaSeal(encKey, AirPlayCrypto.nonceLabel("PV-Msg03"), sub)),
            ),
        )
        val m4 = Tlv8Codec.decode(verify.handle(m3))
        assertNull(m4[0x07])
        assertTrue(verify.isVerified)
        assertNotNull(verify.shared)
        assertNotNull(verify.controlKeys)

        // Replaying M1 must clear prior verified state immediately.
        val eph2 = AirPlayCrypto.x25519Generate()
        verify.handle(Tlv8Codec.encode(listOf(Tlv8Item(0x06, byteArrayOf(1)), Tlv8Item(0x03, eph2.publicKey))))
        assertFalse(verify.isVerified)
        assertNull(verify.shared)
        assertNull(verify.controlKeys)
        assertNull(verify.verifiedControllerId)
    }
}
