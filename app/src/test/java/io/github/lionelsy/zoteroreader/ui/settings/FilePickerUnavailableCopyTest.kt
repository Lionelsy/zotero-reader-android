package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The single new user-visible copy approved for P2-26 (DESIGN-C §2.3.1/§3.3): the area resources
 * `values/strings_settings.xml` and `values-en/strings_settings.xml` must both carry
 * `settings_file_picker_unavailable` with the exact Chinese and English wording.
 *
 * The values are read through the same resource-file implementations the rest of the settings copy
 * tests use; general parity (same file names, same keys, no bare `%`, ASCII English) is already
 * enforced by `ResourceParityTest` and stays green.
 */
class FilePickerUnavailableCopyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun filePickerUnavailableCopyMatchesSpecification() {
        val zh = chinese[R.string.settings_file_picker_unavailable]
        val en = english[R.string.settings_file_picker_unavailable]

        assertEquals("未找到可用的系统文件选择器", zh)
        assertEquals("No system file picker available", en)

        for ((language, text) in listOf("zh" to zh, "en" to en)) {
            assertFalse("$language copy must not contain a percent sign", text.contains('%'))
            assertEquals("$language copy must not carry surrounding whitespace", text.trim(), text)
            assertTrue("$language copy must not be empty", text.isNotEmpty())
        }
        assertFalse(
            "English copy must be plain ASCII without control characters",
            en.any { it.code !in 0x20..0x7E }
        )
        assertFalse("English copy must not end with a period", en.endsWith("."))
    }

    @Test
    fun filePickerUnavailableCopyExistsInBothLanguageResources() {
        assertTrue(
            "values/strings_settings.xml must define settings_file_picker_unavailable",
            chinese.stringNames().contains("settings_file_picker_unavailable")
        )
        assertEquals(
            "未找到可用的系统文件选择器",
            chinese.stringByName()["settings_file_picker_unavailable"]
        )
        assertEquals(
            "No system file picker available",
            english.stringByName()["settings_file_picker_unavailable"]
        )
    }
}
