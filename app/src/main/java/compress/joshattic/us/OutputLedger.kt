package compress.joshattic.us

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** One file this app made by encoding another one again. It names neither of them. */
data class MadeFile(
    val bytes: Long,
    /** [SourceFingerprint] of the file; null when only the record of an older run tells of it ([RunHistory]). */
    val fingerprint: String?,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val sourceBytes: Long,
    val madeAtMs: Long,
    /** The preset, when it was a lossy one. */
    val lossyMode: String? = null,
    /** How many times this app has encoded the video, this time included, and what it weighed before the first. */
    val rounds: Int = 1,
    val firstBytes: Long = sourceBytes
) {
    /** This file as made from [source], itself one of the app's own. */
    fun after(source: MadeFile?): MadeFile =
        if (source == null) this else copy(rounds = source.rounds + 1, firstBytes = source.firstBytes)
}

/**
 * What this app has made, so that one of its own files is recognised by what is in it.
 *
 * Until this existed only the name was looked at (`…_Compressed.mp4`), and a file that replaced its
 * original has the original's name. On Dec 8 2026 the app compressed its own outputs again, one
 * video three times over (960.1, 727.8, 694.4, then 541.9 MB), each round measured only against the
 * one before it.
 *
 * One JSON line for each file, about 200 bytes, the newest [MAX_FILES] of them. It is written before
 * an original is replaced, so a process that dies in between leaves no output unaccounted for. No
 * method throws: a ledger that cannot be read or written costs the recognition and nothing else.
 *
 * @param history what the records of earlier runs tell of files made before there was a ledger. Read
 *   once, when there is none on disk yet.
 */
class OutputLedger(private val file: File, private val history: () -> List<MadeFile> = { emptyList() }) {
    private var known: MutableMap<Long, MutableList<MadeFile>>? = null

    /** Reads the ledger, or makes it from [history]. Everything else does so by itself when it must. */
    @Synchronized
    fun open() { loaded() }

    @get:Synchronized
    val size: Int get() = loaded().values.sumOf { it.size }

    /**
     * The entry of a file of [bytes], or null when this app did not make it. [fingerprint] is asked
     * for only when a file of exactly this size was made, which spares nearly every file the reading.
     *
     * An entry without a fingerprint is matched by its picture and length instead. Two videos that
     * agree on these and on every digit of their size are the same video for any purpose here; over
     * the Dec 8 2026 capture that rule named 52 sources in 7 runs, and all 6 of them that a full
     * hash could confirm were the files it said.
     */
    @Synchronized
    fun find(bytes: Long, width: Int, height: Int, durationMs: Long, fingerprint: () -> String?): MadeFile? {
        val sameSize = loaded()[bytes] ?: return null
        val read by lazy(LazyThreadSafetyMode.NONE) { runCatching(fingerprint).getOrNull() }
        return sameSize.lastOrNull { made ->
            if (made.fingerprint != null) made.fingerprint == read
            else made.width == width && made.height == height && abs(made.durationMs - durationMs) <= SAME_LENGTH_MS
        }
    }

    @Synchronized
    fun remember(made: MadeFile) {
        if (made.bytes <= 0L) return
        add(loaded(), made)
        runCatching {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { out ->
                // On a line of its own, whatever a killed process left at the end of the last one.
                out.write(("\n" + encode(made) + "\n").toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
        }
    }

    private fun loaded(): MutableMap<Long, MutableList<MadeFile>> = known ?: load().also { known = it }

    private fun load(): MutableMap<Long, MutableList<MadeFile>> {
        val onDisk = runCatching {
            file.takeIf { it.isFile }?.useLines { lines -> lines.filter { it.isNotEmpty() }.mapNotNull(::decode).toList() }
        }.getOrNull()
        val made = onDisk ?: runCatching(history).getOrDefault(emptyList())
        if (onDisk == null || onDisk.size > MAX_FILES) replace(made.takeLast(MAX_FILES))
        return linkedMapOf<Long, MutableList<MadeFile>>().also { all -> made.takeLast(MAX_FILES).forEach { add(all, it) } }
    }

    /** The whole ledger, or what was there before it. */
    private fun replace(all: List<MadeFile>) {
        runCatching {
            file.parentFile?.mkdirs()
            val fresh = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(fresh).use { out ->
                all.forEach { out.write((encode(it) + "\n").toByteArray(Charsets.UTF_8)) }
                out.fd.sync()
            }
            if (!fresh.renameTo(file)) fresh.delete()
        }
    }

    companion object {
        /** Excluded from cloud backups, and carried to a new phone, where the videos go too: see the backup rules. */
        const val DIRECTORY = "history"

        /** 15 files a day for more than three years, in about 4 MB. */
        const val MAX_FILES = 20_000

        /** The same file's length was read as 1505860 ms once and 1505861 ms the next time. */
        const val SAME_LENGTH_MS = 100L

        fun inFilesDir(filesDir: File, history: () -> List<MadeFile>): OutputLedger =
            OutputLedger(File(filesDir, "$DIRECTORY/outputs-v1.jsonl"), history)

        private fun add(all: MutableMap<Long, MutableList<MadeFile>>, made: MadeFile) {
            val sameSize = all.getOrPut(made.bytes) { mutableListOf() }
            // Made again from the same source, which gives the same file: only when is news.
            sameSize.removeAll { it.fingerprint == made.fingerprint && it.width == made.width && it.height == made.height && it.durationMs == made.durationMs }
            sameSize += made
        }

        internal fun encode(made: MadeFile): String = JsonText.line(
            linkedMapOf(
                "bytes" to made.bytes, "fp" to made.fingerprint, "w" to made.width, "h" to made.height, "ms" to made.durationMs,
                "from" to made.sourceBytes, "at" to made.madeAtMs, "lossy" to made.lossyMode, "rounds" to made.rounds, "first" to made.firstBytes
            ).filterValues { it != null }
        )

        /** Null for a line this build does not understand, or one that was cut off. */
        internal fun decode(line: String): MadeFile? = runCatching {
            val fields = JsonText.parse(line) as Map<*, *>
            fun number(key: String) = fields[key] as Long
            val from = number("from")
            MadeFile(
                bytes = number("bytes"), fingerprint = fields["fp"] as String?,
                width = number("w").toInt(), height = number("h").toInt(), durationMs = number("ms"),
                sourceBytes = from, madeAtMs = number("at"), lossyMode = fields["lossy"] as String?,
                rounds = (fields["rounds"] as Long? ?: 1L).toInt(), firstBytes = fields["first"] as Long? ?: from
            )
        }.getOrNull()
    }
}

/** Why a selected video is taken for one of this app's own outputs, and what is known of it. */
data class OwnOutput(val evidence: Evidence, val note: String) {
    enum class Evidence(
        /** What a run's record and the journal call it. */
        val code: String
    ) {
        /** The app's own record of the files it made. */
        LEDGER("output_ledger"),
        /** Nothing but how the file is named. */
        NAME("file_name");

        companion object { fun of(code: String?): Evidence? = entries.firstOrNull { it.code == code } }
    }

    companion object {
        /** A file the app has no record of: another copy of it may have been made elsewhere, or be somebody else's. */
        val NAMED = OwnOutput(Evidence.NAME, "Its name ends the way this app names a finished copy.")

        fun of(made: MadeFile, zone: TimeZone = TimeZone.getDefault()): OwnOutput {
            val date = SimpleDateFormat("MMM d, yyyy", Locale.US).apply { timeZone = zone }.format(Date(made.madeAtMs))
            val mode = made.lossyMode?.let { " in the lossy $it mode" } ?: ""
            val sizes = "${SizeText.bytes(made.firstBytes)} became ${SizeText.bytes(made.bytes)}."
            return OwnOutput(
                Evidence.LEDGER,
                if (made.rounds > 1) "This app has compressed this video ${if (made.rounds == 2) "twice" else "${made.rounds} times"}, last$mode on $date: $sizes"
                else "This app made this file$mode on $date: $sizes"
            )
        }
    }
}

/**
 * Reads back what earlier runs wrote down about themselves (`diagnostics/<run>/session.jsonl`), for
 * the parts of the app that began to remember things only later.
 */
internal object RunHistory {

    /** Every file those runs made and kept, oldest first. None of them has a fingerprint. */
    fun madeFiles(root: File): List<MadeFile> {
        val made = mutableListOf<MadeFile>()
        forEachRecord(root, "\"job\"") { record ->
            if (record["eventType"] != "job" || record["finalAccepted"] != true || record["wasStreamCopy"] == true) return@forEachRecord
            fun number(key: String): Long = (record[key] as? Number)?.toLong() ?: 0L
            val file = MadeFile(
                bytes = number("outputSize"), fingerprint = null,
                width = number("w").toInt(), height = number("h").toInt(), durationMs = number("durationMs"),
                sourceBytes = number("sourceSize"), madeAtMs = number("timestampMs"),
                lossyMode = (record["effectiveMode"] as? String)?.takeIf { it != BatchQualityPreset.ORIGINAL.label }
            )
            if (file.bytes <= 0L || file.sourceBytes <= 0L) return@forEachRecord
            made += file.after(made.lastOrNull {
                it.bytes == file.sourceBytes && it.width == file.width && it.height == file.height &&
                    abs(it.durationMs - file.durationMs) <= OutputLedger.SAME_LENGTH_MS
            })
        }
        return made
    }

    /** Hands [use] each record with [marker] in its text, run by run from the oldest. A line that cannot be read is passed over. */
    fun forEachRecord(root: File, marker: String, use: (Map<*, *>) -> Unit) {
        val runs = DiagnosticsRecorder.runDirectories(root).associateBy { it.name }
        DiagnosticsArchivePlan.sortedNewestFirst(runs.keys.toList()) { RunSequence.of(runs.getValue(it)) }.reversed().forEach { run ->
            runCatching {
                File(runs.getValue(run.batchId), "session.jsonl").takeIf { it.isFile }?.useLines { lines ->
                    lines.filter { marker in it }.forEach { line ->
                        (runCatching { JsonText.parse(line) }.getOrNull() as? Map<*, *>)?.let(use)
                    }
                }
            }
        }
    }
}
