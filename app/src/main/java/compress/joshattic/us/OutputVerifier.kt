package compress.joshattic.us

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.MimeTypes
import java.io.File
import java.util.Locale
import kotlin.math.abs

object OutputVerifier {
    internal data class FileProbe(
        val width: Int,
        val height: Int,
        val fps: Float,
        val durationMs: Long,
        val rotationDegrees: Int?,
        val frameCount: Int = 0
    )

    /** A/V codecs may change on encode. Keep subtitle MIME types distinct in the track count. */
    internal data class ContentTrack(val kind: String, val durationMs: Long? = null) {
        companion object {
            fun from(mime: String?, durationMs: Long? = null): ContentTrack? {
                val kind = when {
                    mime == null -> return null
                    mime.startsWith("video/") -> "video"
                    mime.startsWith("audio/") -> "audio"
                    MimeTypes.isText(mime) -> mime
                    else -> return null
                }
                return ContentTrack(kind, durationMs)
            }
        }
    }

    internal data class TrackProbe(
        val videoCodec: String?,
        val audioCodec: String?,
        val videoBitrate: Int,
        val audioBitrate: Int,
        val colorTransfer: Int?,
        val colorStandard: Int?,
        val colorRange: Int?,
        val audioChannelCount: Int?,
        val audioSampleRate: Int?,
        val videoFrameRate: Float = 0f,
        val hdrStaticInfoDigest: String? = null,
        val hdr10PlusInfoDigest: String? = null,
        val videoProfile: Int? = null,
        val extractedContentTracks: List<ContentTrack>? = null,
        /** Null when the reader exposes none, which every player takes as square. */
        val pixelShape: PixelShape? = null
    ) {
        val contentTracks: List<ContentTrack>
            get() = extractedContentTracks ?: listOfNotNull(ContentTrack.from(videoCodec), ContentTrack.from(audioCodec))

        val hdrMetadataPresent: Boolean
            get() = hdrStaticInfoDigest != null || hdr10PlusInfoDigest != null

        val hdrLabel: String
            get() = when (colorTransfer) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> "HDR PQ"
                MediaFormat.COLOR_TRANSFER_HLG -> "HDR HLG"
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
                null -> "not exposed"
                else -> "transfer $colorTransfer"
            }
    }

    internal data class VerificationInput(
        val mode: BatchQualityMode,
        val source: VideoSourceInfo,
        val outputFileProbe: FileProbe,
        val sourceTrackProbe: TrackProbe,
        val outputTrackProbe: TrackProbe,
        val sourceMetadata: VideoMetadataSnapshot,
        val outputMetadata: VideoMetadataSnapshot,
        val sourceSize: Long,
        val outputSize: Long,
        val privacyMode: MetadataPrivacyMode,
        // Video frame count of the source when the platform exposes it (API 28+); 0 = unknown.
        val sourceFrameCount: Int = 0,
        // When a PL encode's target was justified by on-device pixel probes, the bitrate floor
        // the verifier enforces is the pixel-proven one (with encoder-undershoot tolerance
        // already applied by the caller), not the class-level inference floor. Sampled pixel
        // certification of the final output remains mandatory for such encodes (enforced in
        // the batch pipeline); this field only stops the structural floor from rejecting an
        // encode the pixels already justified. Null = classic behavior, byte-identical.
        val pixelProvenVideoBitrateFloor: Int? = null,
        // True only when AudioTrackIdentity proved the output's audio packets byte-identical to
        // the source's. Proof of a pass-through copy, which no bitrate label can give.
        val audioPacketsIdentical: Boolean = false,
        // How many packets that proof compared (0 when it was not made).
        val audioPacketsCompared: Int = 0,
        // True when the packet comparison or its decoder-configuration or timing proof differs.
        val audioPacketsDiffer: Boolean = false,
        val videoTimeline: MediaTimelineEvidence.Result? = null,
        val audioEvidence: AudioTrackIdentity.Outcome? = null,
        /** Checked on the file when location removal was requested; null if the check did not finish. */
        val embeddedLocationDetected: Boolean? = null
    )

    fun verify(
        context: Context,
        source: BatchVideoItem,
        outputFile: File,
        modeLabel: String,
        privacyMode: MetadataPrivacyMode,
        pixelProvenVideoBitrateFloor: Int? = null
    ): OutputVerificationReport = verify(
        captureInput(context, source, outputFile, modeLabel, privacyMode, pixelProvenVideoBitrateFloor)
    )

    /** Immutable evidence for one finalized candidate; never reuse after either file changes. */
    internal fun captureInput(
        context: Context,
        source: BatchVideoItem,
        outputFile: File,
        modeLabel: String,
        privacyMode: MetadataPrivacyMode,
        pixelProvenVideoBitrateFloor: Int? = null,
        cancellationCheck: () -> Unit = {},
        /**
         * How the source declares its picture as the encode read it (ExportInputProbe). The platform
         * reads a pixel shape only from the container, and a source can carry it in the stream alone.
         */
        encodedFrom: SourcePixels? = null
    ): VerificationInput {
        cancellationCheck()
        val rawOutputProbe = readFileProbe(outputFile)
        val sourceTracks = probeTracks(context, source.sourceUri).let { it.copy(pixelShape = it.pixelShape ?: encodedFrom?.shape) }
        // The finished file's own box, which is what a player goes by.
        val outputTracks = readTrackProbe(outputFile.absolutePath).let { it.copy(pixelShape = readPixelShape(outputFile) ?: it.pixelShape) }
        val outputProbe = rawOutputProbe.copy(fps = playbackFrameRate(outputTracks.videoFrameRate, rawOutputProbe.fps) ?: 0f)
        val outputMetadata = runCatching {
            VideoMetadataPreserver.capture(context, Uri.fromFile(outputFile))
        }.getOrDefault(VideoMetadataSnapshot())
        val embeddedLocationDetected = if (privacyMode.removeLocation) runCatching {
            outputFile.inputStream().use(VideoMetadataPreserver::containsEmbeddedLocation)
        }.getOrNull() else null
        // Compared in every re-encoding mode, not only Perceptually Lossless: a lossy mode that
        // requested an audio copy is otherwise described by its mode name instead of by what its
        // output holds (b177 F5). A measurement only; it adds proof and removes no check.
        val pl = BatchQualityMode.fromLabel(modeLabel) == BatchQualityMode.PERCEPTUAL_LOSSLESS
        val timeline = if (pl) MediaTimelineEvidence.inspect(context, source.sourceUri, outputFile, cancellationCheck) else null
        val audioIdentity = if (BatchQualityMode.fromLabel(modeLabel) != BatchQualityMode.REMUX_ONLY &&
            sourceTracks.audioCodec != null && sourceTracks.audioCodec == outputTracks.audioCodec
        ) {
            AudioTrackIdentity.compare(context, source.sourceUri, outputFile,
                timeline?.sourceOriginUs, timeline?.outputOriginUs, requirePresentationProof = pl,
                cancellationCheck = cancellationCheck)
        } else {
            null
        }
        val sourceInfo = VideoSourceInfo(
            width = source.originalWidth,
            height = source.originalHeight,
            frameRate = source.originalFps,
            durationMs = source.durationMs,
            totalBitrate = source.originalBitrate,
            audioBitrate = source.originalAudioBitrate,
            videoMime = sourceTracks.videoCodec,
            audioMime = sourceTracks.audioCodec,
            colorTransfer = sourceTracks.colorTransfer,
            colorStandard = sourceTracks.colorStandard,
            colorRange = sourceTracks.colorRange,
            rotationDegrees = source.metadataSnapshot.rotationDegrees,
            audioChannelCount = sourceTracks.audioChannelCount,
            audioSampleRate = sourceTracks.audioSampleRate,
            audioPresent = sourceTracks.audioCodec != null,
            locationPresent = source.metadataSnapshot.hasLocation,
            mediaStoreDatePresent = source.metadataSnapshot.dateSource?.startsWith("MediaStore") == true,
            mp4DatePresent = source.metadataSnapshot.rawDateTag != null
        )
        return VerificationInput(
            mode = BatchQualityMode.fromLabel(modeLabel),
            source = sourceInfo,
            outputFileProbe = outputProbe,
            sourceTrackProbe = sourceTracks,
            outputTrackProbe = outputTracks,
            sourceMetadata = source.metadataSnapshot,
            outputMetadata = outputMetadata,
            sourceSize = source.originalSize,
            outputSize = outputFile.length(),
            privacyMode = privacyMode,
            sourceFrameCount = readSourceFrameCount(context, source.sourceUri),
            pixelProvenVideoBitrateFloor = pixelProvenVideoBitrateFloor,
            // A matching audio codec makes packet-copy proof possible in any encode mode.
            audioPacketsIdentical = audioIdentity?.result == AudioTrackIdentity.Result.IDENTICAL,
            audioPacketsCompared = audioIdentity?.packets ?: 0,
            audioPacketsDiffer = audioIdentity?.result == AudioTrackIdentity.Result.DIFFERENT,
            videoTimeline = timeline, audioEvidence = audioIdentity,
            embeddedLocationDetected = embeddedLocationDetected
        )
    }

    internal fun verify(input: VerificationInput): OutputVerificationReport {
        val playable = input.outputSize > 0L &&
            input.outputFileProbe.durationMs > 0L &&
            input.outputTrackProbe.videoCodec != null
        val lossy = input.mode == BatchQualityMode.HIGH_QUALITY || input.mode == BatchQualityMode.STORAGE_SAVER
        val sourceTracks = input.sourceTrackProbe.contentTracks
        val outputTracks = input.outputTrackProbe.contentTracks
        val sourceTrackCounts = sourceTracks.groupingBy { it.kind }.eachCount()
        val outputTrackCounts = outputTracks.groupingBy { it.kind }.eachCount()
        // A failed source probe cannot establish that a source was silent. A matching census
        // establishes presence only; PL audio packet and video timeline proof still run separately.
        val contentTracksMatch = "video" in sourceTrackCounts && sourceTrackCounts == outputTrackCounts

        val videoMatches = sameDimensions(
            input.source.width,
            input.source.height,
            input.outputFileProbe.width,
            input.outputFileProbe.height
        )
        // VFR sources (e.g. Samsung Super Steady) expose a nominal capture rate through the
        // retriever (60) but an averaged rate through the extractor (~57). Comparing a nominal
        // source value against a measured output value falsely fails FPS verification on a
        // byte-identical stream copy — so when BOTH sides expose the extractor's track frame
        // rate, compare those (same measurement method on both files).
        val sameMethodFps = input.sourceTrackProbe.videoFrameRate > 0f &&
            input.outputTrackProbe.videoFrameRate > 0f
        val fpsSourceShown = if (sameMethodFps) input.sourceTrackProbe.videoFrameRate else input.source.frameRate
        val fpsOutputShown = if (sameMethodFps) input.outputTrackProbe.videoFrameRate else input.outputFileProbe.fps
        val fpsComparison = OutputVerificationFormatter.fpsComparison(
            fpsSourceShown,
            fpsOutputShown
        )
        val videoCodecMatches = codecsMatch(input.sourceTrackProbe.videoCodec, input.outputTrackProbe.videoCodec)
        val audioCodecMatches = codecsMatch(input.sourceTrackProbe.audioCodec, input.outputTrackProbe.audioCodec)
        val audioShapeMatches = optionalExactMatch(
            input.sourceTrackProbe.audioChannelCount,
            input.outputTrackProbe.audioChannelCount
        ) && optionalExactMatch(
            input.sourceTrackProbe.audioSampleRate,
            input.outputTrackProbe.audioSampleRate
        )
        val colorComparison = compareColorTransition(
            input.mode,
            input.sourceTrackProbe,
            input.outputTrackProbe
        )
        val hdrMatches = colorComparison.transferMatches &&
            colorComparison.hdrMetadataMatches &&
            colorComparison.bitDepthMatches &&
            colorComparison.profileMatches
        val standardMatches = colorComparison.standardMatches
        val rangeMatches = colorComparison.rangeMatches
        // Duration parity closes the truncated-output hole: a 5-second output of a 60-second
        // source must never pass Perceptually Lossless or Remux verification, no matter how good
        // its per-field metadata looks (a truncated file is also "strictly smaller", so without
        // this check it could even qualify for replacement).
        val durationsKnown = input.source.durationMs > 0L && input.outputFileProbe.durationMs > 0L
        // A long audio track can mask a truncated video track in the container duration, or vice
        // versa. Compare separately exposed single tracks to their own source durations. Extractors
        // can omit track durations, and the tracks of a valid source need not end together.
        val mismatchedTrackDuration = if (lossy) listOf("video", "audio").firstOrNull { kind ->
            val sourceMs = sourceTracks.singleOrNull { it.kind == kind }?.durationMs
            val outputMs = outputTracks.singleOrNull { it.kind == kind }?.durationMs
            sourceMs != null && outputMs != null && !durationsMatch(sourceMs, outputMs)
        } else null
        val durationMatches = if (durationsKnown) {
            durationsMatch(input.source.durationMs, input.outputFileProbe.durationMs) && mismatchedTrackDuration == null
        } else !lossy

        // Frame-count parity (when the platform exposes it on both files) catches dropped or
        // duplicated frames that metadata-level FPS tolerance cannot see.
        val reportedFrameCountMatches = input.sourceFrameCount <= 0 ||
            input.outputFileProbe.frameCount <= 0 ||
            abs(input.outputFileProbe.frameCount - input.sourceFrameCount) <=
            maxOf(2, (input.sourceFrameCount * 0.01).toInt())

        val frameCountMatches = reportedFrameCountMatches &&
            (input.mode != BatchQualityMode.PERCEPTUAL_LOSSLESS || input.videoTimeline?.matches == true)

        val rotationMatches = sameDisplayOrientation(
            mode = input.mode,
            sourceWidth = input.source.width,
            sourceHeight = input.source.height,
            displayDimensionsMatch = videoMatches,
            sourceRotationDegrees = input.sourceMetadata.rotationDegrees,
            outputRotationDegrees = input.outputFileProbe.rotationDegrees
        )
        val outputPixelShape = input.outputTrackProbe.pixelShape ?: PixelShape.SQUARE
        val expectedPixelShape = SourcePixels(
            input.sourceTrackProbe.pixelShape ?: PixelShape.SQUARE, input.sourceMetadata.rotationDegrees ?: 0
        ).shapeIn(input.outputFileProbe.rotationDegrees ?: 0)
        val pixelShapeMatches = outputPixelShape.drawsLike(expectedPixelShape)
        val locationDetected = input.embeddedLocationDetected == true || input.outputMetadata.hasLocation || input.outputMetadata.hasRawLocation
        val locationRemovalPass = !input.privacyMode.removeLocation || (input.embeddedLocationDetected == false && !locationDetected)
        val locationMatches = when {
            input.privacyMode.removeLocation -> true
            !input.sourceMetadata.hasLocation -> true
            else -> input.outputMetadata.hasLocation
        }
        // A MediaStore date lives in the content provider's columns, never inside the file. Output
        // verification runs on the pre-insertion cache file (`Uri.fromFile` in the entry point
        // above), and a file:// URI has no provider row at all — `VideoMetadataSnapshot.capture`
        // cannot query one, so `outputMetadata.dateSource` can never begin with "MediaStore".
        // Requiring it therefore asked a temp file for a property only a gallery entry can have:
        // an unsatisfiable predicate, failing 100% of generated outputs whose source came from the
        // gallery. That matches the field data exactly — an S23 Ultra capture rejected 16 of 16
        // generated outputs with `blockReason: null`, and null is the signature of precisely the
        // four predicates the blockReason chain below has no arm for (this one, mp4Date, location,
        // audioShape). Two of those 16 were pixel-proven perceptually lossless at ratio 0.65
        // (VMAF windows 98.9/97.0/91.0) and were discarded anyway.
        //
        // The columns are written from the captured SOURCE snapshot when the output is inserted
        // (`saveFileToGallery` -> `applyToNewGalleryValues`). So what is evaluable at this point is
        // narrower, and stated as narrowly as it is true: the source date that restore depends on
        // was actually captured, AND the output file still carries a date of its own. Losing
        // either remains a hard failure. This does NOT prove the finished gallery entry received
        // the date; that is only observable after the insert.
        val mediaStoreDateMatches = when {
            input.privacyMode.removeDate -> true
            input.sourceMetadata.dateSource?.startsWith("MediaStore") != true -> true
            // An output that IS a MediaStore item is held to the original, stricter comparison.
            input.outputMetadata.dateSource?.startsWith("MediaStore") == true -> true
            else -> input.sourceMetadata.hasDate && input.outputMetadata.hasDate
        }
        val mp4DateMatches = when {
            input.privacyMode.removeDate -> true
            input.sourceMetadata.rawDateTag == null -> true
            else -> input.outputMetadata.rawDateTag != null
        }
        val sourceVideoBitrate = input.sourceTrackProbe.videoBitrate.takeIf { it > 0 }
            ?: input.source.videoBitrate.takeIf { it > 0 }
            ?: BatchQualityBitratePolicy.fallbackOriginalBitrate(input.source)

        // Both the batch and remux pipelines finish through Android's MediaMuxer, which does not
        // write per-track bitrate metadata (btrt), so KEY_BIT_RATE is usually absent on outputs.
        // The average bitrate is still measurable from the real file size and duration, so use
        // that instead of failing verification on missing container metadata.
        val measuredOutputTotalBitrate = if (input.outputSize > 0L && input.outputFileProbe.durationMs > 0L) {
            ((input.outputSize * 8_000.0) / input.outputFileProbe.durationMs).toInt()
        } else {
            0
        }

        // A stream-copied track carries the source packets verbatim. Two ways to recognise one:
        //  - the copied track's bitrate is not exposed but codec/channels/sample-rate all match,
        //    so the source bitrate is the truthful value for the copied packets; or
        //  - AudioTrackIdentity compared the packets and found them byte-identical. That is the
        //    stronger proof, and the one that works when the muxer DOES expose a bitrate. Without
        //    it, a 128 kbps pass-through copy met the PL re-encode rule below (>= 256 kbps less
        //    10%) and failed, which discarded 13 encodes in batch_1790263711162.
        val audioLooksStreamCopied = audioCodecMatches &&
            !input.audioPacketsDiffer &&
            input.sourceTrackProbe.audioCodec != null &&
            audioShapeMatches &&
            input.outputTrackProbe.audioChannelCount != null &&
            input.outputTrackProbe.audioSampleRate != null &&
            (input.outputTrackProbe.audioBitrate <= 0 || input.audioPacketsIdentical)
        val effectiveOutputAudioBitrate = when {
            input.outputTrackProbe.audioBitrate > 0 -> input.outputTrackProbe.audioBitrate
            audioLooksStreamCopied -> input.sourceTrackProbe.audioBitrate
            else -> 0
        }

        val effectiveOutputVideoBitrate = when {
            input.outputTrackProbe.videoBitrate > 0 -> input.outputTrackProbe.videoBitrate
            measuredOutputTotalBitrate > 0 -> {
                val audioShare = effectiveOutputAudioBitrate.coerceAtLeast(0)
                (measuredOutputTotalBitrate - audioShare).coerceAtLeast(measuredOutputTotalBitrate / 2)
            }
            else -> 0
        }
        val videoBitrateMeasured = input.outputTrackProbe.videoBitrate <= 0 && effectiveOutputVideoBitrate > 0

        // Codec-aware floor: the output track's codec decides how many bits perceptual quality needs.
        // For a same-codec stream copy this is byte-identical; for a cross-codec PL encode (H.264 ->
        // HEVC) it lowers the source-codec-calibrated absolute floor so an efficient valid output is
        // not falsely rejected. The ratio floor still guards perceptual quality.
        val minPerceptualVideoBitrate = input.pixelProvenVideoBitrateFloor
            ?: BatchQualityBitratePolicy.perceptualLosslessBitrateFloor(
                input.source,
                input.outputTrackProbe.videoCodec
            )
        val bitratePass = when (input.mode) {
            BatchQualityMode.PERCEPTUAL_LOSSLESS -> effectiveOutputVideoBitrate > 0 && effectiveOutputVideoBitrate >= minPerceptualVideoBitrate
            BatchQualityMode.REMUX_ONLY -> effectiveOutputVideoBitrate <= 0 || sourceVideoBitrate <= 0 || effectiveOutputVideoBitrate >= (sourceVideoBitrate * 0.98).toInt()
            else -> true
        }
        val audioBitratePass = when {
            input.sourceTrackProbe.audioCodec == null -> input.outputTrackProbe.audioCodec == null || (input.mode != BatchQualityMode.REMUX_ONLY && input.mode != BatchQualityMode.PERCEPTUAL_LOSSLESS)
            // No audio-transparency calibration exists. Neither a high bitrate nor absent
            // bitrate metadata proves a second lossy generation is transparent.
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS ->
                input.audioPacketsIdentical && !input.audioPacketsDiffer && audioCodecMatches && audioShapeMatches
            // A stream-copied track carries the source packets verbatim, so bitrate parity holds
            // even when neither container exposes a numeric value.
            audioLooksStreamCopied -> true
            input.mode == BatchQualityMode.REMUX_ONLY -> {
                if (input.sourceTrackProbe.audioBitrate <= 0) {
                    // Bitrate parity is unknowable when the source hides it; codec/shape/size
                    // checks still gate the stream copy.
                    true
                } else {
                    effectiveOutputAudioBitrate > 0 &&
                        abs(effectiveOutputAudioBitrate - input.sourceTrackProbe.audioBitrate) <= input.sourceTrackProbe.audioBitrate * 0.05
                }
            }
            else -> true
        }

        // playable already guarantees outputTrackProbe.videoCodec != null, so it is not re-checked.
        // Audio bitrate counts as complete when exposed OR derivable from an exact stream copy;
        // MediaMuxer outputs never carry btrt metadata, so requiring the raw key would make every
        // on-device output permanently unverifiable.
        val criticalFieldsComplete = playable &&
            input.outputFileProbe.width > 0 &&
            input.outputFileProbe.height > 0 &&
            input.outputFileProbe.fps > 0f &&
            (input.sourceTrackProbe.audioCodec == null || (
                input.outputTrackProbe.audioCodec != null &&
                    (effectiveOutputAudioBitrate > 0 || input.sourceTrackProbe.audioBitrate <= 0) &&
                    input.outputTrackProbe.audioChannelCount != null &&
                    input.outputTrackProbe.audioSampleRate != null
                )) &&
            (!(input.source.isHdr ||
                (input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && colorComparison.sourceHasHdrRisk)
                ) || (
                input.outputTrackProbe.colorTransfer != null &&
                    input.outputTrackProbe.colorStandard != null &&
                    input.outputTrackProbe.colorRange != null
                ))

        // Everything except the video-bitrate floor, factored out so callers can see when the
        // floor was the SOLE failure: that specific case may be re-judged by sampled pixel
        // certification (measured pixels outrank the inferred floor), and a measured pass
        // re-verifies here with a pixel-proven floor. Every other failure stays terminal.
        // Single source of truth for every verdict AND its failure diagnostic. Previously these
        // were separate: the verdict was an inline && chain here, while the diagnostic was
        // reconstructed by scanning rendered display text for a "warn" suffix. Seven predicates
        // render no such suffix, so they failed invisibly — a real device produced
        // "Remux Verification Failed" with "failing=none-identified". Deriving both from
        // VerificationChecks makes that divergence unrepresentable.
        val checks = VerificationChecks(
            playable = playable,
            contentTracksMatch = contentTracksMatch,
            locationRemovalPass = locationRemovalPass,
            criticalFieldsComplete = criticalFieldsComplete,
            durationMatches = durationMatches,
            frameCountMatches = frameCountMatches,
            videoMatches = videoMatches,
            fpsMatches = fpsComparison == VerificationTransitionStatus.MATCH,
            videoCodecMatches = videoCodecMatches,
            audioCodecMatches = audioCodecMatches,
            audioShapeMatches = audioShapeMatches,
            audioBitratePass = audioBitratePass,
            hdrMatches = hdrMatches,
            standardMatches = standardMatches,
            rangeMatches = rangeMatches,
            rotationMatches = rotationMatches,
            pixelShapeMatches = pixelShapeMatches,
            locationMatches = locationMatches,
            mediaStoreDateMatches = mediaStoreDateMatches,
            mp4DateMatches = mp4DateMatches,
            videoBitratePass = bitratePass
        )

        val perceptuallyLosslessVerifiedExceptVideoBitrate =
            checks.passes(VerificationChecks.Scope.PERCEPTUAL_LOSSLESS_EXCEPT_VIDEO_BITRATE)

        val perceptuallyLosslessVerified =
            checks.passes(VerificationChecks.Scope.PERCEPTUAL_LOSSLESS)

        val remuxVerified = checks.passes(VerificationChecks.Scope.REMUX)

        // The failing predicates for the mode actually being judged, straight from the same
        // structure that produced the verdict above. A lossy transcode can change the codec or
        // a portrait source's coded orientation. HQ still verifies the display dimensions.
        val scope = when (input.mode) {
            BatchQualityMode.REMUX_ONLY -> VerificationChecks.Scope.REMUX
            BatchQualityMode.PERCEPTUAL_LOSSLESS -> VerificationChecks.Scope.PERCEPTUAL_LOSSLESS
            BatchQualityMode.HIGH_QUALITY -> VerificationChecks.Scope.HIGH_QUALITY
            BatchQualityMode.STORAGE_SAVER -> VerificationChecks.Scope.LOSSY
        }
        val failedChecks: List<String> = checks.failures(scope)
        val lossyVerified = lossy && failedChecks.isEmpty()

        val outputWithinTolerance = input.sourceSize <= 0L ||
            input.outputSize <= (input.sourceSize * (1.0 + BatchQualityBitratePolicy.PERCEPTUAL_LOSSLESS_SIZE_TOLERANCE)).toLong()

        // Replacing the original is destructive on a locked-down device, so Perceptually Lossless
        // replacement demands a STRICTLY smaller output. A verified output inside the size
        // tolerance but not smaller keeps its "Verified" verdict and may be saved as a copy — it
        // just may not overwrite the user's original.
        val strictlySmaller = input.sourceSize > 0L && input.outputSize in 1 until input.sourceSize

        val replacementSafe = when (input.mode) {
            BatchQualityMode.REMUX_ONLY -> remuxVerified
            BatchQualityMode.PERCEPTUAL_LOSSLESS -> perceptuallyLosslessVerified && outputWithinTolerance && strictlySmaller
            else -> lossyVerified
        }

        val blockReason = when {
            !playable -> "output did not pass playability verification"
            !locationRemovalPass -> if (locationDetected) "output still contains embedded location"
                else "output could not be checked for embedded location"
            !durationsKnown && lossy -> "source duration could not be verified"
            mismatchedTrackDuration != null -> "output $mismatchedTrackDuration track duration differs from the source (possible truncation)"
            !durationMatches -> "output duration differs from the source (possible truncation)"
            !pixelShapeMatches -> "the picture would be drawn in other proportions than the source (pixel shape $outputPixelShape instead of $expectedPixelShape)"
            !contentTracksMatch -> "audio, video or subtitle track count could not be preserved or verified (source=$sourceTrackCounts, output=$outputTrackCounts)"
            input.mode == BatchQualityMode.HIGH_QUALITY && !videoMatches -> "High Quality output could not be verified at the source display resolution"
            !lossy && !frameCountMatches -> "complete video timeline not verified: ${input.videoTimeline?.reason ?: "frame count or timeline evidence unavailable"}"
            input.mode == BatchQualityMode.REMUX_ONLY && !criticalFieldsComplete -> "stream-copy verification was incomplete"
            input.mode == BatchQualityMode.REMUX_ONLY && !videoMatches -> "remux output changed resolution"
            input.mode == BatchQualityMode.REMUX_ONLY && !rotationMatches -> "remux output changed display orientation"
            input.mode == BatchQualityMode.REMUX_ONLY && fpsComparison != VerificationTransitionStatus.MATCH -> "remux output changed FPS"
            input.mode == BatchQualityMode.REMUX_ONLY && !videoCodecMatches -> "remux output changed video codec"
            input.mode == BatchQualityMode.REMUX_ONLY && !audioCodecMatches -> "remux output changed audio codec"
            input.mode == BatchQualityMode.REMUX_ONLY && !audioBitratePass -> "remux output changed audio bitrate"
            input.mode == BatchQualityMode.REMUX_ONLY && !(hdrMatches && standardMatches && rangeMatches) -> "remux output changed HDR/color metadata"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !criticalFieldsComplete -> "perceptually lossless verification is unverified because critical fields were not exposed"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !videoMatches -> "perceptually lossless output changed resolution"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !rotationMatches -> "perceptually lossless output changed display orientation"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && fpsComparison != VerificationTransitionStatus.MATCH -> "perceptually lossless output changed FPS"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !bitratePass -> "perceptually lossless output bitrate fell below the verified safety threshold"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !audioBitratePass ->
                "the audio was not proven to be the source's" + (input.audioEvidence?.failureReason?.let { " ($it)" } ?: "")
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !(hdrMatches && standardMatches && rangeMatches) -> "perceptually lossless output lost HDR/color metadata"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !outputWithinTolerance -> "perceptually lossless output exceeded the allowed size growth tolerance"
            input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !strictlySmaller -> "perceptually lossless output is not smaller than the source, so replacing the original is blocked"
            else -> null
        }

        val verdict = when (input.mode) {
            BatchQualityMode.REMUX_ONLY -> if (remuxVerified) "Remux Verified" else "Remux Verification Failed"
            BatchQualityMode.PERCEPTUAL_LOSSLESS -> when {
                // Structural verdict only — this runs BEFORE sampled pixel certification. The caller
                // qualifies the wording via OutputVerificationReport.withCertificationBasis(...) once
                // it knows whether pixels were actually measured (QUAL-001).
                perceptuallyLosslessVerified && outputWithinTolerance ->
                    OutputVerificationReport.PERCEPTUALLY_LOSSLESS_VERIFIED
                !criticalFieldsComplete -> "Perceptually Lossless Unverified"
                else -> "Perceptually Lossless Verification Failed"
            }
            BatchQualityMode.HIGH_QUALITY, BatchQualityMode.STORAGE_SAVER ->
                if (lossyVerified) "${input.mode.label} (lossy mode)" else "${input.mode.label} Verification Failed"
        }

        return OutputVerificationReport(
            verdict = verdict,
            playability = if (playable) "opens" else "failed",
            video = "${dimensionLabel(input.source.width, input.source.height)} -> ${dimensionLabel(input.outputFileProbe.width, input.outputFileProbe.height)}" +
                (if (expectedPixelShape.isSquare && outputPixelShape.isSquare) "" else " (pixel shape $expectedPixelShape -> $outputPixelShape)") +
                " ${statusSuffix(videoMatches && pixelShapeMatches)}",
            fps = OutputVerificationFormatter.transition(
                fpsLabel(fpsSourceShown),
                fpsLabel(fpsOutputShown),
                fpsComparison
            ),
            videoBitrate = "${bitrateLabel(sourceVideoBitrate)} -> ${bitrateLabel(effectiveOutputVideoBitrate)}${if (videoBitrateMeasured) " (measured from size)" else ""}${if (input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS) " (floor ${bitrateLabel(minPerceptualVideoBitrate)})" else ""}",
            videoCodec = "${codecLabel(input.sourceTrackProbe.videoCodec)} -> ${codecLabel(input.outputTrackProbe.videoCodec)} ${statusSuffix(videoCodecMatches)}",
            audioCodec = "${codecLabel(input.sourceTrackProbe.audioCodec)} -> ${codecLabel(input.outputTrackProbe.audioCodec)} ${statusSuffix(audioCodecMatches)}",
            audioDetails = "${sampleRateLabel(input.sourceTrackProbe.audioSampleRate)}/${channelLabel(input.sourceTrackProbe.audioChannelCount)} -> ${sampleRateLabel(input.outputTrackProbe.audioSampleRate)}/${channelLabel(input.outputTrackProbe.audioChannelCount)} ${statusSuffix(audioShapeMatches)}",
            // In PL only the packet comparison proves a copy (October 1 review), so an inferred copy
            // is not labelled one beside the failing check it causes.
            audioBitrate = "${bitrateLabel(input.sourceTrackProbe.audioBitrate)} -> ${bitrateLabel(effectiveOutputAudioBitrate)}${if (audioLooksStreamCopied && (input.mode != BatchQualityMode.PERCEPTUAL_LOSSLESS || input.audioPacketsIdentical)) " (stream copied)" else ""} ${statusSuffix(audioBitratePass)}",
            audioBasis = AudioPreservation.describe(
                mode = input.mode,
                sourceHasAudio = input.sourceTrackProbe.audioCodec != null,
                packetsIdentical = input.audioPacketsIdentical,
                packetsCompared = input.audioPacketsCompared,
                inferredStreamCopy = audioLooksStreamCopied && !input.audioPacketsIdentical,
                packetsDiffer = input.audioPacketsDiffer,
                identityFailure = input.audioEvidence?.failureReason
            ),
            hdr = "${input.sourceTrackProbe.hdrLabel} -> ${input.outputTrackProbe.hdrLabel}" +
                if (colorComparison.basis == ColorMatchBasis.MEDIA3_ASSUMED_SDR) {
                    " (Media3 assumed SDR default) ${statusSuffix(hdrMatches)}"
                } else {
                    " ${statusSuffix(hdrMatches)}"
                },
            colorStandard = "${colorStandardLabel(input.sourceTrackProbe.colorStandard)} -> ${colorStandardLabel(input.outputTrackProbe.colorStandard)}" +
                (if (colorComparison.standardIsBt601Variant) " (both BT.601: same matrix, NTSC/PAL tag only)" else "") +
                " ${statusSuffix(standardMatches)}",
            colorRange = "${colorRangeLabel(input.sourceTrackProbe.colorRange)} -> ${colorRangeLabel(input.outputTrackProbe.colorRange)} ${statusSuffix(rangeMatches)}",
            // Reports the predicate that is actually judged, not a stricter one the verdict never
            // used: a label saying "unverified" beside a passing check is how a real failure went
            // unnoticed in the first place.
            mediaStoreDate = dateVerificationLabel(
                input.privacyMode.removeDate,
                input.sourceMetadata.dateSource?.startsWith("MediaStore") == true,
                mediaStoreDateMatches
            ),
            mp4Date = dateVerificationLabel(
                input.privacyMode.removeDate,
                input.sourceMetadata.rawDateTag != null,
                input.outputMetadata.rawDateTag != null
            ),
            location = when {
                !input.privacyMode.removeLocation -> locationVerificationLabel(input.sourceMetadata.hasLocation, input.outputMetadata.hasLocation)
                locationRemovalPass -> "no embedded location detected"
                locationDetected -> "embedded location still present"
                else -> "unverified"
            },
            rotation = "${rotationLabel(input.sourceMetadata.rotationDegrees)} -> ${rotationLabel(input.outputFileProbe.rotationDegrees)} ${statusSuffix(rotationMatches)}",
            fileSize = "${formatFileSize(input.sourceSize)} -> ${formatFileSize(input.outputSize)}",
            replacementSafe = replacementSafe,
            replacementBlockReason = blockReason,
            criticalFieldsComplete = criticalFieldsComplete,
            failedChecks = failedChecks,
            unjudgedDifferences = checks.differencesOutside(scope),
            structuralEvidence = mapOf("sourceContentTrackCounts" to sourceTrackCounts,
                "outputContentTrackCounts" to outputTrackCounts, "mismatchedTrackDuration" to mismatchedTrackDuration,
                "videoTimeline" to input.videoTimeline?.let { t -> mapOf(
                "matches" to t.matches, "sourceFrames" to t.sourceFrames, "outputFrames" to t.outputFrames,
                "sourceOriginUs" to t.sourceOriginUs, "outputOriginUs" to t.outputOriginUs,
                "maxSkewUs" to t.maxSkewUs, "firstMismatch" to t.firstMismatch, "reason" to t.reason) },
                "audioPacketEvidence" to input.audioEvidence?.let { a -> mapOf(
                    "result" to a.result.name, "packets" to a.packets, "bytes" to a.evidence?.bytes,
                    "sourceConfigSha256" to a.sourceConfigHash, "outputConfigSha256" to a.outputConfigHash,
                    "sourcePayloadSha256" to a.evidence?.sourceHash, "outputPayloadSha256" to a.evidence?.outputHash,
                    "maxSkewUs" to a.evidence?.maxSkewUs, "firstMismatch" to a.evidence?.firstMismatch,
                    "reason" to a.evidence?.reason, "unavailableBecause" to a.unavailableBecause,
                    "sourcePackets" to a.evidence?.sourcePackets, "outputPackets" to a.evidence?.outputPackets,
                    "sourceFirstPtsUs" to a.evidence?.sourceFirstPtsUs, "outputFirstPtsUs" to a.evidence?.outputFirstPtsUs,
                    "firstMismatchKind" to a.evidence?.firstMismatchKind,
                    "outputLacksFirstSourcePacket" to a.evidence?.outputLacksFirstSourcePacket,
                    "outputHasExtraFirstPacket" to a.evidence?.outputHasExtraFirstPacket,
                    // The one difference a rewrite of the container puts right (CandidateContainerRepair).
                    "differsOnlyInEndPadding" to a.differsOnlyInEndPadding,
                    "sourceConfig" to a.sourceConfig, "outputConfig" to a.outputConfig) }),
            verified = when (input.mode) {
                BatchQualityMode.REMUX_ONLY -> remuxVerified
                BatchQualityMode.PERCEPTUAL_LOSSLESS -> perceptuallyLosslessVerified && outputWithinTolerance
                else -> lossyVerified
            },
            failedOnlyOnVideoBitrateFloor = input.mode == BatchQualityMode.PERCEPTUAL_LOSSLESS &&
                !bitratePass &&
                perceptuallyLosslessVerifiedExceptVideoBitrate &&
                outputWithinTolerance,
            durationParity = "${input.source.durationMs}ms -> ${input.outputFileProbe.durationMs}ms ${statusSuffix(durationMatches)}" +
                if (input.sourceFrameCount > 0 && input.outputFileProbe.frameCount > 0) {
                    "; frames ${input.sourceFrameCount} -> ${input.outputFileProbe.frameCount} ${statusSuffix(frameCountMatches)}"
                } else {
                    "; frames not exposed"
                }
        )
    }

    private fun durationsMatch(sourceMs: Long, outputMs: Long): Boolean =
        abs(outputMs - sourceMs) <= maxOf(500L, (sourceMs * 0.02).toLong())

    private fun readFileProbe(file: File): FileProbe {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            var width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
            if (rotation == 90 || rotation == 270) {
                val oldWidth = width
                width = height
                height = oldWidth
            }
            FileProbe(
                width = width,
                height = height,
                fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f,
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L,
                rotationDegrees = rotation,
                frameCount = readFrameCount(retriever)
            )
        } catch (_: Exception) {
            FileProbe(0, 0, 0f, 0L, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readPixelShape(file: File): PixelShape? = runCatching {
        java.io.FileInputStream(file).channel.use(Mp4PixelShape::read)?.shape
    }.getOrNull()

    // METADATA_KEY_VIDEO_FRAME_COUNT is available on API 28+; 0 means "not exposed".
    private fun readFrameCount(retriever: MediaMetadataRetriever): Int {
        if (android.os.Build.VERSION.SDK_INT < 28) return 0
        return runCatching {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
    }

    // Source-side frame count for parity checking, probed from the source Uri.
    private fun readSourceFrameCount(context: Context, uri: Uri): Int {
        if (android.os.Build.VERSION.SDK_INT < 28) return 0
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            readFrameCount(retriever)
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    // Also used by encode planning to detect HDR/color and codec on the source before encoding.
    internal fun probeTracks(context: Context, uri: Uri): TrackProbe {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            readTrackProbe(extractor)
        } catch (_: Exception) {
            TrackProbe(null, null, 0, 0, null, null, null, null, null)
        } finally {
            extractor.release()
        }
    }

    private fun readTrackProbe(path: String): TrackProbe {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(path)
            readTrackProbe(extractor)
        } catch (_: Exception) {
            TrackProbe(null, null, 0, 0, null, null, null, null, null)
        } finally {
            extractor.release()
        }
    }

    private fun readTrackProbe(extractor: MediaExtractor): TrackProbe {
        var videoCodec: String? = null
        var audioCodec: String? = null
        var videoBitrate = 0
        var audioBitrate = 0
        var colorTransfer: Int? = null
        var colorStandard: Int? = null
        var colorRange: Int? = null
        var audioChannels: Int? = null
        var audioSampleRate: Int? = null
        var videoFrameRate = 0f
        var hdrStaticInfoDigest: String? = null
        var hdr10PlusInfoDigest: String? = null
        var videoProfile: Int? = null
        var pixelShape: PixelShape? = null
        val contentTracks = mutableListOf<ContentTrack>()

        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME)
            val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                runCatching { format.getLong(MediaFormat.KEY_DURATION) / 1000L }.getOrNull()?.takeIf { it > 0 }
            } else null
            ContentTrack.from(mime, durationMs)?.let(contentTracks::add)
            when {
                mime?.startsWith("video/") == true -> {
                    if (videoCodec == null) videoCodec = mime
                    videoBitrate = format.intOrNull(MediaFormat.KEY_BIT_RATE) ?: videoBitrate
                    colorTransfer = format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER) ?: colorTransfer
                    colorStandard = format.intOrNull(MediaFormat.KEY_COLOR_STANDARD) ?: colorStandard
                    colorRange = format.intOrNull(MediaFormat.KEY_COLOR_RANGE) ?: colorRange
                    videoProfile = format.intOrNull(MediaFormat.KEY_PROFILE) ?: videoProfile
                    pixelShape = pixelShape ?: PixelShape.of(
                        format.intOrNull(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH) ?: 0,
                        format.intOrNull(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT) ?: 0
                    )
                    hdrStaticInfoDigest =
                        format.byteBufferDigest(MediaFormat.KEY_HDR_STATIC_INFO) ?: hdrStaticInfoDigest
                    hdr10PlusInfoDigest =
                        format.byteBufferDigest(MediaFormat.KEY_HDR10_PLUS_INFO) ?: hdr10PlusInfoDigest
                    if (videoFrameRate <= 0f) videoFrameRate = format.frameRateOrZero()
                }
                mime?.startsWith("audio/") == true -> {
                    if (audioCodec == null) audioCodec = mime
                    audioBitrate = format.intOrNull(MediaFormat.KEY_BIT_RATE) ?: audioBitrate
                    audioChannels = format.intOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: audioChannels
                    audioSampleRate = format.intOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: audioSampleRate
                }
            }
        }

        return TrackProbe(
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            videoBitrate = videoBitrate,
            audioBitrate = audioBitrate,
            colorTransfer = colorTransfer,
            colorStandard = colorStandard,
            colorRange = colorRange,
            audioChannelCount = audioChannels,
            audioSampleRate = audioSampleRate,
            videoFrameRate = videoFrameRate,
            hdrStaticInfoDigest = hdrStaticInfoDigest,
            hdr10PlusInfoDigest = hdr10PlusInfoDigest,
            videoProfile = videoProfile,
            extractedContentTracks = contentTracks,
            pixelShape = pixelShape
        )
    }

    // Both probes normalize 90/270-degree rotation before reaching this check, so an exact ordered
    // pair is display-space parity. Keep this strict: no tolerance, scaling, cropping, or raw edge
    // transposition is accepted here.
    internal fun sameDimensions(sourceWidth: Int, sourceHeight: Int, outputWidth: Int, outputHeight: Int): Boolean {
        if (sourceWidth <= 0 || sourceHeight <= 0 || outputWidth <= 0 || outputHeight <= 0) return false
        return sourceWidth == outputWidth && sourceHeight == outputHeight
    }

    /**
     * Media3 landscape-encodes portrait video by default and writes a compensating 90/270-degree
     * orientation hint. Raw rotation equality is therefore not required for a real portrait
     * transcode, but the display-normalized dimensions must match exactly. Stream copies remain
     * strict because a remux must preserve the original orientation metadata unchanged.
     */
    internal fun sameDisplayOrientation(
        mode: BatchQualityMode,
        sourceWidth: Int,
        sourceHeight: Int,
        displayDimensionsMatch: Boolean,
        sourceRotationDegrees: Int?,
        outputRotationDegrees: Int?
    ): Boolean {
        if (!displayDimensionsMatch) return false
        val sourceRotation = sourceRotationDegrees ?: 0
        val outputRotation = outputRotationDegrees ?: 0
        if (sourceRotation !in VALID_ROTATIONS || outputRotation !in VALID_ROTATIONS) return false
        if (sourceRotation == outputRotation) return true
        if (mode != BatchQualityMode.PERCEPTUAL_LOSSLESS || sourceHeight <= sourceWidth) return false

        // The only non-exact representation accepted is Media3's default for a coded portrait
        // source: landscape-coded output with a compensating quarter-turn hint. Never accept 0/180
        // as an alternative output hint, or an arbitrary quarter-turn delta from a rotated source.
        return sourceRotation == 0 && (outputRotation == 90 || outputRotation == 270)
    }

    private val VALID_ROTATIONS = setOf(0, 90, 180, 270)

    private fun codecsMatch(left: String?, right: String?): Boolean {
        if (left == null && right == null) return true
        if (left == null || right == null) return false
        return left.equals(right, ignoreCase = true)
    }

    internal enum class ColorMatchBasis {
        EXACT,
        BOTH_NOT_EXPOSED,
        MEDIA3_ASSUMED_SDR,
        MISMATCH
    }

    private val BT601_STANDARDS = setOf(
        MediaFormat.COLOR_STANDARD_BT601_NTSC,
        MediaFormat.COLOR_STANDARD_BT601_PAL
    )

    internal data class ColorTransitionComparison(
        val transferMatches: Boolean,
        val standardMatches: Boolean,
        // True when standardMatches holds only through the BT.601 NTSC <-> PAL equivalence.
        val standardIsBt601Variant: Boolean = false,
        val rangeMatches: Boolean,
        val hdrMetadataMatches: Boolean,
        val bitDepthMatches: Boolean,
        val profileMatches: Boolean,
        val sourceHasHdrRisk: Boolean,
        val basis: ColorMatchBasis
    ) {
        val matches: Boolean
            get() = transferMatches && standardMatches && rangeMatches && hdrMetadataMatches &&
                bitDepthMatches && profileMatches
    }

    /**
     * Media3 normalizes absent/invalid input color metadata to its canonical SDR BT.709 limited
     * representation before encoding. Accept that specific, asymmetric transition only for a
     * Perceptually Lossless source with no HDR, wide-color, non-default-range, static-HDR, or
     * high-bit-depth profile evidence. An absent source field is never a general wildcard, and a
     * remux remains exact because a stream copy must not rewrite container color metadata.
     */
    internal fun compareColorTransition(
        mode: BatchQualityMode,
        source: TrackProbe,
        output: TrackProbe
    ): ColorTransitionComparison {
        val sourceHasHdrRisk = source.hasHdrOrNonDefaultColorRisk()
        val allowMedia3SdrDefault = mode == BatchQualityMode.PERCEPTUAL_LOSSLESS && !sourceHasHdrRisk
        val transfer = compareColorField(
            source.colorTransfer,
            output.colorTransfer,
            MediaFormat.COLOR_TRANSFER_SDR_VIDEO,
            allowMedia3SdrDefault
        )
        val exactOrDefaultStandard = compareColorField(
            source.colorStandard,
            output.colorStandard,
            MediaFormat.COLOR_STANDARD_BT709,
            allowMedia3SdrDefault
        )
        // Media3 collapses the BT.601 tags, but NTSC/PAL have distinct primaries. Record
        // this transition and reject it until a separate decoded-color proof exists.
        val bt601Variant = !exactOrDefaultStandard.first &&
            mode == BatchQualityMode.PERCEPTUAL_LOSSLESS &&
            source.colorStandard in BT601_STANDARDS &&
            output.colorStandard in BT601_STANDARDS
        // NTSC/PAL primaries differ. Media3's abstraction losing that distinction is not
        // decoded-color proof. Keep the diagnostic, but fail the metadata comparison.
        val standard = exactOrDefaultStandard
        val range = compareColorField(
            source.colorRange,
            output.colorRange,
            MediaFormat.COLOR_RANGE_LIMITED,
            allowMedia3SdrDefault
        )
        val staticHdrMatches = source.hdrStaticInfoDigest == output.hdrStaticInfoDigest
        // KEY_HDR10_PLUS_INFO does not prove that all per-frame dynamic metadata survived a
        // transcode. A stream copy can compare the exposed payload; a real encode fails closed.
        val hdr10PlusMatches = if (mode == BatchQualityMode.REMUX_ONLY) {
            source.hdr10PlusInfoDigest == output.hdr10PlusInfoDigest
        } else {
            source.hdr10PlusInfoDigest == null && output.hdr10PlusInfoDigest == null
        }
        val hdrMetadataMatches = staticHdrMatches && hdr10PlusMatches
        val sourceRequiresTenBit = source.requiresTenBitOutput()
        val bitDepthMatches = !sourceRequiresTenBit ||
            profileSupportsTenBit(output.videoCodec, output.videoProfile)
        val profileMatches = mode != BatchQualityMode.REMUX_ONLY ||
            source.videoProfile == output.videoProfile
        val bases = listOf(transfer.second, standard.second, range.second)
        val basis = when {
            !hdrMetadataMatches || !bitDepthMatches || !profileMatches ||
                bases.any { it == ColorMatchBasis.MISMATCH } -> ColorMatchBasis.MISMATCH
            bases.any { it == ColorMatchBasis.MEDIA3_ASSUMED_SDR } -> ColorMatchBasis.MEDIA3_ASSUMED_SDR
            bases.all { it == ColorMatchBasis.BOTH_NOT_EXPOSED } -> ColorMatchBasis.BOTH_NOT_EXPOSED
            else -> ColorMatchBasis.EXACT
        }
        return ColorTransitionComparison(
            transferMatches = transfer.first,
            standardMatches = standard.first,
            standardIsBt601Variant = bt601Variant,
            rangeMatches = range.first,
            hdrMetadataMatches = hdrMetadataMatches,
            bitDepthMatches = bitDepthMatches,
            profileMatches = profileMatches,
            sourceHasHdrRisk = sourceHasHdrRisk,
            basis = basis
        )
    }

    private fun compareColorField(
        source: Int?,
        output: Int?,
        media3SdrDefault: Int,
        allowMedia3SdrDefault: Boolean
    ): Pair<Boolean, ColorMatchBasis> = when {
        source != null && source == output -> true to ColorMatchBasis.EXACT
        source == null && output == null -> true to ColorMatchBasis.BOTH_NOT_EXPOSED
        source == null && output == media3SdrDefault && allowMedia3SdrDefault ->
            true to ColorMatchBasis.MEDIA3_ASSUMED_SDR
        else -> false to ColorMatchBasis.MISMATCH
    }

    private fun TrackProbe.hasHdrOrNonDefaultColorRisk(): Boolean {
        if (hdrMetadataPresent || videoCodec == MimeTypes.VIDEO_DOLBY_VISION) return true
        if (colorTransfer != null && colorTransfer != MediaFormat.COLOR_TRANSFER_SDR_VIDEO) return true
        if (colorStandard != null && colorStandard != MediaFormat.COLOR_STANDARD_BT709) return true
        if (colorRange != null && colorRange != MediaFormat.COLOR_RANGE_LIMITED) return true
        return profileSupportsTenBit(videoCodec, videoProfile)
    }

    private fun TrackProbe.requiresTenBitOutput(): Boolean =
        videoCodec == MimeTypes.VIDEO_DOLBY_VISION ||
            colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
            colorTransfer == MediaFormat.COLOR_TRANSFER_HLG ||
            colorStandard == MediaFormat.COLOR_STANDARD_BT2020 ||
            hdrMetadataPresent ||
            profileSupportsTenBit(videoCodec, videoProfile)

    private fun profileSupportsTenBit(mime: String?, profile: Int?): Boolean {
        if (mime == MimeTypes.VIDEO_DOLBY_VISION) return true
        if (profile == null) return false
        return when (mime) {
            MimeTypes.VIDEO_H264 -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422,
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444
            )
            MimeTypes.VIDEO_H265 -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            )
            MimeTypes.VIDEO_VP9 -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.VP9Profile2,
                MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR,
                MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR10Plus,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR,
                MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR10Plus
            )
            MimeTypes.VIDEO_AV1 -> profile in setOf(
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10,
                MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus
            )
            else -> false
        }
    }

    private fun optionalExactMatch(left: Int?, right: Int?): Boolean {
        if (left == null && right == null) return true
        if (left == null || right == null) return false
        return left == right
    }

    private fun dimensionLabel(width: Int, height: Int): String {
        return if (width > 0 && height > 0) "${width}x${height}" else "not exposed"
    }

    private fun fpsLabel(fps: Float): String {
        return if (fps > 0f) String.format(Locale.US, "%.1f", fps) else "not exposed"
    }

    private fun codecLabel(codec: String?): String {
        return when (codec) {
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.AUDIO_AAC -> "AAC"
            null -> "not exposed"
            else -> codec.substringAfter("/")
        }
    }

    private fun bitrateLabel(bitrate: Int): String {
        return if (bitrate > 0) "${bitrate / 1000} kbps" else "not exposed"
    }

    private fun rotationLabel(rotation: Int?): String {
        return rotation?.let { "${it}deg" } ?: "not exposed"
    }

    private fun sampleRateLabel(sampleRate: Int?): String {
        return sampleRate?.let { "${it}Hz" } ?: "not exposed"
    }

    private fun channelLabel(channels: Int?): String {
        return channels?.let { "${it}ch" } ?: "not exposed"
    }

    private fun colorStandardLabel(value: Int?): String {
        return value?.toString() ?: "not exposed"
    }

    private fun colorRangeLabel(value: Int?): String {
        return value?.toString() ?: "not exposed"
    }

    private fun dateVerificationLabel(removedByPrivacy: Boolean, sourcePresent: Boolean, outputPresent: Boolean): String {
        return when {
            removedByPrivacy -> "omitted by privacy setting"
            !sourcePresent -> "not exposed"
            outputPresent -> "verified"
            else -> "unverified"
        }
    }

    private fun locationVerificationLabel(sourcePresent: Boolean, outputPresent: Boolean): String {
        return when {
            !sourcePresent -> "not required"
            outputPresent -> "verified"
            else -> "unverified"
        }
    }

    private fun statusSuffix(ok: Boolean): String = if (ok) "ok" else "warn"

    private fun MediaFormat.intOrNull(key: String): Int? {
        return if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
    }

    private fun MediaFormat.byteBufferDigest(key: String): String? {
        if (!containsKey(key)) return null
        return runCatching {
            val copy = getByteBuffer(key)?.duplicate() ?: return@runCatching null
            val bytes = ByteArray(copy.remaining())
            copy.get(bytes)
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    // KEY_FRAME_RATE may be stored as an int or a float depending on the container/framework path.
    private fun MediaFormat.frameRateOrZero(): Float {
        if (!containsKey(MediaFormat.KEY_FRAME_RATE)) return 0f
        return runCatching { getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
            .recoverCatching { getFloat(MediaFormat.KEY_FRAME_RATE) }
            .getOrDefault(0f)
    }
}
