package compress.joshattic.us

import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Why a batch ended before every video in it was done. */
enum class BatchStopCause(
    /** Machine value: the session record's reason, and what the journal stores. */
    val code: String,
    /** What the user is told happened. */
    val explanation: String,
    /** What an unfinished row says. */
    val rowMessage: String
) {
    USER("user_cancelled", "You cancelled it.", "Cancelled before this video finished; no output was kept."),
    TIME_LIMIT(
        "background_time_limit",
        "Android limits background video processing to 6 hours a day, so the run was paused. Opening the app starts a new allowance.",
        "Not done: the run was paused before this video finished."
    ),
    FAILURE("batch_failed", "An unexpected error stopped it.", "Not done: the run stopped before this video finished."),
    PROCESS_ENDED("process_ended", "The app was closed while it was running.", "Not done: the app was closed before this video finished.");

    companion object {
        fun of(code: String?): BatchStopCause? = entries.firstOrNull { it.code == code }
    }
}

/** How a video ended: what its row needs to read the same after a restart. */
data class JournaledResult(
    val status: BatchItemStatus,
    val terminal: BatchTerminalResult?,
    val outputBytes: Long = 0L,
    val outputPath: String? = null,
    val outputMode: String? = null,
    val message: String? = null,
    val replacementOutcome: String? = null,
    val copySaved: Boolean? = null,
    val galleryCopySaved: Boolean = false,
    val measuredQuality: String? = null
) {
    /** An output that exists only inside the app: clearing or losing this row loses it. */
    val isUnsavedCopy: Boolean
        get() = outputPath != null && !galleryCopySaved && copySaved != true && status != BatchItemStatus.Replaced
}

/** One video of a run as the journal remembers it. */
data class JournaledVideo(
    val uri: String,
    val name: String,
    val sourceBytes: Long,
    val width: Int,
    val height: Int,
    val fps: Float,
    val durationMs: Long,
    /** One of this app's own outputs that the user did not ask to compress again, so no run works on it. */
    val alreadyCompressed: Boolean = false,
    /** Why the video is taken for such an output, whether or not it is left out. */
    val ownOutput: OwnOutput? = null,
    /** Times the process died while this video was being worked on, over every run that tried it. */
    val interruptions: Int = 0,
    /** Null until the video is done. */
    val result: JournaledResult? = null
)

/**
 * A run as its journal describes it.
 *
 * @param stop null only for a run that reached its end. A journal that simply breaks off belongs to
 *   a process that died, and reads as [BatchStopCause.PROCESS_ENDED].
 * @param interruptedReplacement the video whose original was being replaced when the process died,
 *   with the result it was about to have. Its file may already hold the output.
 */
data class JournaledRun(
    val batchId: String,
    val settings: Map<String, String>,
    val videos: List<JournaledVideo>,
    val stop: BatchStopCause? = null,
    val interruptedReplacement: Pair<Int, JournaledResult>? = null
)

/**
 * The journal's text: one record per line, a kind and its fields, closed by [END].
 *
 * The run and its videos are written once, in full, when it starts; from then on each step appends
 * one line. A process killed while appending leaves a line without its closing mark, which is
 * skipped: that step is then done again rather than half believed.
 */
internal object BatchJournalFormat {
    private const val MAGIC = "compressor-batch-journal"
    private const val VERSION = "1"
    private const val END = "."

    fun snapshot(run: JournaledRun): String = buildString {
        append(line(MAGIC, "version" to VERSION))
        append(line("run", "id" to run.batchId))
        run.settings.forEach { (key, value) -> append(line("setting", "key" to key, "value" to value)) }
        run.videos.forEachIndexed { index, video ->
            append(
                line(
                    "video", "i" to index, "uri" to video.uri, "name" to video.name, "bytes" to video.sourceBytes,
                    "w" to video.width, "h" to video.height, "fps" to video.fps, "ms" to video.durationMs,
                    "own" to video.alreadyCompressed.takeIf { it }, "ownBy" to video.ownOutput?.evidence?.code, "ownNote" to video.ownOutput?.note,
                    "died" to video.interruptions.takeIf { it > 0 }
                )
            )
            video.result?.let { append(ended(index, it)) }
        }
    }

    fun started(index: Int): String = line("start", "i" to index)
    fun replacing(index: Int, result: JournaledResult): String = result("replace", index, result)
    fun ended(index: Int, result: JournaledResult): String = result("end", index, result)
    fun published(index: Int): String = line("saved", "i" to index)
    fun stopped(cause: BatchStopCause): String = line("stop", "cause" to cause.code)
    fun finished(): String = line("finish")

    private fun result(kind: String, index: Int, r: JournaledResult) = line(
        kind, "i" to index, "status" to r.status.name, "terminal" to r.terminal?.name, "out" to r.outputBytes,
        "path" to r.outputPath, "mode" to r.outputMode, "message" to r.message, "replacement" to r.replacementOutcome,
        "copySaved" to r.copySaved, "inGallery" to r.galleryCopySaved.takeIf { it }, "quality" to r.measuredQuality
    )

    private fun line(kind: String, vararg fields: Pair<String, Any?>): String = buildString {
        append(kind)
        for ((key, value) in fields) {
            if (value == null) continue
            append('\t').append(key).append('=').append(URLEncoder.encode(value.toString(), "UTF-8"))
        }
        append('\t').append(END).append('\n')
    }

    private class Record(val kind: String, private val fields: Map<String, String>) {
        operator fun get(key: String): String? = fields[key]
        val index: Int? get() = fields["i"]?.toIntOrNull()
    }

    private fun parse(line: String): Record? {
        val parts = line.split('\t')
        if (parts.size < 2 || parts.last() != END) return null
        val fields = parts.subList(1, parts.size - 1).associate { part ->
            val at = part.indexOf('=')
            if (at < 0) return null
            part.substring(0, at) to URLDecoder.decode(part.substring(at + 1), "UTF-8")
        }
        return Record(parts.first(), fields)
    }

    private fun resultOf(record: Record): JournaledResult? {
        val status = BatchItemStatus.entries.firstOrNull { it.name == record["status"] } ?: return null
        // A result this build has no name for came from another build: the video is done again.
        val terminal = record["terminal"]?.let { name -> BatchTerminalResult.entries.firstOrNull { it.name == name } ?: return null }
        return JournaledResult(
            status = status,
            terminal = terminal,
            outputBytes = record["out"]?.toLongOrNull() ?: 0L,
            outputPath = record["path"],
            outputMode = record["mode"],
            message = record["message"],
            replacementOutcome = record["replacement"],
            copySaved = record["copySaved"]?.toBooleanStrictOrNull(),
            galleryCopySaved = record["inGallery"] == "true",
            measuredQuality = record["quality"]
        )
    }

    /** Null for text that is not a journal this build understands: never guessed at. */
    fun decode(text: String): JournaledRun? = runCatching {
        val records = text.lineSequence().filter { it.isNotEmpty() }.mapNotNull { runCatching { parse(it) }.getOrNull() }.toList()
        val head = records.firstOrNull() ?: return null
        if (head.kind != MAGIC || head["version"] != VERSION) return null

        var batchId: String? = null
        val settings = linkedMapOf<String, String>()
        val videos = sortedMapOf<Int, JournaledVideo>()
        var inFlight: Int? = null
        var replacing: Pair<Int, JournaledResult>? = null
        var stop: BatchStopCause? = null
        var finished = false
        for (record in records.drop(1)) {
            val index = record.index
            when (record.kind) {
                "run" -> batchId = record["id"]
                "setting" -> settings[record["key"] ?: continue] = record["value"] ?: ""
                "video" -> videos[index ?: continue] = JournaledVideo(
                    uri = record["uri"] ?: continue,
                    name = record["name"] ?: "",
                    sourceBytes = record["bytes"]?.toLongOrNull() ?: 0L,
                    width = record["w"]?.toIntOrNull() ?: 0,
                    height = record["h"]?.toIntOrNull() ?: 0,
                    fps = record["fps"]?.toFloatOrNull() ?: 0f,
                    durationMs = record["ms"]?.toLongOrNull() ?: 0L,
                    alreadyCompressed = record["own"] == "true",
                    ownOutput = OwnOutput.Evidence.of(record["ownBy"])?.let { OwnOutput(it, record["ownNote"] ?: "") },
                    interruptions = record["died"]?.toIntOrNull() ?: 0
                )
                "start" -> { inFlight = index; replacing = null; stop = null; finished = false }
                "replace" -> replacing = resultOf(record)?.let { (index ?: return@let null) to it }
                "end" -> {
                    val video = videos[index ?: continue] ?: continue
                    videos[index] = video.copy(result = resultOf(record) ?: continue)
                    if (inFlight == index) inFlight = null
                    if (replacing?.first == index) replacing = null
                }
                "saved" -> {
                    val video = videos[index ?: continue] ?: continue
                    videos[index] = video.copy(result = video.result?.copy(galleryCopySaved = true))
                }
                "stop" -> { stop = BatchStopCause.of(record["cause"]) ?: BatchStopCause.FAILURE; inFlight = null; replacing = null }
                "finish" -> { finished = true; stop = null; inFlight = null; replacing = null }
            }
        }
        // A gap in the list means a video's own line was lost: its index would name another video.
        if (batchId == null || videos.isEmpty() || videos.keys.toList() != videos.keys.indices.toList()) return null
        // No closing record: the process died. What it was working on may be why.
        inFlight?.let { index -> videos[index]?.let { videos[index] = it.copy(interruptions = it.interruptions + 1) } }
        JournaledRun(
            batchId = batchId,
            settings = settings,
            videos = videos.values.toList(),
            stop = stop ?: if (finished) null else BatchStopCause.PROCESS_ENDED,
            interruptedReplacement = replacing?.takeIf { it.first == inFlight }
        )
    }.getOrNull()
}

/**
 * What the app needs to give a run back after its process is gone.
 *
 * Until this existed a batch lived only in memory. On Dec 8 2026 the app left the screen in
 * multi-window, its process was killed, and 108 videos' worth of rows went with it: the finished
 * results, the copies not yet saved, and the list of what was still to do.
 *
 * Every write is synced before the batch moves on, and a journal that cannot be written costs only
 * the ability to resume: no method throws. The file names the user's videos, so it lives in
 * app-private storage, stays out of backups (`batch_journal` in the backup rules) and is never part
 * of a diagnostics export.
 */
class BatchJournal(private val file: File) {
    private var indexOf: Map<String, Int> = emptyMap()
    private var lastEnded: Pair<String, JournaledResult>? = null

    val exists: Boolean get() = file.isFile

    /** Replaces whatever was journaled before with [run], whole or not at all. */
    @Synchronized
    fun begin(run: JournaledRun): Boolean {
        indexOf = emptyMap()
        lastEnded = null
        val written = runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temp).use { out ->
                out.write(BatchJournalFormat.snapshot(run).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            temp.renameTo(file).also { if (!it) temp.delete() }
        }.getOrDefault(false)
        if (written) {
            indexOf = run.videos.withIndex().associate { (index, video) -> video.uri to index }
        } else {
            // The old journal describes a run that is over: better none than one that is wrong.
            discard()
        }
        return written
    }

    @Synchronized
    fun read(): JournaledRun? {
        val run = runCatching { file.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()?.let(BatchJournalFormat::decode)
        indexOf = run?.videos?.withIndex()?.associate { (index, video) -> video.uri to index }.orEmpty()
        return run
    }

    @Synchronized
    fun started(uri: String) {
        lastEnded = null
        append(uri) { BatchJournalFormat.started(it) }
    }

    /** Before the original of [uri] is opened for writing; [result] is what it becomes if that succeeds. */
    fun replacing(uri: String, result: JournaledResult) = append(uri) { BatchJournalFormat.replacing(it, result) }

    /** The result of [uri]. Said again unchanged, it is not written again. */
    @Synchronized
    fun ended(uri: String, result: JournaledResult) {
        if (lastEnded == uri to result) return
        append(uri) { BatchJournalFormat.ended(it, result) }
        lastEnded = uri to result
    }

    /** The output of [uri] is in the gallery: nothing of it is only in the app any more. */
    fun published(uri: String) = append(uri) { BatchJournalFormat.published(it) }

    @Synchronized
    fun stopped(cause: BatchStopCause) = write(BatchJournalFormat.stopped(cause))

    @Synchronized
    fun finished() = write(BatchJournalFormat.finished())

    @Synchronized
    fun discard() {
        indexOf = emptyMap()
        lastEnded = null
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
    }

    @Synchronized
    private fun append(uri: String, line: (Int) -> String) {
        indexOf[uri]?.let { write(line(it)) }
    }

    /** Only onto a journal this process wrote or read: anything else belongs to no known run. */
    private fun write(line: String) {
        if (indexOf.isEmpty() || !file.isFile) return
        runCatching {
            FileOutputStream(file, true).use { out ->
                // On a line of its own, whatever a killed process left at the end of the last one.
                out.write(("\n" + line).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
        }
    }

    companion object {
        const val DIRECTORY = "batch_journal"
        fun inFilesDir(filesDir: File): BatchJournal = BatchJournal(File(filesDir, "$DIRECTORY/run-v1.log"))
    }
}

/**
 * Runs [block] off the calling thread and to its end, in a coroutine that may have been cancelled.
 *
 * The two contexts are nested on purpose. `withContext(NonCancellable + Dispatchers.IO)` does run
 * the block, but it changes dispatcher, and the way back into a cancelled coroutine then throws: in
 * a `finally`, everything after it would be skipped.
 */
internal suspend fun <T> ioToTheEnd(block: () -> T): T = withContext(NonCancellable) { withContext(Dispatchers.IO) { block() } }
