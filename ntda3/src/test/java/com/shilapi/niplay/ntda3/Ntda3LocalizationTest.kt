package com.shilapi.niplay.ntda3

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.Locale
import com.shilapi.xcertplay.orchestration.ManualHotspotValidation
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
class Ntda3LocalizationTest {
    @Test
    fun everyStringHasEnglishAndSimplifiedChineseEntries() {
        val english = stringNames(File("src/main/res/values/strings.xml"))
        val chinese = stringNames(File("src/main/res/values-zh-rCN/strings.xml"))
        assertEquals(english, chinese)
    }

    @Test
    fun stringFormatArgumentsMatchInBothLanguages() {
        fun formats(file: File): Map<String, List<String>> {
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(file).getElementsByTagName("string")
            val argument = Regex("%(?:\\d+\\$)?[a-zA-Z]")
            return (0 until nodes.length).map { nodes.item(it) }.associate { node ->
                    node.attributes.getNamedItem("name").nodeValue to
                        argument.findAll(node.textContent).map { it.value }.sorted().toList()
                }
        }
        val english = formats(File("src/main/res/values/strings.xml"))
        val chinese = formats(File("src/main/res/values-zh-rCN/strings.xml"))
        assertEquals(english, chinese)
        assertEquals(listOf("%1\$s", "%2\$s"), english["niplay_failure_with_guidance"])
    }

    @Test
    fun sameLanValidationIsLocalized() {
        val context = RuntimeEnvironment.getApplication()
        val configuration = context.resources.configuration.apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
        @Suppress("DEPRECATION")
        context.resources.updateConfiguration(configuration, context.resources.displayMetrics)

        assertEquals("路由器密码必须为 8–63 个字符",
            Ntda3ValidationText.forError(context, ManualHotspotValidation.Error.PASSWORD_LENGTH))
    }

    private fun stringNames(file: File): Set<String> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("string")
        return (0 until nodes.length).map { nodes.item(it).attributes.getNamedItem("name").nodeValue }.toSet()
    }
}
