package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The detail pane is a long scroll of sections (abstract, metadata, PDF, notes, annotations). Each
 * section title was plain text, so TalkBack's "navigate by heading" had nothing to find. Both the
 * inline and the stacked header layout render the title through [SectionTitleWithCount], so the
 * heading semantics live there and cover every section at once.
 */
@RunWith(AndroidJUnit4::class)
class DetailSectionHeadingUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aDetailSectionTitleIsAHeading() {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SectionTitleWithCount(title = "Notes", count = 3)
            }
        }

        composeRule
            .onNodeWithText("Notes")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }
}
