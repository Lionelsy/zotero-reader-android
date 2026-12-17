package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Behavior of the settings theme selection contract.
 *
 * `SettingsThemeSelection` and the theme string resources are reached through reflection only so
 * this red test compiles against the pre-implementation tree and fails with an [AssertionError]
 * when the object, methods or resources are missing; once they exist, every assertion runs against
 * the real object and the default/English resource files.
 */
class SettingsThemeSelectionTest {

    // ---------------------------------------------------------------------------------------
    // Reflection access to the new settings theme API
    // ---------------------------------------------------------------------------------------

    private fun classOrFail(name: String): Class<*> = try {
        Class.forName(name)
    } catch (e: ClassNotFoundException) {
        throw AssertionError("$name is missing", e)
    }

    private fun selectionInstance(): Any {
        val type = classOrFail(SELECTION_CLASS)
        val field = try {
            type.getField("INSTANCE")
        } catch (e: NoSuchFieldException) {
            throw AssertionError("$SELECTION_CLASS.INSTANCE is missing", e)
        }
        val instance = try {
            field.get(null)
        } catch (e: IllegalAccessException) {
            throw AssertionError("$SELECTION_CLASS.INSTANCE is not accessible", e)
        }
        return instance ?: throw AssertionError("$SELECTION_CLASS.INSTANCE is null")
    }

    private fun themeModeClass(): Class<*> =
        classOrFail("io.github.lionelsy.zoteroreader.domain.ThemeMode")

    private fun themeMode(name: String): Any {
        val type = themeModeClass()
        if (!type.isEnum) throw AssertionError("ThemeMode must be an enum")
        val constants = type.enumConstants?.toList()
            ?: throw AssertionError("ThemeMode has no enum constants")
        return constants.firstOrNull { (it as Enum<*>).name == name }
            ?: throw AssertionError("ThemeMode.$name is missing")
    }

    private fun options(): List<Any?> {
        val selection = selectionInstance()
        val method = try {
            selection.javaClass.getMethod("options")
        } catch (e: NoSuchMethodException) {
            throw AssertionError("SettingsThemeSelection.options() is missing", e)
        }
        return invokeUnwrapped(method, selection) as? List<*>
            ?: throw AssertionError("SettingsThemeSelection.options() must return a List")
    }

    private fun labelRes(mode: Any): Int {
        val selection = selectionInstance()
        val method = try {
            selection.javaClass.getMethod("labelRes", themeModeClass())
        } catch (e: NoSuchMethodException) {
            throw AssertionError("SettingsThemeSelection.labelRes(ThemeMode) is missing", e)
        }
        return invokeUnwrapped(method, selection, mode) as? Int
            ?: throw AssertionError("SettingsThemeSelection.labelRes must return Int")
    }

    private fun stringId(name: String): Int {
        val type = classOrFail("io.github.lionelsy.zoteroreader.R\$string")
        val field = try {
            type.getField(name)
        } catch (e: NoSuchFieldException) {
            throw AssertionError("R.string.$name is missing", e)
        }
        return try {
            field.getInt(null)
        } catch (e: IllegalAccessException) {
            throw AssertionError("cannot read R.string.$name", e)
        }
    }

    private fun invokeUnwrapped(method: Method, receiver: Any?, vararg args: Any?): Any? = try {
        method.invoke(receiver, *args)
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    } catch (e: IllegalAccessException) {
        throw AssertionError("cannot access ${method.name}", e)
    }

    // ---------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------

    @Test
    fun themeModeOptionsAreExactlyTheThreeSupportedModesInDisplayOrder() {
        val names = options().map { (it as? Enum<*>)?.name }
        assertEquals(listOf("SYSTEM", "LIGHT", "DARK"), names)
        assertFalse("high contrast must not be offered", names.contains("HIGH_CONTRAST"))
    }

    @Test
    fun eachThemeModeMapsToItsOwnBilingualLabel() {
        val followSystemId = stringId("settings_theme_follow_system")
        val lightId = stringId("settings_theme_light")
        val darkId = stringId("settings_theme_dark")

        assertEquals(
            "each theme mode must map to a distinct label resource",
            3,
            setOf(followSystemId, lightId, darkId).size
        )

        assertEquals("SYSTEM label", followSystemId, labelRes(themeMode("SYSTEM")))
        assertEquals("LIGHT label", lightId, labelRes(themeMode("LIGHT")))
        assertEquals("DARK label", darkId, labelRes(themeMode("DARK")))

        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()

        assertEquals("跟随系统", chinese[followSystemId])
        assertEquals("浅色", chinese[lightId])
        assertEquals("深色", chinese[darkId])

        assertEquals("Follow system", english[followSystemId])
        assertEquals("Light", english[lightId])
        assertEquals("Dark", english[darkId])
    }

    @Test
    fun themeSelectorCopyIsBilingualAndHasNoPlaceholders() {
        val names = listOf(
            "settings_theme_title",
            "settings_theme_cancel",
            "settings_theme_follow_system",
            "settings_theme_light",
            "settings_theme_dark"
        )
        val ids = names.associateWith { stringId(it) }

        val chinese = ResourceFileAppStrings()
        val english = EnglishTestStrings()
        val chineseByName = chinese.stringByName()
        val englishByName = english.stringByName()

        assertEquals("主题", chinese[ids.getValue("settings_theme_title")])
        assertEquals("Theme", english[ids.getValue("settings_theme_title")])
        assertEquals("取消", chinese[ids.getValue("settings_theme_cancel")])
        assertEquals("Cancel", english[ids.getValue("settings_theme_cancel")])

        ids.forEach { (name, id) ->
            val chineseText = chineseByName[name]
                ?: throw AssertionError("R.string.$name is missing from the default resources")
            val englishText = englishByName[name]
                ?: throw AssertionError("R.string.$name is missing from the English resources")
            assertFalse(
                "R.string.$name must not contain a placeholder in the default resources",
                chineseText.contains('%')
            )
            assertFalse(
                "R.string.$name must not contain a placeholder in the English resources",
                englishText.contains('%')
            )
            assertEquals("R.string.$name is plain copy", chineseText, chinese[id])
            assertEquals("R.string.$name is plain copy in English", englishText, english[id])
        }
    }

    private companion object {
        const val SELECTION_CLASS =
            "io.github.lionelsy.zoteroreader.ui.settings.SettingsThemeSelection"
    }
}
