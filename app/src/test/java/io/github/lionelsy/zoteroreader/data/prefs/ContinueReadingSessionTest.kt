package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.ui.list.visibleAgainst
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the v1.3.0 continue-reading records stored in the ordinary preferences: codec and
 * validity rules, dismissal/visibility, clear-all deletion and the guarantee that writing them
 * never re-reads or re-emits the whole settings snapshot.
 */
class ContinueReadingSessionTest {

    private val strings = ResourceFileAppStrings()

    /** Counts every read so a write path that emitted a settings snapshot would be caught. */
    private class CountingGeneralStore(
        private val delegate: InMemoryGeneralPrefsStore = InMemoryGeneralPrefsStore()
    ) : GeneralPrefsStore {
        var reads = 0
            private set

        override fun getString(key: String): String? {
            reads++
            return delegate.getString(key)
        }

        override fun putString(key: String, value: String?) {
            delegate.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            reads++
            return delegate.getLong(key, defaultValue)
        }

        override fun putLong(key: String, value: Long) {
            delegate.putLong(key, value)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            reads++
            return delegate.getBoolean(key, defaultValue)
        }

        override fun putBoolean(key: String, value: Boolean) {
            delegate.putBoolean(key, value)
        }

        override fun removeKeys(vararg keys: String) {
            delegate.removeKeys(*keys)
        }
    }

    private fun session(
        itemKey: String = "ITEM1",
        attachmentKey: String = "ATT1",
        title: String = "A study of margins",
        pageIndex: Int = 12,
        totalPages: Int = 40,
        edition: ContinueReadingEdition = ContinueReadingEdition.BILINGUAL_DUAL,
        updatedAtEpochMillis: Long = 1_700_000_000_000L
    ) = ContinueReadingSession(
        itemKey = itemKey,
        attachmentKey = attachmentKey,
        title = title,
        pageIndex = pageIndex,
        totalPages = totalPages,
        edition = edition,
        updatedAtEpochMillis = updatedAtEpochMillis
    )

    @Test
    fun aValidSessionRoundTripsThroughGeneralPrefsWithoutEmittingASettingsSnapshot() {
        val store = CountingGeneralStore()
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        val record = session()
        val snapshotBefore = prefs.settingsFlow.value

        val readsBefore = store.reads
        prefs.writeContinueReadingSession(record)
        assertEquals(
            "writing the continue-reading record must not re-read the settings snapshot",
            readsBefore,
            store.reads
        )
        assertEquals(record, prefs.readContinueReadingSession())
        assertEquals(
            ContinueReadingSessionCodec.encodeSession(record),
            store.getString(AppPreferences.KEY_CONTINUE_READING_SESSION)
        )
        assertSame(snapshotBefore, prefs.settingsFlow.value)

        val dismissal = StoredContinueReadingDismissal(record.itemKey, record.updatedAtEpochMillis)
        val readsAfterSession = store.reads
        prefs.writeContinueReadingDismissal(dismissal)
        assertEquals(
            "writing the dismissal must not re-read the settings snapshot",
            readsAfterSession,
            store.reads
        )
        assertEquals(dismissal, prefs.readContinueReadingDismissal())
        assertEquals(
            ContinueReadingSessionCodec.encodeDismissal(dismissal),
            store.getString(AppPreferences.KEY_CONTINUE_READING_DISMISSAL)
        )
        assertSame(snapshotBefore, prefs.settingsFlow.value)
    }

    @Test
    fun incompleteOrOutOfRangeSessionsAreRejected() {
        val valid = session()
        assertTrue(valid.isValid())
        assertFalse(valid.copy(itemKey = "").isValid())
        assertFalse(valid.copy(itemKey = "  ").isValid())
        assertFalse(valid.copy(attachmentKey = "").isValid())
        assertFalse(valid.copy(attachmentKey = " ").isValid())
        assertFalse(valid.copy(title = "").isValid())
        assertFalse(valid.copy(title = " \n").isValid())
        assertFalse(valid.copy(updatedAtEpochMillis = 0L).isValid())
        assertFalse(valid.copy(updatedAtEpochMillis = -1L).isValid())
        assertFalse(valid.copy(pageIndex = -1).isValid())
        assertFalse(valid.copy(totalPages = -1).isValid())
        assertFalse(valid.copy(pageIndex = 40, totalPages = 40).isValid())
        assertFalse(valid.copy(pageIndex = 41, totalPages = 40).isValid())

        val dismissal = StoredContinueReadingDismissal("ITEM1", 1_700_000_000_000L)
        assertTrue(dismissal.isValid())
        assertFalse(dismissal.copy(itemKey = "").isValid())
        assertFalse(dismissal.copy(itemKey = "  ").isValid())
        assertFalse(dismissal.copy(lastReadAtEpochMillis = 0L).isValid())
        assertFalse(dismissal.copy(lastReadAtEpochMillis = -5L).isValid())
    }

    @Test
    fun zeroTotalPagesStaysValidUntilTheReaderReportsOne() {
        val unknownPages = session(totalPages = 0, pageIndex = 0)
        assertTrue(unknownPages.isValid())
        assertTrue(unknownPages.copy(pageIndex = 12).isValid())

        val knownPages = session(totalPages = 5, pageIndex = 4)
        assertTrue(knownPages.isValid())
        assertFalse(knownPages.copy(pageIndex = 5).isValid())
    }

    @Test
    fun aDismissedRecordStaysHiddenUntilANewerReadingRecordArrives() {
        val t1 = 1_700_000_000_000L
        val first = session(updatedAtEpochMillis = t1)
        assertTrue(first.visibleAgainst(dismissal = null, editionLabel = "双语对照"))

        val dismissal = StoredContinueReadingDismissal(first.itemKey, t1)
        assertFalse(first.visibleAgainst(dismissal, editionLabel = "双语对照"))

        val later = first.copy(pageIndex = 13, updatedAtEpochMillis = t1 + 60_000L)
        assertTrue(later.visibleAgainst(dismissal, editionLabel = null))

        val otherItem = first.copy(itemKey = "ITEM2", updatedAtEpochMillis = t1)
        assertTrue(otherItem.visibleAgainst(dismissal, editionLabel = null))
    }

    @Test
    fun clearingAllSecretsRemovesTheStoredSessionAndDismissal() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false
        val record = session()
        prefs.writeContinueReadingSession(record)
        prefs.writeContinueReadingDismissal(
            StoredContinueReadingDismissal(record.itemKey, record.updatedAtEpochMillis)
        )

        prefs.clearAllSecrets()

        assertNull(prefs.readContinueReadingSession())
        assertNull(prefs.readContinueReadingDismissal())
        assertNull(store.getString(AppPreferences.KEY_CONTINUE_READING_SESSION))
        assertNull(store.getString(AppPreferences.KEY_CONTINUE_READING_DISMISSAL))
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.settingsFlow.value.pdfPaperTint)
        assertTrue(prefs.settingsFlow.value.pdfKeepScreenOn)
        assertFalse(prefs.settingsFlow.value.pdfSmartFitEnabled)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)
    }

    @Test
    fun invalidStoredValuesDecodeAsNoRecord() {
        assertNull(ContinueReadingSessionCodec.decodeSession(null))
        assertNull(ContinueReadingSessionCodec.decodeSession(""))
        assertNull(ContinueReadingSessionCodec.decodeSession("   "))
        assertNull(ContinueReadingSessionCodec.decodeSession("not json"))
        assertNull(ContinueReadingSessionCodec.decodeSession("{"))
        assertNull(
            "a record missing required fields is not a session",
            ContinueReadingSessionCodec.decodeSession(
                """{"itemKey":"ITEM1","attachmentKey":"ATT1","title":"A","pageIndex":0,"totalPages":1}"""
            )
        )
        assertNull(
            "a page at or past the total page count is not a session",
            ContinueReadingSessionCodec.decodeSession(
                """{"itemKey":"ITEM1","attachmentKey":"ATT1","title":"A","pageIndex":3,"totalPages":3,"updatedAtEpochMillis":1700000000000}"""
            )
        )
        assertNull(
            "an unknown edition name is not a session",
            ContinueReadingSessionCodec.decodeSession(
                """{"itemKey":"ITEM1","attachmentKey":"ATT1","title":"A","pageIndex":0,"totalPages":3,"edition":"TWO_PAGE","updatedAtEpochMillis":1700000000000}"""
            )
        )
        assertEquals(
            session(),
            ContinueReadingSessionCodec.decodeSession(
                ContinueReadingSessionCodec.encodeSession(session())
            )
        )

        assertNull(ContinueReadingSessionCodec.decodeDismissal(null))
        assertNull(ContinueReadingSessionCodec.decodeDismissal("not json"))
        assertNull(
            ContinueReadingSessionCodec.decodeDismissal("""{"itemKey":"ITEM1"}""")
        )
        assertNull(
            ContinueReadingSessionCodec.decodeDismissal(
                """{"itemKey":"","lastReadAtEpochMillis":1700000000000}"""
            )
        )
        assertNull(
            ContinueReadingSessionCodec.decodeDismissal(
                """{"itemKey":"ITEM1","lastReadAtEpochMillis":0}"""
            )
        )

        val store = InMemoryGeneralPrefsStore()
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        store.putString(AppPreferences.KEY_CONTINUE_READING_SESSION, """{"itemKey":"ITEM1"}""")
        store.putString(AppPreferences.KEY_CONTINUE_READING_DISMISSAL, "garbage")
        assertNull(prefs.readContinueReadingSession())
        assertNull(prefs.readContinueReadingDismissal())
    }
}
