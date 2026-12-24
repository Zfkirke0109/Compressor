package compress.joshattic.us

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner

/**
 * Installs [CrashRecorder] before any activity or service code runs, including in a process that
 * the platform starts only to host [BatchForegroundService]. Installing it from an activity would
 * miss those crashes.
 *
 * It also owns the batch's view model. An activity's view model ends with the activity, and with it
 * every coroutine: on Dec 8 2026 another app took this one's place in multi-window, its task was
 * removed, and a running batch of 108 videos was cancelled by its own screen closing. The batch
 * belongs to the process, which [BatchForegroundService] keeps alive for as long as it runs; every
 * screen the app opens shows the same one.
 */
class CompressorApplication : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    /** Main thread. The same instance for every activity of this process. */
    fun batchViewModel(): BatchCompressorViewModel =
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[BatchCompressorViewModel::class.java]

    /** What this app has made, for every batch and every screen. Files older than the ledger come from the runs' own records. */
    val outputLedger: OutputLedger by lazy {
        OutputLedger.inFilesDir(filesDir) { RunHistory.madeFiles(EvidenceStorage.root(this)) }
    }

    private var startedActivities = 0

    /** Whether any of the app's screens is showing. Main thread. */
    val isOnScreen: Boolean get() = startedActivities > 0

    override fun onCreate() {
        super.onCreate()
        CrashRecorder.install(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { startedActivities++ }
            override fun onActivityStopped(activity: Activity) { startedActivities-- }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Why did the last process end? Native crashes, ANRs and system kills bypass
        // CrashRecorder entirely; the platform keeps the reason and this writes it down.
        Thread({ ProcessExitRecorder.recordPreviousExits(this) }, "exit-reasons").start()
        // Bring what earlier builds left behind within the evidence budget. On the first start
        // after updating from a build without one, this is the one-time cleanup: probe clips go,
        // every run record, crash report and learned result stays. First, what those records tell
        // that the app now remembers for itself: a sweep may drop the oldest of them.
        Thread({
            outputLedger.open()
            runCatching { EvidenceStorage.sweep(this) }
        }, "evidence-sweep").start()
    }
}
