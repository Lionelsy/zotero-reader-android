package io.github.lionelsy.zoteroreader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the Settings "App language" decision. The UI reads the system's stored locale
 * tags and writes one of the three option tags back, so the mapping between the two is where a
 * wrong switch (an English system showing "简体中文" as selected, or a choice that cannot be
 * cleared back to "follow system") would come from.
 *
 * No device and no `LocaleManager`: `AppLanguage` is a plain JVM type.
 */
class AppLanguageTest {

    @Test
    fun aStoredChineseTagSelectsSimplifiedChinese() {
        listOf("zh", "zh-CN", "zh-Hans-CN", "zh-TW").forEach { tag ->
            assertEquals(
                "a tag starting with zh must select Simplified Chinese: $tag",
                AppLanguage.SIMPLIFIED_CHINESE,
                AppLanguage.forTag(tag)
            )
        }
    }

    @Test
    fun aStoredEnglishTagSelectsEnglish() {
        listOf("en", "en-US", "en-GB").forEach { tag ->
            assertEquals(
                "a tag starting with en must select English: $tag",
                AppLanguage.ENGLISH,
                AppLanguage.forTag(tag)
            )
        }
    }

    @Test
    fun anotherOrMissingTagFollowsTheSystem() {
        listOf("fr-FR", "de", "ja", "").forEach { tag ->
            assertEquals(
                "only zh and en select an explicit language: $tag",
                AppLanguage.SYSTEM,
                AppLanguage.forTag(tag)
            )
        }
        assertEquals("no stored tag means the app follows the system", AppLanguage.SYSTEM, AppLanguage.forTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.forTags(emptyList()))
    }

    @Test
    fun theMostPreferredStoredTagDecides() {
        // LocaleManager returns the user's ordered list; the first entry is the one in effect.
        assertEquals(
            AppLanguage.ENGLISH,
            AppLanguage.forTags(listOf("en-US", "zh-CN"))
        )
        assertEquals(
            AppLanguage.SIMPLIFIED_CHINESE,
            AppLanguage.forTags(listOf("zh-CN", "en-US"))
        )
    }

    @Test
    fun eachOptionWritesTheTagTheSystemStores() {
        assertEquals("follow system clears the per-app locale", "", AppLanguage.SYSTEM.tag)
        assertEquals("zh-CN", AppLanguage.SIMPLIFIED_CHINESE.tag)
        assertEquals("en", AppLanguage.ENGLISH.tag)
    }

    @Test
    fun theRowIsSelectableFromAndroid13On() {
        assertFalse(AppLanguage.isSelectableOnSdk(26))
        assertFalse(AppLanguage.isSelectableOnSdk(32))
        assertTrue(AppLanguage.isSelectableOnSdk(33))
        assertTrue(AppLanguage.isSelectableOnSdk(35))
    }

    @Test
    fun everyOptionRoundTripsThroughItsOwnTag() {
        AppLanguage.entries.forEach { option ->
            assertEquals(
                "reading back the tag $option writes must select $option again",
                option,
                AppLanguage.forTags(listOf(option.tag))
            )
        }
    }
}
