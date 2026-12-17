package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * JVM checks for device checklist UI-50 #1/#3.
 *
 * #1: the progress text must use the expandable long-text notification style, so the 200% /
 * lock-screen truncation of the collapsed row does not hide the processed counts.
 * #3: the channel name and description are stored when the channel is created; creating it only
 * in `onCreate` left the old language after a system language switch. Every sync start must
 * re-register the same channel id, which updates name and description on Android O+.
 *
 * The service wiring that maps [SyncNotificationModel] and [SyncNotificationChannelRegistrar]
 * onto Android's notification APIs stays a review-covered call site; these tests drive the pure
 * decisions it consumes.
 */
class SyncNotificationContractTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun notificationModelExpandsTheSameTitleAndTextInCountAndPreparingStates() {
        val strings = LegacyPlaceholderStrings(chinese)
        val count = SyncNotificationModel.from(
            SyncProgress(currentCount = 3, totalCount = 10),
            strings
        )
        assertEquals(chinese[R.string.sync_notification_title], count.title)
        assertEquals("已处理 3 / 10 条", count.text)
        assertTrue("count text must use the expandable long-text style", count.expandable)
        assertEquals("the expanded body must be the count text", count.text, count.bigText)
        assertEquals(30, count.progressPercent)
        assertFalse(count.indeterminate)

        val preparing = SyncNotificationModel.from(SyncProgress(), strings)
        assertEquals(chinese[R.string.sync_notification_title], preparing.title)
        assertEquals(chinese[R.string.sync_notification_preparing], preparing.text)
        assertTrue("preparing text must use the expandable long-text style", preparing.expandable)
        assertEquals("the expanded body must be the preparing text", preparing.text, preparing.bigText)
        assertEquals(0, preparing.progressPercent)
        assertTrue(preparing.indeterminate)
    }

    @Test
    fun notificationModelExcludesReplayedDuplicatesFromTextAndProgressPercent() {
        val strings = LegacyPlaceholderStrings(chinese)
        val excludingReplays = SyncNotificationModel.from(
            SyncProgress(currentCount = 6, totalCount = 7, replayedDuplicateCount = 4),
            strings
        )
        assertEquals("已处理 2 / 3 条", excludingReplays.text)
        assertEquals(excludingReplays.text, excludingReplays.bigText)
        assertEquals(66, excludingReplays.progressPercent)
        assertFalse(excludingReplays.indeterminate)

        val completeEffective = SyncNotificationModel.from(
            SyncProgress(currentCount = 2, totalCount = 2, replayedDuplicateCount = 1),
            strings
        )
        assertEquals("已处理 1 / 1 条", completeEffective.text)
        assertEquals("已处理 1 / 1 条", completeEffective.bigText)
        assertEquals(100, completeEffective.progressPercent)
        assertFalse(completeEffective.indeterminate)

        val allReplayed = SyncNotificationModel.from(
            SyncProgress(currentCount = 5, totalCount = 5, replayedDuplicateCount = 5),
            strings
        )
        assertEquals(chinese[R.string.sync_notification_preparing], allReplayed.text)
        assertEquals(allReplayed.text, allReplayed.bigText)
        assertEquals(0, allReplayed.progressPercent)
        assertTrue(allReplayed.indeterminate)
    }

    @Test
    fun everySyncStartReRegistersTheSameChannelIdInTheCurrentLanguage() {
        val registrations = mutableListOf<SyncNotificationChannelSpec>()
        val sink = SyncNotificationChannelSink { registrations += it }

        SyncNotificationChannelRegistrar.register(chinese, sink)
        SyncNotificationChannelRegistrar.register(english, sink)

        assertEquals("every sync start must register the channel", 2, registrations.size)
        assertEquals(
            "both starts must re-register the same fixed channel id",
            listOf("zotero_sync", "zotero_sync"),
            registrations.map { it.id }
        )

        val first = registrations[0]
        assertEquals(chinese[R.string.sync_notification_channel_name], first.name)
        assertEquals(chinese[R.string.sync_notification_channel_description], first.description)

        val second = registrations[1]
        assertEquals(english[R.string.sync_notification_channel_name], second.name)
        assertEquals(english[R.string.sync_notification_channel_description], second.description)
        assertTrue(
            "the next start must update the stored name after a language change",
            first.name != second.name
        )
        assertTrue(
            "the next start must update the stored description after a language change",
            first.description != second.description
        )
    }

    @Test
    fun notificationModelCarriesTheCancelActionInBothLanguages() {
        val chineseModel = SyncNotificationModel.from(
            SyncProgress(currentCount = 1, totalCount = 2),
            LegacyPlaceholderStrings(chinese)
        )
        assertEquals(chinese[R.string.sync_notification_action_cancel], chineseModel.cancelActionLabel)

        val englishModel = SyncNotificationModel.from(SyncProgress(), english)
        assertEquals(english[R.string.sync_notification_action_cancel], englishModel.cancelActionLabel)
        assertTrue("the cancel action must have a visible label", chineseModel.cancelActionLabel.isNotBlank())
        assertTrue(
            "the English action label is not the Chinese one",
            chineseModel.cancelActionLabel != englishModel.cancelActionLabel
        )
    }

    @Test
    fun onlyTheCancelActionIsRoutedToCancellation() {
        assertTrue(SyncNotificationModel.ACTION_CANCEL_SYNC.isNotBlank())
        assertEquals(
            SyncServiceCommand.CANCEL,
            resolveSyncServiceCommand(SyncNotificationModel.ACTION_CANCEL_SYNC)
        )
        assertEquals(SyncServiceCommand.START, resolveSyncServiceCommand(null))
        assertEquals(SyncServiceCommand.START, resolveSyncServiceCommand(""))
        assertEquals(
            SyncServiceCommand.START,
            resolveSyncServiceCommand("io.github.lionelsy.zoteroreader.action.OTHER")
        )
    }

    /**
     * [ResourceFileAppStrings] refuses the pre-existing legacy `%1$d` typed placeholders in
     * `sync_notification_progress` (new resources must use `%1$s`), while Android's
     * `Resources.getString` formats them. This wrapper reads the real resource text through
     * [ResourceFileAppStrings] and formats those typed placeholders like Android does.
     */
    private class LegacyPlaceholderStrings(private val base: ResourceFileAppStrings) : AppStrings {
        override fun get(id: Int): String = base[id]

        override fun format(id: Int, vararg args: Any?): String {
            val text = base.raw(id).replace(TYPED_PLACEHOLDER) { match ->
                "%${match.groupValues[1]}\$s"
            }
            return String.format(Locale.ROOT, text, *args.map { it.toString() }.toTypedArray())
        }

        override fun plural(id: Int, count: Int, vararg args: Any?): String =
            base.plural(id, count, *args)

        companion object {
            private val TYPED_PLACEHOLDER = Regex("""%(\d+)\${'$'}d""")
        }
    }
}
