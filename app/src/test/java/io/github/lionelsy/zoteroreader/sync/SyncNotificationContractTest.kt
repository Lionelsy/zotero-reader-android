package io.github.lionelsy.zoteroreader.sync

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM checks for device checklist UI-50 #1/#3.
 *
 * #1: the progress text must use the expandable long-text notification style, so the 200% /
 * lock-screen truncation of the collapsed row does not hide the processed counts.
 * #3: the channel name and description are stored when the channel is created; creating it only
 * in `onCreate` left the old language after a system language switch. Every sync start must
 * re-register the same channel id, which updates name and description on Android O+.
 */
class SyncNotificationContractTest {

    @Test
    fun theProgressNotificationUsesTheExpandableLongTextStyle() {
        assertTrue(
            "the collapsed notification truncates the progress text at 200%",
            service.contains("NotificationCompat.BigTextStyle()")
        )
        assertTrue(service.contains(".bigText(text)"))
    }

    @Test
    fun everySyncStartReRegistersTheChannelInTheCurrentLanguage() {
        val start = blockBetween("override fun onStartCommand(", "override fun onBind(")
        assertTrue(
            "the channel must be re-created when a sync starts, not only in onCreate",
            start.contains("createChannel()")
        )
        val channel = blockBetween("private fun createChannel()", "companion object {")
        assertTrue(
            "creating the same id updates the stored name and description",
            channel.contains("manager.createNotificationChannel(channel)")
        )
        assertTrue(channel.contains("R.string.sync_notification_channel_name"))
        assertTrue(channel.contains("R.string.sync_notification_channel_description"))
    }

    private val service: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/sync/SyncForegroundService.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = service.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = service.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return service.substring(start, end)
    }
}
