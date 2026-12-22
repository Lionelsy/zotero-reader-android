package io.github.lionelsy.zoteroreader.ui.theme

import io.github.lionelsy.zoteroreader.ui.detail.resolveNoteDarkTheme
import io.github.lionelsy.zoteroreader.ui.pdf.resolvePdfSystemBarAppearance
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavior of the three-way theme mode resolution.
 *
 * The production API (`ThemeMode`, `resolveDarkTheme`, `fromPersisted`) is reached through
 * reflection only so this red test compiles against the pre-implementation tree and fails with an
 * [AssertionError] when the model is missing; once the model exists, every assertion runs against
 * the real enum and the existing note/PDF theme policies.
 */
class ThemeModeResolutionTest {

    // ---------------------------------------------------------------------------------------
    // Reflection access to the new domain model
    // ---------------------------------------------------------------------------------------

    private fun themeModeClass(): Class<*> = try {
        Class.forName("io.github.lionelsy.zoteroreader.domain.ThemeMode")
    } catch (e: ClassNotFoundException) {
        throw AssertionError("domain.ThemeMode is missing", e)
    }

    private fun enumValues(): List<Any> {
        val type = themeModeClass()
        if (!type.isEnum) throw AssertionError("ThemeMode must be an enum")
        return type.enumConstants?.toList()
            ?: throw AssertionError("ThemeMode has no enum constants")
    }

    private fun constant(name: String): Any =
        enumValues().firstOrNull { (it as Enum<*>).name == name }
            ?: throw AssertionError("ThemeMode.$name is missing")

    private fun resolveDarkTheme(mode: Any, systemInDarkTheme: Boolean): Boolean {
        val method = try {
            mode.javaClass.getMethod("resolveDarkTheme", Boolean::class.javaPrimitiveType!!)
        } catch (e: NoSuchMethodException) {
            throw AssertionError("ThemeMode.resolveDarkTheme(Boolean) is missing", e)
        }
        val result = invokeUnwrapped(method, mode, systemInDarkTheme)
        return result as? Boolean
            ?: throw AssertionError("ThemeMode.resolveDarkTheme must return Boolean")
    }

    private fun fromPersisted(raw: String?): Any {
        val type = themeModeClass()
        val method = findFromPersisted(type)
            ?: throw AssertionError("ThemeMode.fromPersisted(String?) is missing")
        val receiver = if (java.lang.reflect.Modifier.isStatic(method.modifiers)) {
            null
        } else {
            companionObject(type)
                ?: throw AssertionError("ThemeMode companion object is missing")
        }
        return invokeUnwrapped(method, receiver, raw)
            ?: throw AssertionError("ThemeMode.fromPersisted($raw) returned null")
    }

    private fun findFromPersisted(type: Class<*>): Method? {
        val staticMatch = type.methods.firstOrNull {
            it.name == "fromPersisted" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        }
        if (staticMatch != null) return staticMatch
        val companion = companionObject(type) ?: return null
        return companion.javaClass.methods.firstOrNull {
            it.name == "fromPersisted" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        }
    }

    private fun companionObject(type: Class<*>): Any? = try {
        type.getField("Companion").get(null)
    } catch (_: NoSuchFieldException) {
        null
    } catch (_: IllegalAccessException) {
        null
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
    fun enumHasExactlyTheThreeSupportedModes() {
        assertEquals(
            listOf("SYSTEM", "LIGHT", "DARK"),
            enumValues().map { (it as Enum<*>).name }
        )
    }

    @Test
    fun systemModeFollowsTheSystemDarkThemeFlag() {
        val system = constant("SYSTEM")
        assertFalse(resolveDarkTheme(system, false))
        assertTrue(resolveDarkTheme(system, true))
    }

    @Test
    fun lightModeForcesLightRegardlessOfSystem() {
        val light = constant("LIGHT")
        assertFalse(resolveDarkTheme(light, false))
        assertFalse(resolveDarkTheme(light, true))
    }

    @Test
    fun darkModeForcesDarkRegardlessOfSystem() {
        val dark = constant("DARK")
        assertTrue(resolveDarkTheme(dark, false))
        assertTrue(resolveDarkTheme(dark, true))
    }

    @Test
    fun fromPersistedReadsEnumNamesAndFallsBackToSystem() {
        val system = constant("SYSTEM")
        val light = constant("LIGHT")
        val dark = constant("DARK")

        assertEquals(system, fromPersisted("SYSTEM"))
        assertEquals(light, fromPersisted("LIGHT"))
        assertEquals(dark, fromPersisted("DARK"))

        listOf(null, "", "HIGH_CONTRAST", "dark", "2").forEach { raw ->
            assertEquals(
                "persisted value '$raw' must fall back to SYSTEM",
                system,
                fromPersisted(raw)
            )
        }
    }

    @Test
    fun noteAndPdfPalettesResolveFromModeAndNightInvert() {
        for (mode in enumValues()) {
            for (systemDark in listOf(false, true)) {
                val resolved = resolveDarkTheme(mode, systemDark)
                val label = "$mode/systemDark=$systemDark"

                val noteDark = resolveNoteDarkTheme(null, resolved)
                val notePalette = resolveNotePalette(noteDark)
                if (resolved) {
                    assertSame("note uses the dark palette for $label", DarkNotePalette, notePalette)
                    assertEquals("#F3EADF", notePalette.textPrimaryCss)
                    assertEquals("#C3B3A1", notePalette.textSecondaryCss)
                } else {
                    assertSame("note uses the light palette for $label", LightNotePalette, notePalette)
                    assertEquals("#2F2721", notePalette.textPrimaryCss)
                    assertEquals("#6A5C4E", notePalette.textSecondaryCss)
                }

                // The PDF reader palette is owned by its night-invert switch, not the app mode.
                assertSame(
                    "light PDF palette stays independent of $label",
                    LightPdfReaderPalette,
                    resolvePdfReaderPalette(nightInvert = false)
                )
                assertSame(
                    "night-invert PDF palette stays independent of $label",
                    DarkPdfReaderPalette,
                    resolvePdfReaderPalette(nightInvert = true)
                )
            }
        }
    }

    @Test
    fun resolvedFlagDrivesExistingNoteAndPdfSystemBarPolicies() {
        for (mode in enumValues()) {
            for (systemDark in listOf(false, true)) {
                val resolved = resolveDarkTheme(mode, systemDark)
                val label = "$mode/systemDark=$systemDark"

                assertEquals(
                    "note theme follows the resolved app theme for $label",
                    resolved,
                    resolveNoteDarkTheme(null, resolved)
                )

                val lightReader = resolvePdfSystemBarAppearance(
                    nightInvert = false,
                    darkTheme = resolved
                )
                assertTrue("visible light reader keeps light icons for $label", lightReader.whileReaderVisible)
                assertEquals(
                    "closing the reader restores the resolved theme polarity for $label",
                    !resolved,
                    lightReader.afterReaderLeaves
                )

                val nightReader = resolvePdfSystemBarAppearance(
                    nightInvert = true,
                    darkTheme = resolved
                )
                assertFalse(
                    "night-invert reader keeps dark icons independently of $label",
                    nightReader.whileReaderVisible
                )
                assertEquals(
                    "closing the night-invert reader still restores the resolved theme polarity for $label",
                    !resolved,
                    nightReader.afterReaderLeaves
                )
            }
        }
    }
}
