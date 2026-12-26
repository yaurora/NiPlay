package com.shilapi.xcertplay.transport

import java.io.File
import java.net.URLDecoder
import java.util.jar.JarFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the G0-blocking API 19 incompatibility (API19_FINDINGS F9): Android
 * before API 21 has no android.hardware.usb.UsbConfiguration class and UsbInterface has no
 * mAlternateSetting field, so any class loaded on the API 19 USB path must not reference either
 * — verification failures surface at class load, not at the SDK guard. The compiled class files
 * are scanned directly: a constant-pool reference is what kills class loading, regardless of
 * which Build.VERSION check wraps the source line.
 */
class Api19UsbClassLoadingTest {

    @Test
    fun api19LoadedClassesNeverReferenceUsbConfigurationOrAlternateSettingReflection() {
        val files = classFiles()
        val scanned = files.filter { (name, _) -> !name.startsWith("IphoneCarPlayConfigurationApi21") }
        assertTrue("no class files scanned", scanned.isNotEmpty())
        for ((name, bytes) in scanned) {
            val constantPool = String(bytes, Charsets.ISO_8859_1)
            assertFalse(
                "$name references android.hardware.usb.UsbConfiguration",
                constantPool.contains("android/hardware/usb/UsbConfiguration"),
            )
            assertFalse(
                "$name reflects on UsbInterface.mAlternateSetting",
                constantPool.contains("mAlternateSetting"),
            )
        }
    }

    @Test
    fun onlyTheApi21ImplementationReferencesUsbConfiguration() {
        // Positive control: the scan above is meaningful only if it can find the reference.
        val entry = classFiles().firstOrNull { (name, _) -> name == "IphoneCarPlayConfigurationApi21.class" }
        assertNotNull("IphoneCarPlayConfigurationApi21.class not found", entry)
        assertTrue(
            String(entry!!.second, Charsets.ISO_8859_1).contains("android/hardware/usb/UsbConfiguration"),
        )
    }

    /** Class file name → bytes for every compiled class of this package on the test classpath. */
    private fun classFiles(): List<Pair<String, ByteArray>> {
        val resource = IphoneCarPlayConfiguration::class.java.getResource("IphoneCarPlayConfiguration.class")
            ?: error("IphoneCarPlayConfiguration.class is not on the test classpath")
        return when (resource.protocol) {
            "file" -> File(resource.toURI()).parentFile!!
                .listFiles { file -> file.name.endsWith(".class") }
                .orEmpty()
                .map { it.name to it.readBytes() }
            "jar" -> {
                val jarPath = URLDecoder.decode(
                    resource.path.substringBefore("!").removePrefix("file:"),
                    Charsets.UTF_8,
                )
                JarFile(File(jarPath)).use { jar ->
                    jar.entries().asSequence()
                        .filter { it.name.startsWith(PACKAGE_PATH) && it.name.endsWith(".class") }
                        .map { it.name.removePrefix(PACKAGE_PATH) to jar.getInputStream(it).readBytes() }
                        .toList()
                }
            }
            else -> error("Unexpected test classpath protocol ${resource.protocol}")
        }
    }

    private companion object {
        const val PACKAGE_PATH = "com/shilapi/xcertplay/transport/"
    }
}
