package io.github.lionelsy.zoteroreader.i18n

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * H-21: every name below was reported by lint's `UnusedResources` for the legacy
 * `values/strings.xml`, and none has a call site in `app/src`. `guide_step3_action` was the odd
 * one: only `OnboardingSmokeTest` read it, and it passed only because the card rendered a
 * different resource with the same Chinese text; the test now reads
 * `FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT`.
 *
 * The legacy files predate the per-area resources and are outside the frozen-value fixtures, so
 * this test is the guard against reintroducing dead entries in either language.
 */
class LegacyStringsCleanupTest {

    private val removed = listOf(
        "guide_step1_title",
        "guide_step1_desc",
        "guide_step2_title",
        "guide_step2_desc",
        "guide_step2_locked",
        "guide_step3_title",
        "guide_step3_desc",
        "guide_step3_action",
        "guide_step_done",
        "onboarding_continue",
        "onboarding_skip",
        "settings_client_id_help",
        "settings_privacy_policy_title"
    )

    private val files = listOf(
        "src/main/res/values/strings.xml",
        "src/main/res/values-en/strings.xml"
    )

    @Test
    fun legacyStringFilesDoNotDefineTheUnusedEntries() {
        files.forEach { path ->
            val file = File(path)
            assertTrue("missing resource file: ${file.absolutePath}", file.isFile)
            val text = file.readText()
            removed.forEach { name ->
                assertFalse(
                    "$path still defines $name; no production code reads it (lint UnusedResources)",
                    text.contains("name=\"$name\"")
                )
            }
        }
    }
}
