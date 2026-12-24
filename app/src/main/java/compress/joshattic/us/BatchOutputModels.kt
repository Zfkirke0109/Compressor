package compress.joshattic.us

import java.util.Locale

enum class MetadataPrivacyMode(
    val label: String,
    val description: String,
    val removeDate: Boolean,
    val removeLocation: Boolean
) {
    PRESERVE_ALL(
        "Preserve all metadata",
        "Keep source date and location where Android allows.",
        removeDate = false,
        removeLocation = false
    ),
    REMOVE_LOCATION(
        "Remove location only",
        "Keep dates, omit GPS/location metadata.",
        removeDate = false,
        removeLocation = true
    ),
    REMOVE_DATE(
        "Remove date only",
        "Keep location, omit source date/time metadata.",
        removeDate = true,
        removeLocation = false
    ),
    REMOVE_DATE_LOCATION(
        "Remove location + date",
        "Omit source date/time and GPS/location metadata.",
        removeDate = true,
        removeLocation = true
    ),
    KEEP_TECHNICAL(
        "Keep camera/video technical metadata",
        "Keep codec, rotation, and color behavior; omit private date/location.",
        removeDate = true,
        removeLocation = true
    ),
    PRIVACY_SHARING(
        "Privacy mode for sharing",
        "Prepare a sharing copy without source date or GPS/location.",
        removeDate = true,
        removeLocation = true
    );

    val summary: String
        get() = when {
            removeDate && removeLocation -> "source date/location omitted"
            removeDate -> "source date omitted"
            removeLocation -> "source location omitted"
            else -> "source metadata preserved"
        }

    companion object {
        fun fromLabel(label: String): MetadataPrivacyMode {
            return entries.firstOrNull { it.label == label } ?: PRESERVE_ALL
        }
    }
}

enum class BatchPresetOption(val label: String) {
    S26_BEST("S26 Ultra Best Quality"),
    S26_STORAGE("S26 Ultra Storage Saver"),
    S23_BEST("S23 Ultra Best Quality"),
    S23_STORAGE("S23 Ultra Storage Saver"),
    SOCIAL("Social Upload"),
    ARCHIVE("Archive Mode"),
    HDR_SAFE("HDR Safe Mode");

    companion object {
        fun forDevice(profile: DeviceCapabilityProfile): List<BatchPresetOption> = when {
            profile.isGalaxyS26Ultra -> listOf(S26_BEST, S26_STORAGE, SOCIAL, ARCHIVE, HDR_SAFE)
            profile.isGalaxyS23Ultra -> listOf(S23_BEST, S23_STORAGE, SOCIAL, ARCHIVE, HDR_SAFE)
            else -> listOf(SOCIAL, ARCHIVE, HDR_SAFE)
        }

        fun fromLabel(label: String): BatchPresetOption? {
            return entries.firstOrNull { it.label == label }
        }
    }
}

data class CompressionRecommendation(
    val title: String,
    val expectedSavings: String,
    val qualityRisk: String,
    val reason: String,
    val qualityPreset: String,
    val codecOption: String,
    val frameRateOption: String
) {
    val summary: String
        get() = "Recommended: $title • Expected savings: $expectedSavings • Quality risk: $qualityRisk"
}

data class OutputVerificationReport(
    val verdict: String,
    val playability: String,
    val video: String,
    val fps: String,
    val videoBitrate: String,
    val videoCodec: String,
    val audioCodec: String,
    val audioDetails: String,
    val audioBitrate: String,
    val hdr: String,
    val colorStandard: String,
    val colorRange: String,
    val mediaStoreDate: String,
    val mp4Date: String,
    val location: String,
    val rotation: String,
    val fileSize: String,
    val replacementSafe: Boolean,
    val replacementBlockReason: String? = null,
    val criticalFieldsComplete: Boolean = false,
    val verified: Boolean = false,
    val durationParity: String = "",
    // What happened to the audio, stated separately from the video verdict: see AudioPreservation.
    // A Perceptually Lossless verdict is a claim about the pixels; the audio is either a proven
    // bit-identical copy, or it was re-encoded and NOT validated as perceptually lossless.
    val audioBasis: String? = null,
    // True only when a Perceptually Lossless output failed SOLELY on the inferred video
    // bitrate floor — every structural, color, audio, timing, and metadata check passed.
    // That one case may be re-judged by sampled pixel certification (measured pixels
    // outrank the inferred floor); any other failure combination is terminal.
    val failedOnlyOnVideoBitrateFloor: Boolean = false,
    // True ONLY when sampled on-device VMAF actually measured this output against its source and
    // those measured windows passed. It is NOT set by probe eligibility, and NOT set when
    // certification was merely unavailable (decoder/geometry/alignment failure) and the encode was
    // accepted structurally at the codec-default ratio. Defaults false so any path that does not
    // explicitly prove pixels stays honest — the "Verified" wording is chosen from this flag.
    val pixelCertified: Boolean = false,
    // The predicate names that actually failed, taken from the SAME [VerificationChecks] instance
    // that produced [verdict]. Authoritative — [failingChecks] prefers it over any reconstruction.
    //
    // Nullable on purpose: an EMPTY authoritative list ("derived, and nothing failed") must not be
    // confused with an ABSENT one ("this report was built without a derivation"). Treating empty as
    // absent sent passing reports down the text-scanning fallback, which knows nothing about
    // verification scopes and flagged the deliberate H.264 -> HEVC codec change — so the first two
    // outputs ever to pass Perceptually Lossless were recorded as `failedChecks: ["videoCodec"]`
    // while also being verified, pixel-certified and replacement-safe.
    //   null - no scope-based derivation (legacy/synthetic report, or a mode with no scope)
    //   []   - derived: every predicate in scope passed
    //   [..] - derived: these predicates failed
    val failedChecks: List<String>? = null,
    // Predicates that do not hold and that this mode's verdict does not judge
    // (VerificationChecks.differencesOutside): a Perceptually Lossless transcode changes the video
    // codec, a lossy mode may also change a portrait source's coded orientation. They describe the
    // output; they are never failed checks. Null on a report built without a derivation.
    val unjudgedDifferences: List<String>? = null,
    val structuralEvidence: Map<String, Any?> = emptyMap()
) {
    /**
     * Names of the per-field checks that did NOT pass, for diagnosing a rejection.
     *
     * `OutputVerifier` renders each field as human text ending in `statusSuffix()` — "ok" when the
     * check passed, "warn" when it did not — but only the overall verdict was ever logged. That
     * made a failed verification undiagnosable from a capture, which is exactly what happened to
     * two pixel-proven outputs in the 2026-08-13 S23 Ultra batch.
     *
     * Reads the rendered strings rather than re-deriving the predicates deliberately: duplicating
     * the pass/fail logic here would let this drift out of step with the real decision, and a
     * diagnostic that disagrees with the verdict is worse than none. Fields that carry no status
     * suffix (free-text metadata lines) simply never appear.
     */
    fun failingChecks(): List<String> {
        // Authoritative path: the predicates the verdict itself was computed from. An empty list
        // is an answer ("nothing failed"), not a missing one, so it returns here too.
        failedChecks?.let { return it }

        // Fallback for reports built without [failedChecks] (legacy records, synthetic fixtures).
        // It must recognise the three ways a failure hides in rendered text, because scanning only
        // for a "warn" suffix is exactly what produced "failing=none-identified" on-device:
        //   1. a "warn" status suffix          - the obvious case
        //   2. the literal "unverified"        - what the date/location labels say on failure
        //   3. a transition with no suffix     - NOT_EXPOSED renders "a -> b" with neither ok nor
        //      warn, yet anything other than MATCH fails the verdict
        // Purely informational fields (videoBitrate, fileSize) carry no status and are excluded;
        // flagging them would bury the real cause in noise.
        return buildList {
            fun suffixed(name: String, rendered: String) {
                if (rendered.trimEnd().endsWith("warn")) add(name)
            }
            fun labelled(name: String, rendered: String) {
                if (rendered.trim().equals("unverified", ignoreCase = true)) add(name)
            }
            fun transition(name: String, rendered: String) {
                val t = rendered.trimEnd()
                if (t.endsWith("warn")) add(name)
                else if (t.contains("->") && !t.endsWith("ok")) add(name)
            }
            suffixed("video", video)
            transition("fps", fps)
            suffixed("videoCodec", videoCodec)
            suffixed("audioCodec", audioCodec)
            suffixed("audioDetails", audioDetails)
            suffixed("audioBitrate", audioBitrate)
            suffixed("hdr", hdr)
            suffixed("colorStandard", colorStandard)
            suffixed("colorRange", colorRange)
            suffixed("rotation", rotation)
            suffixed("durationParity", durationParity)
            labelled("mediaStoreDate", mediaStoreDate)
            labelled("mp4Date", mp4Date)
            labelled("location", location)
        }
    }

    val summaryLines: List<String>
        get() = listOf(
            "Verdict: $verdict",
            "Playability: $playability",
            "Video: $video",
            "FPS: $fps",
            "Video bitrate: $videoBitrate",
            "Codec: $videoCodec",
            "Audio: $audioCodec",
            "Audio details: $audioDetails",
            "Audio bitrate: $audioBitrate",
            "HDR/color: $hdr",
            "Color standard: $colorStandard",
            "Color range: $colorRange",
            "MediaStore date: $mediaStoreDate",
            "MP4/retriever date: $mp4Date",
            "Location: $location",
            "Rotation: $rotation",
            "Size: $fileSize"
        ) + (if (durationParity.isNotBlank()) listOf("Duration/frames: $durationParity") else emptyList()) +
            (audioBasis?.let { listOf("Audio preservation: $it") } ?: emptyList())

    /**
     * Records whether sampled pixel scoring ACTUALLY certified this output, and qualifies the
     * Perceptually Lossless success wording accordingly.
     *
     * Only the unqualified PL success verdict is ever rewritten: remux, lossy-mode, "Unverified" and
     * failure verdicts pass through untouched. A verdict is never UPGRADED — passing
     * [pixelCertified] = true cannot turn a structural/failed verdict into a pixel-certified one; it
     * only preserves the existing full claim when pixels genuinely backed it. This keeps the strong
     * wording reserved for outputs whose pixels were measured and passed.
     */
    fun withCertificationBasis(pixelCertified: Boolean): OutputVerificationReport {
        if (verdict != PERCEPTUALLY_LOSSLESS_VERIFIED) return copy(pixelCertified = pixelCertified)
        return copy(
            pixelCertified = pixelCertified,
            verdict = if (pixelCertified) PERCEPTUALLY_LOSSLESS_VERIFIED else PERCEPTUALLY_LOSSLESS_STRUCTURAL_ONLY
        )
    }

    companion object {
        /** Full claim: structural checks passed AND sampled pixels were measured and passed. */
        const val PERCEPTUALLY_LOSSLESS_VERIFIED = "Perceptually Lossless Verified"

        /**
         * Structural checks passed but NO pixels were sampled (source above the VMAF scoring cap,
         * VMAF unavailable on this device/ABI, or certification produced no measured evidence). The
         * encode is still accepted under the existing rules — this wording just refuses to imply
         * perceptual proof that was never obtained.
         */
        const val PERCEPTUALLY_LOSSLESS_STRUCTURAL_ONLY =
            "Perceptually Lossless — structural checks only (pixels not sampled)"
    }
}

data class BatchItemMetrics(
    val operationLabel: String,
    val elapsedMs: Long,
    val outputBytes: Long,
    val savedBytes: Long,
    val thermalStart: String,
    val thermalEnd: String,
    val batteryStart: Int?,
    val batteryEnd: Int?,
    val cooldownMs: Long
) {
    val elapsedSeconds: Double get() = elapsedMs.coerceAtLeast(1L) / 1000.0
    val speedLabel: String
        get() {
            val mb = outputBytes / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.1f MB/min", mb / elapsedSeconds * 60.0)
        }
    val savingsPerMinuteLabel: String
        get() {
            val mb = savedBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
            // A rate of size reduction, not of storage freed: the original may still sit beside the copy.
            return String.format(Locale.US, "%.1f MB smaller/min", mb / elapsedSeconds * 60.0)
        }
    val batterySummary: String
        get() = "${batteryStart?.let { "$it%" } ?: "not available"} -> ${batteryEnd?.let { "$it%" } ?: "not available"}"
    val summary: String
        get() = "$operationLabel: ${String.format(Locale.US, "%.1fs", elapsedSeconds)} • $speedLabel • $savingsPerMinuteLabel • thermal $thermalStart -> $thermalEnd • battery $batterySummary"
}

/** What a run that ended leaves on the screen: how its videos ended ([BatchTally]) and how long it took. */
data class BatchMetricsSummary(
    val totalElapsedMs: Long,
    val totalCooldownMs: Long,
    val tally: BatchTally,
    // Real compressions whose original was actually replaced, and whether a backup was kept.
    val originalsReplacedCount: Int = 0,
    val backupsKept: Boolean = false
) {
    val summaryLines: List<String>
        get() = results("Results", tally, originalsReplacedCount, backupsKept) +
            "Elapsed: ${String.format(Locale.US, "%.1f min", totalElapsedMs.coerceAtLeast(0L) / 60000.0)} • Cooldown used: ${totalCooldownMs / 1000}s"

    companion object {
        /** The same lines for rows that no finished run stands behind: one still running, or one brought back. */
        fun linesSoFar(state: BatchCompressorUiState): List<String> = results(
            if (state.isCompressing) "So far" else "Results",
            BatchTally.of(state.items), state.originalsReplacedCount, state.backupBeforeReplace
        )

        private fun results(heading: String, tally: BatchTally, replaced: Int, backupsKept: Boolean): List<String> = listOfNotNull(
            "$heading: ${tally.breakdown}".takeIf { tally.outcomes.isNotEmpty() },
            AcceptedReduction.sizeLine(tally),
            AcceptedReduction.storageNote(tally.compressed, replaced, backupsKept)
        )
    }
}

/**
 * What the batch total means. It is the size reduction of accepted real compressions (source
 * minus kept output), not storage freed: an output saved beside its original, or an original
 * replaced after a backup copy, frees nothing. The pilot runs with replacement off, where
 * "Saved by real compression" (the first label) read as space that was never reclaimed.
 */
object AcceptedReduction {

    /** "Compressed videos: 960.1 MiB → 727.8 MiB, 232.3 MiB (24%) smaller"; null when nothing was made smaller. */
    fun sizeLine(tally: BatchTally): String? {
        if (tally.compressed == 0 || tally.compressedFromBytes <= 0L) return null
        val from = tally.compressedFromBytes
        return "Compressed video${if (tally.compressed == 1) "" else "s"}: ${SizeText.bytes(from)} → ${SizeText.bytes(tally.compressedToBytes)}, " +
            "${SizeText.bytes(tally.smallerBytes)} (${SizeText.percent(tally.smallerBytes, from)}) smaller"
    }

    fun storageNote(realCompressions: Int, originalsReplaced: Int, backupsKept: Boolean): String? {
        if (realCompressions <= 0) return null
        val replaced = originalsReplaced.coerceIn(0, realCompressions)
        val parts = buildList {
            val copies = realCompressions - replaced
            if (copies > 0) {
                add("$copies of $realCompressions compressed file${if (realCompressions == 1) "" else "s"} ${if (copies == 1) "is a copy beside its original" else "are copies beside their originals"}")
            }
            if (replaced > 0 && backupsKept) {
                add(if (replaced == 1) "a backup of the replaced original is kept" else "backups of $replaced replaced originals are kept")
            }
        }
        return if (parts.isEmpty()) null else "Not free space yet: ${parts.joinToString("; ")}"
    }
}

fun VideoMetadataSnapshot.filteredForPrivacy(mode: MetadataPrivacyMode): VideoMetadataSnapshot {
    return copy(
        dateTakenMs = if (mode.removeDate) null else dateTakenMs,
        dateModifiedSeconds = if (mode.removeDate) null else dateModifiedSeconds,
        dateAddedSeconds = if (mode.removeDate) null else dateAddedSeconds,
        rawDateTag = if (mode.removeDate) null else rawDateTag,
        dateSource = if (mode.removeDate) null else dateSource,
        latitude = if (mode.removeLocation) null else latitude,
        longitude = if (mode.removeLocation) null else longitude,
        rawLocationTag = if (mode.removeLocation) null else rawLocationTag
    )
}
