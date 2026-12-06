package io.github.lionelsy.zoteroreader.i18n

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Base64
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Freezes the Chinese value of every resource of the per-area files, so "the Chinese wording did not
 * change" is an assertion rather than a claim.
 *
 * Each `app/src/test/resources/i18n/<area>_expected.tsv` is `resourceName<TAB>base64(value)`; a
 * `<plurals>` form is stored as `name[quantity]`. The test finds the fixture files itself, so adding
 * an `<area>_expected.tsv` starts checking that area immediately. The fixture of an area is frozen
 * once from the wording the area had before its copy moved into resources; it is not derived from
 * the resource file it checks.
 *
 * A deliberate wording change has to bring its fixture along. Regenerate the fixtures from the
 * current resources with
 *
 * `bash docker-build.sh :app:testDebugUnitTest --tests "*MigratedResourceValuesTest" -PrewriteI18nFixtures`
 *
 * and then read the fixture diff in the change: it lists every Chinese text that changed. Never
 * regenerate to silence a failure that was not meant.
 */
class MigratedResourceValuesTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun everyAreaKeepsItsFrozenChineseValues() {
        val fixtures = fixtureDir().listFiles { file ->
            file.isFile && file.name.endsWith("_expected.tsv")
        }?.sortedBy { it.name }.orEmpty()
        assertTrue("no <area>_expected.tsv fixture under ${fixtureDir().absolutePath}", fixtures.isNotEmpty())
        val rewrite = System.getProperty(REWRITE_PROPERTY) == "true"

        fixtures.forEach { fixture ->
            val area = fixture.name.removeSuffix("_expected.tsv")
            val actual = actualValues(area)
            if (rewrite) {
                write(fixture, actual)
                return@forEach
            }
            val expected = load(fixture)
            assertEquals(
                "the frozen fixture and the resources of $area should name the same entries",
                expected.keys,
                actual.keys
            )
            expected.forEach { (name, value) ->
                assertEquals(
                    "$area/$name changed; the frozen Chinese is in ${fixture.name}",
                    value,
                    actual.getValue(name)
                )
            }
        }
    }

    private fun actualValues(area: String): Map<String, String> {
        val values = linkedMapOf<String, String>()
        val stringIdByName = stringIds()
        areaResourceNames(area, "string").forEach { name ->
            val id = stringIdByName[name] ?: error("R.string.$name is missing; rebuild so R is regenerated")
            values[name] = strings.raw(id)
        }
        val pluralIdByName = pluralIds()
        areaResourceNames(area, "plurals").forEach { name ->
            val id = pluralIdByName[name] ?: error("R.plurals.$name is missing; rebuild so R is regenerated")
            strings.pluralForms(name).forEach { (quantity, text) ->
                values["$name[$quantity]"] = text
            }
        }
        return values
    }

    /**
     * Names declared in the area's own file (`values/strings_<area>.xml`), not every `R` entry with
     * that prefix. `values/strings.xml` keeps older resources such as `settings_get_key_link`; those
     * are outside the area and are not part of its fixture.
     */
    private fun areaResourceNames(area: String, tagName: String): List<String> {
        val file = valuesDir().resolve("strings_$area.xml")
        require(file.isFile) { "missing area resource file: ${file.absolutePath}" }
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.isXIncludeAware = false
        val root = factory.newDocumentBuilder().parse(file).documentElement
        return (0 until root.childNodes.length).mapNotNull { index ->
            val node = root.childNodes.item(index)
            if (node is Element && node.tagName == tagName) node.getAttribute("name") else null
        }
    }

    private fun valuesDir(): File =
        sequenceOf(File("src/main/res/values"), File("app/src/main/res/values"))
            .firstOrNull { it.isDirectory }
            ?: error(
                "app/src/main/res/values not found from the working directory " +
                    "(${System.getProperty("user.dir")}); run the test through Gradle"
            )

    private fun stringIds(): Map<String, Int> =
        R.string::class.java.fields.associate { field -> field.name to field.getInt(null) }

    private fun pluralIds(): Map<String, Int> {
        val clazz = try {
            Class.forName(R::class.java.name + "\$plurals")
        } catch (_: ClassNotFoundException) {
            return emptyMap()
        }
        return clazz.fields.associate { field -> field.name to field.getInt(null) }
    }

    private fun fixtureDir(): File =
        sequenceOf(File("src/test/resources/i18n"), File("app/src/test/resources/i18n"))
            .firstOrNull { it.isDirectory }
            ?: error(
                "app/src/test/resources/i18n not found from the working directory " +
                    "(${System.getProperty("user.dir")}); run the test through Gradle"
            )

    private fun load(file: File): Map<String, String> {
        val values = linkedMapOf<String, String>()
        file.readLines(Charsets.UTF_8).forEach { line ->
            if (line.isEmpty()) return@forEach
            val tab = line.indexOf('\t')
            require(tab > 0) { "malformed fixture line in ${file.name}: $line" }
            val name = line.substring(0, tab)
            val value = String(Base64.getDecoder().decode(line.substring(tab + 1)), Charsets.UTF_8)
            require(values.put(name, value) == null) { "duplicate fixture name in ${file.name}: $name" }
        }
        return values
    }

    /** `-PrewriteI18nFixtures`: store the current values, in resource order, one line per entry. */
    private fun write(file: File, values: Map<String, String>) {
        val text = values.entries.joinToString("") { (name, value) ->
            name + "\t" + Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8)) + "\n"
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private companion object {
        const val REWRITE_PROPERTY = "i18n.rewriteFixtures"
    }
}
