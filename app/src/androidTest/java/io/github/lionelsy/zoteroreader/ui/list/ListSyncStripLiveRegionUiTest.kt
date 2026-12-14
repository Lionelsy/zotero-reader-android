package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The sync strip under the filter breadcrumb changes its sentence as the sync advances. Without a
 * live region TalkBack only announces it if the user swipes onto it again, so a blind user cannot
 * tell that a sync started, moved on or finished. The strip must be a polite live region: the
 * status is useful but must not interrupt whatever the user is reading.
 */
@RunWith(AndroidJUnit4::class)
class ListSyncStripLiveRegionUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun theSyncStripTextIsAPoliteLiveRegion() {
        val status = app.getString(R.string.sidebar_sync_copy_checking_updates)

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                ListSyncStrip(
                    state = ListSyncBannerState(
                        isRunning = true,
                        text = status,
                        fraction = 0.4f
                    )
                )
            }
        }

        composeRule
            .onNodeWithText(status)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
    }
}
