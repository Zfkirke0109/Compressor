package compress.joshattic.us

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * What a batch's notification says. It names no file: a notification can be read on the lock
 * screen, and the names are the user's.
 */
data class BatchNotice(
    val title: String,
    val text: String,
    /** Videos done and to do, for the bar; no bar when [total] is 0. */
    val done: Int = 0,
    val total: Int = 0
)

object BatchNotificationText {

    fun running(state: BatchCompressorUiState): BatchNotice {
        val work = state.items.filter { !it.isAlreadyCompressed }
        val done = work.count(ItemProgressModel::isTerminal)
        val active = work.firstOrNull { it.status == BatchItemStatus.Compressing }
        return BatchNotice(
            title = "Video ${(done + 1).coerceAtMost(work.size)} of ${work.size}",
            text = listOfNotNull(
                active?.takeIf { state.pauseReason == null }?.let(ItemProgressModel::describe)
                    ?: state.pauseReason ?: "Getting the next video ready",
                smaller(work)?.let { "$it smaller so far" }
            ).joinToString(" • "),
            done = done,
            total = work.size
        )
    }

    /** Shown when a batch ends while the app is not on screen. */
    fun ended(items: List<BatchVideoItem>, stop: BatchStopCause?): BatchNotice {
        val work = items.filter { !it.isAlreadyCompressed }
        val left = work.count(BatchResume::isRemaining)
        val done = work.size - left
        val outcome = listOfNotNull(
            "${work.count { it.terminalResult?.countsAsRealCompression == true }} compressed",
            smaller(work)?.let { "$it smaller" }
        ).joinToString(", ")
        return when (stop) {
            null -> BatchNotice("Finished ${work.size} video${if (work.size == 1) "" else "s"}", outcome)
            BatchStopCause.TIME_LIMIT -> BatchNotice(
                "Paused after $done of ${work.size} videos",
                "Android's daily limit for background work was reached. Open the app to continue with the other $left."
            )
            else -> BatchNotice("Stopped after $done of ${work.size} videos", "$outcome. Open the app to continue with the other $left.")
        }
    }

    private fun smaller(items: List<BatchVideoItem>): String? = items
        .mapNotNull { item -> item.terminalResult?.let { BatchTerminalAccounting.savedBytes(BatchTerminalAccountingEntry(it, item.originalSize, item.outputSize)) } }
        .sum().takeIf { it > 0L }?.let(::formatFileSize)
}

/** What the screen says about a run that ended before all its videos were done. */
data class StoppedRunText(val title: String, val body: String, val action: String) {
    companion object {
        fun of(stopped: StoppedRun, state: BatchCompressorUiState): StoppedRunText {
            val work = state.items.filter { !it.isAlreadyCompressed }
            val left = work.count(BatchResume::isRemaining)
            val videos = "$left video${if (left == 1) "" else "s"}"
            return StoppedRunText(
                title = "Your last run stopped after ${work.size - left} of ${work.size} videos",
                body = listOfNotNull(
                    stopped.explanation,
                    "Finished videos keep their results; only the other $left will be worked on.",
                    "Replacing originals is on for them.".takeIf { state.replaceOriginals }
                ).joinToString(" "),
                action = "Resume $videos"
            )
        }
    }
}

/**
 * The batch this process is running, for what reaches it from outside a screen: the button on its
 * notification, and Android ending the foreground service's allowance.
 */
object RunningBatch {
    private var token: Any? = null
    private var stop: ((BatchStopCause) -> Unit)? = null

    /** Registers the running batch; the returned token ends exactly this registration. */
    @Synchronized
    fun attach(onStop: (BatchStopCause) -> Unit): Any {
        stop = onStop
        return Any().also { token = it }
    }

    @Synchronized
    fun detach(owner: Any) {
        if (token !== owner) return
        token = null
        stop = null
    }

    /** False when nothing is running here, such as for a tap that arrives just after the end. */
    fun requestStop(cause: BatchStopCause): Boolean {
        val handler = synchronized(this) { stop } ?: return false
        handler(cause)
        return true
    }
}

/** The notification's Stop button. Not exported: only this app's own notification can send it. */
class BatchActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_STOP) RunningBatch.requestStop(BatchStopCause.USER)
    }

    companion object {
        const val ACTION_STOP = "io.github.zfkirke0109.galaxycompressor.action.STOP_BATCH"
    }
}
