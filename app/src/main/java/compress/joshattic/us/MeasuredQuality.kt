package compress.joshattic.us

import compress.joshattic.us.quality.QualityProbePolicy
import compress.joshattic.us.quality.RungEvidence
import compress.joshattic.us.quality.WindowScore
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * What the quality measurements of a video found, as text for its row.
 *
 * The Dec 8 2026 run left 82 originals alone with a sentence that listed the ratios tried and no
 * score, so a video that missed by a tenth of a point and one that missed by twenty read the same.
 * Scores are rounded down: a miss must never read as meeting the number beside it.
 */
object MeasuredQuality {

    /** The scores of an output whose own pixels passed: the lowest of each over its samples. */
    fun certified(windows: List<WindowScore>): String? {
        val scored = windows.filter(::decides)
        if (scored.isEmpty()) return null
        return "Measured quality: VMAF ${score(scored.minOf { it.mean })} on average, " +
            "${score(scored.minOf { it.p5 })} in the weakest 5% of frames and ${score(scored.minOf { it.min })} in the worst frame, " +
            "over ${counted(scored.size, "sample")}. " +
            "${bar(QualityProbePolicy.WINDOW_MEAN_MIN)}, ${bar(QualityProbePolicy.WINDOW_P5_MIN)} and ${bar(QualityProbePolicy.WINDOW_MIN_MIN)} are needed."
    }

    /** A finished copy that was measured and did not pass; null when its scores show no miss. */
    fun rejectedCopy(windows: List<WindowScore>): String? =
        Shortfall.of(windows)?.takeIf { it.missed }?.let { "The finished copy scored ${it.text}." }

    /** The try that came closest, for a video on which every bitrate that decided anything failed. */
    fun closestTry(rungs: List<RungEvidence>): String? {
        val failed = rungs.filter { it.measured && it.measuredVerdict == QualityProbePolicy.RungVerdict.FAILED }
        val (rung, miss) = failed
            .mapNotNull { rung -> Shortfall.of(rung.scores)?.takeIf { it.missed }?.let { rung to it } }
            .minWithOrNull(compareBy({ it.second.mean }, { it.second.p5 }, { it.second.min }, { -it.first.ratio }))
            ?: return null
        val tried = failed.map { (it.ratio * 1000).roundToInt() }.distinct().size
        return "Closest try: ${miss.text}, at ${(rung.ratio * 100).roundToInt()}% of the original's video bitrate. " +
            "${counted(tried, "bitrate")} ${if (tried == 1) "was" else "were"} tried."
    }

    /**
     * Why a measured video was left alone. Only the density is this file's own reading; that few bits
     * leave little to remove is what the measurements behind [QualityProbePolicy]'s healthy density say.
     */
    fun whyKept(bitsPerPixel: Double?): String {
        val limit = "This phone's video encoder could not keep the picture as close to the original as Perceptually Lossless asks in fewer bits."
        if (bitsPerPixel == null || bitsPerPixel <= 0.0 || bitsPerPixel >= QualityProbePolicy.PROBE_HEALTHY_SOURCE_BITS_PER_PIXEL) return limit
        return "$limit The video already uses only ${String.format(Locale.US, "%.3f", bitsPerPixel)} bits per pixel, which leaves little to remove."
    }

    /** How far the lowest scores fall short of each gate; 0 where a gate is met. */
    private class Shortfall(val mean: Double, val p5: Double, val min: Double, val text: String) {
        val missed: Boolean get() = mean > 0.0 || p5 > 0.0 || min > 0.0

        companion object {
            fun of(windows: List<WindowScore>): Shortfall? {
                val scored = windows.filter(::decides)
                if (scored.isEmpty()) return null
                val mean = scored.minOf { it.mean }
                val p5 = scored.minOf { it.p5 }
                val min = scored.minOf { it.min }
                // The average is named first when it misses: a miss there is about the whole picture,
                // while the other two can come from a few frames.
                val text = when {
                    mean < QualityProbePolicy.WINDOW_MEAN_MIN -> "an average VMAF of ${score(mean)} (${bar(QualityProbePolicy.WINDOW_MEAN_MIN)} needed)"
                    p5 < QualityProbePolicy.WINDOW_P5_MIN -> "VMAF ${score(p5)} in the weakest 5% of frames (${bar(QualityProbePolicy.WINDOW_P5_MIN)} needed)"
                    else -> "VMAF ${score(min)} in the worst frame (${bar(QualityProbePolicy.WINDOW_MIN_MIN)} needed)"
                }
                return Shortfall(
                    mean = (QualityProbePolicy.WINDOW_MEAN_MIN - mean).coerceAtLeast(0.0),
                    p5 = (QualityProbePolicy.WINDOW_P5_MIN - p5).coerceAtLeast(0.0),
                    min = (QualityProbePolicy.WINDOW_MIN_MIN - min).coerceAtLeast(0.0),
                    text = text
                )
            }
        }
    }

    /** A window with too few frames decides nothing, so its scores are not quoted. */
    private fun decides(w: WindowScore): Boolean =
        QualityProbePolicy.validScore(w) && w.comparedFrames >= QualityProbePolicy.MIN_COMPARED_FRAMES_PER_WINDOW

    // A hair is added first so that 95.5 stored as 95.49999999 does not read 95.4.
    private fun score(value: Double): String = String.format(Locale.US, "%.1f", floor(value * 10.0 + 1e-6) / 10.0)

    private fun bar(value: Double): String = if (value == floor(value)) value.toInt().toString() else value.toString()

    private fun counted(n: Int, noun: String): String = "$n $noun${if (n == 1) "" else "s"}"
}
