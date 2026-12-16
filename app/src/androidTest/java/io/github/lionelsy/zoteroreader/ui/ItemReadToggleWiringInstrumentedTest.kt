package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The detail pane's read toggle must flip the row's current value in the database instead of
 * writing the opposite of the item snapshot the pane last rendered: a stale snapshot or two rapid
 * taps must not swallow a tap.
 */
@RunWith(AndroidJUnit4::class)
class ItemReadToggleWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private suspend fun awaitRow(
        dao: LibraryDao,
        key: String,
        predicate: (ItemEntity) -> Boolean
    ): ItemEntity {
        var result: ItemEntity? = null
        withTimeout(5_000L) {
            while (result == null) {
                val row = dao.getItemsByKeys(listOf(key)).singleOrNull()
                if (row != null && predicate(row)) {
                    result = row
                } else {
                    delay(10L)
                }
            }
        }
        return requireNotNull(result)
    }

    @Test
    fun rapidOrStaleTapsFlipTheStoredReadFlag() = runBlocking {
        val dao = app.database.libraryDao()
        val key = "K4READTOGGLE"
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = key,
                    itemType = "journalArticle",
                    title = "Read toggle wiring",
                    isRead = false,
                    lastReadAt = 0L
                )
            )
        )
        val viewModel = MainViewModel(app, app)
        try {
            viewModel.selectItem(key)
            val staleRendered = ItemEntity(
                key = key,
                itemType = "journalArticle",
                title = "Read toggle wiring",
                isRead = false,
                lastReadAt = 0L
            )

            // The rendered snapshot says unread, but the row is already read by another writer.
            dao.markItemRead(key, isRead = true, lastReadAt = 0L)
            viewModel.toggleItemReadStatus(staleRendered)
            val flipped = awaitRow(dao, key) { !it.isRead }
            assertFalse("a tap must flip the row's current value, not the stale snapshot", flipped.isRead)

            // Two rapid taps against the same rendered snapshot must flip twice, ending unread.
            dao.upsertItems(
                listOf(
                    ItemEntity(
                        key = key,
                        itemType = "journalArticle",
                        title = "Read toggle wiring",
                        isRead = false,
                        lastReadAt = 0L
                    )
                )
            )
            viewModel.toggleItemReadStatus(staleRendered)
            viewModel.toggleItemReadStatus(staleRendered)
            val afterTwo = awaitRow(dao, key) { !it.isRead && it.lastReadAt > 0L }
            assertFalse("two quick taps must not both write the same target value", afterTwo.isRead)
            assertTrue("the first flip recorded the read time", afterTwo.lastReadAt > 0L)
        } finally {
            viewModel.viewModelScope.cancel()
            dao.clearAllLibraryData()
        }
    }
}
