package compress.joshattic.us

import java.util.Locale
import kotlin.math.roundToInt

/**
 * How a batch's videos stand: the counts that the progress header, the summary card, the
 * notification and the closing message share.
 *
 * The Dec 8 2026 recording showed "Outputs ready: 26" on one card and "Outputs ready: 23/108" on
 * the next, because a kept original counted as an output on the first and by its size on the
 * second. Here a video has a new file or it has none, and every video that ended is counted once,
 * under the words its row shows ([BatchTerminalResult.badge]).
 */
data class BatchTally(
    /** Videos the batch works on. Those recognised as this app's own outputs are not among them. */
    val videos: Int,
    /** Of [videos], how many have ended. */
    val done: Int,
    val compressed: Int,
    val compressedFromBytes: Long,
    val compressedToBytes: Long,
    /** Ended with the original as it was and nothing new beside it. A failure is not counted here. */
    val kept: Int,
    val failed: Int,
    /** Every row that ended, by its badge: the compressed ones first, then the largest group. */
    val outcomes: List<Outcome>
) {
    data class Outcome(val badge: String, val count: Int)

    val smallerBytes: Long get() = (compressedFromBytes - compressedToBytes).coerceAtLeast(0L)
    val left: Int get() = videos - done

    /** "3 compressed, 82 at quality limit, 10 already compressed"; empty while nothing has ended. */
    val breakdown: String get() = outcomes.joinToString(", ") { "${it.count} ${it.badge.lowercase(Locale.US)}" }

    companion object {
        fun of(items: List<BatchVideoItem>): BatchTally {
            val work = items.filter { !it.isAlreadyCompressed }
            val compressed = work.filter { it.terminalResult?.countsAsRealCompression == true }
            return BatchTally(
                videos = work.size,
                done = work.count(ItemProgressModel::isTerminal),
                compressed = compressed.size,
                compressedFromBytes = compressed.sumOf { it.originalSize },
                compressedToBytes = compressed.sumOf { it.outputSize },
                kept = work.count { ItemProgressModel.isTerminal(it) && !StatusLabel.isFailed(it) && it.terminalResult != BatchTerminalResult.CANCELLED && !hasNewFile(it) },
                failed = work.count(StatusLabel::isFailed),
                outcomes = items.mapNotNull { it.terminalResult }.groupingBy { it.badge }.eachCount()
                    .map { (badge, count) -> Outcome(badge, count) }
                    .sortedWith(compareBy({ rank(it.badge) }, { -it.count }, { it.badge }))
            )
        }

        /** Whether this video has a file it did not have before: an output kept in the app, saved, or in the original's place. */
        fun hasNewFile(item: BatchVideoItem): Boolean =
            item.outputPath != null || item.status == BatchItemStatus.Replaced || item.copySaved == true || item.galleryCopySaved

        private fun rank(badge: String): Int = when (badge) {
            BatchTerminalResult.TRANSCODED_SMALLER.badge -> 0
            BatchTerminalResult.LOSSY_SMALLER.badge -> 1
            BatchTerminalResult.FAILED.badge -> 3
            BatchTerminalResult.CANCELLED.badge -> 4
            else -> 2
        }
    }
}

/** When a run began and what it had already behind it, for a guess at how long the rest will take. */
data class RunClock(val startedAtMs: Long, val doneBefore: Int)

/** How long the rest of a run may take if its videos go on taking what they took so far. */
object RunPace {
    /** Fewer videos than this say too little: one long encode would promise hours. */
    const val MIN_VIDEOS = 3

    fun timeLeft(clock: RunClock?, nowMs: Long, done: Int, left: Int): String? {
        val finished = done - (clock ?: return null).doneBefore
        val elapsed = nowMs - clock.startedAtMs
        if (finished < MIN_VIDEOS || left <= 0 || elapsed <= 0L) return null
        val minutes = (elapsed.toDouble() / finished * left / 60_000.0).roundToInt()
        return "about ${duration(minutes)} left"
    }

    private fun duration(minutes: Int): String = when {
        minutes < 2 -> "1 min"
        minutes < 10 -> "$minutes min"
        minutes < 60 -> (minutes / 5.0).roundToInt().let { fives -> if (fives == 12) "1 h" else "${fives * 5} min" }
        else -> {
            val tens = (minutes / 10.0).roundToInt()
            val rest = tens % 6 * 10
            "${tens / 6} h" + if (rest == 0) "" else " $rest min"
        }
    }
}

/** What stays at the top of the screen while a batch runs, whatever the list below is scrolled to. */
data class RunHeader(
    val title: String,
    val activity: String,
    val counts: String?,
    val fraction: Float
) {
    companion object {
        fun of(state: BatchCompressorUiState, timeLeft: String?): RunHeader {
            val notice = BatchNotificationText.running(state)
            val tally = BatchTally.of(state.items)
            return RunHeader(
                title = listOfNotNull(notice.title, timeLeft).joinToString(" • "),
                activity = BatchNotificationText.activity(state),
                counts = listOfNotNull(
                    if (tally.compressed > 0) "${tally.compressed} compressed (${SizeText.bytes(tally.smallerBytes)} smaller)" else null,
                    if (tally.kept > 0) "${tally.kept} original${if (tally.kept == 1) "" else "s"} kept" else null,
                    if (tally.failed > 0) "${tally.failed} failed" else null
                ).joinToString(", ").ifEmpty { null },
                fraction = if (notice.total == 0) 0f else notice.done.toFloat() / notice.total
            )
        }
    }
}

/** What the batch list shows above its videos, in this order. */
internal enum class ListBlock {
    SELECTION, STOPPED_RUN, SETTINGS, DIAGNOSTICS, SUMMARY, HIGH_QUALITY_OFFER,
    STATUS, ERROR, START, OUTPUTS, CLEAR, HINT
}

/**
 * The one answer to what stands above the videos: the list draws these blocks, and a jump to a
 * video counts them. Each has a name of its own as its key, so a block that appears or goes while
 * a batch runs leaves the rest of the list where it was.
 */
internal object BatchListLayout {
    fun blocksAboveVideos(state: BatchCompressorUiState): List<ListBlock> {
        val any = state.items.isNotEmpty()
        return ListBlock.entries.filter { block ->
            when (block) {
                ListBlock.SELECTION, ListBlock.SETTINGS, ListBlock.DIAGNOSTICS -> true
                ListBlock.STOPPED_RUN -> state.stoppedRun != null && !state.selectionBusy
                ListBlock.SUMMARY -> any
                ListBlock.HIGH_QUALITY_OFFER -> any && !state.selectionBusy && state.highQualityRetryCount > 0
                ListBlock.STATUS -> state.statusMessage != null
                ListBlock.ERROR -> state.errorMessage != null
                // While a batch runs its Stop button is in the header, which does not scroll away.
                ListBlock.START, ListBlock.CLEAR -> any && !state.isCompressing
                ListBlock.OUTPUTS -> state.hasOutputs
                ListBlock.HINT -> !any && !state.isLoading
            }
        }
    }

    /** Where the video at [index] stands in the list. */
    fun positionOf(state: BatchCompressorUiState, index: Int): Int = blocksAboveVideos(state).size + index
}
