package compress.joshattic.us

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Minimal foreground service that keeps a running batch alive while the app is backgrounded, the
 * screen is off, or the app has been swiped away or replaced on screen. Without it Android can kill
 * the process mid-encode (Doze / background execution limits) and silently stop the batch.
 *
 * This service does NOT perform any compression — it raises process priority and shows the batch's
 * progress, with a way to stop it, for as long as it runs. It is started while the app is in the
 * foreground (the user taps Start, satisfying the Android 12+ background-start restriction) and
 * stopped in the batch's finally block. If that stop arrives before the service has called
 * startForeground, [ForegroundStartStopGate] defers it to the service itself. Start failures are swallowed by the caller so the batch can
 * still proceed (just without the priority boost) rather than crash.
 */
class BatchForegroundService : Service() {

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = runningNotification(this)
        try {
            if (ForegroundServiceTypePolicy.requiresTypedStartForeground(Build.VERSION.SDK_INT)) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ForegroundServiceTypePolicy.typeForSdk(Build.VERSION.SDK_INT)
                )
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            // e.g. ForegroundServiceStartNotAllowedException if the app left the foreground before
            // the service attached. The batch continues without the priority boost.
            Log.w(TAG, "startForeground failed: ${t.message}")
            gate.onForegroundFailed()
            stopSelf()
            return START_NOT_STICKY
        }
        if (gate.onForegroundEntered()) {
            // The batch ended before this service got to startForeground (a keep-original item can
            // finish in 30 ms). stop() deferred to us instead of calling stopService, because
            // stopping first is what kills the app. startForeground has run now, so the
            // contract is met and the service can leave.
            Log.i(TAG, "batch ended before the service reached the foreground; stopping now that it has")
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
        // The batch lives in the process's view model, not here. If the process is killed, its journal
        // offers the rest of the run when the app is next opened (BatchJournal); a service recreated
        // on its own would have nothing to do.
        return START_NOT_STICKY
    }

    /**
     * The app was swiped away, or its window was closed to make room for another. The batch goes on:
     * the notification still shows it, and its Stop button is how to end it.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagLog.i(TAG, "the app's task was removed; the batch goes on under this service")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        gate.onServiceDestroyed()
        super.onDestroy()
    }

    /**
     * Android's limit on this service type: 6 hours in 24, started over when the user opens the app.
     * The platform calls this when it is used up and REQUIRES a prompt stop, or it crashes the app.
     *
     * The batch is paused with it. Until this was so it ran on without protection, as a cached
     * process that Android freezes or kills at will: a run that looks alive and does nothing. A
     * paused run keeps everything it finished and continues from there (BatchJournal).
     */
    override fun onTimeout(startId: Int) = handleTimeout()

    // API 35+ delivers the timeout through the two-arg overload; the one-arg (API 34) is never
    // called on 35+, so BOTH must be handled or a 35+ dataSync/mediaProcessing timeout would hit the
    // no-op super and the system would kill the process with a fatal RemoteServiceException.
    override fun onTimeout(startId: Int, fgsType: Int) = handleTimeout()

    private fun handleTimeout() {
        DiagLog.w(TAG, "Android's time limit for this foreground service was reached; pausing the batch")
        // The service first: the platform allows only a few seconds for it. The gate before that, or
        // a progress update that arrives until onDestroy would post the notification again, with no
        // service left to take it away.
        gate.onStopRequested()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) } // STOP_FOREGROUND_REMOVE is API 24 = minSdk
        stopSelf()
        RunningBatch.requestStop(BatchStopCause.TIME_LIMIT)
    }

    companion object {
        private const val TAG = "BatchFgs"
        private const val CHANNEL_ID = "batch_compression"
        private const val NOTIFICATION_ID = 4711
        private const val ENDED_NOTIFICATION_ID = 4712

        /** What the running batch last reported. */
        @Volatile
        private var latest: BatchNotice? = null

        /**
         * Orders stop against start. See [ForegroundStartStopGate] for the crash this prevents:
         * build pr44-b158 on Android 17, where a 42 ms batch called stopService before the service
         * had called startForeground.
         */
        private val gate = ForegroundStartStopGate()

        /**
         * Starts the batch foreground service. Safe to call when already running (no-op restart).
         *
         * @param borrowedSources videos this app may read only because its screen was handed them (a
         *   share). Android takes such access back with the screen, so the service is handed them
         *   too, and the batch can still read them once the app has left the screen.
         */
        fun start(context: Context, borrowedSources: List<Uri> = emptyList()) {
            val app = context.applicationContext
            latest = null
            app.getSystemService(NotificationManager::class.java)?.cancel(ENDED_NOTIFICATION_ID)
            gate.onStartRequested()
            try {
                try {
                    ContextCompat.startForegroundService(app, serviceIntent(app, borrowedSources))
                } catch (e: RuntimeException) {
                    // One source this app cannot pass on, or more of them than one call can carry, must
                    // not cost the batch its protection. The service's own refusals fail again below.
                    if (borrowedSources.isEmpty()) throw e
                    Log.w(TAG, "could not hand the sources to the service: ${e.javaClass.simpleName}")
                    ContextCompat.startForegroundService(app, serviceIntent(app, emptyList()))
                }
            } catch (t: Throwable) {
                gate.onStartFailed()
                throw t
            }
        }

        private fun serviceIntent(app: Context, sources: List<Uri>) = Intent(app, BatchForegroundService::class.java).apply {
            if (sources.isEmpty()) return@apply
            clipData = ClipData("videos", arrayOf("video/*"), ClipData.Item(sources.first())).also { clip ->
                sources.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        /** Shows the running batch's progress. Ignored unless the service is up, so nothing is left behind. */
        fun update(context: Context, notice: BatchNotice) {
            latest = notice
            if (gate.currentState != ForegroundStartStopGate.State.FOREGROUND) return
            val app = context.applicationContext
            runCatching { app.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, runningNotification(app)) }
        }

        /** Says how a batch ended. For a batch that ended while the app was not on screen. */
        fun announceEnd(context: Context, notice: BatchNotice) {
            val app = context.applicationContext
            runCatching {
                ensureChannel(app)
                app.getSystemService(NotificationManager::class.java)?.notify(
                    ENDED_NOTIFICATION_ID,
                    base(app, notice.title, notice.text).setAutoCancel(true).build()
                )
            }
        }

        /**
         * Stops the batch foreground service. Safe to call when not running, and safe to call
         * before the service has started: in that case the service stops itself as soon as it has
         * called startForeground, instead of this call crashing the app.
         */
        fun stop(context: Context) {
            val app = context.applicationContext
            when (gate.onStopRequested()) {
                ForegroundStartStopGate.StopAction.STOP_NOW ->
                    app.stopService(Intent(app, BatchForegroundService::class.java))
                ForegroundStartStopGate.StopAction.DEFER_UNTIL_FOREGROUND ->
                    Log.i(TAG, "stop requested before startForeground; the service will stop itself once it has")
                ForegroundStartStopGate.StopAction.NONE -> Unit
            }
        }

        // The platform-level -> FGS-type decision lives in ForegroundServiceTypePolicy so it is pure
        // and unit-testable (ForegroundServiceTypePolicyTest pins the API-35 boundary). Getting it
        // wrong fails silently at startForeground on real devices rather than at build time.

        private fun runningNotification(context: Context): Notification {
            ensureChannel(context)
            val notice = latest
            val stop = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, BatchActionReceiver::class.java).setAction(BatchActionReceiver.ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE
            )
            return base(
                context,
                notice?.title ?: context.getString(R.string.batch_fgs_title),
                notice?.text ?: context.getString(R.string.batch_fgs_text)
            )
                .setProgress(notice?.total ?: 0, notice?.done ?: 0, notice == null)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .addAction(0, context.getString(R.string.batch_fgs_stop), stop)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        private fun base(context: Context, title: String, text: String): NotificationCompat.Builder {
            // The launcher's own intent, so the app comes back to the screen it was on.
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClass(context, BatchMainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_stat_batch)
                .setContentIntent(open)
                .setPriority(NotificationCompat.PRIORITY_LOW)
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            context.getString(R.string.batch_fgs_channel),
                            NotificationManager.IMPORTANCE_LOW
                        )
                    )
                }
            }
        }
    }
}
