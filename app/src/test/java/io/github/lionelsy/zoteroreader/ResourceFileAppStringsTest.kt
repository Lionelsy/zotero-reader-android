package io.github.lionelsy.zoteroreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Locks the JVM stand-in for Android's string resources. "A test asserts the Chinese the user
 * sees" only holds while this class reads a resource the way aapt2 wrote it and formats it the
 * way [android.content.res.Resources] does, so the decoding and formatting rules are pinned here
 * against small fixture files; the expected values are what aapt2 2.19-12006047 (the one AGP
 * 8.7.3 bundles) produced for the same inputs.
 */
class ResourceFileAppStringsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    /** The app's `R.string` and the files under `values/` must describe the same resources. */
    @Test
    fun appStringIdsAndDefaultResourceFilesAgree() {
        val rNames = R.string::class.java.fields.associate { it.name to it.getInt(null) }
        assertTrue("R.string should list the app's string resources", rNames.isNotEmpty())

        rNames.forEach { (_, id) ->
            // Throws when the id is not in the parsed XML, so a file the loader skipped shows up here.
            strings.raw(id)
        }
        assertEquals(
            "every <string> in values/ should be a field of R.string",
            rNames.keys,
            strings.stringNames()
        )
        val rPlurals = runCatching { Class.forName(R::class.java.name + "\$plurals") }.getOrNull()
        val rPluralNames = rPlurals?.fields?.associate { it.name to it.getInt(null) }.orEmpty()
        assertEquals(
            "every <plurals> in values/ should be a field of R.plurals",
            rPluralNames.keys,
            strings.pluralNames()
        )
    }

    @Test
    fun aStringWithAChildElementIsRejectedLikeTheRuleAgainstRichText() {
        expectIllegalArgument {
            fixture(
                "<resources><string name=\"rich\">已<b>同步</b></string></resources>",
                stringIds = mapOf(1 to "rich")
            )
        }
    }

    @Test
    fun anUnescapedLeadingAtOrQuestionMarkIsRejectedButAnEscapedOneIsKept() {
        expectIllegalArgument {
            fixture(
                "<resources><string name=\"ref\">@home</string></resources>",
                stringIds = mapOf(1 to "ref")
            )
        }
        expectIllegalArgument {
            fixture(
                "<resources><string name=\"ref\">?attr</string></resources>",
                stringIds = mapOf(1 to "ref")
            )
        }
        val escaped = fixture(
            "<resources><string name=\"ref\">\\@home \\?attr</string></resources>",
            stringIds = mapOf(1 to "ref")
        )
        assertEquals("@home ?attr", escaped.raw(1))
    }

    @Test
    fun anApostropheWrittenAsAnEntityIsRejectedLikeAapt2() {
        expectIllegalArgument {
            fixture(
                "<resources><string name=\"apos\">Don&apos;t</string></resources>",
                stringIds = mapOf(1 to "apos")
            )
        }
        expectIllegalArgument {
            fixture(
                "<resources><string name=\"apos\">Don&#39;t</string></resources>",
                stringIds = mapOf(1 to "apos")
            )
        }
    }

    @Test
    fun decodesEntitiesEscapesQuotesAndWhitespaceLikeAapt2() {
        val fixture = fixture(
            """<resources>
                <string name="entities">A &amp; B &lt; C &gt; D &quot;E&quot;</string>
                <string name="escapes">Don\'t\tstop\n"now" \@home \? \\end</string>
                <string name="numeric">A&#8230;B&#160;C</string>
                <string name="trimmed"> 等 </string>
                <string name="quoted">" 等"</string>
                <string name="runs">A  B</string>
                <string name="kept">他说\"好\"</string>
            </resources>""",
            stringIds = mapOf(
                1 to "entities",
                2 to "escapes",
                3 to "numeric",
                4 to "trimmed",
                5 to "quoted",
                6 to "runs",
                7 to "kept"
            )
        )
        // &quot; decodes to a plain ", which aapt2 treats as a quote delimiter and drops; only
        // \" keeps a double quote. Escapes are resolved, unescaped quotes switch quoting off.
        assertEquals("A & B < C > D E", fixture.raw(1))
        assertEquals("Don't\tstop\nnow @home ? \\end", fixture.raw(2))
        assertEquals("A…B\u00A0C", fixture.raw(3))
        assertEquals("他说\"好\"", fixture.raw(7))
        // Unquoted text loses its surrounding whitespace and its whitespace runs; quoted keeps both.
        assertEquals("等", fixture.raw(4))
        assertEquals(" 等", fixture.raw(5))
        assertEquals("A B", fixture.raw(6))
    }

    @Test
    fun formatFillsNumberedPlaceholdersInAnyOrderAndRepeatedly() {
        val fixture = fixture(
            "<resources><string name=\"line\">已处理 %2\$s / %1\$s 条，重复 %1\$s，完成 100%%</string></resources>",
            stringIds = mapOf(1 to "line")
        )
        assertEquals("已处理 3 / 10 条，重复 10，完成 100%", fixture.format(1, "10", "3"))
    }

    /** Why every placeholder is `%N$s`: it renders an argument exactly as a Kotlin template would. */
    @Test
    fun placeholdersRenderArgumentsExactlyLikeKotlinStringTemplates() {
        val fixture = fixture(
            "<resources><string name=\"n\">共 %1\$s 个，比例 %2\$s</string></resources>",
            stringIds = mapOf(1 to "n")
        )
        val count: Any? = 1234567
        val ratio: Any? = 0.5
        // The left side is what the Kotlin template "共 $count 个，比例 $ratio" produced.
        assertEquals("共 $count 个，比例 $ratio", fixture.format(1, count, ratio))
        val flag: Any? = true
        assertEquals("共 $count 个，比例 $flag", fixture.format(1, count, flag))
        assertEquals("共 ${null} 个，比例 ${2.5}", fixture.format(1, null, 2.5))
    }

    /** `get` shows the text verbatim, so any percent at all (placeholder, `%%`, bare) is refused. */
    @Test
    fun getRefusesAnyStringThatContainsAPercentSign() {
        val fixture = fixture(
            "<resources><string name=\"bad\">共 %1\$s 个</string>" +
                "<string name=\"escaped\">100%%</string>" +
                "<string name=\"bare\">缩放到 100%</string></resources>",
            stringIds = mapOf(1 to "bad", 2 to "escaped", 3 to "bare")
        )
        expectIllegalArgument { fixture.get(1) }
        expectIllegalArgument { fixture.get(2) }
        expectIllegalArgument { fixture.get(3) }
    }

    /** A literal percent is written `%%` and rendered by `format`, even when there is no argument. */
    @Test
    fun formatRendersAnEscapedPercentWithoutArguments() {
        val fixture = fixture(
            "<resources><string name=\"percent\">重置缩放到 100%%</string></resources>",
            stringIds = mapOf(1 to "percent")
        )
        assertEquals("重置缩放到 100%", fixture.format(1))
        assertEquals("重置缩放到 100%", fixture.format(1, "unused"))
    }

    @Test
    fun formatRefusesMissingUnnumberedTypedOrBarePercents() {
        val fixture = fixture(
            "<resources><string name=\"none\">没有占位符</string>" +
                "<string name=\"unnumbered\">共 %s 个</string>" +
                "<string name=\"typed\">共 %1\$d 个</string>" +
                "<string name=\"bare\">缩放到 100%</string></resources>",
            stringIds = mapOf(1 to "none", 2 to "unnumbered", 3 to "typed", 4 to "bare")
        )
        expectIllegalArgument { fixture.format(1, "x") }
        expectIllegalArgument { fixture.format(2, "x") }
        expectIllegalArgument { fixture.format(3, 1) }
        expectIllegalArgument { fixture.format(4) }
    }

    /** Chinese has no `one` form, so `other` is picked whatever the count; args are still filled in. */
    @Test
    fun pluralPicksOtherForEveryCount() {
        val fixture = fixture(
            "<resources><plurals name=\"changes\">" +
                "<item quantity=\"other\">已更新 %1\$s 处变更</item></plurals></resources>",
            stringIds = emptyMap(),
            pluralIds = mapOf(101 to "changes")
        )
        assertEquals("已更新 1 处变更", fixture.plural(101, 1, 1))
        assertEquals("已更新 42 处变更", fixture.plural(101, 42, 42))
    }

    @Test
    fun pluralRefusesAnEnglishOnlyQuantityInTheDefaultResources() {
        val fixture = fixture(
            "<resources><plurals name=\"items\">" +
                "<item quantity=\"one\">%1\$s item</item>" +
                "<item quantity=\"other\">%1\$s items</item></plurals></resources>",
            stringIds = emptyMap(),
            pluralIds = mapOf(101 to "items")
        )
        expectIllegalArgument { fixture.plural(101, 1, 1) }
    }

    @Test
    fun aNameDefinedTwiceInOneDirectoryIsRejected() {
        val dir = tempFolder.newFolder("values")
        File(dir, "a.xml").writeText("<resources><string name=\"dup\">一</string></resources>")
        File(dir, "b.xml").writeText("<resources><string name=\"dup\">二</string></resources>")
        expectIllegalArgument { ResourceFileAppStrings(valuesDir = dir) }
    }

    @Test
    fun anUnknownIdIsReportedByNumberNotSilentlyBlank() {
        val dir = tempFolder.newFolder("values")
        File(dir, "strings.xml").writeText("<resources><string name=\"known\">已知</string></resources>")
        val fixture = ResourceFileAppStrings(valuesDir = dir, stringNames = mapOf(7 to "known"))
        assertEquals("已知", fixture.get(7))
        expectIllegalState { fixture.get(8) }
    }

    @Test
    fun pluralFormsExposesEveryQuantityForTheValueFixture() {
        val fixture = fixture(
            "<resources><plurals name=\"items\">" +
                "<item quantity=\"other\">%1\$s 条</item></plurals></resources>",
            stringIds = emptyMap(),
            pluralIds = mapOf(102 to "items")
        )
        assertEquals(mapOf("other" to "%1\$s 条"), fixture.pluralForms("items"))
    }

    private var fixtureCount = 0

    /** A [ResourceFileAppStrings] over one small file; ids are given explicitly because a fixture has no `R`. */
    private fun fixture(
        xml: String,
        stringIds: Map<Int, String>,
        pluralIds: Map<Int, String> = emptyMap()
    ): ResourceFileAppStrings {
        val dir = tempFolder.newFolder("values-${fixtureCount++}")
        File(dir, "strings.xml").writeText(xml)
        return ResourceFileAppStrings(valuesDir = dir, stringNames = stringIds, pluralNames = pluralIds)
    }

    private fun expectIllegalArgument(block: () -> Any?) {
        try {
            block()
            fail("expected an IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // the guard fired
        }
    }

    private fun expectIllegalState(block: () -> Any?) {
        try {
            block()
            fail("expected an IllegalStateException")
        } catch (_: IllegalStateException) {
            // the lookup failed loudly
        }
    }
}
