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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the process alive and shows a single ongoing notification while a Zotero sync is
 * running. The sync itself is owned by [SyncController] in the application scope, so the
 * worker is not tied to an Activity/ViewModel lifecycle.
 *
 * The service is deliberately a thin observer: it never calls the network or the database.
 * If the process is killed, Android stops the service and the repository's persisted
 * watermark makes the next run resumable.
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
        if (resolveSyncServiceCommand(intent?.action) == SyncServiceCommand.CANCEL) {
            app.syncController.cancel()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Re-register the channel on every start. Creating an existing channel id updates its
        // stored name and description, so after a language change (system or per-app) the
        // notification settings page stops showing the previous language from onCreate time.
        createChannel()
        startForegroundCompat(buildNotification(app.zoteroSync.syncProgress.value))
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            // A sync is normally already starting when the service is launched. Give it a
            // short grace period; if it never enters RUNNING, this service has nothing to
            // keep alive and must not leave an orphan notification behind.
            val running = withTimeoutOrNull(5_000L) {
                app.zoteroSync.syncProgress.first { it.isRunning }
            }
            if (running == null) {
                stopSelf()
                return@launch
            }
            app.zoteroSync.syncProgress.collect { progress ->
                if (!progress.isRunning) {
                    stopSelf()
                    return@collect
                }
                updateNotification(app)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * Android 15 limits dataSync foreground services to six hours per 24-hour window. A
     * pathological first sync can hit that ceiling; stop cleanly and let the persisted
     * watermark resume on the next user-initiated run instead of being killed mid-write.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        (application as? ZoteroOdApplication)?.syncController
            ?.requestCancel(SyncCancelReason.SYSTEM_TIMEOUT)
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

    private fun buildNotification(progress: SyncProgress): android.app.Notification {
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
        val cancelSync = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncForegroundService::class.java)
                .setAction(SyncNotificationModel.ACTION_CANCEL_SYNC),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val model = SyncNotificationModel.from(progress, ResourceAppStrings(resources))
        return NotificationCompat.Builder(this, SyncNotificationChannelRegistrar.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_sync)
            .setContentTitle(model.title)
            .setContentText(model.text)
            // The collapsed row truncates the processed counts at 200% text and on the lock
            // screen; BigTextStyle lets the shade expand the same text instead.
            .apply {
                if (model.expandable) {
                    setStyle(NotificationCompat.BigTextStyle().bigText(model.bigText))
                }
            }
            .setContentIntent(openApp)
            .addAction(0, model.cancelActionLabel, cancelSync)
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
    private fun updateNotification(app: ZoteroOdApplication) {
        // The foreground service can run even when the user denied the Android 13 notification
        // permission; in that case the system still shows the FGS in its task manager, but an
        // updateNotification() call must not be treated as an error.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        NotificationManagerCompat.from(this).notify(
            NOTIFICATION_ID,
            buildNotification(app.zoteroSync.syncProgress.value)
        )
    }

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

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, SyncForegroundService::class.java)
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, SyncForegroundService::class.java)) }
        }
    }
}
