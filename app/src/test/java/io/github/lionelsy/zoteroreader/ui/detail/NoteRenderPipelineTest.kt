package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** JVM tests for the render-key cache and the coordinator that discards stale async results. */
class NoteRenderPipelineTest {

    private val strings = ResourceFileAppStrings()

    private fun key(
        rawHtml: String = "<p>Hello</p>",
        dark: Boolean = false,
        compact: Boolean = false,
        paper: Boolean = false,
        language: String? = null,
        localeTag: String = "en-US",
        appStrings: io.github.lionelsy.zoteroreader.domain.AppStrings = strings
    ) = noteRenderKeyFor(
        rawHtml = rawHtml,
        isDarkTheme = dark,
        isCompactPreview = compact,
        usePaperBackground = paper,
        documentLanguage = language,
        systemLocale = Locale.forLanguageTag(localeTag),
        strings = appStrings
    )

    @Test
    fun renderKeyIncludesEveryInputThatChangesTheDocument() {
        val base = key()
        assertNotEquals(base, key(rawHtml = "<p>Other</p>"))
        assertNotEquals(base, key(dark = true))
        assertNotEquals(base, key(compact = true))
        assertNotEquals(base, key(paper = true))
        assertNotEquals(base, key(language = "en"))
        assertNotEquals(base, key(localeTag = "zh-CN"))
        assertNotEquals(base, key(appStrings = EnglishTestStrings()))
        assertEquals(base, key())
        assertEquals(
            "zh-CN",
            noteRenderKeyFor(
                rawHtml = "<p>x</p>",
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = false,
                systemLocale = Locale.SIMPLIFIED_CHINESE,
                strings = strings
            ).systemLocaleTag
        )
    }

    @Test
    fun cacheHitReturnsReadyWithoutBackgroundWork() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val renderKey = key()
        val rendered = renderNoteDocument(renderKey)
        cache.put(renderKey, rendered)

        val start = coordinator.begin(renderKey)
        assertTrue(start is Ready)
        val ready = start as Ready
        assertEquals(renderKey, ready.key)
        assertEquals(rendered, ready.html)
        assertEquals(renderKey, coordinator.activeKey)
    }

    @Test
    fun staleCommitIsRejectedAndNeverPollutesTheCache() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val firstKey = key(rawHtml = "<p>First</p>")
        val secondKey = key(rawHtml = "<p>Second</p>")

        val firstStart = coordinator.begin(firstKey)
        assertTrue(firstStart is Loading)
        val firstToken = (firstStart as Loading).token

        val secondStart = coordinator.begin(secondKey)
        assertTrue(secondStart is Loading)
        val secondToken = (secondStart as Loading).token
        assertTrue(secondToken > firstToken)

        assertFalse(coordinator.commit(firstToken, firstKey, "<html>first</html>"))
        assertNull(cache.get(firstKey))
        assertFalse(cache.get(secondKey) == "<html>first</html>")

        assertTrue(coordinator.commit(secondToken, secondKey, "<html>second</html>"))
        assertEquals("<html>second</html>", cache.get(secondKey))
        assertNull(cache.get(firstKey))
    }

    @Test
    fun lateResultForAnOlderTokenOfTheSameKeyIsDiscarded() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val renderKey = key()
        val first = coordinator.begin(renderKey) as Loading
        val second = coordinator.begin(renderKey) as Loading
        assertFalse(coordinator.commit(first.token, renderKey, "<html>old</html>"))
        assertTrue(coordinator.commit(second.token, renderKey, "<html>new</html>"))
        assertEquals("<html>new</html>", cache.get(renderKey))
    }

    @Test
    fun currentDocumentOnlyMatchesTheActiveKey() {
        val coordinator = NoteRenderCoordinator(NoteDocumentCache())
        val keyA = key(rawHtml = "<p>A</p>")
        val keyB = key(rawHtml = "<p>B</p>")
        val readyA = Ready(keyA, "<html>A</html>")
        assertEquals("<html>A</html>", coordinator.currentDocument(readyA, keyA))
        assertNull(coordinator.currentDocument(readyA, keyB))
        assertNull(coordinator.currentDocument(Loading(keyB, 1L), keyB))
        assertNull(coordinator.currentDocument(null, keyA))
    }

    @Test
    fun documentCacheEvictsTheLeastRecentlyUsedEntry() {
        val cache = NoteDocumentCache(maxEntries = 2)
        val first = key(rawHtml = "<p>1</p>")
        val second = key(rawHtml = "<p>2</p>")
        val third = key(rawHtml = "<p>3</p>")
        cache.put(first, "one")
        cache.put(second, "two")
        assertEquals("one", cache.get(first))
        cache.put(third, "three")
        assertNotNull(cache.get(first))
        assertNull(cache.get(second))
        assertNotNull(cache.get(third))
        assertEquals(2, cache.size)
    }

    @Test
    fun loadingPlaceholderCarriesCspAndThemeBackgroundButNoNoteBody() {
        val placeholder = buildNoteLoadingPlaceholderHtml(
            isDarkTheme = true,
            isCompactPreview = false,
            usePaperBackground = true
        )
        assertTrue(placeholder.contains("Content-Security-Policy"))
        assertTrue(placeholder.contains("default-src 'none'"))
        assertTrue(placeholder.contains("#27201B"))
        assertFalse(placeholder.contains("editorial-root"))
    }

    @Test
    fun loadingPlaceholderShowsEscapedLoadingTextAndKeepsCsp() {
        val placeholder = buildNoteLoadingPlaceholderHtml(
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            loadingText = "正在加载笔记… <script>"
        )
        assertTrue(placeholder.contains("Content-Security-Policy"))
        assertTrue(placeholder.contains("default-src 'none'"))
        assertTrue(placeholder.contains("正在加载笔记… &lt;script&gt;"))
        assertFalse(placeholder.contains("<script>"))
        assertTrue(placeholder.contains("#6A5C4E"))
        assertTrue(placeholder.contains("text-align:center"))
    }

    @Test
    fun noteDarkThemePrefersAnExplicitOverrideOverTheAppTheme() {
        assertTrue(resolveNoteDarkTheme(darkThemeOverride = true, appDarkTheme = false))
        assertTrue(resolveNoteDarkTheme(darkThemeOverride = true, appDarkTheme = true))
        assertFalse(resolveNoteDarkTheme(darkThemeOverride = false, appDarkTheme = true))
        assertFalse(resolveNoteDarkTheme(darkThemeOverride = false, appDarkTheme = false))
        assertTrue(resolveNoteDarkTheme(darkThemeOverride = null, appDarkTheme = true))
        assertFalse(resolveNoteDarkTheme(darkThemeOverride = null, appDarkTheme = false))
    }

    @Test
    fun switchingLocalDarkThemeGivesTheSameNoteADistinctRenderKey() {
        val lightKey = key(dark = resolveNoteDarkTheme(null, false))
        val darkKey = key(dark = resolveNoteDarkTheme(null, true))

        assertNotEquals("a theme switch must miss the old cached document", lightKey, darkKey)
        assertEquals(key(dark = false), lightKey)
        assertEquals(key(dark = true), darkKey)
        assertFalse(lightKey.isDarkTheme)
        assertTrue(darkKey.isDarkTheme)

        // An explicit override keeps the same key across app-theme switches and maps onto the
        // matching local-theme key.
        assertEquals(
            key(dark = resolveNoteDarkTheme(true, false)),
            key(dark = resolveNoteDarkTheme(true, true))
        )
        assertEquals(
            key(dark = resolveNoteDarkTheme(false, false)),
            key(dark = resolveNoteDarkTheme(false, true))
        )
        assertEquals(darkKey, key(dark = resolveNoteDarkTheme(true, false)))
        assertEquals(lightKey, key(dark = resolveNoteDarkTheme(false, true)))
    }
}
