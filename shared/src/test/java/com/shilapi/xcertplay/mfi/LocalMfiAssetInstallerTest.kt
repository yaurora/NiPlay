package com.shilapi.xcertplay.mfi

import android.content.Context
import android.content.res.AssetManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LocalMfiAssetInstallerTest {
    private lateinit var context: Context
    private lateinit var target: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        target = LocalMfiAuthenticationClient.directory(context)
        target.deleteRecursively()
    }

    @Test
    fun installFromAssetsKeepsExistingIdentityDirectory() {
        assertTrue(target.mkdirs())
        File(target, "identity.pk8").writeBytes(byteArrayOf(9))

        val installed = LocalMfiAssetInstaller.installFromAssets(context,
            validateDirectory = {})

        assertEquals(target, installed)
        assertEquals(9.toByte(), File(target, "identity.pk8").readBytes().single())
        assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
    }

    @Test
    fun installFromAssetsCopiesAndValidatesBothFiles() {
        val assets = mock(AssetManager::class.java)
        doReturn(ByteArrayInputStream(byteArrayOf(1))).`when`(assets).open("offline-mfi/identity.pk8")
        doReturn(ByteArrayInputStream(byteArrayOf(2))).`when`(assets).open("offline-mfi/certificate.p7b")
        val assetContext = spy(context)
        doReturn(assets).`when`(assetContext).assets
        val validated = mutableListOf<File>()

        val installed = LocalMfiAssetInstaller.installFromAssets(assetContext) { directory ->
            validated += directory
            assertTrue(File(directory, "identity.pk8").readBytes().contentEquals(byteArrayOf(1)))
            assertTrue(File(directory, "certificate.p7b").readBytes().contentEquals(byteArrayOf(2)))
        }

        assertEquals(target, installed)
        assertEquals(1, validated.size)
        assertEquals(File(target.parentFile, "offline-mfi-staging"), validated.single())
        assertTrue(File(target, "identity.pk8").readBytes().contentEquals(byteArrayOf(1)))
        assertTrue(File(target, "certificate.p7b").readBytes().contentEquals(byteArrayOf(2)))
    }

    @Test
    fun missingSecondAssetRemovesThePartialStagingDirectory() {
        val assets = mock(AssetManager::class.java)
        doReturn(ByteArrayInputStream(byteArrayOf(1))).`when`(assets).open("offline-mfi/identity.pk8")
        doThrow(IOException("missing")).`when`(assets).open("offline-mfi/certificate.p7b")
        val assetContext = spy(context)
        doReturn(assets).`when`(assetContext).assets

        org.junit.Assert.assertThrows(LocalMfiAssetsMissingException::class.java) {
            LocalMfiAssetInstaller.installFromAssets(assetContext)
        }
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
    }

    @Test
    fun emptyOrInvalidAssetsAreNeverInstalled() {
        for (key in listOf(byteArrayOf(), byteArrayOf(1))) {
            val assets = mock(AssetManager::class.java)
            doReturn(ByteArrayInputStream(key)).`when`(assets).open("offline-mfi/identity.pk8")
            doReturn(ByteArrayInputStream(byteArrayOf(2))).`when`(assets).open("offline-mfi/certificate.p7b")
            val assetContext = spy(context)
            doReturn(assets).`when`(assetContext).assets

            org.junit.Assert.assertThrows(Exception::class.java) {
                LocalMfiAssetInstaller.installFromAssets(assetContext)
            }
            assertFalse(target.exists())
            assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
        }
    }

    @Test
    fun oversizedAssetsFailAsInvalidAndRemoveStaging() {
        for (oversizedName in listOf("identity.pk8", "certificate.p7b")) {
            val assets = mock(AssetManager::class.java)
            for (name in listOf("identity.pk8", "certificate.p7b")) {
                val size = if (name == oversizedName) 16 * 1024 + 1 else 1
                doReturn(ByteArrayInputStream(ByteArray(size))).`when`(assets).open("offline-mfi/$name")
            }
            val assetContext = spy(context)
            doReturn(assets).`when`(assetContext).assets

            val error = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                LocalMfiAssetInstaller.installFromAssets(assetContext) { }
            }
            assertTrue(error.message!!.contains("too large"))
            assertFalse(target.exists())
            assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
        }
    }

    @Test
    fun assetsAtSizeLimitAreAcceptedForValidation() {
        val assets = mock(AssetManager::class.java)
        for (name in listOf("identity.pk8", "certificate.p7b")) {
            doReturn(ByteArrayInputStream(ByteArray(16 * 1024))).`when`(assets).open("offline-mfi/$name")
        }
        val assetContext = spy(context)
        doReturn(assets).`when`(assetContext).assets
        var validated = false

        LocalMfiAssetInstaller.installFromAssets(assetContext) { directory ->
            validated = true
            assertEquals(16 * 1024L, File(directory, "identity.pk8").length())
            assertEquals(16 * 1024L, File(directory, "certificate.p7b").length())
        }
        assertTrue(validated)
    }

    @Test
    fun invalidExistingIdentityIsNotReplaced() {
        assertTrue(target.mkdirs())
        File(target, "identity.pk8").writeBytes(byteArrayOf(9))

        org.junit.Assert.assertThrows(Exception::class.java) {
            LocalMfiAssetInstaller.installFromAssets(context)
        }
        assertEquals(9.toByte(), File(target, "identity.pk8").readBytes().single())
    }

    @Test
    fun validationIoFailureIsNotReportedAsMissingAssets() {
        val assets = mock(AssetManager::class.java)
        doReturn(ByteArrayInputStream(byteArrayOf(1))).`when`(assets).open("offline-mfi/identity.pk8")
        doReturn(ByteArrayInputStream(byteArrayOf(2))).`when`(assets).open("offline-mfi/certificate.p7b")
        val assetContext = spy(context)
        doReturn(assets).`when`(assetContext).assets

        val error = org.junit.Assert.assertThrows(IOException::class.java) {
            LocalMfiAssetInstaller.installFromAssets(assetContext) { throw IOException("validation failed") }
        }
        assertEquals("validation failed", error.message)
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
    }

    @Test
    fun failedInstallRemovesTheStagingDirectory() {
        val assets = mock(AssetManager::class.java)
        doReturn(ByteArrayInputStream(byteArrayOf(1))).`when`(assets).open("offline-mfi/identity.pk8")
        doReturn(ByteArrayInputStream(byteArrayOf(2))).`when`(assets).open("offline-mfi/certificate.p7b")
        val assetContext = spy(context)
        doReturn(assets).`when`(assetContext).assets

        val error = org.junit.Assert.assertThrows(Exception::class.java) {
            LocalMfiAssetInstaller.installFromAssets(assetContext) {
                throw IllegalArgumentException("invalid identity")
            }
        }

        assertEquals(false, target.exists())
        assertFalse(File(target.parentFile, "offline-mfi-staging").exists())
        assertTrue(error.message!!.contains("invalid"))
    }
}
