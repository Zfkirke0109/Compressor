package compress.joshattic.us

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Pure presentation-timeline comparison, separate from quality evidence.
 *
 * Two timelines match only frame for frame: the same number of frames, and every output
 * presentation time within [compare]'s tolerance of the source's once each timeline is measured
 * from its own first frame (a uniform origin shift, such as an edit list or a trimmed start, is
 * not frame loss). There is no count tolerance: one missing frame is a mismatch at any length,
 * and a retimed middle frame is a mismatch even when the count and duration agree. A timeline
 * with a repeated or reversed presentation time is ambiguous and never matches.
 *
 * Every sample counts, whether or not the source's edit list presents it. MediaExtractor, which
 * both timelines are read with, lists the whole sample table, and a player built on it can show
 * what it lists: to such a player a candidate that holds only what an edit list presents is that
 * many frames short, and frames it does not hold were compared by nothing. Decided November 12
 * (docs/DEVICE_VALIDATION.md, section 6): such a source keeps its original.
 */
object MediaTimelineEvidence {
    data class Result(val matches: Boolean, val sourceFrames: Int, val outputFrames: Int,
        val sourceOriginUs: Long? = null, val outputOriginUs: Long? = null,
        val maxSkewUs: Long = 0, val firstMismatch: Int? = null, val reason: String? = null,
        val firstVideoPtsToRestoreUs: Long? = null)

    fun compare(source: LongArray, output: LongArray, toleranceUs: Long = 1000): Result {
        require(toleranceUs >= 0)
        val sourceOrigin = source.firstOrNull()
        val outputOrigin = output.firstOrNull()
        fun result(matches: Boolean, maxSkew: Long = 0, first: Int? = null, reason: String? = null) =
            Result(matches, source.size, output.size, sourceOrigin, outputOrigin, maxSkew, first, reason)
        if (source.isEmpty() || output.isEmpty()) return result(false, reason = "empty timeline")
        strictlyIncreasingViolation(source)?.let { return result(false, first = it, reason = "source presentation times repeat or reverse") }
        strictlyIncreasingViolation(output)?.let { return result(false, first = it, reason = "output presentation times repeat or reverse") }
        var maxSkew = 0L
        var firstMismatch: Int? = null
        for (i in 0 until minOf(source.size, output.size)) {
            val skew = kotlin.math.abs((source[i] - sourceOrigin!!) - (output[i] - outputOrigin!!))
            if (skew > maxSkew) maxSkew = skew
            if (skew > toleranceUs && firstMismatch == null) firstMismatch = i
        }
        if (source.size != output.size) {
            return result(false, maxSkew, firstMismatch ?: minOf(source.size, output.size),
                "frame count ${source.size} -> ${output.size}")
        }
        return if (firstMismatch == null) result(true, maxSkew)
        else {
            // Media3 1.11's MuxerWrapper zeroes the first video PTS, and no other, when audio is
            // present (Media3MuxerObservationTest runs it and holds this branch against what it
            // writes). Identify that exact pattern while continuing to reject the original candidate.
            val restore = sourceOrigin?.takeIf { origin ->
                firstMismatch == 1 && outputOrigin == 0L && origin > toleranceUs &&
                    origin < output[1] && (1 until source.size).all { i ->
                        kotlin.math.abs(source[i] - output[i]) <= toleranceUs
                    }
            }
            result(false, maxSkew, firstMismatch, "frame $firstMismatch retimed beyond ${toleranceUs}us")
                .copy(firstVideoPtsToRestoreUs = restore)
        }
    }

    private fun strictlyIncreasingViolation(pts: LongArray): Int? =
        (1 until pts.size).firstOrNull { pts[it] <= pts[it - 1] }
    /** Complete compressed-sample presentation timeline; no pixels or sample payloads retained. */
    fun inspect(context: Context, source: Uri, output: File, cancellationCheck: () -> Unit = {}): Result = try {
        compare(read(context, source, cancellationCheck), read(context, Uri.fromFile(output), cancellationCheck))
    } catch (e: CancellationException) {
        throw e
    } catch (e: TrackReadLimit.Reached) {
        Result(false, 0, 0, reason = "timeline unavailable: ${e.message}")
    } catch (e: Exception) {
        Result(false, 0, 0, reason = "timeline unavailable: ${e.javaClass.simpleName}")
    }

    private fun read(context: Context, uri: Uri, cancellationCheck: () -> Unit): LongArray {
        cancellationCheck()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val videos = (0 until extractor.trackCount).filter {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            require(videos.size == 1) { "exactly one video track required" }
            extractor.selectTrack(videos.single())
            val limit = TrackReadLimit.of(extractor.getTrackFormat(videos.single()), "the video's timestamps")
            val points = ArrayList<Long>()
            while (extractor.sampleTime >= 0) {
                require(points.size < 1_000_000) { "timeline sample budget exceeded" }
                if (points.size % 1024 == 0) {
                    cancellationCheck()
                    limit.check()
                    check(!Thread.currentThread().isInterrupted) { "timeline interrupted" }
                }
                points.add(extractor.sampleTime)
                if (!extractor.advance()) break
            }
            // Extractor emits compressed samples in decode order when B-frames are present.
            // The pure comparator consumes presentation order and rejects duplicate timestamps.
            return points.toLongArray().apply { sort() }
        } finally { extractor.release() }
    }

}
