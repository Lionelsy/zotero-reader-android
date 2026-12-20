package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * The download of a PDF outlives the intent to open it. These tests drive the production
 * [PdfFileTaskCoordinator] with a recording host whose resolves are released one by one, so every
 * ordering of taps, cancels and finishes can be pinned:
 *
 * - opening another PDF never cancels a download, and a download that finishes late never
 *   replaces the PDF being read;
 * - several PDFs download at once; only the newest open intent publishes when its file arrives;
 * - tapping a PDF that is still downloading rebinds that download instead of restarting it, and
 *   an annotation's "定位" moves where it lands, before the file is there or while the reader is
 *   being opened;
 * - only an explicit cancel stops a download, and it stops exactly that one;
 * - an in-reader switch adopts the download an earlier open started, and takes OneDrive's copy
 *   where an open would have asked about the local one; closing the reader or an account switch
 *   leaves the choice to the intent, never to the transfer;
 * - a failure nobody is waiting for is settled on its card, not in a dialog over another PDF;
 * - a result that was stopped or replaced on purpose, or that outlived a wipe, says nothing.
 *
 * The host mirrors the production one where it matters: the clear epoch is a counter a task
 * captures when it starts and the host checks again between its IO hops.
 */
class PdfFileTaskCoordinatorTest {

    private val mismatch = LocalMirrorCopyMismatchException(ResourceFileAppStrings())

    private val rigs = mutableListOf<Rig>()

    @After
    fun tearDown() {
        rigs.forEach { it.scope.cancel() }
    }

    private fun attachment(key: String, lastReadPage: Int = 0): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM",
        filename = "$key.pdf",
        contentType = "application/pdf",
        lastReadPage = lastReadPage
    )

    private fun openIntent(key: String, initialPage: Int? = null): PdfOpenIntent {
        val attachment = attachment(key)
        return PdfOpenIntent(
            item = ItemEntity(key = "ITEM", itemType = "journalArticle", title = "Paper"),
            attachment = attachment,
            allPdfAttachments = listOf(attachment),
            initialPage = initialPage
        )
    }

    private class Harness(private val reader: () -> ReaderRequestCoordinator) : PdfFileTaskHost {
        val events = mutableListOf<String>()
        private val gates = HashMap<String, MutableList<CompletableDeferred<Result<File>>>>()

        /** Files that are already there: the resolve answers at once, no download. */
        val instant = HashMap<String, Result<File>>()

        /** Verified cached copies, which a switch takes without asking [resolve]. */
        val cached = HashMap<String, File>()
        val resolveCount = HashMap<String, Int>()
        var session: PdfDocumentSession? = null
        var switchOverlay: PdfSwitchProgress? = null
        var overlayClears = 0
        val prompts = mutableListOf<String>()
        val failureMessages = mutableListOf<String>()
        val customReports = mutableListOf<String>()
        val switchFailures = mutableListOf<String>()
        val detached = mutableListOf<Pair<String, Result<File>>>()
        val cancelledTasks = mutableListOf<Pair<String, Job?>>()
        val committedSwitches = mutableListOf<Pair<String, Int>>()
        val refreshed = mutableListOf<String>()

        /** The clear generation: a task from before an advance has nothing left to say. */
        var epoch = 0L

        fun advanceEpoch() {
            epoch++
        }

        /** Runs inside [publishOpen], i.e. while the task is between its IO hops. */
        var whilePublishing: (() -> Unit)? = null

        /** A new unresolved answer for [key], for a resolver the test holds itself. */
        fun gate(key: String): CompletableDeferred<Result<File>> =
            CompletableDeferred<Result<File>>().also { gates.getOrPut(key) { mutableListOf() }.add(it) }

        /** Answers the [position]-th answer asked for [key] (the oldest one by default). */
        fun answer(key: String, result: Result<File>, position: Int = 0) {
            val waiting = gates[key]
            assertNotNull("no resolve is waiting for $key", waiting)
            assertTrue("every resolve of $key was already answered", waiting!!.size > position)
            waiting.removeAt(position).complete(result)
        }

        fun succeed(key: String) {
            answer(key, Result.success(File("/cache/$key.pdf")))
        }

        fun fail(key: String, error: Throwable) {
            answer(key, Result.failure(error))
        }

        override suspend fun resolve(
            attachment: AttachmentEntity,
            entry: AttachmentResolutionEntry
        ): Result<File> {
            resolveCount[attachment.key] = (resolveCount[attachment.key] ?: 0) + 1
            events += "resolve:${attachment.key}:${entry.name}"
            instant[attachment.key]?.let { return it }
            val gate = CompletableDeferred<Result<File>>()
            gates.getOrPut(attachment.key) { mutableListOf() }.add(gate)
            return try {
                gate.await()
            } finally {
                // A resolve that was cancelled takes its unanswered gate with it.
                gates[attachment.key]?.remove(gate)
            }
        }

        override fun currentEpoch(): Long = epoch

        override fun isStaleEpoch(startedEpoch: Long): Boolean = startedEpoch != epoch

        override suspend fun publishOpen(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            startedEpoch: Long,
            file: File,
            landingPage: () -> Int?
        ): Boolean {
            events += "publishOpen:${intent.attachment.key}"
            whilePublishing?.invoke()
            whilePublishing = null
            // What the production flow checks once its row reads are over.
            if (isStaleEpoch(startedEpoch) || !reader().isCurrent(request)) return false
            session = PdfDocumentSession(
                itemKey = intent.item.key,
                itemTitle = intent.item.title,
                activeAttachment = intent.attachment,
                filePath = file.path,
                initialPage = landingPage() ?: 0
            )
            return true
        }

        override fun reportOpenFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            error: Throwable,
            landingPage: Int?
        ) {
            events += "reportOpenFailure:${intent.attachment.key}"
            val custom = intent.reportFailure
            if (custom != null) {
                custom(error)
            } else if (error is LocalMirrorCopyMismatchException && intent.surfaceLocalCopyMismatch) {
                prompts += "${intent.attachment.key}:$landingPage"
            } else {
                failureMessages += "${intent.attachment.key}:${intent.surfaceLocalCopyMismatch}:${error.javaClass.simpleName}"
            }
        }

        override suspend fun latestAttachment(attachment: AttachmentEntity): AttachmentEntity = attachment

        override suspend fun reusableCachedFile(attachment: AttachmentEntity): File? = cached[attachment.key]

        override suspend fun commitSwitch(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent,
            startedEpoch: Long,
            file: File
        ): Boolean {
            val source = intent.sourceSession
            val live = session
            if (isStaleEpoch(startedEpoch) || !reader().isCurrent(request) || live == null) return false
            if (live.activeAttachment.key != source.activeAttachment.key) return false
            events += "commitSwitch:${intent.target.key}:${intent.targetPageIndex}"
            overlayClears++
            switchOverlay = null
            session = switchedPdfSession(
                latestSession = live,
                targetAttachment = intent.target,
                filePath = file.path,
                alternateAttachments = source.alternateAttachments + source.activeAttachment,
                pagePlan = intent.pagePlan
            )
            committedSwitches += intent.target.key to intent.targetPageIndex
            return true
        }

        override fun publishSwitchProgress(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent
        ) {
            if (!reader().publishProgress(request, intent.target.key)) return
            events += "switchProgress:${intent.target.key}"
            switchOverlay = PdfSwitchProgress(
                targetAttachment = intent.target,
                targetPageIndex = intent.targetPageIndex
            )
        }

        override fun clearSwitchProgress(request: ReaderRequestCoordinator.Request) {
            // Only the request that owns the overlay clears it, as in the production host.
            if (!reader().clearProgress(request)) return
            overlayClears++
            switchOverlay = null
        }

        override fun reportSwitchFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent,
            error: Throwable
        ) {
            events += "reportSwitchFailure:${intent.target.key}"
            switchFailures += "${intent.target.key}:${error.javaClass.simpleName}"
        }

        override fun onDetachedResult(attachmentKey: String, result: Result<File>) {
            events += "detached:${attachmentKey}:${if (result.isSuccess) "ok" else result.exceptionOrNull()?.javaClass?.simpleName}"
            detached += attachmentKey to result
            refreshed += attachmentKey
        }

        override fun cancelTask(job: Job?, attachmentKey: String) {
            events += "cancelTask:$attachmentKey"
            job?.cancel()
            cancelledTasks += attachmentKey to job
        }
    }

    private class Rig {
        val reader = ReaderRequestCoordinator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val taskJobs = HashMap<String, Job>()
        var newIntents = 0
        val host = Harness { reader }
        val coordinator = PdfFileTaskCoordinator(
            readerCoordinator = reader,
            host = host,
            clearEpoch = { host.currentEpoch() },
            isStaleEpoch = { host.isStaleEpoch(it) },
            launch = { _, _, block -> scope.launch { block() } },
            taskJobs = taskJobs,
            onNewIntent = { newIntents++ }
        )
    }

    private fun rig(): Rig = Rig().also(rigs::add)

    private fun Rig.sessionOn(key: String): PdfDocumentSession = PdfDocumentSession(
        itemKey = "ITEM",
        itemTitle = "Paper",
        activeAttachment = attachment(key),
        filePath = "/cache/$key.pdf"
    )

    private fun Rig.switchTo(sourceKey: String, targetKey: String, page: Int): PdfSwitchIntent =
        PdfSwitchIntent(
            target = attachment(targetKey),
            targetPageIndex = page,
            sourceSession = host.session ?: sessionOn(sourceKey),
            pagePlan = planPdfAttachmentSwitch(attachment(sourceKey), page)
        )

    private fun Rig.resolvesOf(key: String): List<String> =
        host.events.filter { it.startsWith("resolve:$key") }

    @Test
    fun openingACachedPdfWhileAnotherDownloadsLeavesThatDownloadRunningAndNeverStealsTheReader() = runBlocking {
        val rig = rig()
        rig.host.instant["BBBB2222"] = Result.success(File("/cache/BBBB2222.pdf"))
        assertEquals(PdfOpenRequest.STARTED, rig.coordinator.requestOpen(openIntent("AAAA1111")))
        val downloadA = rig.taskJobs.getValue("AAAA1111")
        assertEquals(1, rig.host.resolveCount["AAAA1111"])

        assertEquals(PdfOpenRequest.STARTED, rig.coordinator.requestOpen(openIntent("BBBB2222")))
        assertEquals("BBBB2222", rig.host.session?.activeAttachment?.key)
        assertNull("a published open is over: the next tap on it is a real open", rig.reader.currentRequest())

        assertTrue("opening another PDF must not cancel the download in flight", downloadA.isActive)
        assertTrue(rig.host.cancelledTasks.isEmpty())
        assertEquals(setOf("AAAA1111"), rig.coordinator.liveTaskKeys)

        rig.host.succeed("AAAA1111")
        assertEquals(
            "a download that finishes late must not replace the PDF being read",
            "BBBB2222",
            rig.host.session?.activeAttachment?.key
        )
        assertEquals(1, rig.host.events.count { it.startsWith("publishOpen:") })
        assertEquals(
            "the late download only refreshes the offline state",
            listOf("AAAA1111"),
            rig.host.refreshed
        )
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
        assertTrue(rig.host.prompts.isEmpty())
        assertTrue(rig.host.failureMessages.isEmpty())

        assertEquals(
            "the PDF that was opened before can be opened again",
            PdfOpenRequest.STARTED,
            rig.coordinator.requestOpen(openIntent("BBBB2222"))
        )
        assertEquals(2, rig.host.resolveCount["BBBB2222"])
    }

    @Test
    fun severalPdfsDownloadAtOnceAndOnlyTheNewestOpenIntentPublishes() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.coordinator.requestOpen(openIntent("BBBB2222"))
        rig.coordinator.requestOpen(openIntent("CCCC3333"))

        assertEquals(
            "three PDFs download at the same time",
            setOf("AAAA1111", "BBBB2222", "CCCC3333"),
            rig.coordinator.liveTaskKeys
        )
        assertTrue(rig.taskJobs.values.all { it.isActive })
        assertTrue(rig.host.cancelledTasks.isEmpty())

        rig.host.succeed("BBBB2222")
        rig.host.succeed("AAAA1111")
        assertNull("an older intent never publishes over the newest one", rig.host.session)
        assertEquals(setOf("AAAA1111", "BBBB2222"), rig.host.detached.map { it.first }.toSet())

        rig.host.succeed("CCCC3333")
        assertEquals("CCCC3333", rig.host.session?.activeAttachment?.key)
        assertEquals(listOf("publishOpen:CCCC3333"), rig.host.events.filter { it.startsWith("publishOpen:") })
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
        assertNull("the published open ended its own intent and only its own", rig.reader.currentRequest())
    }

    @Test
    fun aTapOnADownloadingPdfThatLostTheIntentRebindsItWithoutRestarting() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        val downloadA = rig.taskJobs.getValue("AAAA1111")
        rig.coordinator.requestOpen(openIntent("CCCC3333"))

        assertEquals(
            "the annotation's \"定位\" moves the intent back to the running download",
            PdfOpenRequest.REBOUND,
            rig.coordinator.requestOpen(openIntent("AAAA1111", initialPage = 12))
        )
        assertSame("the download itself is not restarted", downloadA, rig.taskJobs.getValue("AAAA1111"))
        assertTrue(downloadA.isActive)
        assertEquals(1, rig.host.resolveCount["AAAA1111"])
        assertTrue("CCCC3333" in rig.coordinator.liveTaskKeys)

        assertEquals(
            "a plain repeat tap on the PDF that already has the intent adds nothing",
            PdfOpenRequest.REFINED,
            rig.coordinator.requestOpen(openIntent("AAAA1111"))
        )
        assertEquals(
            "another \"定位\" on the PDF that already has the intent moves the page again",
            PdfOpenRequest.REFINED,
            rig.coordinator.requestOpen(openIntent("AAAA1111", initialPage = 30))
        )
        assertEquals("starting A, starting C and rebinding A are three intents", 3, rig.newIntents)

        rig.host.succeed("CCCC3333")
        assertNull(rig.host.session)
        rig.host.succeed("AAAA1111")
        assertEquals("AAAA1111", rig.host.session?.activeAttachment?.key)
        assertEquals(
            "the reader lands on the last page the annotation named, a plain tap did not undo it",
            30,
            rig.host.session?.initialPage
        )
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun aLocateThatLandsWhileTheReaderIsBeingOpenedMovesThePage() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))

        // The file is in, and the open is between its IO hops when the annotation is tapped.
        rig.host.whilePublishing = {
            assertEquals(
                PdfOpenRequest.REFINED,
                rig.coordinator.requestOpen(openIntent("AAAA1111", initialPage = 12))
            )
        }
        rig.host.succeed("AAAA1111")

        assertEquals("AAAA1111", rig.host.session?.activeAttachment?.key)
        assertEquals("the reader lands on the page named while it was being opened", 12, rig.host.session?.initialPage)
        assertEquals("one open was published, not two", 1, rig.host.events.count { it.startsWith("publishOpen:") })
    }

    @Test
    fun cancellingOneDownloadStopsOnlyThatOne() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.coordinator.requestOpen(openIntent("BBBB2222"))
        rig.coordinator.requestOpen(openIntent("CCCC3333"))
        val downloadB = rig.taskJobs.getValue("BBBB2222")
        val intentC = rig.reader.currentRequest()

        assertTrue(rig.coordinator.cancel("BBBB2222"))

        assertFalse(downloadB.isActive)
        assertEquals(listOf("BBBB2222"), rig.host.cancelledTasks.map { it.first })
        assertSame(downloadB, rig.host.cancelledTasks.single().second)
        assertTrue(rig.taskJobs.getValue("AAAA1111").isActive)
        assertTrue(rig.taskJobs.getValue("CCCC3333").isActive)
        assertEquals(setOf("AAAA1111", "CCCC3333"), rig.coordinator.liveTaskKeys)
        assertNull(
            "the cancelled PDF has no intent in flight: the next tap is a real open",
            rig.reader.inFlightFor("BBBB2222")
        )
        assertSame("cancelling B must not end the intent waiting for C", intentC, rig.reader.currentRequest())

        assertEquals(
            "a tap right after the cancel starts a fresh download",
            PdfOpenRequest.STARTED,
            rig.coordinator.requestOpen(openIntent("BBBB2222"))
        )
        assertEquals(2, rig.host.resolveCount["BBBB2222"])

        rig.host.succeed("AAAA1111")
        rig.host.succeed("CCCC3333")
        rig.host.succeed("BBBB2222")
        assertEquals("BBBB2222", rig.host.session?.activeAttachment?.key)
        assertTrue("a cancelled task reports nothing", rig.host.failureMessages.isEmpty())
    }

    @Test
    fun aStoppedTaskThatFinishesLateNeitherDeliversNorEndsTheRequestThatReplacedIt() = runBlocking {
        val rig = rig()
        val late = CompletableDeferred<Result<File>>()
        val stubborn: PdfFileResolver = { _, _ ->
            // A blocking read that outlives the cancel of its own coroutine.
            withContext(NonCancellable) { late.await() }
        }
        rig.coordinator.requestOpenWith(openIntent("AAAA1111"), stubborn)

        // The user answers the copy-mismatch dialog about this PDF again: the first download is
        // replaced, and the answer is a download of its own that is still on its way.
        val answer: PdfFileResolver = { attachment, _ -> rig.host.gate(attachment.key).await() }
        rig.coordinator.requestOpenWith(openIntent("AAAA1111", initialPage = 9), answer)
        val waiting = rig.reader.currentRequest()
        assertNotNull("the answer's open is the intent in flight", waiting)

        late.complete(Result.success(File("/cache/late.pdf")))

        assertNull("the replaced download's file opens nothing", rig.host.session)
        assertTrue("and refreshes nothing either", rig.host.refreshed.isEmpty())
        assertTrue(rig.host.events.none { it.startsWith("publishOpen:") || it.startsWith("detached:") })
        assertSame("nor does it end the request that replaced it", waiting, rig.reader.currentRequest())
        assertEquals(setOf("AAAA1111"), rig.coordinator.liveTaskKeys)

        rig.host.succeed("AAAA1111")
        assertEquals("AAAA1111", rig.host.session?.activeAttachment?.key)
        assertEquals("the answer's open lands where the answer said", 9, rig.host.session?.initialPage)
    }

    @Test
    fun aStoppedOpenResultPublishesAndReportsNothing() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))

        // The transfer was stopped from outside the task (a cache wipe), and says so as a result.
        rig.host.fail("AAAA1111", DownloadCancelledException("AAAA1111"))

        assertNull("a stopped download opens nothing", rig.host.session)
        assertTrue("and says nothing on the snackbar", rig.host.failureMessages.isEmpty())
        assertTrue("nor in a dialog", rig.host.prompts.isEmpty())
        assertTrue("the intent consumed it: there is nothing left to settle", rig.host.refreshed.isEmpty())
        assertNull("the stopped open is over", rig.reader.currentRequest())
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun closingTheReaderWithdrawsTheIntentButLetsTheDownloadFinish() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.host.instant["BBBB2222"] = Result.success(File("/cache/BBBB2222.pdf"))
        rig.coordinator.requestOpen(openIntent("BBBB2222"))
        assertEquals("BBBB2222", rig.host.session?.activeAttachment?.key)
        rig.coordinator.requestOpen(openIntent("CCCC3333"))

        // "关闭阅读器": the intent goes, the download of CCCC3333 keeps running.
        rig.coordinator.withdrawAll()
        rig.host.session = null
        assertTrue(rig.taskJobs.getValue("CCCC3333").isActive)
        assertTrue(rig.host.cancelledTasks.isEmpty())

        assertEquals(
            "tapping the PDF that is still downloading rebinds it",
            PdfOpenRequest.REBOUND,
            rig.coordinator.requestOpen(openIntent("CCCC3333", initialPage = 4))
        )
        rig.host.succeed("CCCC3333")
        assertEquals("CCCC3333", rig.host.session?.activeAttachment?.key)
        assertEquals(4, rig.host.session?.initialPage)

        // Closing again while the last download runs: it settles as a cached copy.
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.coordinator.withdrawAll()
        rig.host.succeed("AAAA1111")
        assertEquals(
            "the reader was closed: the finished download must not reopen it",
            "CCCC3333",
            rig.host.session?.activeAttachment?.key
        )
        assertEquals(listOf("AAAA1111"), rig.host.refreshed)
    }

    @Test
    fun aSwitchAdoptsTheDownloadAnEarlierOpenStarted() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertEquals("XXXX1111", rig.host.session?.activeAttachment?.key)
        rig.coordinator.requestOpen(openIntent("YYYY2222"))
        assertEquals(1, rig.host.resolveCount["YYYY2222"])

        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 3)))
        assertEquals(
            "the switch uses the download already running; nothing is resolved again",
            1,
            rig.host.resolveCount["YYYY2222"]
        )
        assertEquals(
            "the overlay names the target at once",
            "YYYY2222",
            rig.host.switchOverlay?.targetAttachment?.key
        )
        assertEquals(3, rig.host.switchOverlay?.targetPageIndex)

        rig.host.succeed("YYYY2222")
        assertEquals(listOf("YYYY2222" to 3), rig.host.committedSwitches)
        assertEquals("YYYY2222", rig.host.session?.activeAttachment?.key)
        assertEquals(3, rig.host.session?.initialPage)
        assertNull("the overlay goes with the committed switch", rig.host.switchOverlay)
        assertTrue(
            "an adopted download is published as the switch, never as a fresh open",
            rig.host.events.none { it.startsWith("publishOpen:YYYY2222") }
        )
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun aSwitchToAFileAlreadyInCacheCommitsWithoutDownloadingOrAnOverlay() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        rig.host.cached["YYYY2222"] = File("/cache/YYYY2222.pdf")

        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 2)))

        assertNull("the verified cache answers: no download", rig.host.resolveCount["YYYY2222"])
        assertNull("nothing to wait for: no overlay", rig.host.switchOverlay)
        assertEquals(listOf("YYYY2222" to 2), rig.host.committedSwitches)
        assertEquals("/cache/YYYY2222.pdf", rig.host.session?.filePath)
        assertEquals(2, rig.host.session?.initialPage)
    }

    @Test
    fun aSwitchTakesOneDrivesCopyWhenTheLocalOneContradictsTheChecksum() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        rig.coordinator.requestOpen(openIntent("YYYY2222"))
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 5)))
        assertNotNull(rig.host.switchOverlay)

        // The download asks the question a reader open would ask.
        rig.host.fail("YYYY2222", mismatch)

        assertEquals(
            "the switch does not ask: the same file is fetched once more the switch's way",
            listOf("resolve:YYYY2222:PRIMARY_READER_OPEN", "resolve:YYYY2222:IN_READER_SWITCH"),
            rig.resolvesOf("YYYY2222")
        )
        assertNotNull("the overlay stays up for the second attempt", rig.host.switchOverlay)
        assertTrue("no dialog over the PDF being read", rig.host.prompts.isEmpty())

        rig.host.succeed("YYYY2222")
        assertEquals(listOf("YYYY2222" to 5), rig.host.committedSwitches)
        assertTrue(rig.host.switchFailures.isEmpty())
    }

    @Test
    fun aSwitchWhoseSecondAttemptFailsReportsThatFailure() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))
        assertEquals(
            "a switch's own download gets its file the way an open does too, so a later tap from the card can ask",
            listOf("resolve:YYYY2222:PRIMARY_READER_OPEN"),
            rig.resolvesOf("YYYY2222")
        )

        rig.host.fail("YYYY2222", mismatch)
        rig.host.fail("YYYY2222", IOException("offline"))

        assertEquals(listOf("YYYY2222:IOException"), rig.host.switchFailures)
        assertNull(rig.host.switchOverlay)
        assertEquals("XXXX1111", rig.host.session?.activeAttachment?.key)
    }

    @Test
    fun aSwitchsDownloadAskedForFromTheCardOnceTheReaderClosedGetsTheChecksumQuestion() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 3)))

        // "关闭阅读器", then the user taps that same PDF on its card.
        rig.coordinator.withdrawAll()
        rig.host.session = null
        rig.host.switchOverlay = null
        assertEquals(PdfOpenRequest.REBOUND, rig.coordinator.requestOpen(openIntent("YYYY2222")))

        rig.host.fail("YYYY2222", mismatch)

        assertEquals(
            "a tap on the card is a reader open: the question is asked, not passed over",
            listOf("YYYY2222:null"),
            rig.host.prompts
        )
        assertTrue("nothing is committed into a closed reader", rig.host.committedSwitches.isEmpty())
        assertTrue(rig.host.switchFailures.isEmpty())
    }

    @Test
    fun aSwitchsPageIsNotWhereAPlainOpenLands() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 3)))

        rig.coordinator.withdrawAll()
        rig.host.session = null
        rig.host.switchOverlay = null
        assertEquals(PdfOpenRequest.REBOUND, rig.coordinator.requestOpen(openIntent("YYYY2222")))
        rig.host.succeed("YYYY2222")

        assertEquals("YYYY2222", rig.host.session?.activeAttachment?.key)
        assertEquals(
            "the page was the switch's; the plain open lands where the reader decides",
            0,
            rig.host.session?.initialPage
        )
        assertTrue(rig.host.committedSwitches.isEmpty())
    }

    @Test
    fun aSwitchRequestedWhileTheOpenIsPublishingStillCommitsTheSwitch() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        rig.coordinator.requestOpen(openIntent("YYYY2222"))

        // The reader is showing X and the user picks Y from the picker while Y's own open is
        // between its last IO hop and the session write.
        rig.host.whilePublishing = {
            rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 7))
        }
        rig.host.succeed("YYYY2222")

        assertEquals(
            "the file goes to the switch that took over, not to a fresh open",
            listOf("YYYY2222" to 7),
            rig.host.committedSwitches
        )
        assertEquals("YYYY2222", rig.host.session?.activeAttachment?.key)
        assertEquals(7, rig.host.session?.initialPage)
        assertTrue(rig.host.switchOverlay == null)
    }

    @Test
    fun closingTheReaderMidSwitchKeepsTheDownloadAndSettlesItQuietly() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))
        assertNotNull(rig.host.switchOverlay)
        assertEquals(1, rig.host.resolveCount["YYYY2222"])

        rig.coordinator.withdrawAll()
        rig.host.session = null
        rig.host.switchOverlay = null
        assertTrue("closing the reader must not cancel the switch's download", rig.taskJobs.getValue("YYYY2222").isActive)

        rig.host.succeed("YYYY2222")
        assertTrue("nothing may be committed into a closed reader", rig.host.committedSwitches.isEmpty())
        assertNull(rig.host.session)
        assertEquals(listOf("YYYY2222"), rig.host.refreshed)
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun aSwitchStoppedByAWipeTakesItsOverlayWithIt() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))
        assertNotNull(rig.host.switchOverlay)

        // Stopped from outside the overlay's own button, so nothing cleared the overlay yet.
        rig.host.fail("YYYY2222", DownloadCancelledException("YYYY2222"))

        assertNull("a switch that was stopped leaves no overlay behind", rig.host.switchOverlay)
        assertTrue("a stopped download reports nothing", rig.host.switchFailures.isEmpty())
        assertEquals("XXXX1111", rig.host.session?.activeAttachment?.key)
        assertNull("the stopped switch is over", rig.reader.currentRequest())
    }

    @Test
    fun aRepeatTapOnTheSwitchInFlightAddsNothing() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))

        assertFalse("the same switch is already on its way", rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))
        assertEquals(1, rig.host.resolveCount["YYYY2222"])
        assertEquals("opening X and the first switch are the only two intents", 2, rig.newIntents)

        rig.host.succeed("YYYY2222")
        assertEquals(listOf("YYYY2222" to 0), rig.host.committedSwitches)
    }

    @Test
    fun cancellingTheSwitchStopsItsDownloadAndOnlyItsDownload() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 0)))
        val switchDownload = rig.taskJobs.getValue("YYYY2222")

        assertTrue(rig.coordinator.cancel("YYYY2222"))

        assertFalse(switchDownload.isActive)
        assertEquals(listOf("YYYY2222"), rig.host.cancelledTasks.map { it.first })
        assertTrue(rig.taskJobs.getValue("AAAA1111").isActive)
        assertNull(rig.reader.inFlightFor("YYYY2222"))
        assertEquals(setOf("AAAA1111"), rig.coordinator.liveTaskKeys)

        // The reader stays on X; A was left for another PDF earlier, so it only settles as cached.
        rig.host.succeed("AAAA1111")
        assertEquals("XXXX1111", rig.host.session?.activeAttachment?.key)
        assertEquals(listOf("AAAA1111"), rig.host.refreshed)
        assertNull(rig.host.switchOverlay)
    }

    @Test
    fun aCancelWithoutATaskOfOursEndsASwitchThatIsStillWaiting() = runBlocking {
        val rig = rig()
        // A switch whose transfer belongs to someone else (a prefetch holding the key): the
        // coordinator has no task for it, only the request is in flight.
        val waiting = rig.reader.begin(Kind.SWITCH, "YYYY2222")
        assertTrue(rig.reader.publishProgress(waiting, "YYYY2222"))
        rig.host.switchOverlay = PdfSwitchProgress(attachment("YYYY2222"), targetPageIndex = 0)

        assertFalse("no task of ours is running, so none is stopped", rig.coordinator.cancel("YYYY2222"))

        assertEquals(listOf("cancelTask:YYYY2222"), rig.host.events.filter { it.startsWith("cancelTask:") })
        assertNull("the switch the user cancelled no longer blocks the next one", rig.reader.inFlightFor("YYYY2222"))
        assertNull(rig.host.switchOverlay)
    }

    @Test
    fun aFailedDownloadNobodyWaitsForIsSettledOnItsCardNotInADialog() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.host.instant["BBBB2222"] = Result.success(File("/cache/BBBB2222.pdf"))
        rig.coordinator.requestOpen(openIntent("BBBB2222"))
        assertEquals("BBBB2222", rig.host.session?.activeAttachment?.key)

        rig.host.fail("AAAA1111", mismatch)
        assertTrue("no dialog over the PDF being read", rig.host.prompts.isEmpty())
        assertTrue("no snackbar either", rig.host.failureMessages.isEmpty())
        assertEquals(
            "the failure is handed to the card of its own attachment",
            listOf("AAAA1111" to mismatch),
            rig.host.detached.map { it.first to it.second.exceptionOrNull() }
        )
        assertEquals("BBBB2222", rig.host.session?.activeAttachment?.key)

        // The same failure while the open is still the intent keeps the dialog.
        rig.coordinator.requestOpen(openIntent("CCCC3333"))
        rig.host.fail("CCCC3333", mismatch)
        assertEquals(listOf("CCCC3333:null"), rig.host.prompts)
    }

    @Test
    fun aSwitchThatFailsReportsOnceAndClearsItsOverlay() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("XXXX1111"))
        rig.host.succeed("XXXX1111")
        assertTrue(rig.coordinator.requestSwitch(rig.switchTo("XXXX1111", "YYYY2222", 2)))
        assertNotNull(rig.host.switchOverlay)

        rig.host.fail("YYYY2222", IOException("offline"))

        assertEquals(listOf("YYYY2222:IOException"), rig.host.switchFailures)
        assertNull(rig.host.switchOverlay)
        assertEquals("XXXX1111", rig.host.session?.activeAttachment?.key)
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun aResultThatOutlivedAClearIsDroppedWithoutAWord() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))

        // "清除全部数据" started after the task did: whatever it brings back is from a library
        // that is gone, and may neither open, report, nor put a failure on a card.
        rig.host.advanceEpoch()
        rig.host.succeed("AAAA1111")
        assertNull(rig.host.session)
        assertTrue("nothing is refreshed for a wiped library", rig.host.refreshed.isEmpty())
        assertTrue(rig.host.events.none { it.startsWith("publishOpen:") || it.startsWith("detached:") })

        rig.coordinator.requestOpen(openIntent("BBBB2222"))
        rig.host.advanceEpoch()
        rig.host.fail("BBBB2222", mismatch)
        assertTrue("a stale open shows nothing", rig.host.prompts.isEmpty())
        assertTrue(rig.host.failureMessages.isEmpty())
        assertTrue(rig.host.refreshed.isEmpty())
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun aWipeThatLandsWhileTheReaderIsBeingOpenedDropsTheOpen() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))

        rig.host.whilePublishing = { rig.host.advanceEpoch() }
        rig.host.succeed("AAAA1111")

        assertNull("the session of a wiped library is never written", rig.host.session)
        assertTrue(rig.host.refreshed.isEmpty())
        assertNull(rig.reader.currentRequest())
    }

    @Test
    fun aTaskThatOutlivedAClearIsNotTakenByTheNextOpen() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        val stranded = rig.taskJobs.getValue("AAAA1111")

        // The wipe stopped the task, but its blocking read has not returned yet; it also closed
        // the reader and dropped every pointer into the library.
        rig.host.advanceEpoch()
        rig.coordinator.withdrawAll()
        assertEquals(
            "the next tap starts a download of the new library instead of waiting on the stranded one",
            PdfOpenRequest.STARTED,
            rig.coordinator.requestOpen(openIntent("AAAA1111", initialPage = 6))
        )
        assertEquals(2, rig.host.resolveCount["AAAA1111"])
        assertTrue("the stranded task is left where it is", stranded.isActive)

        rig.host.answer("AAAA1111", Result.success(File("/cache/old-library.pdf")))
        assertNull(rig.host.session)
        assertTrue(rig.host.refreshed.isEmpty())
        assertNotNull("the new open is still waiting", rig.reader.currentRequest())

        rig.host.succeed("AAAA1111")
        assertEquals("AAAA1111", rig.host.session?.activeAttachment?.key)
        assertEquals(6, rig.host.session?.initialPage)
    }

    @Test
    fun cancellingAPdfWithoutATaskOfItsOwnStillStopsTheTransferOnTheWire() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        rig.host.succeed("AAAA1111")
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())

        assertFalse(
            "no task of ours is running, so none is stopped",
            rig.coordinator.cancel("AAAA1111")
        )
        assertEquals(
            listOf("cancelTask:AAAA1111"),
            rig.host.events.filter { it.startsWith("cancelTask:") }
        )
        assertNull("no task, so no coroutine of ours to stop", rig.host.cancelledTasks.single().second)
    }

    @Test
    fun theCopyMismatchAnswersResolveThroughTheirOwnResolverAndLandOnTheNamedPage() = runBlocking {
        val rig = rig()
        val resolver: PdfFileResolver = { attachment, entry ->
            rig.host.events += "customResolve:${attachment.key}:${entry.name}"
            Result.success(File("/cache/unverified/${attachment.key}.pdf"))
        }

        rig.coordinator.requestOpenWith(openIntent("AAAA1111", initialPage = 5), resolver)

        assertEquals(
            "the dialog's answer is the file source; the host's own resolve is not asked",
            listOf("customResolve:AAAA1111:PRIMARY_READER_OPEN"),
            rig.host.events.filter { it.startsWith("customResolve:") || it.startsWith("resolve:") }
        )
        assertEquals(listOf("publishOpen:AAAA1111"), rig.host.events.filter { it.startsWith("publishOpen:") })
        assertEquals("AAAA1111", rig.host.session?.activeAttachment?.key)
        assertEquals(5, rig.host.session?.initialPage)
        assertTrue(rig.coordinator.liveTaskKeys.isEmpty())
    }

    @Test
    fun theCopyMismatchAnswersReportThroughTheirOwnReporterAndNeverOpenTheDialog() = runBlocking {
        val rig = rig()
        val resolver: PdfFileResolver = { _, _ ->
            Result.failure(mismatch)
        }
        val intent = openIntent("AAAA1111").copy(
            surfaceLocalCopyMismatch = false,
            reportFailure = { error -> rig.host.customReports += "reported:${error.javaClass.simpleName}" }
        )

        rig.coordinator.requestOpenWith(intent, resolver)

        assertEquals(listOf("reported:LocalMirrorCopyMismatchException"), rig.host.customReports)
        assertTrue("the dialog was already answered; it must not come back", rig.host.prompts.isEmpty())
        assertTrue(rig.host.failureMessages.isEmpty())
        assertNull(rig.host.session)
    }

    @Test
    fun theCopyMismatchAnswersReplaceADownloadStillRunningForThatPdf() = runBlocking {
        val rig = rig()
        rig.coordinator.requestOpen(openIntent("AAAA1111"))
        val earlier = rig.taskJobs.getValue("AAAA1111")
        val answer = CompletableDeferred<Result<File>>()
        val resolver: PdfFileResolver = { attachment, _ ->
            rig.host.events += "customResolve:${attachment.key}"
            answer.await()
        }

        rig.coordinator.requestOpenWith(openIntent("AAAA1111"), resolver)

        assertFalse("the user just decided about this PDF: the old download is replaced, not adopted", earlier.isActive)
        assertEquals(listOf("AAAA1111"), rig.host.cancelledTasks.map { it.first })
        assertEquals(listOf("customResolve:AAAA1111"), rig.host.events.filter { it.startsWith("customResolve:") })
        assertEquals(1, rig.host.resolveCount["AAAA1111"])
        assertNotSame(earlier, rig.taskJobs.getValue("AAAA1111"))
        assertTrue("the replacement is a live task like any other", rig.coordinator.cancel("AAAA1111"))
    }
}
