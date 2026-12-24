package compress.joshattic.us

/**
 * How much of each kind of run evidence the device keeps. Pure so the rules are unit-tested; the
 * files are deleted by [EvidenceStorage].
 *
 * Why there is a byte budget at all. The run count was capped at [DiagnosticsRetention.MAX_RUNS],
 * but the encoded probe clips had only a per-run cap of 512 MiB, so the folder could reach about
 * 15 GB. On the Dec 8 2026 capture it held 4.51 GB of clips next to 43.7 MB of frame traces and
 * 13.3 MB of records. The records are what the learner and every review read; the clips repeat no
 * number that is not already in them.
 *
 * So the three kinds are budgeted separately, and the bulky one can never push out the small ones:
 *  - records (`session.jsonl`, `decisions.log`) go last, a whole run at a time, oldest first;
 *  - frame traces go oldest first once they pass their own cap;
 *  - clips are kept only for runs that were explicitly armed for them, and only for a few days.
 */
object EvidenceBudget {

    /** Every retained clip on the device together. Also the most one run may add. */
    const val MAX_CLIP_BYTES = 256L * 1024 * 1024

    /** Every per-frame trace on the device together. */
    const val MAX_FRAME_BYTES = 64L * 1024 * 1024

    /** Every session record and decision log together. */
    const val MAX_RECORD_BYTES = 64L * 1024 * 1024

    /** Clips are for one offline comparison soon after the run. After this they are only weight. */
    const val CLIP_LIFETIME_MS = 7L * 24 * 60 * 60 * 1000

    /** The newest runs whose records survive whatever they weigh: history is never swept empty. */
    const val MIN_RUNS_WITH_RECORDS = 5

    /**
     * What one run directory holds. [clipsArmed] is true when the run was started with the
     * one-batch clip switch on; clips from before that switch existed carry no such mark.
     */
    data class RunFootprint(
        val name: String,
        val clipBytes: Long = 0,
        val frameBytes: Long = 0,
        val recordBytes: Long = 0,
        val clipsArmed: Boolean = false
    ) {
        val totalBytes: Long get() = clipBytes + frameBytes + recordBytes
    }

    /** Run names, by what to delete from each. A run in [dropRuns] is deleted whole. */
    data class Plan(
        val dropClips: List<String> = emptyList(),
        val dropFrames: List<String> = emptyList(),
        val dropRuns: List<String> = emptyList()
    ) {
        val isEmpty: Boolean get() = dropClips.isEmpty() && dropFrames.isEmpty() && dropRuns.isEmpty()
    }

    /**
     * What to delete from [newestFirst]. Runs in [protect] (the one being written) are counted
     * against each budget but nothing is ever deleted from them.
     */
    fun plan(newestFirst: List<RunFootprint>, nowMs: Long, protect: Set<String> = emptySet()): Plan {
        val dropClips = mutableListOf<String>()
        val dropFrames = mutableListOf<String>()
        val dropRuns = mutableListOf<String>()
        var clips = 0L
        var frames = 0L
        var records = 0L
        newestFirst.forEachIndexed { index, run ->
            val writing = run.name in protect
            val overRecords = records + run.recordBytes > MAX_RECORD_BYTES
            if (!writing && overRecords && index >= MIN_RUNS_WITH_RECORDS) {
                dropRuns += run.name
                return@forEachIndexed
            }
            records += run.recordBytes
            if (run.frameBytes > 0) {
                if (!writing && frames + run.frameBytes > MAX_FRAME_BYTES) dropFrames += run.name
                else frames += run.frameBytes
            }
            if (run.clipBytes > 0) {
                if (!writing && !keepsClips(run, clips, nowMs)) dropClips += run.name
                else clips += run.clipBytes
            }
        }
        return Plan(dropClips, dropFrames, dropRuns)
    }

    private fun keepsClips(run: RunFootprint, clipsSoFar: Long, nowMs: Long): Boolean {
        if (!run.clipsArmed) return false
        if (clipsSoFar + run.clipBytes > MAX_CLIP_BYTES) return false
        val startedAt = DiagnosticsArchivePlan.startedAtOf(run.name)
        // A run dated in the future was recorded before the clock was set back. Its age is unknown,
        // so the size cap alone decides.
        return startedAt < 0 || nowMs - startedAt <= CLIP_LIFETIME_MS
    }
}
