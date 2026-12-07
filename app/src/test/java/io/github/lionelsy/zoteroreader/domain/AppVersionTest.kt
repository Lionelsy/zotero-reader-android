package io.github.lionelsy.zoteroreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The version rule the update check relies on: `MAJOR.MINOR.PATCH`, an optional `-alpha.N`,
 * `-beta.N` or `-rc.N`, and a release tag with one leading `v` (`docs/releasing.md` §2.2).
 *
 * A tag comes from a server. Whatever does not fit this shape is refused rather than guessed at,
 * because the accepted text becomes part of a URL the app opens.
 */
class AppVersionTest {

    private fun version(text: String): AppVersion = AppVersion.parse(text) ?: error("not parsed: $text")

    @Test
    fun parsesAVersionNameAndTheTagThatNamesIt() {
        assertEquals(AppVersion(1, 2, 3), version("1.2.3"))
        assertEquals(AppVersion(1, 2, 3), version("v1.2.3"))
        assertEquals(AppVersion(1, 2, 3), version(" 1.2.3 "))

        val preRelease = AppVersion.PreRelease(AppVersion.Stage.RC, 1)
        assertEquals(AppVersion(1, 0, 2, preRelease), version("1.0.2-rc.1"))
        assertEquals(AppVersion(1, 0, 2, preRelease), version("v1.0.2-rc.1"))
        assertTrue(version("1.0.2-rc.1").isPreRelease)
        assertFalse(version("1.0.2").isPreRelease)
    }

    @Test
    fun toStringIsTheCanonicalTextOfEitherSpelling() {
        assertEquals("1.2.3", version("v1.2.3").toString())
        assertEquals("1.0.2-rc.1", version(" 1.0.2-rc.1 ").toString())
        assertEquals("1.0.2", version(version("1.0.2").toString()).toString())
    }

    @Test
    fun refusesEverythingThatIsNotSuchAVersion() {
        val refused = listOf(
            null,
            "",
            "  ",
            "1",
            "1.2",
            "1.2.3.4",
            "v",
            "vv1.0.2",
            "V1.0.2",
            "latest",
            "1.0.2+build.7",
            "1.0.2-rc",
            "1.0.2-rc.x",
            "1.0.2-RC.1",
            "1.0.2-nightly.3",
            "1.0.2-rc.1-rc.2",
            "1..2",
            "x.y.z",
            "1.0.2\r\nx",
            "../../1.0.2",
            "1.0.2/other",
            "1.0.2?x=1",
            "1.0.2-rc.1;rm -rf"
        )
        refused.forEach { assertNull("should be refused: [$it]", AppVersion.parse(it)) }
    }

    @Test
    fun ordersLikeAReleaseLine() {
        val ascending = listOf(
            "1.0.0-alpha.1",
            "1.0.0-alpha.2",
            "1.0.0-beta.1",
            "1.0.0-beta.9",
            "1.0.0-rc.1",
            "1.0.0",
            "1.0.1-alpha.1",
            "1.0.1-rc.1",
            "1.0.1",
            "1.1.0",
            "1.10.0",
            "2.0.0"
        )
        for (index in 1 until ascending.size) {
            val lower = version(ascending[index - 1])
            val higher = version(ascending[index])
            assertTrue("$lower must sort before $higher", lower < higher)
            assertTrue("$higher must sort after $lower", higher > lower)
        }
    }

    @Test
    fun theSameVersionComparesEqualWhateverItsSpelling() {
        assertEquals(0, version("v1.0.1").compareTo(version("1.0.1")))
        assertEquals(0, version("1.0.1-rc.1").compareTo(version("v1.0.1-rc.1")))
    }

    @Test
    fun aPreReleaseIsOlderThanTheReleaseItLeadsTo_notJustDifferent() {
        val release = version("1.0.1")
        assertTrue(version("1.0.1-rc.99") < release)
        assertTrue(version("1.0.1-beta.99") < version("1.0.1-rc.1"))
        assertTrue(version("1.0.1-alpha.99") < version("1.0.1-beta.1"))
    }
}
