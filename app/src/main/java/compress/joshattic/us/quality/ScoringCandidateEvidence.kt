package compress.joshattic.us.quality

import compress.joshattic.us.DiagnosticsArchivePlan
import compress.joshattic.us.EvidenceBudget
import compress.joshattic.us.EvidenceStorage
import java.io.File
import java.io.OutputStream

/**
 * Content-addressed encoded files make an exact candidate reproducible. Never saves decoded frames.
 *
 * Keeping a clip is a convenience for one offline comparison. It never throws: a failed copy, a
 * full disk or a refused rename is written into the trace's provenance, and the score it belongs
 * to stands. (An exception from here used to end a scorer self-check part way.)
 */
internal object ScoringCandidateEvidence {
    const val MAX_RETAINED_BYTES_PER_RUN = EvidenceBudget.MAX_CLIP_BYTES

    /**
     * The largest single file worth keeping. Probe clips are a few MB. Certification passes the
     * whole encoded output, and one feature-length file would otherwise take the whole budget.
     */
    const val MAX_RETAINED_FILE_BYTES = 32L * 1024 * 1024

    fun attach(request: FrameTraceRequest?, file: File): FrameTraceRequest? {
        if (request == null) return null
        // Hashing reads the whole file, so it is only done for a file that may be kept.
        if (request.provenance["retainEncodedCandidates"] != true) return request.with(null, file.length(), false, "disabled")
        if (file.length() > MAX_RETAINED_FILE_BYTES) return request.with(null, file.length(), false, "file-too-large")
        return runCatching { retain(request, file) }
            .getOrElse { request.with(null, file.length(), false, "not-kept:${it.javaClass.simpleName}") }
    }

    private fun retain(request: FrameTraceRequest, file: File): FrameTraceRequest {
        val hash = file.inputStream().use {
            DiagnosticsArchivePlan.copyPayload("candidate", it, object : OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {}
            })
        }
        val dir = File(request.directory.parentFile, EvidenceStorage.CLIPS).apply { mkdirs() }
        // Says this run asked for its clips, so the budget may keep them (EvidenceBudget).
        File(dir, EvidenceStorage.ARMED_MARKER).createNewFile()
        val target = File(dir, "${hash.sha256}.mp4")
        val used = dir.listFiles().orEmpty().filter { it.name.endsWith(".mp4") }.sumOf { it.length() }
        var reason = "per-run-cap"
        if (!target.exists() && used + hash.bytes <= MAX_RETAINED_BYTES_PER_RUN) {
            val pending = File.createTempFile("candidate_", ".tmp", dir)
            try {
                file.copyTo(pending, overwrite = true)
                if (!pending.renameTo(target)) reason = "rename-refused"
            } finally { pending.delete() }
        }
        val retained = target.isFile
        return request.with(hash.sha256, hash.bytes, retained, if (retained) "retained" else reason)
    }

    private fun FrameTraceRequest.with(sha256: String?, bytes: Long, retained: Boolean, reason: String) =
        copy(provenance = provenance + mapOf(
            "candidateSha256" to sha256, "candidateBytes" to bytes,
            "candidateRetained" to retained, "candidateRetentionReason" to reason))
}
