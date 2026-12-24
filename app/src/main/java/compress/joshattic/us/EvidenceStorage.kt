package compress.joshattic.us

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Measures and trims what the app's own runs leave under `files/diagnostics` ([EvidenceBudget]
 * holds the rules).
 *
 * It deletes only four things: encoded probe clips (`<run>/candidates`), per-frame traces
 * (`<run>/frames`), whole runs whose records are past the record budget, and the folders of the
 * synthetic self-test. It never touches crash reports, the learned profiles, the learning journal,
 * the measurement memory or the recovery copies of originals, which all live elsewhere.
 */
internal object EvidenceStorage {

    private const val TAG = "CompressorBatch"
    private const val PREFS = "evidence_storage"
    private const val KEY_FREED_BYTES = "last_freed_bytes"
    private const val KEY_FREED_AT = "last_freed_at"

    const val CLIPS = "candidates"
    const val FRAMES = "frames"

    private const val SELF_TEST_LIFETIME_MS = 24L * 60 * 60 * 1000

    /** Goes up whenever evidence was freed, so a screen showing the sizes knows to read them again. */
    private val _revision = MutableStateFlow(0)
    val revision = _revision.asStateFlow()

    /** Marks a run that was started with the one-batch clip switch on. Not exported. */
    const val ARMED_MARKER = ".armed"

    /** What the Diagnostics card shows. */
    data class Usage(val clipBytes: Long = 0, val frameBytes: Long = 0, val recordBytes: Long = 0, val runs: Int = 0) {
        val totalBytes: Long get() = clipBytes + frameBytes + recordBytes

        /** In words, which also say why the button that deletes clips and traces has nothing to do. */
        fun describe(): String {
            if (totalBytes == 0L) return "Nothing is stored yet."
            fun size(bytes: Long) = DiagnosticsExportPlan.describeSize(bytes)
            val evidence = if (clipBytes + frameBytes == 0L) "No clips or frame traces are stored, so there is nothing to delete"
            else "${size(frameBytes)} of frame traces and ${size(clipBytes)} of video clips can be deleted"
            return "${size(totalBytes)} in $runs run${if (runs == 1) "" else "s"}, of which ${size(recordBytes)} is run history. $evidence."
        }
    }

    data class Freed(val bytes: Long, val atMs: Long)

    fun root(context: Context): File = File(context.filesDir, "diagnostics")

    fun usage(context: Context): Usage = usage(root(context))

    internal fun usage(root: File): Usage = footprints(root).fold(Usage()) { sum, run ->
        Usage(sum.clipBytes + run.clipBytes, sum.frameBytes + run.frameBytes, sum.recordBytes + run.recordBytes, sum.runs + 1)
    }

    /** Apply the budget. [protect] names the run being written, if any. Returns the bytes freed. */
    fun sweep(context: Context, protect: Set<String> = emptySet()): Long {
        val freed = sweep(root(context), System.currentTimeMillis(), protect)
        if (freed > 0) remember(context, freed)
        return freed
    }

    @Synchronized
    internal fun sweep(root: File, nowMs: Long, protect: Set<String> = emptySet()): Long {
        if (!root.isDirectory) return 0
        val before = sizeOf(root)
        val plan = EvidenceBudget.plan(footprints(root), nowMs, protect)
        plan.dropRuns.forEach { File(root, it).deleteRecursively() }
        plan.dropClips.forEach { File(root, "$it/$CLIPS").deleteRecursively() }
        plan.dropFrames.forEach { File(root, "$it/$FRAMES").deleteRecursively() }
        // The debug self-test writes a session of its own, which no other cap counts.
        root.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith("selftest_") && it.name !in protect }
            .filter { nowMs - it.lastModified() > SELF_TEST_LIFETIME_MS }
            .forEach { it.deleteRecursively() }
        return (before - sizeOf(root)).coerceAtLeast(0)
    }

    /**
     * Delete every retained clip and frame trace now, whatever the budget says, and keep every
     * record. [protect] names the run being written, if any.
     */
    fun clearEvidence(context: Context, protect: Set<String> = emptySet()): Long {
        val freed = clearEvidence(root(context), protect)
        if (freed > 0) remember(context, freed)
        return freed
    }

    @Synchronized
    internal fun clearEvidence(root: File, protect: Set<String> = emptySet()): Long {
        if (!root.isDirectory) return 0
        val before = sizeOf(root)
        for (run in footprints(root)) {
            if (run.name in protect) continue
            File(root, "${run.name}/$CLIPS").deleteRecursively()
            File(root, "${run.name}/$FRAMES").deleteRecursively()
        }
        return (before - sizeOf(root)).coerceAtLeast(0)
    }

    fun lastFreed(context: Context): Freed? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val bytes = prefs.getLong(KEY_FREED_BYTES, 0L)
        return if (bytes > 0) Freed(bytes, prefs.getLong(KEY_FREED_AT, 0L)) else null
    }

    private fun remember(context: Context, freed: Long) {
        Log.i(TAG, "evidence storage: freed ${DiagnosticsExportPlan.describeSize(freed)}; run records kept")
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_FREED_BYTES, freed).putLong(KEY_FREED_AT, System.currentTimeMillis()).apply()
        _revision.update { it + 1 }
    }

    /** Every run directory, newest first, with what each kind of evidence in it weighs. */
    internal fun footprints(root: File): List<EvidenceBudget.RunFootprint> {
        // Not DiagnosticsRecorder.runDirectories: that lists only runs with a record, and a run
        // killed before its first line could still hold clips.
        val names = root.listFiles().orEmpty()
            .filter { it.isDirectory && DiagnosticsArchivePlan.isRunDirectoryName(it.name) }.map { it.name }
        return DiagnosticsArchivePlan.sortedNewestFirst(names) { RunSequence.of(File(root, it)) }.map { run ->
            val directory = File(root, run.batchId)
            val clips = File(directory, CLIPS)
            val frames = File(directory, FRAMES)
            val clipBytes = sizeOf(clips)
            val frameBytes = sizeOf(frames)
            EvidenceBudget.RunFootprint(
                name = run.batchId,
                clipBytes = clipBytes,
                frameBytes = frameBytes,
                recordBytes = sizeOf(directory) - clipBytes - frameBytes,
                clipsArmed = File(clips, ARMED_MARKER).isFile
            )
        }
    }

    private fun sizeOf(file: File): Long =
        if (!file.exists()) 0L else file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
