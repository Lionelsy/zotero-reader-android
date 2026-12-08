package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the list scroll reset (quality backlog `shell-1`): a list shown for
 * another filter or another search starts at the top; rotation, a fold and a layout swap do not
 * scroll.
 *
 * The rule itself is [ListScrollAnchor], tested in `ListScrollAnchorTest`. What is left to pin is
 * the wiring that feeds it, because two details decide whether the fix works at all:
 *
 *  - The filter/search a list was loaded for has to reach the pane *together* with its rows. If
 *    the key arrives first, the pane asks for the top while the previous rows are still shown:
 *    the previous list jumps to its top in full view, and only then do the new rows replace it.
 *    One `StateFlow` for both (`displayedList` / `displayedNoteList`) rules that out; two
 *    separately collected flows would not.
 *  - The scroll is a request (`requestScrollToItem`), not the suspending `scrollToItem`: the
 *    suspending call waits for the first layout of a list, and the notes list has none until the
 *    notes view is opened for the first time.
 *  - The anchors live at the root, with the hoisted `LazyListState`s, as plain `remember`: a
 *    recreated composition that shows the same list must not look like a filter change, or the
 *    restored scroll position would be thrown away.
 *
 * The persisted sort order is pinned here for the same JVM reason: `MainViewModel` takes the
 * `Application` and its Room/OneDrive dependencies, so a unit test cannot construct it and observe
 * that it starts from the preference and writes the pick back. The preference's own round trip is
 * a behavior test (`AppPreferencesSortOrderTest`); this class only pins that the ViewModel uses it
 * in both directions.
 *
 * The first-run Settings focus follows the same recreation rule: the request must wait until the
 * crash banner is known (it shifts the card indices) and be consumed once applied, so a screen
 * rebuilt for a language, dark-mode or font-size change keeps its scroll position instead of
 * jumping back to the card.
 */
class ListScrollResetContractTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    @Test
    fun eachListScrollsToTheTopOnlyWhenItsOwnKeyChanges() {
        val mainScreen = source("ui/MainScreen.kt")

        assertTrue(
            "the item list must reset through the shared keyed effect",
            mainScreen.contains(
                "ListScrollOnKeyChange(anchor = itemScrollAnchor, key = displayedList?.key, state = itemListState)"
            )
        )
        assertTrue(
            "the notes list must reset through the same effect, on its own key",
            mainScreen.contains(
                "ListScrollOnKeyChange(anchor = noteScrollAnchor, key = displayedNoteList?.key, state = noteListState)"
            )
        )
        val effect = mainScreen.substring(
            mainScreen.indexOf("private fun ListScrollOnKeyChange("),
            minOf(mainScreen.length, mainScreen.indexOf("private fun ListScrollOnKeyChange(") + 600)
        )
        assertTrue(
            "the effect must scroll only for a different list",
            effect.contains("if (key != null && anchor.accept(key)) state.requestScrollToItem(0)")
        )
        // Only a request: the suspending call waits for the first layout of a list, and the notes
        // list has none until the notes view is opened for the first time.
        assertEquals(
            "the item list must not be scrolled by anything else, least of all a suspending call",
            0,
            occurrences(mainScreen, "itemListState.scrollToItem(") +
                occurrences(mainScreen, "itemListState.animateScrollToItem(") +
                occurrences(mainScreen, "itemListState.requestScrollToItem(")
        )
        assertEquals(
            "the notes list must not be scrolled by anything else, least of all a suspending call",
            0,
            occurrences(mainScreen, "noteListState.scrollToItem(") +
                occurrences(mainScreen, "noteListState.animateScrollToItem(") +
                occurrences(mainScreen, "noteListState.requestScrollToItem(")
        )
    }

    @Test
    fun theSortOrderIsPartOfTheItemsKey_andOfNoOther() {
        val viewModel = source("ui/MainViewModel.kt")
        // Changing the sort order used to leave the list where it was, on an item that was now
        // somewhere else entirely. The order is part of what the list was loaded for.
        val displayedList = viewModel.substring(
            viewModel.indexOf("val displayedList: StateFlow<DisplayedList<ItemListRow>?>")
        )
        val combined = displayedList.substring(0, displayedList.indexOf(".flowOn("))
        assertTrue(
            "the rows must reach the pane together with the order they are shown in: the key " +
                "travels with the rows, so the order travels with both",
            combined.contains("DisplayedList(key.copy(sort = order), applyOrder(snapshot, order))")
        )
        val notes = viewModel.substring(
            viewModel.indexOf("val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?>")
        )
        val notesCombined = notes.substring(0, notes.indexOf(".flowOn("))
        assertFalse(
            "the notes list keeps its own order and carries no sort order in its key",
            notesCombined.contains("copy(sort")
        )
        // Picking the order that is already in force changes nothing: no second list, no scroll.
        // It is also written to the preference, so the next process starts in it.
        assertTrue(
            "a sort pick must update the shown order and persist it",
            viewModel.contains(
                "fun updateSortOrder(order: ItemSortOrder) {\n" +
                    "        _sortOrder.value = order\n" +
                    "        deps.prefs.itemSortOrder = order"
            )
        )
        assertTrue(
            "a new process must start in the order the user last picked, not in the default",
            viewModel.contains("private val _sortOrder = MutableStateFlow(deps.prefs.itemSortOrder)")
        )
    }

    @Test
    fun theAnchorsAreHoistedToTheRootAndDoNotSurviveRecreationAsAChange() {
        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "the item anchor must sit next to the hoisted list states",
            mainScreen.contains("val itemScrollAnchor = remember { ListScrollAnchor() }")
        )
        assertTrue(
            "the notes anchor must sit next to the hoisted list states",
            mainScreen.contains("val noteScrollAnchor = remember { ListScrollAnchor() }")
        )
        assertFalse(
            "an anchor is not a saved position: restoring one would make a recreated composition " +
                "see the first key as a change only when it is restored, which is the wrong question",
            mainScreen.contains("rememberSaveable { ListScrollAnchor() }")
        )
        val states = mainScreen.indexOf("val itemListState = rememberLazyListState()")
        val anchors = mainScreen.indexOf("val itemScrollAnchor = remember { ListScrollAnchor() }")
        assertTrue("the anchors must be created before the pane lambdas that use them", states in 0 until anchors)
    }

    @Test
    fun theFirstRunSettingsFocusWaitsForTheCrashReportAndIsConsumedOnce() {
        val settings = source("ui/settings/SettingsScreen.kt")
        assertTrue(
            "the crash report must be known before the banner-dependent indices are used",
            settings.contains("var crashReportLoaded by remember { mutableStateOf(false) }") &&
                settings.contains("crashReportLoaded = true")
        )
        val effect = blockBetween(
            settings,
            "    LaunchedEffect(initialFocus, lastCrashReport, crashReportLoaded) {",
            "    // Android 10+ Scoped Storage compliant read-only folder picker (SAF)."
        )
        assertTrue(
            "the focus request must not run before the crash report has loaded",
            effect.contains("if (!crashReportLoaded || initialFocus == SettingsFocus.NONE) return@LaunchedEffect")
        )
        assertTrue(
            "the applied request must be consumed, or a rebuilt screen would scroll and focus again",
            effect.contains("onSettingsFocusConsumed()")
        )

        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "the screen must reach the consuming action",
            mainScreen.contains("onSettingsFocusConsumed = viewModel::consumeSettingsFocus")
        )
        val viewModel = source("ui/MainViewModel.kt")
        val consume = viewModel.substring(
            viewModel.indexOf("    fun consumeSettingsFocus() {"),
            viewModel.indexOf("    fun launchConfigBackupAction(")
        )
        assertTrue(
            "consuming means clearing the request",
            consume.contains("_settingsFocus.value = SettingsFocus.NONE")
        )
    }

    @Test
    fun theKeyTravelsWithTheRowsInOneStateFlow() {
        val viewModel = source("ui/MainViewModel.kt")
        assertTrue(
            "the item rows and their filter/search must be one shared value",
            viewModel.contains("val displayedList: StateFlow<DisplayedList<ItemListRow>?>")
        )
        assertTrue(
            "the notes rows and their filter/search must be one shared value",
            viewModel.contains("val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?>")
        )
        // Null until the first list has arrived. A placeholder carrying some other key (the
        // filter at start-up) would look like a change to another list and scroll a restored
        // position to the top; a flow shared for the whole ViewModel would keep re-querying Room
        // while no pane shows the list.
        val displayedList = viewModel.substring(viewModel.indexOf("val displayedList: StateFlow<DisplayedList<ItemListRow>?>"))
        val listStateIn = displayedList.substring(0, displayedList.indexOf('\n', displayedList.indexOf(".stateIn(")))
        assertTrue(
            "the keyed list starts with no list, not with a placeholder key",
            listStateIn.contains("SharingStarted.WhileSubscribed(5_000)") && listStateIn.endsWith(", null)")
        )
        assertFalse(
            "nothing outside the list query may put a key back that was not loaded",
            viewModel.contains("DisplayedList(initialListKey") || viewModel.contains("SharingStarted.Eagerly, DisplayedList(")
        )
        val notes = viewModel.substring(viewModel.indexOf("val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?>"))
        val notesStateIn = notes.substring(0, notes.indexOf('\n', notes.indexOf(".stateIn(")))
        assertTrue(
            "the keyed notes list starts with no list, not with a placeholder key",
            notesStateIn.contains("SharingStarted.WhileSubscribed(5_000)") && notesStateIn.endsWith(", null)")
        )

        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "the pane must take the rows from the keyed value, so both come from one snapshot",
            mainScreen.contains("val displayedItems = displayedList?.rows.orEmpty()") &&
                mainScreen.contains("val displayedNotes = displayedNoteList?.rows.orEmpty()")
        )
        val effect = mainScreen.substring(
            mainScreen.indexOf("private fun ListScrollOnKeyChange("),
            minOf(mainScreen.length, mainScreen.indexOf("private fun ListScrollOnKeyChange(") + 400)
        )
        assertTrue(
            "no key is no list: it must not reach the anchor",
            effect.contains("key != null && anchor.accept(key)")
        )
        assertFalse(
            "collecting the rows a second time, separately from their key, reintroduces the gap",
            mainScreen.contains("viewModel.displayedItems.collectAsStateWithLifecycle()") ||
                mainScreen.contains("viewModel.displayedNotes.collectAsStateWithLifecycle()")
        )
    }
}
