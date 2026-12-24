package compress.joshattic.us

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.io.File

/**
 * Structured, privacy-safe batch diagnostics (schema v2).
 *
 * Every record is emitted as one compact JSON line to the `CompressorDiag` logcat tag AND appended
 * to an on-device session file. Logcat is the canonical transport here because the app runs inside
 * Samsung Secure Folder, whose private files directory cannot be pulled over adb (cross-user); the
 * system log crosses that boundary, so `adb logcat -s CompressorDiag` reconstructs the full dataset
 * even for a Secure Folder run. When the files dir IS reachable (main-profile runs) the same records
 * also land in files/diagnostics/<batchId>/ for direct inspection.
 *
 * Schema v3 (from the b169 review): job records carry the FINAL verdict in `verdict`/`verified`/
 * `replacementSafe` and the structural verifier's in `structuralVerdict`/`structuralVerified`/
 * `structuralReplacementSafe` (see FinalAcceptance), plus `finalAccepted`, `candidateBytes`,
 * `certificationDecision` and `encodePlan`; `stage` events and the learned-state snapshot/updates
 * are new. v2 records are still read: a v2 job whose candidate was discarded may carry the
 * structural verdict as if it were final, and the summariser flags those instead of trusting them.
 *
 * Schema v2 envelope (on every record): schemaVersion, batchId, eventId, sequence, eventType (also
 * mirrored as `type` for v1 readers), jobId, timestampMs, androidUserId, profileKind. `sequence` is a
 * thread-safe monotonic counter per batch; `eventId` is a fresh unique token per logical event, so a
 * reconnect replay of the same emitted line carries the same eventId (deduped downstream) while two
 * genuinely different events never collide.
 *
 * Privacy: NO video frames, NO source bytes, NO Secure Folder paths, NO raw display names or content
 * URIs ever enter a record. Sources are identified by a stable salted hash so every job can be
 * correlated across the before/after runs without exposing the private name. androidUserId is the
 * app's own user id (public via Process.myUid()); profileKind is a truthful "normal"/"secondary_profile"
 * classification — it never claims Secure Folder specifically because that cannot be proven from a
 * public API.
 */
class DiagnosticsRecorder private constructor(
    private val batchId: String,
    private val sessionFile: File?,
    private val identity: SessionIdentity
) {
    private val outcomes = mutableListOf<BatchTerminalAccountingEntry>()
    private val sequence = AtomicInteger(0)
    // Content fingerprints of every job recorded, for the session's source manifest (b177 F4).
    private val fingerprints = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var snapshotSha256: String? = null
    private val learningUpdates = AtomicInteger(0)

    /**
     * Which job and attempt the next learned-state writes belong to (b177 F4). Items run one at a
     * time, so the pipeline sets this when an item or an attempt starts and clears it after; a
     * write outside any item is recorded with a null job, as before.
     */
    data class LearningContext(val sourceKey: String, val token: Int, val attemptIndex: Int)

    @Volatile var learningContext: LearningContext? = null

    fun jobId(sourceKey: String): String = redactedJobId(sourceKey)

    /**
     * One record. [type] names the event; [jobId] correlates per-item events (null for session
     * events); [fields] must already be privacy-safe. The v2 envelope is added here so no caller can
     * forget it, and the sequence/eventId are generated atomically per event.
     */
    fun record(type: String, jobId: String? = null, fields: Map<String, Any?>) {
        val obj = JSONObject()
        obj.put("schemaVersion", SCHEMA_VERSION)
        obj.put("batchId", batchId)
        obj.put("eventId", newEventId())
        obj.put("sequence", sequence.getAndIncrement())
        obj.put("eventType", type)
        // Mirror the v1 field name so older parsers keep working during migration.
        obj.put("type", type)
        obj.put("jobId", jobId ?: JSONObject.NULL)
        obj.put("timestampMs", System.currentTimeMillis())
        obj.put("androidUserId", identity.androidUserId)
        obj.put("profileKind", identity.profileKind)
        putFields(obj, fields)
        val line = obj.toString()
        Log.i(TAG, line)
        runCatching { sessionFile?.appendText(line + "\n") }
    }

    /**
     * @param learnedStateIdentity fingerprint of the learned per-profile ratios at batch start
     *   (see [SmartPerceptualProfileEngine.learnedStateIdentity]). The engine is a ratchet: once a
     *   profile class has measured visible loss it stops probing for several ladders, so two runs
     *   of the same corpus are NOT comparable unless this value matches. Recording it is what lets
     *   `compare_sessions.py` say whether a difference between runs was controlled for at all.
     */
    fun sessionStart(
        mode: String,
        selectedCount: Int,
        learnedStateIdentity: String? = null,
        exhaustivePerceptualLossless: Boolean? = null
    ) {
        record(
            "session_start",
            fields = mapOf(
                "schema" to SCHEMA_VERSION,
                "packageName" to identity.packageName,
                "appVersionName" to identity.appVersionName,
                "appVersionCode" to identity.appVersionCode,
                "buildCommit" to identity.buildCommit,
                // Monotonic and orderable, unlike buildCommit: a PR build's commit is a merge SHA
                // GitHub recomputes, so two captures cannot be ranked by it. See app/build.gradle.kts.
                "buildTag" to identity.buildTag,
                "buildNumber" to identity.buildNumber,
                "buildType" to identity.buildType,
                "gitAppId" to APP_ID,
                "androidUserId" to identity.androidUserId,
                "profileKind" to identity.profileKind,
                "processUid" to identity.processUid,
                "deviceModel" to Build.MODEL,
                "manufacturer" to Build.MANUFACTURER,
                "androidRelease" to Build.VERSION.RELEASE,
                "sdkInt" to Build.VERSION.SDK_INT,
                "mode" to mode,
                "selectedCount" to selectedCount,
                "exhaustivePerceptualLossless" to exhaustivePerceptualLossless,
            "learnedStateIdentity" to learnedStateIdentity,
                "privacy" to "redacted-hashes"
            )
        )
    }

    /** Full per-job record: identity + probe + plan + operation + verification + terminal. */
    fun job(
        sourceKey: String,
        displayNameForHashOnly: String,
        sourceMime: String?,
        width: Int,
        height: Int,
        fps: Float,
        durationMs: Long,
        sourceSize: Long,
        sourceTotalBitrate: Int,
        bitrateWasMeasured: Boolean,
        hdr: Boolean,
        audioMime: String?,
        audioBitrate: Int,
        requestedMode: String,
        effectiveMode: String,
        plannedOutputMime: String?,
        plannedTargetRatio: Double?,
        plannedTargetVideoBitrate: Int?,
        plannedDecisionReason: String?,
        wasStreamCopy: Boolean,
        verdict: String?,
        verified: Boolean,
        // Whether sampled pixel scoring ACTUALLY measured and passed this output (QUAL-001). Keeps
        // captures/analytics consistent with the user-facing wording: a structurally-verified output
        // records verified=true but pixelCertified=false, so no analysis can mistake structural
        // acceptance for perceptual proof.
        pixelCertified: Boolean = false,
        replacementSafe: Boolean,
        blockReason: String?,
        outputSize: Long,
        terminal: BatchTerminalResult,
        elapsedMs: Long,
        // When a Perceptually Lossless encode was attempted and then discarded in favour of a remux,
        // these preserve WHY in the structured record itself — the per-field verification block reason
        // and the discarded encode's measured video bitrate. Without them the remux re-verification
        // overwrites verdict/blockReason and an UNEXPECTED_REMUX is opaque in a privacy-mode capture.
        fallbackReason: String? = null,
        // Probe-ladder trace (schema-additive): the exact ratios attempted ("0.70,0.80,0.90"),
        // the pixel-proven winner, and the prober's decision detail. Together these prove
        // whether a trial encode happened for this job and what it measured — the difference
        // between "rejected by prediction" and "rejected by evidence" in every capture.
        probedRatios: String? = null,
        pixelProvenRatio: Double? = null,
        probeDetail: String? = null,
        // Raw evidence behind the probe/certification decisions ("mean/p5/min;…" per window)
        // and the job's thermal bracket — enough to recalibrate window thresholds and correlate
        // throughput vs thermal state from a privacy-mode capture alone.
        probeWindowScores: String? = null,
        // Per-window frame-pairing diagnostics of the same rung ("ref=N,dist=N,extra=a/b,
        // skewMs=first/maxAbs/meanAbs;…"): whether the scored pairs were actually the same
        // moments in time. Separates "measured real quality" from "scored misaligned frames".
        probePairDiag: String? = null,
        certWindowScores: String? = null,
        // Per-window CAMBI banding summary of the certified output ("cambi=mean/p95/max;…"),
        // collected on certification only. Higher means MORE banding — the opposite polarity to
        // VMAF. Recorded so a capture round can establish what banding real perceptually-lossless
        // outputs actually produce; NO acceptance decision reads it (see WindowBandingDiag).
        certBandingDiag: String? = null,
        certV1Scores: String? = null,
        probeV1Scores: String? = null,
        probeRateDiag: String? = null,
        // Why sampled pixel certification did or did not run (see CertificationStatus). A null
        // certWindowScores is ambiguous on its own; this disambiguates it.
        certificationStatus: String? = null,
        // See AudioPreservation: bit-identical copy / inferred copy / re-encoded, per job.
        audioPreservation: String? = null,
        // For a kept original: on what basis (measured, learned, heuristic, cannot be measured),
        // in the same words the user saw. plannedDecisionReason keeps the plan's raw reason, which
        // may be a heuristic prediction; this field says so.
        decisionBasis: String? = null,
        // Set only when Media3 could not parse the source: what it read instead, or why nothing
        // (Media3InputNormalizer). Null for every file Media3 read directly.
        media3Input: String? = null,
        // Requested vs actual encoder configuration (see EncoderConfigDelta). Media3 format
        // fallback can substitute MIME or resolution and still report success; without this a
        // later verification rejection is inexplicable from a capture alone.
        encoderConfig: String? = null,
        // The named verification predicates that did NOT pass (VerificationChecks.failures).
        // Three distinct states, all meaningful, so this is emitted as a JSON array and never
        // collapsed to a string:
        //   null  - no output verification ran (retained source, or the job never produced a file)
        //   []    - verification ran and every predicate in scope passed... OR the verdict was
        //           negative while naming nothing, which is the "failing=none-identified"
        //           contradiction and must stay visible in the capture rather than be hidden
        //   [..]  - the diagnosable case
        // A capture without this field cannot explain a rejection: two 219-job batches ended with
        // a 0% pass rate on generated outputs and nothing on record to say which parity check
        // rejected them.
        failedChecks: List<String>? = null,
        thermalStart: String? = null,
        thermalEnd: String? = null,
        // Inter-item handoff: thermal cooldown (ms) applied after the previous item, before this
        // one. 0 when the previous item ran no full encode or was skipped. Timing telemetry only.
        precedingCooldownMs: Long? = null,
        // Keep-original fast path: REUSED_SOURCE (original surfaced, no copy) vs GENERATED_FILE;
        // the guard that blocked reuse; and the bytes whose stream-copy was avoided.
        materializationMode: String? = null,
        originalReuseBlockReason: String? = null,
        copyAvoidedBytes: Long? = null,
        discardedVideoBitrate: Int? = null,
        // Schema v3: final acceptance kept apart from structural verification (FinalAcceptance).
        finalAccepted: Boolean? = null,
        candidateBytes: Long? = null,
        structuralVerdict: String? = null,
        structuralVerified: Boolean? = null,
        structuralReplacementSafe: Boolean? = null,
        // CertificationDecision.wire for the certification that decided the job, when one ran.
        certificationDecision: String? = null,
        // ResolvedEncodePlan.describe() of the encode that ran (null when none did).
        encodePlan: String? = null,
        // Every full-encode attempt for this job, in order (see SaferRungRetry): ratio, outcome, ms.
        attempts: String? = null,
        // b177 F3: the same attempts as structured objects (AttemptLedger.Entry.toMap), and how many
        // started, which counts attempts that ended without a candidate.
        attemptLedger: List<Map<String, Any?>>? = null,
        attemptsStarted: Int? = null,
        // b177 F2: the probe rung whose windows are in probeWindowScores (RungEvidence.id), and the
        // request identity of the kept encode (EncodeConfigIdentity). A drift join needs both to match.
        probeRungId: String? = null,
        encodeConfigId: String? = null,
        // b177 F5: what the resolved plan asked for the audio ("copy", "reencode", "none"); the
        // observed result is audioPreservation.
        audioRequested: String? = null,
        // SourceFingerprint of the source (sampled content hash), for matching runs by content.
        sourceFingerprint: String? = null,
        // VerificationChecks.differencesOutside: how the output differs from the source in ways
        // its mode does not judge. Never failed checks.
        unjudgedDifferences: List<String>? = null,
        // OutputDisposition.fields(): generated, verified, kept, counted and replaceable, each
        // stated on its own. Null only on records written by code that predates it.
        disposition: Map<String, Any?>? = null
    ) {
        val accountingEntry = BatchTerminalAccountingEntry(terminal, sourceSize, outputSize)
        outcomes += accountingEntry
        val rawByteDelta = if (outputSize > 0L) sourceSize - outputSize else 0L
        val savedBytes = BatchTerminalAccounting.savedBytes(accountingEntry)
        val savedPct = if (sourceSize > 0 && terminal.countsAsRealCompression) {
            savedBytes.toDouble() / sourceSize.toDouble()
        } else {
            0.0
        }
        val id = jobId(sourceKey)
        sourceFingerprint?.let { fingerprints[id] = it }
        record(
            "job",
            jobId = id,
            fields = mapOf(
                "id" to id,
                "nameHash" to redactedNameHash(displayNameForHashOnly),
                "ext" to (displayNameForHashOnly.substringAfterLast('.', "none").lowercase()),
                "sourceMime" to sourceMime,
                "w" to width, "h" to height, "fps" to fps, "durationMs" to durationMs,
                "sourceSize" to sourceSize,
                "sourceTotalBitrate" to sourceTotalBitrate,
                "bitrateMeasuredFromSize" to bitrateWasMeasured,
                "hdr" to hdr,
                "audioMime" to audioMime, "audioBitrate" to audioBitrate,
                "requestedMode" to requestedMode,
                "effectiveMode" to effectiveMode,
                "plannedOutputMime" to plannedOutputMime,
                "plannedTargetRatio" to plannedTargetRatio,
                "plannedTargetVideoBitrate" to plannedTargetVideoBitrate,
                "plannedDecisionReason" to plannedDecisionReason,
                "wasStreamCopy" to wasStreamCopy,
                "verdict" to verdict,
                "verified" to verified,
                "failedChecks" to failedChecks?.let { JSONArray(it) },
                "unjudgedDifferences" to unjudgedDifferences?.let { JSONArray(it) },
                "disposition" to disposition?.let { JSONObject(it as Map<*, *>) },
                "pixelCertified" to pixelCertified,
                "replacementSafe" to replacementSafe,
                "blockReason" to blockReason,
                "fallbackReason" to fallbackReason,
                "discardedVideoBitrate" to discardedVideoBitrate,
                "probedRatios" to probedRatios,
                "pixelProvenRatio" to pixelProvenRatio,
                "probeDetail" to probeDetail,
                "probeWindowScores" to probeWindowScores,
                "probePairDiag" to probePairDiag,
                "certWindowScores" to certWindowScores,
                "certBandingDiag" to certBandingDiag,
                // VMAF v1 shadow scores (mean/p5/min per window, ";"-joined). Telemetry only.
                "certV1Scores" to certV1Scores,
                "probeV1Scores" to probeV1Scores,
                "probeRateDiag" to probeRateDiag,
                "certificationStatus" to certificationStatus,
                "audioPreservation" to audioPreservation,
                "decisionBasis" to decisionBasis,
                "media3Input" to media3Input,
                "encoderConfig" to encoderConfig,
                "thermalStart" to thermalStart,
                "thermalEnd" to thermalEnd,
                "precedingCooldownMs" to precedingCooldownMs,
                "materializationMode" to materializationMode,
                "originalReuseBlockReason" to originalReuseBlockReason,
                "copyAvoidedBytes" to copyAvoidedBytes,
                "finalAccepted" to finalAccepted,
                "candidateBytes" to candidateBytes,
                "structuralVerdict" to structuralVerdict,
                "structuralVerified" to structuralVerified,
                "structuralReplacementSafe" to structuralReplacementSafe,
                "certificationDecision" to certificationDecision,
                "encodePlan" to encodePlan,
                "attempts" to attempts,
                "attemptLedger" to attemptLedger?.let { list -> JSONArray(list.map { JSONObject(it as Map<*, *>) }) },
                "attemptsStarted" to attemptsStarted,
                "probeRungId" to probeRungId,
                "encodeConfigId" to encodeConfigId,
                "audioRequested" to audioRequested,
                "sourceFingerprint" to sourceFingerprint,
                "outputSize" to outputSize,
                "rawByteDelta" to rawByteDelta,
                "savedBytes" to savedBytes,
                "savedPct" to savedPct,
                "terminal" to terminal.name,
                "countsAsRealCompression" to terminal.countsAsRealCompression,
                "elapsedMs" to elapsedMs
            )
        )
    }

    /**
     * One pipeline stage of one attempt: `plan`, `probe_rung`, `size_gate`, `encode`, `finalize`,
     * `verify`, `certify`, `retry`, `accept`. [reasonCode] is a stable machine-readable token (see
     * [StageEvent]); [fields] are privacy-safe values of that stage. Additive telemetry: no decision
     * reads it.
     */
    fun stage(event: StageEvent) {
        record(
            "stage",
            jobId = jobId(event.sourceKey),
            fields = linkedMapOf<String, Any?>(
                "attempt" to event.attempt,
                "attemptIndex" to event.attemptIndex,
                "stage" to event.stage,
                "reasonCode" to event.reasonCode,
                "elapsedMs" to event.elapsedMs
            ) + event.fields
        )
    }

    /**
     * The learned state the batch STARTS from, in full, with its hash: a replay needs the state,
     * not only [SmartPerceptualProfileEngine.learnedStateIdentity]. Keys are technical profile
     * buckets (device, codecs, resolution/fps/bitrate classes); they carry no file names or paths.
     */
    fun learnedStateSnapshot(snapshot: LearnedStateSnapshot) {
        snapshotSha256 = snapshot.sha256
        record(
            "learned_state_snapshot",
            fields = mapOf(
                "profiles" to JSONObject(snapshot.entries as Map<*, *>),
                "profileCount" to snapshot.entries.size,
                "sha256" to snapshot.sha256
            )
        )
    }

    /** One learned-state write, in the order it happened, so the snapshot plus updates replays exactly. */
    fun learnedStateUpdate(key: String, before: String?, after: String) {
        val ctx = learningContext
        record(
            "learned_state_update",
            jobId = ctx?.let { jobId(it.sourceKey) },
            fields = mapOf(
                "profileKey" to key, "before" to before, "after" to after,
                // Linked to the job/attempt that caused it and to the snapshot it builds on.
                "attempt" to ctx?.token, "attemptIndex" to ctx?.attemptIndex,
                "updateIndex" to learningUpdates.getAndIncrement(),
                "snapshotSha256" to snapshotSha256
            )
        )
    }

    /**
     * A full-content hash of one source (opt-in, FullSourceHash), taken [phase] "before" its job
     * starts or "after" it ends. The recorder hashes the source key into the job id as usual; no
     * path or name is written. The hashing time is kept here, outside the job's elapsed time.
     */
    fun sourceHash(sourceKey: String, phase: String, result: FullSourceHash.Result) {
        record(
            "source_hash",
            jobId = jobId(sourceKey),
            fields = mapOf(
                "phase" to phase,
                "sha256" to result.sha256,
                "bytes" to result.bytes,
                "hashMs" to result.elapsedMs,
                "error" to result.error
            )
        )
    }

    /**
     * Session-level identities: scoring libraries/models, the device's encoder inventory, and the
     * batch's output settings as they stood when it started ([batchSettings]: replace originals,
     * backup before replace, the Shizuku fallback, metadata privacy, codec and frame-rate options).
     * Without them a capture could not say whether an untouched original meant "replacement was
     * off" or "replacement was refused". Option labels and switches only: no path, name or URI.
     */
    fun runIdentity(
        scoring: Map<String, Any?>,
        encoders: List<EncoderInventory.Entry>,
        batchSettings: Map<String, Any?> = emptyMap()
    ) {
        record(
            "run_identity",
            fields = linkedMapOf<String, Any?>(
                "scoring" to JSONObject(scoring as Map<*, *>),
                "encoderInventory" to JSONArray(encoders.map { it.compact() }),
                "encoderCount" to encoders.size,
                "sourceFingerprintBasis" to SourceFingerprint.BASIS,
                "batchSettings" to JSONObject(batchSettings as Map<*, *>)
            )
        )
    }

    fun sessionSummary(totalElapsedMs: Long) {
        val summary = BatchTerminalAccounting.summarize(outcomes)
        record(
            "session_summary",
            fields = mapOf(
                "processed" to summary.processedCount,
                "failed" to summary.failedCount,
                "skipped" to summary.skippedCount,
                "cancelled" to summary.cancelledCount,
                "realCompressions" to summary.realCompressionCount,
                "nonCompressions" to summary.nonCompressionCount,
                "realCompressionInputBytes" to summary.realCompressionInputBytes,
                "realCompressionOutputBytes" to summary.realCompressionOutputBytes,
                "totalBytesSaved" to summary.totalBytesSaved,
                "totalElapsedMs" to totalElapsedMs,
                "sourceManifestSha256" to SourceFingerprint.manifest(fingerprints),
                "sourceManifestJobs" to fingerprints.size,
                "learnedStateUpdates" to learningUpdates.get()
            )
        )
    }

    /** Terminal record for a user-cancelled batch. Still one session terminal event. */
    fun sessionCancelled(totalElapsedMs: Long, reason: String) {
        val summary = BatchTerminalAccounting.summarize(outcomes)
        record(
            "session_cancelled",
            fields = mapOf(
                "processed" to summary.processedCount,
                "cancelled" to summary.cancelledCount,
                "realCompressions" to summary.realCompressionCount,
                "totalBytesSaved" to summary.totalBytesSaved,
                "totalElapsedMs" to totalElapsedMs,
                "reason" to reason
            )
        )
    }

    /** Terminal record for a batch that aborted with an unrecovered error. */
    fun sessionFailed(totalElapsedMs: Long, reason: String) {
        val summary = BatchTerminalAccounting.summarize(outcomes)
        record(
            "session_failed",
            fields = mapOf(
                "processed" to summary.processedCount,
                "failed" to summary.failedCount,
                "realCompressions" to summary.realCompressionCount,
                "totalElapsedMs" to totalElapsedMs,
                "reason" to reason
            )
        )
    }

    private fun newEventId(): String = "evt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)

    private data class SessionIdentity(
        val packageName: String,
        val appVersionName: String,
        val appVersionCode: Long,
        val buildCommit: String,
        val buildTag: String,
        val buildNumber: Int,
        val buildType: String,
        val androidUserId: Int,
        val profileKind: String,
        val processUid: Int
    )

    companion object {
        const val TAG = "CompressorDiag"
        internal fun putFields(obj: JSONObject, fields: Map<String, Any?>) {
            // put(Object) stringifies raw Kotlin maps on Android. The ledger uses real JSON;
            // per-session observations and nested window details must preserve the same types.
            for ((key, value) in fields) obj.put(key, JSONObject.wrap(value) ?: JSONObject.NULL)
        }
        const val SCHEMA_VERSION = 3
        private const val APP_ID = "io.github.zfkirke0109.galaxycompressor"
        // Per-process random-free salt: a fixed app salt keeps hashes stable across the before/after
        // runs (so jobs correlate) while still not being a reversible identifier.
        private const val SALT = "galaxycompressor-diag-v1"

        internal fun redactedJobId(sourceKey: String): String = "job_" + stableHash(sourceKey)
        internal fun redactedNameHash(displayName: String): String = stableHash(displayName)

        private fun stableHash(value: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-1")
            md.update(SALT.toByteArray())
            md.update(value.toByteArray(Charsets.UTF_8))
            return md.digest().joinToString("") { "%02x".format(it) }.substring(0, 12)
        }

        // UID layout is userId * PER_USER_RANGE + appId; PER_USER_RANGE is 100000. Process.myUid()
        // is public, so this yields the app's own Android user id (0 normal, >0 secondary profile
        // such as Secure Folder) without any cross-user permission.
        private const val PER_USER_RANGE = 100_000

        private fun buildIdentity(context: Context): SessionIdentity {
            val uid = Process.myUid()
            val userId = uid / PER_USER_RANGE
            val info = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0)
            }.getOrNull()
            @Suppress("DEPRECATION")
            val versionCode = info?.let {
                if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
            } ?: -1L
            val debuggable = context.applicationInfo.flags and
                android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            val buildCommit = runCatching { BuildConfig.GIT_COMMIT }.getOrDefault("unknown")
            val buildTag = runCatching { BuildConfig.BUILD_TAG }.getOrDefault("unknown")
            val buildNumber = runCatching { BuildConfig.BUILD_NUMBER }.getOrDefault(0)
            return SessionIdentity(
                packageName = context.packageName,
                appVersionName = info?.versionName ?: "unknown",
                appVersionCode = versionCode,
                buildCommit = buildCommit,
                buildTag = buildTag,
                buildNumber = buildNumber,
                buildType = if (debuggable) "debug" else "release",
                androidUserId = userId,
                profileKind = if (userId == 0) "normal" else "secondary_profile",
                processUid = uid
            )
        }

        /**
         * The identity every session record carries, as a map for the diagnostics archive
         * manifest. Technical identifiers only.
         */
        fun identityMap(context: Context): Map<String, Any?> {
            val id = buildIdentity(context)
            return linkedMapOf(
                "packageName" to id.packageName,
                "appVersionName" to id.appVersionName,
                "appVersionCode" to id.appVersionCode,
                "buildCommit" to id.buildCommit,
                "buildTag" to id.buildTag,
                "buildNumber" to id.buildNumber,
                "buildType" to id.buildType,
                "androidUserId" to id.androidUserId,
                "profileKind" to id.profileKind,
                "deviceModel" to Build.MODEL,
                "manufacturer" to Build.MANUFACTURER,
                "androidRelease" to Build.VERSION.RELEASE,
                "sdkInt" to Build.VERSION.SDK_INT,
                "schemaVersion" to SCHEMA_VERSION
            )
        }

        /** Every run directory under `diagnostics/` that holds a session or decision log. */
        fun runDirectories(context: Context): List<File> = runDirectories(File(context.filesDir, "diagnostics"))

        /** Every run directory under [root] that holds a session or decision log. */
        internal fun runDirectories(root: File): List<File> {
            if (!root.isDirectory) return emptyList()
            return root.listFiles().orEmpty().filter { dir ->
                dir.isDirectory && DiagnosticsArchivePlan.isRunDirectoryName(dir.name) &&
                    (File(dir, "session.jsonl").isFile || File(dir, "decisions.log").isFile)
            }
        }

        /**
         * The directory [runId] writes to under [root]: room is made for it first (keep the newest
         * runs, so the export stays one archive a phone can send and the folder cannot grow without
         * bound), then it is created and given its place in the start order. Every run starts
         * here, whichever file it opens first: a batch's decision log and session record, the
         * synthetic self-test's session, and the scorer self-check, which writes only a decision
         * log and used to make no room at all. Null when the directory cannot be created.
         */
        internal fun openRunDirectory(root: File, runId: String): File? {
            runCatching {
                DiagnosticsRetention.runsToPruneBeforeStart(runDirectories(root).map { it.name }, runId) { RunSequence.of(File(root, it)) }
                    .forEach { name -> File(root, name).deleteRecursively() }
            }
            // The run count says nothing about size: see EvidenceBudget.
            runCatching { EvidenceStorage.sweep(root, System.currentTimeMillis(), protect = setOf(runId)) }
            return runCatching { File(root, runId).apply { mkdirs() }.also { RunSequence.stamp(root, it) } }.getOrNull()
        }

        fun start(
            context: Context,
            batchId: String,
            mode: String,
            selectedCount: Int,
            learnedStateIdentity: String? = null,
            exhaustivePerceptualLossless: Boolean? = null
        ): DiagnosticsRecorder {
            val file = openRunDirectory(File(context.filesDir, "diagnostics"), batchId)?.let { File(it, "session.jsonl") }
            return DiagnosticsRecorder(batchId, file, buildIdentity(context)).also {
                it.sessionStart(mode, selectedCount, learnedStateIdentity, exhaustivePerceptualLossless)
            }
        }

        /**
         * Emit a self-contained, privacy-safe synthetic session (session_start + one synthetic job +
         * session_summary) so the autonomous recorder can be validated in normal Android and Secure
         * Folder WITHOUT running a real video batch. Touches no media, replaces no files, exposes no
         * personal data. batchId carries a "selftest" marker and a caller token so repeated runs are
         * distinguishable in the log buffer.
         */
        fun runSelfTest(context: Context, token: String): String {
            val batchId = "selftest_$token"
            val recorder = start(context, batchId, mode = "self_test", selectedCount = 1)
            recorder.job(
                sourceKey = "selftest://synthetic/$token",
                displayNameForHashOnly = "selftest_synthetic.mp4",
                sourceMime = "video/avc",
                width = 1080, height = 1920, fps = 30f, durationMs = 5_000L,
                sourceSize = 10_000_000L,
                sourceTotalBitrate = 16_000_000,
                bitrateWasMeasured = false,
                hdr = false,
                audioMime = "audio/mp4a-latm", audioBitrate = 128_000,
                requestedMode = "Perceptually Lossless",
                effectiveMode = "Perceptually Lossless",
                plannedOutputMime = "video/hevc",
                plannedTargetRatio = 0.85,
                plannedTargetVideoBitrate = 13_600_000,
                plannedDecisionReason = null,
                wasStreamCopy = false,
                verdict = "Perceptually Lossless Verified (self-test synthetic)",
                verified = true,
                replacementSafe = false,
                blockReason = null,
                outputSize = 7_000_000L,
                terminal = BatchTerminalResult.TRANSCODED_SMALLER,
                elapsedMs = 1_234L
            )
            recorder.sessionSummary(totalElapsedMs = 1_500L)
            return batchId
        }
    }
}
