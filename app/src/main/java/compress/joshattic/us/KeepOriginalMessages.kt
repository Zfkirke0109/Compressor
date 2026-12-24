package compress.joshattic.us

import compress.joshattic.us.quality.SizeGateEvidence
import java.util.Locale

/**
 * What the user is told when a Perceptually Lossless run keeps a file as-is WITHOUT a measured
 * rejection, and on what basis.
 *
 * Until b163 every such file read "Already optimal — original retained" followed by the plan's
 * reason, for example "Source is already heavily compressed; a re-encode would visibly lose
 * quality". That sentence claims a perceptual fact that nothing measured. In batch_1790270611232
 * it was shown for twelve 8K sources that cannot be pixel-scored on this device at all, and for
 * four files whose probe export timed out. The rule now: a keep-original message names its basis,
 * and only a measurement may say "visibly".
 *
 * Pure, so every wording is unit-tested.
 */
object KeepOriginalMessages {

    /**
     * @param reason the plan's remux reason (the heuristic that decided), or null.
     * @param evidencePreferred the learning engine's class-level latch decided.
     * @param probedRatios ratios the probe ladder attempted on THIS file, if any.
     * @param probeDetail the ladder's own summary of what it measured, if it ran.
     * @param pixelCertifiableBlockReason why this file cannot be pixel-scored at all, if so
     *   (a CertificationStatus.SKIPPED_* value), else null.
     */
    fun upFront(
        reason: String?,
        evidencePreferred: Boolean,
        probedRatios: List<Double>,
        probeDetail: String?,
        pixelCertifiableBlockReason: String?,
        sizeGateBasis: String? = null
    ): String {
        val why = reason?.let { softenUnmeasuredClaim(it) } ?: "No re-encode was planned."
        return "Kept original, no copy written. $why " +
            basis(evidencePreferred, probedRatios, probeDetail, pixelCertifiableBlockReason, sizeGateBasis)
    }

    /** The user-facing reason when a probe-proven rung is predicted not to be smaller. */
    const val SIZE_GATE_REASON = "Re-encoding would not make this file smaller."

    /**
     * The basis when the size prediction kept the original. Says what the probe rung measured, how
     * it stood against the bar and the selection margin, on how many of its planned windows, and
     * that the size was predicted and where its overshoot came from.
     *
     * Only a rung that cleared the selection margin "passed". A marginal rung cleared the bar and
     * nothing more: b287 job_8227cd6d6a43 was kept on predicted size after a marginal 0.97 on one
     * window, and read "pixel probes passed at 0.97" (SizeGateEvidence).
     */
    fun sizeGateBasis(gate: SizeGateEvidence): String {
        val ratio = "%.2f".format(Locale.US, gate.assessedRatio)
        val windows = "${gate.measuredWindows} of ${gate.plannedWindows} planned window${if (gate.plannedWindows == 1) "" else "s"}"
        val quality = when (gate.rungVerdict) {
            SizeGateEvidence.PASSED -> "pixel probes passed at $ratio on $windows"
            SizeGateEvidence.MARGINAL ->
                "the $ratio probe cleared the Perceptually Lossless bar on $windows but not the selection margin " +
                    "(marginal), so no ratio was selected on quality"
            else -> "the $ratio probe was the rung assessed, and its verdict was not recorded"
        }
        val origin = if (gate.overshootMeasured) "measured on this file's probe clips, less a margin" else "learned for this device and content class; this file's probes gave too few windows"
        return "Basis: $quality; the size prediction decided. " +
            "At that rate the re-encode is predicted at ${mb(gate.predictedBytes)} against the ${mb(gate.sourceBytes)} original " +
            "(encoder overshoot ×${"%.2f".format(Locale.US, gate.overshoot)}, $origin), so it would not be smaller. " +
            "The quality was measured on sampled windows; the size was predicted."
    }

    /** The basis sentence alone, for records and tests. */
    fun basis(
        evidencePreferred: Boolean,
        probedRatios: List<Double>,
        probeDetail: String?,
        pixelCertifiableBlockReason: String?,
        sizeGateBasis: String? = null
    ): String = when {
        // A measured rung (passed, or only marginal) that the size prediction overruled. Checked
        // first: whatever inference or class history proposed, this is what decided.
        sizeGateBasis != null -> sizeGateBasis
        evidencePreferred ->
            "Basis: earlier measured failures for this device and content class (learned), not a measurement of this file."
        probedRatios.isEmpty() && pixelCertifiableBlockReason != null ->
            "Basis: heuristic. This file cannot be pixel-measured on this device: ${describeBlock(pixelCertifiableBlockReason)}."
        probedRatios.isEmpty() ->
            "Basis: heuristic. This file was not pixel-measured (${probeDetail?.let(::shorten) ?: "no probe ran"})."
        else ->
            "Basis: heuristic. Probes at ${probedRatios.joinToString(", ") { "%.2f".format(java.util.Locale.US, it) }} " +
                "produced no measurement that could decide it" +
                (probeDetail?.let { " (${shorten(it)})" } ?: "") + "."
    }

    /**
     * A heuristic reason may not assert what the user would see. "would visibly lose quality"
     * becomes "is predicted to lose quality"; measured wording stays only where a measurement
     * produced it (the SKIPPED_WOULD_DEGRADE path never comes through here).
     */
    internal fun softenUnmeasuredClaim(reason: String): String =
        reason
            .replace("a re-encode would visibly lose quality", "a re-encode is predicted to lose quality")
            .replace("kept exact stream copy", "the original is kept")

    private fun describeBlock(blockReason: String): String = when (blockReason) {
        CertificationStatus.SKIPPED_HDR -> "HDR has no validated quality model"
        CertificationStatus.SKIPPED_CODEC_DOWNGRADE -> "the output codec would be a downgrade from the source's"
        CertificationStatus.SKIPPED_VMAF_UNAVAILABLE -> "the VMAF scorer is not available on this device build"
        CertificationStatus.SKIPPED_GEOMETRY_ABOVE_CAP -> "its resolution is above the 4K scoring limit"
        else -> blockReason
    }

    /** Long enough for one cause told in full. */
    private const val MAX_DETAIL = 220

    private fun mb(bytes: Long) = String.format(Locale.US, "%,.1f MB", bytes / 1e6)

    private fun shorten(detail: String): String {
        val cut = detail.indexOf(" — ")
        val head = if (cut > 0) detail.substring(0, cut) else detail
        return if (head.length > MAX_DETAIL) head.substring(0, MAX_DETAIL - 3) + "..." else head
    }
}
