package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The ViewModel subscribes to the OneDrive cache notice source at startup, so a notice produced
 * without a reader open on screen still reaches [MainViewModel.currentSnackbar] and is consumed
 * after it has been queued.
 */
@RunWith(AndroidJUnit4::class)
class CacheNoticeWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class FakeOneDriveFiles(delegate: OneDriveFileService) :
        OneDriveFileService by delegate, CacheNoticeSource {

        private val _cacheNotices = MutableStateFlow<List<CacheNotice>>(emptyList())
        override val cacheNotices: StateFlow<List<CacheNotice>> = _cacheNotices.asStateFlow()
        val consumed = CopyOnWriteArrayList<Long>()

        fun post(notice: CacheNotice) {
            _cacheNotices.value = _cacheNotices.value + notice
        }

        override fun consumeNotice(id: Long) {
            consumed += id
            _cacheNotices.value = _cacheNotices.value.filterNot { it.id == id }
        }
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val oneDriveFiles: OneDriveFileService
    ) : AppDependencies by app

    private suspend fun awaitConsumed(fake: FakeOneDriveFiles, count: Int) {
        withTimeout(5_000L) {
            while (fake.consumed.size < count) delay(10L)
        }
    }

    @Test
    fun cacheNoticesReachTheSnackbarQueueAndAreConsumed() = runBlocking {
        val fake = FakeOneDriveFiles(app.oneDriveFiles)
        val viewModel = MainViewModel(Dependencies(app, fake), app)
        try {
            val mismatch = CacheNotice(
                id = 1L,
                attachmentKey = "KEY1",
                kind = CacheNoticeKind.MD5_MISMATCH_ACCEPTED
            )
            fake.post(mismatch)

            val strings = ResourceAppStrings(app.resources)
            val first = withTimeout(5_000L) {
                viewModel.currentSnackbar.filterNotNull().first {
                    it.snackbar.content ==
                        SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
                }
            }
            assertEquals(
                SnackbarContent.CacheNotice(CacheNoticeKind.MD5_MISMATCH_ACCEPTED),
                first.snackbar.content
            )
            assertEquals(
                app.getString(R.string.data_onedrive_file_notice_md5_mismatch_accepted),
                snackbarPresentation(first.snackbar, strings).message
            )
            awaitConsumed(fake, 1)
            assertEquals(listOf(1L), fake.consumed.toList())

            viewModel.onSnackbarShown(first.id)
            val stale = CacheNotice(
                id = 2L,
                attachmentKey = "KEY2",
                kind = CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY
            )
            fake.post(stale)

            val second = withTimeout(5_000L) {
                viewModel.currentSnackbar.filterNotNull().first {
                    it.snackbar.content ==
                        SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
                }
            }
            assertEquals(
                SnackbarContent.CacheNotice(CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY),
                second.snackbar.content
            )
            assertEquals(
                app.getString(R.string.data_onedrive_file_notice_opened_possibly_stale),
                snackbarPresentation(second.snackbar, strings).message
            )
            awaitConsumed(fake, 2)
            assertEquals(listOf(1L, 2L), fake.consumed.toList())
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
