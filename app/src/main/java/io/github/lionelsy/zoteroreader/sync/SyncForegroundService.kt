package io.github.lionelsy.zoteroreader.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.lionelsy.zoteroreader.MainActivity
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.sync.transfer.AppWorkSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferNotificationAction
import io.github.lionelsy.zoteroreader.sync.transfer.TransferNotificationModel
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Single foreground service shared by Zotero sync and application-level PDF transfers.
 *
 * The service is deliberately a thin observer: it never calls the network or the database. It
 * observes [io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker] and stops only
 * when the tracker has no active lease left; a sync ending never stops a PDF queue notification
 * and vice versa. If the process is killed, Android stops the service and persisted watermarks /
 * cache files make the next run resumable.
 */
class SyncForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as ZoteroOdApplication
        when (resolveSyncServiceCommand(intent?.action)) {
            SyncServiceCommand.CANCEL -> {
                app.syncController.cancel()
                if (!app.foregroundWorkTracker.snapshot.value.hasActiveWork) stopSelf(startId)
                return START_NOT_STICKY
            }

            SyncServiceCommand.CANCEL_TRANSFERS -> {
                app.transferCoordinator.cancelAll()
                if (!app.foregroundWorkTracker.snapshot.value.hasActiveWork) stopSelf(startId)
                return START_NOT_STICKY
            }

            SyncServiceCommand.CANCEL_ALL -> {
                app.syncController.cancel()
                app.transferCoordinator.cancelAll()
                if (!app.foregroundWorkTracker.snapshot.value.hasActiveWork) stopSelf(startId)
                return START_NOT_STICKY
            }

            SyncServiceCommand.START -> Unit
        }
        // Re-register the channel on every start. Creating an existing channel id updates its
        // stored name and description, so after a language change (system or per-app) the
        // notification settings page stops showing the previous language from onCreate time.
        createChannel()
        startForegroundCompat(buildCurrentNotification(app))
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            combine(
                app.foregroundWorkTracker.snapshot,
                app.zoteroSync.syncProgress,
                app.transferCoordinator.queue
            ) { work, syncProgress, queue ->
                Triple(work, syncProgress, queue)
            }.collect { (work, syncProgress, queue) ->
                if (!work.hasActiveWork) {
                    stopSelf()
                    return@collect
                }
                updateNotification(work, syncProgress, queue)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        (application as? ZoteroOdApplication)?.foregroundWorkTracker?.onServiceDestroyed()
        super.onDestroy()
    }

    /**
     * Android 15 limits dataSync foreground services to six hours per 24-hour window. A long
     * sync or PDF transfer can hit that ceiling; stop cleanly with normal-cancel semantics so
     * committed cache files survive and the persisted watermark resumes on the next run.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        val app = application as? ZoteroOdApplication ?: run {
            stopSelf(startId)
            return
        }
        app.foregroundWorkTracker.onSystemTimeout()
        app.syncController.requestCancel(SyncCancelReason.SYSTEM_TIMEOUT)
        // Normal cancellation preserves already committed files; never use the cache-wipe path.
        app.transferCoordinator.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)
        stopSelf(startId)
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    private fun buildCurrentNotification(app: ZoteroOdApplication): android.app.Notification {
        val model = TransferNotificationModel.from(
            work = app.foregroundWorkTracker.snapshot.value,
            syncProgress = app.zoteroSync.syncProgress.value,
            queue = app.transferCoordinator.queue.value,
            strings = ResourceAppStrings(resources)
        )
        return buildNotification(model)
    }

    private fun buildNotification(model: TransferNotificationModel): android.app.Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelAction = when (model.action) {
            TransferNotificationAction.CANCEL_SYNC -> SyncNotificationModel.ACTION_CANCEL_SYNC
            TransferNotificationAction.CANCEL_TRANSFERS -> TransferNotificationModel.ACTION_CANCEL_TRANSFERS
            TransferNotificationAction.CANCEL_ALL -> TransferNotificationModel.ACTION_CANCEL_ALL
        }
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncForegroundService::class.java).setAction(cancelAction),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SyncNotificationChannelRegistrar.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_sync)
            .setContentTitle(model.title)
            .setContentText(model.text)
            // BigTextStyle lets the shade expand the counts instead of truncating them at 200%
            // text or on the lock screen.
            .apply {
                if (model.expandable) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(model.bigText))
                }
            }
            .setContentIntent(openApp)
            .addAction(0, model.cancelActionLabel, cancelIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(
                SyncNotificationModel.PROGRESS_MAX,
                model.progressPercent,
                model.indeterminate
            )
            .build()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun updateNotification(
        work: AppWorkSnapshot,
        syncProgress: SyncProgress,
        queue: TransferQueueSnapshot
    ) {
        // The foreground service can run even when the user denied the Android 13 notification
        // permission; in that case the system still shows the FGS in its task manager, but an
        // updateNotification() call must not be treated as an error.
        if (!canPostNotifications()) return
        val model = TransferNotificationModel.from(
            work = work,
            syncProgress = syncProgress,
            queue = queue,
            strings = ResourceAppStrings(resources)
        )
        NotificationManagerCompat.from(this).notify(
            NOTIFICATION_ID,
            buildNotification(model)
        )
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        SyncNotificationChannelRegistrar.register(
            strings = ResourceAppStrings(resources),
            sink = SyncNotificationChannelSink { spec ->
                manager.createNotificationChannel(
                    NotificationChannel(
                        spec.id,
                        spec.name,
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = spec.description
                        setShowBadge(false)
                    }
                )
            }
        )
    }

    companion object {
        private const val NOTIFICATION_ID = 4101
        private const val COMPLETION_NOTIFICATION_ID = 4102

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, SyncForegroundService::class.java)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SyncForegroundService::class.java))
        }

        /**
         * One low-priority auto-cancelling notice for a finished background batch. It is only
         * called when the app is in the background and the notification permission is granted;
         * in the foreground the app shows its own summary instead.
         */
        @android.annotation.SuppressLint("MissingPermission")
        fun notifyBatchCompleted(context: Context, completed: Int, failed: Int, skipped: Int = 0) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val strings = ResourceAppStrings(context.resources)
            val notification = NotificationCompat.Builder(
                context,
                SyncNotificationChannelRegistrar.CHANNEL_ID
            )
                .setSmallIcon(R.drawable.ic_notification_sync)
                .setContentTitle(strings[R.string.transfer_notification_completed_title])
                .setContentText(
                    strings.format(
                        R.string.transfer_notification_completed_text,
                        completed.toString(),
                        failed.toString(),
                        skipped.toString()
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        0,
                        Intent(context, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
            runCatching {
                NotificationManagerCompat.from(context).notify(
                    COMPLETION_NOTIFICATION_ID,
                    notification
                )
            }
        }
    }
}
