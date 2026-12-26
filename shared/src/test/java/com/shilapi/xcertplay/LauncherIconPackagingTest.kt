package com.shilapi.xcertplay

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LauncherIconPackagingTest {

    @Test
    fun mainAppManifestsDeclareExpectedLauncherIcons() {
        val root = repoRoot()
        assertApplicationIcon(
            manifest = File(root, "mobile/src/main/AndroidManifest.xml"),
            expectedIcon = "@mipmap/ic_launcher",
            expectedRoundIcon = "@mipmap/ic_launcher_round",
        )
        assertApplicationIcon(
            manifest = File(root, "ntda3/src/main/AndroidManifest.xml"),
            expectedIcon = "@mipmap/ic_launcher",
            expectedRoundIcon = null,
        )
    }

    @Test
    fun sharedMipmapsContainNoLegacyWebpDuplicates() {
        val sharedRes = File(repoRoot(), "shared/src/main/res")
        val legacyWebp = sharedRes.listFiles { dir -> dir.isDirectory && dir.name.startsWith("mipmap-") }
            .orEmpty()
            .flatMap { dir -> dir.listFiles().orEmpty().toList() }
            .filter { it.extension.equals("webp", ignoreCase = true) }
        assertTrue(
            "Unexpected legacy .webp launcher resources that conflict with PNG mipmaps: $legacyWebp",
            legacyWebp.isEmpty(),
        )
    }

    @Test
    fun allPackagedIconPngsHaveExpectedHdDimensions() {
        val root = repoRoot()
        assertPngSize(File(root, "asset/app_icon_hd.png"), 2048, 2048)
        assertPngSize(File(root, "shared/src/main/ic_launcher-playstore.png"), 512, 512)
        assertPngSize(File(root, "common/src/main/res/drawable/ic_carplay.png"), 512, 512)

        val densities = listOf(
            DensitySpec("mdpi", legacyPx = 48, adaptivePx = 108, ntda3Px = 120),
            DensitySpec("hdpi", legacyPx = 72, adaptivePx = 162, ntda3Px = 180),
            DensitySpec("xhdpi", legacyPx = 96, adaptivePx = 216, ntda3Px = 240),
            DensitySpec("xxhdpi", legacyPx = 144, adaptivePx = 324, ntda3Px = 360),
            DensitySpec("xxxhdpi", legacyPx = 192, adaptivePx = 432, ntda3Px = 480),
        )

        for (density in densities) {
            val sharedDir = File(root, "shared/src/main/res/mipmap-${density.name}")
            assertPngSize(File(sharedDir, "ic_launcher.png"), density.legacyPx, density.legacyPx)
            assertPngSize(File(sharedDir, "ic_launcher_round.png"), density.legacyPx, density.legacyPx)
            assertPngSize(File(sharedDir, "ic_launcher_background.png"), density.adaptivePx, density.adaptivePx)
            assertPngSize(File(sharedDir, "ic_launcher_foreground.png"), density.adaptivePx, density.adaptivePx)
            assertPngSize(File(sharedDir, "ic_launcher_monochrome.png"), density.adaptivePx, density.adaptivePx)

            val ntda3Dir = File(root, "ntda3/src/main/res/mipmap-${density.name}")
            assertPngSize(File(ntda3Dir, "ic_launcher.png"), density.ntda3Px, density.ntda3Px)
        }
    }

    private fun assertApplicationIcon(
        manifest: File,
        expectedIcon: String,
        expectedRoundIcon: String?,
    ) {
        assertTrue("Missing manifest: ${manifest.path}", manifest.isFile)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val app = doc.getElementsByTagName("application").item(0) as Element
        assertEquals(manifest.path, expectedIcon, app.getAttributeNS(ANDROID_NS, "icon"))
        if (expectedRoundIcon != null) {
            assertEquals(manifest.path, expectedRoundIcon, app.getAttributeNS(ANDROID_NS, "roundIcon"))
        }
    }

    private fun assertPngSize(file: File, expectedWidth: Int, expectedHeight: Int) {
        assertTrue("Missing icon PNG: ${file.path}", file.isFile)
        val header = file.inputStream().use { input ->
            val buf = ByteArray(24)
            val read = input.read(buf)
            assertEquals("Truncated PNG header: ${file.path}", 24, read)
            buf
        }
        assertArrayEquals("Invalid PNG magic bytes: ${file.path}", PNG_MAGIC, header.copyOfRange(0, 8))
        assertEquals("IHDR", String(header, 12, 4, Charsets.US_ASCII))
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        assertEquals("Width mismatch for ${file.path}", expectedWidth, buffer.getInt(16))
        assertEquals("Height mismatch for ${file.path}", expectedHeight, buffer.getInt(20))
    }

    private fun repoRoot(): File {
        val cwd = File(".").canonicalFile
        return if (File(cwd, "src/main").exists()) cwd.parentFile else cwd
    }

    private data class DensitySpec(
        val name: String,
        val legacyPx: Int,
        val adaptivePx: Int,
        val ntda3Px: Int,
    )

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        val PNG_MAGIC = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )
    }
}
