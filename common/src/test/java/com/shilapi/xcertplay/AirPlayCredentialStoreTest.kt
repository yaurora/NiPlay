package com.shilapi.xcertplay

import android.content.Context
import com.shilapi.xcertplay.transport.LockdownPairRecord
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AirPlayCredentialStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val credentialDir: File get() = File(context.noBackupFilesDir, "airplay-credentials")

    @After
    fun tearDown() {
        context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
        credentialDir.deleteRecursively()
    }

    @Test
    fun pairingsRoundTripWithoutFiringOnSaveDuringInitialLoad() {
        val firstKey = byteArrayOf(1, 2, 3, 4, 5)
        val secondKey = byteArrayOf(9, 8, 7, 6)
        AirPlayPersistence.savePairing(context, "iphone-1", firstKey)
        AirPlayPersistence.savePairing(context, "iphone-2", secondKey)

        val savedCallbacks = mutableListOf<String>()
        val loaded = AirPlayPersistence.loadPairings(context) { id, _ -> savedCallbacks += id }
        assertTrue("Initial load should not trigger onSave", savedCallbacks.isEmpty())
        assertArrayEquals(firstKey, loaded.get("iphone-1"))
        assertArrayEquals(secondKey, loaded.get("iphone-2"))
        assertTrue(File(credentialDir, "pairings.bin").isFile)
        assertFalse(
            context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).contains("pairing_ids"),
        )

        loaded.save("iphone-3", byteArrayOf(11, 22))
        assertEquals(listOf("iphone-3"), savedCallbacks)
    }

    @Test
    fun lockdownRecordRoundTripAndClear() {
        val record = sampleRecord()
        AirPlayPersistence.saveLockdownRecord(context, record)
        assertTrue(File(credentialDir, "lockdown.bin").isFile)

        val loaded = AirPlayPersistence.loadLockdownRecord(context)
        assertNotNull(loaded)
        assertEquals(record.hostId, loaded!!.hostId)
        assertEquals(record.systemBuid, loaded.systemBuid)
        assertEquals(record.wifiMacAddress, loaded.wifiMacAddress)
        assertArrayEquals(record.devicePublicKeyPem, loaded.devicePublicKeyPem)
        assertArrayEquals(record.deviceCertificatePem, loaded.deviceCertificatePem)
        assertArrayEquals(record.hostPrivateKeyPem, loaded.hostPrivateKeyPem)
        assertArrayEquals(record.hostCertificatePem, loaded.hostCertificatePem)
        assertArrayEquals(record.rootPrivateKeyPem, loaded.rootPrivateKeyPem)
        assertArrayEquals(record.rootCertificatePem, loaded.rootCertificatePem)

        AirPlayPersistence.clearLockdownRecord(context)
        assertNull(AirPlayPersistence.loadLockdownRecord(context))
        assertFalse(File(credentialDir, "lockdown.bin").exists())
    }

    @Test
    fun migratesLegacySharedPreferencesOnceAndRemovesOldEntries() {
        val prefs = context.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
        val record = sampleRecord()
        val legacyPairingKey = byteArrayOf(0x0A, 0x0B, 0x0C, 0x0D)
        prefs.edit()
            .putStringSet("pairing_ids", setOf("legacy-iphone"))
            .putString("pairing.legacy-iphone", legacyPairingKey.toHex())
            .putString("lockdown_host_id", record.hostId)
            .putString("lockdown_system_buid", record.systemBuid)
            .putString("lockdown_wifi_mac", record.wifiMacAddress)
            .putString("lockdown_device_public", record.devicePublicKeyPem.toHex())
            .putString("lockdown_device_cert", record.deviceCertificatePem.toHex())
            .putString("lockdown_host_private", record.hostPrivateKeyPem.toHex())
            .putString("lockdown_host_cert", record.hostCertificatePem.toHex())
            .putString("lockdown_root_private", record.rootPrivateKeyPem.toHex())
            .putString("lockdown_root_cert", record.rootCertificatePem.toHex())
            .commit()

        val migratedPairings = AirPlayPersistence.loadPairings(context) { _, _ -> }
        assertArrayEquals(legacyPairingKey, migratedPairings.get("legacy-iphone"))
        assertFalse(prefs.contains("pairing_ids"))
        assertFalse(prefs.contains("pairing.legacy-iphone"))
        assertTrue(File(credentialDir, "pairings.bin").isFile)

        val migratedLockdown = AirPlayPersistence.loadLockdownRecord(context)
        assertNotNull(migratedLockdown)
        assertEquals(record.hostId, migratedLockdown!!.hostId)
        assertArrayEquals(record.rootPrivateKeyPem, migratedLockdown.rootPrivateKeyPem)
        assertFalse(prefs.contains("lockdown_host_id"))
        assertFalse(prefs.contains("lockdown_root_cert"))
        assertTrue(File(credentialDir, "lockdown.bin").isFile)
    }

    @Test
    fun corruptFilesReturnEmptyAndNullSafely() {
        credentialDir.mkdirs()
        File(credentialDir, "pairings.bin").writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        File(credentialDir, "lockdown.bin").writeBytes("corrupt-data".toByteArray())

        val store = AirPlayPersistence.loadPairings(context) { _, _ -> }
        assertNull(store.get("anything"))
        assertNull(AirPlayPersistence.loadLockdownRecord(context))
    }

    private fun sampleRecord(): LockdownPairRecord = LockdownPairRecord.restore(
        hostId = "HOST-1234",
        systemBuid = "BUID-5678",
        wifiMacAddress = "AA:BB:CC:DD:EE:FF",
        devicePublicKeyPem = "dev-pub".toByteArray(),
        deviceCertificatePem = "dev-cert".toByteArray(),
        hostPrivateKeyPem = "host-priv".toByteArray(),
        hostCertificatePem = "host-cert".toByteArray(),
        rootPrivateKeyPem = "root-priv".toByteArray(),
        rootCertificatePem = "root-cert".toByteArray(),
    )

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
