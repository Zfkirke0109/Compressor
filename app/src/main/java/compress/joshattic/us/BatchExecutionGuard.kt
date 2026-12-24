package compress.joshattic.us

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The OS-level side effects a running batch needs to stay alive. Extracted behind an interface so
 * [BatchExecutionGuard]'s idempotent lifecycle state machine is unit-testable on the JVM without
 * Android. Real behavior lives in [AndroidBatchExecutionSink].
 */
interface BatchExecutionSink {
    fun startForegroundProtection()
    fun stopForegroundProtection()
    fun acquireCpuWakeLock()
    fun releaseCpuWakeLock()

    /** Starts the wake lock's time limit over. Only ever called while it is held. */
    fun renewCpuWakeLock() = Unit
}

/**
 * Idempotent coordinator that brackets a running batch with foreground protection and a CPU wake
 * lock. [begin] and [end] are each safe to call repeatedly and in any order: the sink effects fire
 * exactly once per active interval (compareAndSet gates them), so a double-start can never create
 * duplicate notifications/locks and a double-stop can never double-release.
 *
 * This owns NO business logic and starts NO compression — it only reflects "a batch is running"
 * into OS priority. The single caller (the batch coroutine) is the sole owner of the work itself.
 */
class BatchExecutionGuard(private val sink: BatchExecutionSink) {
    private val active = AtomicBoolean(false)

    /** Enter the protected interval. No-op when already active. */
    fun begin() {
        if (!active.compareAndSet(false, true)) return
        sink.startForegroundProtection()
        sink.acquireCpuWakeLock()
    }

    /**
     * Called as each item starts, so a run that is still working never outlives its wake lock. The
     * lock's limit is a leak guard of 3 hours and a batch can take longer: past it, the CPU slept
     * whenever the screen was off. No-op when inactive.
     */
    fun renew() {
        if (active.get()) sink.renewCpuWakeLock()
    }

    /** Leave the protected interval, releasing in reverse acquisition order. No-op when inactive. */
    fun end() {
        if (!active.compareAndSet(true, false)) return
        sink.releaseCpuWakeLock()
        sink.stopForegroundProtection()
    }

    val isActive: Boolean get() = active.get()
}

/**
 * Android-backed sink: the batch foreground service plus a bounded PARTIAL wake lock (CPU stays on;
 * the screen is NEVER forced on). The FGS alone prevents process death but not Doze CPU suspension
 * while the screen is off, so encodes could stall between items; the partial lock keeps them
 * progressing. The timeout is only a last-resort leak guard — [releaseCpuWakeLock] releases
 * deterministically, and release is idempotent (guarded by isHeld). Holds application context only.
 */
class AndroidBatchExecutionSink(
    context: Context,
    /** Videos the service must be handed so that they stay readable; see [BatchForegroundService.start]. */
    private val borrowedSources: () -> List<Uri> = { emptyList() }
) : BatchExecutionSink {
    private val appContext = context.applicationContext

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    override fun startForegroundProtection() {
        runCatching { BatchForegroundService.start(appContext, borrowedSources()) }
            .onFailure { Log.w(TAG, "foreground start failed: ${it.message}") }
    }

    override fun stopForegroundProtection() {
        runCatching { BatchForegroundService.stop(appContext) }
    }

    override fun acquireCpuWakeLock() {
        runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
            wakeLock = lock
            Log.i(TAG, "batch wake lock acquired (bounded ${WAKELOCK_TIMEOUT_MS / 60_000L} min)")
        }.onFailure { Log.w(TAG, "wake lock acquire failed: ${it.message}") }
    }

    // The lock is not reference counted: acquiring it again only moves its limit.
    override fun renewCpuWakeLock() {
        runCatching { wakeLock?.acquire(WAKELOCK_TIMEOUT_MS) }
            .onFailure { Log.w(TAG, "wake lock renew failed: ${it.message}") }
    }

    override fun releaseCpuWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            .onFailure { Log.w(TAG, "wake lock release failed: ${it.message}") }
        wakeLock = null
        Log.i(TAG, "batch wake lock released")
    }

    companion object {
        private const val TAG = "BatchExecGuard"
        private const val WAKELOCK_TAG = "galaxycompressor:batch"

        // Leak-guard bound ONLY; end() releases deterministically long before this fires. Each item
        // renews it, so it has to outlast one video, not a whole batch.
        private const val WAKELOCK_TIMEOUT_MS = 3L * 60L * 60L * 1000L
    }
}
