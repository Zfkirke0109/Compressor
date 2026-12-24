# Perceptually Lossless: definition, gates, and how to validate the claim

This document says what the app means when it labels an output "Perceptually Lossless", what
evidence it requires before it says so, and how that claim is to be validated with people rather
than with one number.

The viewing reference below was established on the S23 Ultra. The S26 Ultra and S23 Ultra now have separate encoder profiles. Sections 8–12 of the [device validation notes](DEVICE_VALIDATION.md) cover the S26 measurements, including retries, audio repair and safe-copy recovery.

## 1. The definition

An output is *perceptually lossless* for a viewing condition **V** when a normal-sighted viewer,
watching the output and the source under **V**, cannot reliably tell which is which.

- **V for this project:** the Galaxy S23 Ultra's own display at its native resolution, held at a
  normal hand-held distance (about 5 screen heights, the condition VMAF's phone models are built
  for), indoors, at the brightness the user normally uses, played at native frame rate with the
  device's own player. Audio through the device's speakers or wired/Bluetooth headphones at a
  normal listening level.
- **"Cannot reliably tell"** means: in a forced-choice test the viewer does no better than chance
  at a stated confidence (Section 4).
- The definition is about the *whole output* — video and audio — but the two are validated by
  separate paths and reported separately (Section 3).

Everything else in the pipeline is a *proxy* for this definition. Objective metrics are gates that
decide whether a file may carry the label; they do not define it.

## 2. The objective gates (what the app checks today)

The video verdict requires **all** of:

1. **Structural parity** (`OutputVerifier`): resolution, frame rate, frame count, duration,
   rotation, HDR/colour metadata, audio codec/channels/sample rate, and metadata survive intact;
   the output is strictly smaller than the source. A failure here is terminal.
   The frame count is the whole timeline: every video sample the platform's reader lists for the
   source has to be in the output, at the same time relative to the first. Samples outside the
   source's edit list count too, because that reader lists them and a player built on it can show
   them (decided November 12; `docs/DEVICE_VALIDATION.md` §6).
2. **Sampled pixel measurement** (`VmafPairScorer`, libvmaf 3.0.0, model `vmaf_v0.6.1`, luma,
   8-bit, native resolution, no rescaling, **no phone transform**: `VmafPairScorer` passes
   `phoneModel = false` explicitly, pinned by `VmafPairScorer.PRODUCTION_PHONE_MODEL` and a unit
   test, because `VmafNative.open` defaults to true): up to three 1.2 s windows of the *final
   output* (longer below ~12 fps, so each holds at least 12 frames) are decoded and paired
   frame-for-frame with the source by presentation time. Every window must hold at least 12
   compared frames and pass `mean ≥ 95.5`, `5th percentile ≥ 91`, `minimum frame ≥ 84`
   (`QualityProbePolicy`).
   **Coverage is a sample, not the file.** A clip too short for three separate windows gets fewer:
   in b169, 21 of the 23 accepted outputs were certified on three windows and 2 on one. No claim is
   made about anything outside the windows (Section 2.1); the job record carries the window count
   and scores, so a reader can see how much of each file was looked at.
   The same windows, at the same positions, are used by the probe ladder that chose the bitrate,
   so probe and certification are comparable frame for frame.
3. **Measured evidence only.** A window that could not be decoded or aligned is "unavailable",
   never a pass and never a rejection of the content. Only a scored window may reject a file as
   "would visibly lose quality", and only a scored window may certify it. A window with fewer than
   12 compared frames is **insufficient evidence** (`CertificationDecision.INSUFFICIENT_EVIDENCE`):
   the output is not accepted, the original is kept as "re-encode could not be verified", and the
   learned profile is not told anything. One adequately sampled window below the bar is a measured
   failure whatever the other windows hold. Frames that cannot be time-aligned stay a measured
   rejection (frame loss or retiming), distinct from "unavailable".

### 2.0.1 Two protocols, two sets of numbers

The app and the offline harness do not apply the same test, and one must never stand in for the
other:

| | **App PL certification** (`QualityProbePolicy`) | **Offline whole-clip audit** (`measure_quality.py`) |
|---|---|---|
| What is scored | up to 3 sampled windows, each after a decoded, unscored lead-in, one motion-context pair | every frame of the clip |
| Gates | window mean ≥ 95.5, 5th percentile ≥ 91, minimum ≥ 84, ≥ 12 frames per window | clip mean ≥ 95, 1st percentile ≥ 90, minimum ≥ 80, plus SSIM (mean ≥ 0.990, min ≥ 0.950) and PSNR (mean ≥ 40 dB, min ≥ 30 dB) |
| Model | libvmaf 3.0.0 `vmaf_v0.6.1`, no phone transform, 8-bit 4:2:0 luma, native resolution | libvmaf `vmaf_v0.6.1` default model, native resolution |
| Probe selection | + 0.5 / + 1.25 / + 1.0 margins (probe only) | none |

An offline label is not an app decision. A **parity measurement** that could settle whether the
two agree on the same frames must match: the model and library version, the transform flag, the
decoded pixel format and range, PTS alignment, the context frame, the exact window bounds, the
quantile definition (the app's p5 is the value at index `floor((n − 1) × 0.05)` of the sorted
frames) and the actual frame counts. That parity mode does not exist yet; until it does, a
disagreement is a question, not evidence that either threshold is wrong.

### 2.0 How the probe ladder chooses a ratio

The ladder encodes the three windows at each candidate ratio and scores them against the source.
It does **not** select a ratio the moment it clears the bar above. A full encode lands slightly
below its probe on the same frames: in b165, 63 windows scored on both showed the full encode
lower by (10th percentile / worst) 0.52 / 1.16 on the mean, 1.25 / 1.76 on the 5th percentile and
0.89 / 3.62 on the minimum. Seven of 23 certified encodes failed, every one after a probe that had
cleared some gate by less than 0.5.

So a rung is **selected** only when it clears the bar by the 10th-percentile drift
(`QualityProbePolicy.PROBE_SELECTION`: +0.5 mean, +1.25 5th percentile, +1.0 minimum). A rung that
clears the bar but not the margin is *marginal*: the ladder tries the next, safer rung. If no rung
clears the margin, the highest marginal rung is still attempted, labelled "by only X, below the
selection margin; certification decides", and certification judges the real output against the
unchanged bar. The margin changes which encode is attempted, never what is accepted. The session
summariser prints the drift and the marginal trials of every capture (`probe->cert`,
`marginal trials`), so the margin is re-measured each run rather than trusted. A marginal trial is
a full encode whose attempt-ledger entry names a probe rung that the job's own `probe_rung` record
(same rung and config id) calls marginal; its outcome is that attempt's own, and a safer retry that
passes afterwards is counted as the retry's. Prose such as "below the selection margin" is not
evidence of an encode: in the v1.6.311 batch it matched one size-gated job that never encoded, while
the ledger holds six trials (four accepted, two measured below the bar and then accepted at 0.95).

A ladder that runs past its time budget skips the rungs in between and still measures the safest
one, so a file is never re-encoded at the default ratio on no evidence after its lower rungs
failed (b166 wasted three full encodes that way).

A passing rung is encoded only if the output is predicted to be smaller than the source. That
prediction uses the encoder's overshoot, and the probe clips measure it on the file itself: b167's
4K `job_732f7ecfb699` was predicted at 1.003x from the class's learned value, measured at 1.26x by
its probes and encoded at 1.235x, 587 MB for a 528 MB source. The probe measurement runs high
(over 40 encodes, actual minus predicted averaged −0.030, sd 0.033; b168 repeated it), so the gate
takes the measured mean less 0.13 (`MeasuredOvershoot`). The first version also took the class's
learned value whenever that was higher, and claimed from a replay that this skipped nothing that
saved. b168 disproved it: `job_458aa0663c3e` passed its probes at 0.90 and was kept, because one
heavily compressed file had raised the 4K H.264 bucket's learned overshoot to 1.119, although b167
had encoded 458a itself at 1.003 and saved 9.5 %. The replay had assumed a learned value of 1.0 for
every file. Now a file's own probe bound decides whenever it has one; the learned value, now a plain
order-independent mean, only stands in when the probes gave fewer than two windows. When the gate
keeps the original, the message says the quality was measured and the size was predicted. It no
longer falls back to the inference plan, whose target ratio may be a rung the probes had just
measured as failing.

In Exhaustive mode, when the preferred rung predicts an output at least as large as the source,
the planner checks the other rungs it already measured on the same windows and encoder. It first
looks for the smallest predicted output among candidates that cleared the selection margin. If
only marginal passes fit, it tries the highest of those ratios. The chosen rung supplies its own
scores and bitrate observations. Only the verified size and certification of the finished file
can count as savings.

Each window holds at least 12 compared frames. At 30 fps the calibrated 1.2 s holds 36; below about
11.7 fps the window now grows to hold 14 (`QualityProbePolicy.windowDurationUs`). A rung whose only
problem is a window with too few frames is *undecided*, never a measured rejection: b168's 10 fps
`job_478c2fa19100` was skipped as "would visibly lose quality" on windows that cleared every gate.

The retry at the 0.97 ceiling after a failing safest rung now needs that rung within 0.5 of the bar
(it was 2.5). Across b166–b168 that retry ran 122 times and passed 0 times; near the ceiling the
mean gains about 0.04 VMAF per +0.01 of ratio. A 0.98 or 0.99 rung was considered and not added:
at 0.97 the encoder already spends 97 % of the source's own bitrate, it responds normally (+1.8 %
bits for +2.1 % requested), quality barely moves, and on each file's own measured slope at most two
b168 files could cross, both with under 1 % to gain before overshoot.

The encoder request is the same for probes and the full encode: bitrate mode, keyframe interval
(matched to the source's own, 1 to 5 s; see `KeyframeIntervalPolicy`) and the opt-in B-frame
experiment. Media3's default of one keyframe per second spent roughly three times the source's
share of bits on intra frames for every b165 source, all of which had 3 s keyframe intervals.

The thresholds were set from an offline calibration suite on a PC (`scripts/diagnostics/
measure_quality.py`) and have not been changed since. They are deliberately strict; whether they
are *right* for the definition above is exactly what Section 4 is for. **They must not be moved to
make more files pass.** They may be moved only with the evidence Section 4 produces.

### 2.1 What the gates do not measure

- Chroma. `vmaf_v0.6.1` scores luma only. A colour shift that leaves luma intact would pass.
  This is why a tag change such as an untagged SD source acquiring a BT.601 tag is still rejected
  structurally: the scorer could not catch it. The same holds for BT.601 NTSC written as PAL
  (Media3 has one BT.601 colour space): accepted for PL from `355d19f`, rejected again since the
  October 1 review, because the primaries differ and nothing decodes colour to show they render
  the same.
- Banding at 8 bit. CAMBI is recorded per window (`banding[...]`) but is not a gate: no
  calibration exists for it on this content.
- Temporal artefacts longer than a window, and anything outside the three windows.
- Audio (Section 3).

### 2.2 The shadow score

**Since b177 the shadow is opt-in** (Settings → Experiment: VMAF v1 shadow calibration, off by
default) and budgeted (`ShadowCalibration`): at most 24 certification windows per batch, never
above 1080p class. Unconditionally, in b177 PL-B, it logged 748,120 ms over 74 windows (399,072 ms
on one 25 s 4K clip) without affecting a decision. Turning it off changes no acceptance: the gate
never reads it (`ShadowCalibrationTest.v1DataNeverChangesTheVerdict`). When enabled, each
certification window is also scored with **VMAF v1** (`vmaf_v1.0.16_5d0h`, libvmaf 3.2.0,
10-bit input by bit replication). **Shadow only: no acceptance decision reads it, and a lower v1
score is not, by itself, evidence that a v0-certified output fails anything.** This is the model Netflix (June 2026) recommends for phone
viewing at about 5H; it drops VIF, adds CAMBI and chroma awareness, and replaces the v0 phone
polynomial with a viewing-distance model. It is recorded next to the v0.6.1 score for the same
frame pairs (`v1shadow[...]`, and `certV1Scores` in the job record) so that, once Section 4 has
produced ground truth, the two models can be compared on the same frames and the gate re-based on
whichever predicts the human result better. It is not a gate today, and probes do not run it.

Before v1 scores are used for any calibration, three things in how they are produced need their
own parity evidence (b169 review; none has been shown to cause a score error):

- **One model for every source.** `vmaf_v1.0.16_5d0h` (phone, about 5 screen heights) is used for
  every resolution and frame rate, including 4K and 60 fps; Netflix publishes separate viewing
  conditions and high-frame-rate variants.
- **8 → 10-bit conversion.** `to10` replicates bits (`(v << 2) | (v >> 6)`), which maps 0 → 0 and
  255 → 1023 but limited-range white 235 → 943, where a left shift gives 940. Which convention the
  model was trained on is not established here.
- **CAMBI's source bit depth.** The v1 model's CAMBI feature is fed the expanded 10-bit frames
  with no encode-side bit-depth hint, although the encode was 8-bit.

Each is a separate, staged change with parity evidence, never bundled with a verdict change.

## 3. Audio

Audio is never covered by the video gate.

- When the source's audio is AAC, Perceptually Lossless passes it through unchanged. The verifier
  proves this by comparing every packet of the output's audio track with the source's
  (`AudioTrackIdentity`). The record then says **bit-identical copy of the source's compressed
  audio (N packets compared)**. Nothing was decoded or re-encoded; there is nothing to validate
  perceptually.
- When the source's audio is not AAC (Opus in WebM, for instance) the pipeline re-encodes it to
  AAC. That is a second lossy generation. It is labelled **re-encoded, not validated as
  perceptually lossless**, and the word "lossless" is not applied to it. If this path is ever to
  carry the claim, it needs its own listening test (an ABX with the same statistics as Section 4)
  or a validated objective proxy; neither exists in this project today.
- **Requested, observed and proven are three fields (b177 F5).** `audioRequested` is what the
  resolved plan asked for (`copy`, `reencode`, `none`); `audioPreservation` is what the output
  shows, at the strength it was shown: bit-identical (packets compared), an inferred copy (codec,
  channels and rate match, no new bitrate written), packets that differ, or not shown to be a copy.
  The lossy modes are now described the same way instead of by their name: before b177 both HDR
  High Quality jobs requested `audio=copy` and were recorded "re-encoded (lossy mode)" regardless.
  Packets are compared in every re-encoding mode; it is a measurement and removes no check.
- The summariser flags a job that requested a copy but is not recorded as one. In b177 PL-B one
  accepted PL output does this: `job_c0f82bb62f94` (877,194 bytes saved) requested
  `audio=copy(source=256000bps)` and its audio is recorded as a re-encode, not validated. It passed
  the audio bitrate rule of the time; whether Media3 re-encoded it or the packets merely differ is
  not known from the log and needs the file.
- **Only proof passes PL audio (October 1 review).** A Perceptually Lossless output whose source has
  audio passes the audio check only when `AudioTrackIdentity` shows the packets byte-identical. A
  re-encode at any bitrate (the old rule passed 256 kbps less 10 %), packets that differ, and an
  inferred copy whose packets were not compared all keep the original. `job_c0f82bb62f94` would be
  kept today. In b184 all 21 accepted outputs with audio were bit-identical copies, so this changes
  none of them.
- **Identical includes the configuration (decided November 12).** The comparison covers every
  packet, its time against the video, and the decoder configuration the platform reads, encoder
  delay and end padding included. A copy that differs only in end padding, which both muxers can
  write for a copied AAC track, is still a difference and does not pass; there is no tolerance.
  The source's value is written into such a file instead (`AudioEndPadding`), and the result is
  judged by this same rule (`docs/DEVICE_VALIDATION.md` §8).
- **Every packet of the source has to reach the encode (December 8 run).** A sound track says in an
  edit list which part of it is played. When that part ends up to a millisecond past the track's own
  end, which is how muxers that round to whole milliseconds write it, Media3 drops the packets the
  decoder needs before the start. Two large files lost two packets each that way, in every run, and
  their finished encodes with them. The app now shows Media3 the longest length it accepts
  (`Mp4AudioEdit.forMedia3`); the source file is not touched.
- **The comparison may take as long as the sound is long.** It used to stop after 30 seconds, which
  a 25 minute file on a warm phone exceeds, and an unfinished comparison proves nothing. It now
  stops after a quarter of the track's length, and never before a minute (`TrackReadLimit`).

## 4. Validating the definition: a 2AFC / ABX procedure

Objective gates can be cross-checked against each other, but only people can validate a claim
about people. The procedure below is small enough to run on one phone in an afternoon and strict
enough to defend.

### 4.1 Material

- **Representative clips**: at least 12 short clips (8–15 s) from the user's own library, chosen
  to span content, not to flatter the pipeline: camera 1080p and 4K, screen recordings, social-media
  downloads at low bit density, dark scenes, fast motion, fine texture, smooth gradients (skies,
  walls), text overlays, and at least two with fades.
- For each clip, the app's Perceptually Lossless output where it produced one, plus two
  **anchors** made offline: a *transparent* anchor (same encoder, 2× the source bitrate; the
  self-check's ceiling) and a *visibly worse* anchor (the same encoder at 0.4× the source
  bitrate). Anchors calibrate the viewer and the statistics: a viewer who cannot separate the
  visibly-worse anchor from the source is not a usable observer for that clip.

### 4.2 Presentation

- **Two-alternative forced choice with a reference (ABX).** The viewer sees A and B (source and
  candidate, order randomised per trial) and then X, a copy of one of them, and must say whether
  X is A or B. Playback in the device's own player, full screen, in condition **V**, with the
  viewer free to replay each of A, B and X as often as wanted.
- Video and audio are tested in **separate sessions**: video with the sound muted; audio with the
  screen blank (only for outputs whose audio was re-encoded; bit-identical audio needs no test).
- Each clip × candidate gets **at least 20 trials** per viewer, interleaved with the anchors, and
  at least **3 viewers** who are not the person who built the pipeline.

### 4.3 Decision rule

- **Detection.** With 60 pooled trials (3 viewers × 20) at chance (p = 0.5), the exact one-sided
  binomial tail is P(X ≥ 39) = 0.0136700669 and P(X ≥ 40) = 0.0067446469. So at α = 0.01 a
  candidate is *detected* at **40 or more correct out of 60**, not 39 (an earlier version of this
  document said 39, which is significant only at p < 0.014). Report the count and the exact
  binomial p, not just pass/fail.
- **Not detected is not equivalent.** Failing to reject chance says the test did not detect a
  difference; it does not demonstrate that none exists (NIST TN 2106, section 5). A claim of
  equivalence under **V** needs a prespecified practical margin (for example, a true correct rate
  of at most 0.60 counts as "not reliably told apart"), a sample size with enough power to exclude
  rates above that margin, and a one-sided upper confidence bound on the correct rate that falls
  below it. Until such a study is run, results are reported as "not detected in this test (n, k,
  p, upper bound)".
- **Repeated trials within a viewer are not independent.** Pooling 3 × 20 trials treats one
  viewer's 20 answers as 20 people. Report per-viewer results, and analyse the pooled rate with a
  model that allows viewer-level variation (or require the criterion per viewer), and fix the
  analysis before the trials are run.
- A viewer's results on a clip are discarded if that viewer did not detect the visibly-worse anchor
  on the same clip (≥ 15/20).
- Do not pool across clips to rescue a clip: the claim is per file.

### 4.4 What to do with the result

- Every trial's VMAF v0.6.1 window scores (mean/p5/min), v1 shadow scores, CAMBI and the
  per-frame minimum position are already in the diagnostics ZIP. Join them to the ABX outcomes.
- If files that people cannot detect are being rejected by one gate (for example, a single-frame
  minimum), that gate is too strict *for this definition*, and the evidence to relax it is the
  ABX table, not the desire for more compressions. If files people do detect are passing, a gate
  is too loose, and it tightens the same way.
- Prefer the model whose scores separate detected from undetected files best (v0.6.1 vs v1
  phone) as the primary gate, and keep the other as a shadow.
- Independent cross-checks that should agree with the chosen gate: SSIM/MS-SSIM on the same
  paired frames, and an offline libvmaf run on the same windows with explicitly synchronised
  timestamps (`scripts/diagnostics/measure_quality.py`). Disagreement between the on-device
  scorer and the offline scorer on the same frames is a measurement defect and blocks any
  threshold change until it is explained.

## 4.5 Opt-in experiment: safer-rung retry

Off by default (Settings → Experiment: safer-rung retry). When a full encode fails certification
on **adequately measured** windows, and the same probe ladder had also passed a **higher** ratio
with the selection margin (it then refined below it), the item is encoded once more at that higher
ratio. The retry is a new attempt through every check: structural verification, audio, metadata,
the actual-size rule and the unchanged pixel bar. It runs only with a fresh size check predicting a
useful saving, on the original source with the planned codec, within the item's 20-minute budget,
below severe thermal status, with free space for the output, and at most once per file and five
times per batch (`SaferRungRetry`). Both attempts are recorded (`attempts` in the job record,
`retry` stage events with the reason a retry was allowed or denied). The first attempt's measured
failure is learned once; the retry's outcome is learned as its own attempt at its own ratio.

The motivating case is b169 `job_478c2fa19100` (10 fps): 0.90 passed the probes, 0.85 was selected
by refinement, and the 0.85 full encode's third window scored mean 95.423 against 95.5.
`job_c92a4ca7e1be` failed at 0.97 with nothing measured above it and is never retried. Wider
ladders (0.98/0.99), smaller margins or new overshoot constants are not part of this experiment.

**Observed in b177 PL-B (one run, observational):** `job_478c2fa19100` was retried at 0.90 and
certified: output 15,658,828 bytes, 1,094,517 bytes saved (6.53 %), final window means 98.978 /
97.873 / 95.676 (p5 97.143 / 95.165 / 92.758), audio packet-identical. It was the only outcome
that changed against PL-A. That is one measured recovery of that file on that build, not evidence
that 0.90 is safe for its class.

**Bookkeeping fixed after b177 (F2/F3):** the retry's record carried the 0.85 rung's probe windows
beside the 0.90 encode, and the summariser read the difference as drift. Every probe rung is now
frozen as it finishes (`RungEvidence`: ratio, config id, planned window ids, full-precision scores,
rate factors, time), and the retry carries the 0.90 rung's own evidence and `probeRungId`. Every
encode attempt is in an append-only ledger (`AttemptLedger`, `attemptLedger` / `attemptsStarted`
in the record) finished exactly once by whichever path ends it: export failure, structural
failure, certification, acceptance, fallback, cancellation or an unexpected failure. A retry that
fails before producing a candidate now counts in the denominator. Stage events carry the per-job
`attemptIndex` beside the batch-wide callback token.

## 5. Where measurement can still go wrong, and how each is guarded

| Risk | Guard |
|---|---|
| Frames paired out of time | first-frame origins plus a 4 ms timestamp tolerance; unalignable windows are "unavailable" |
| Probe clip scores encoder warm-up | every probe clip starts at a source keyframe ≥ 2 s before the window; the lead-in is decoded and paired but not scored |
| Decoder output not 8-bit 4:2:0 | any other format fails closed to "unavailable" |
| Rotation/crop mismatch | both sides are converted to display orientation with the crop rectangle applied; a geometry mismatch is "unavailable", and the rung or certification names both sizes |
| Pixels that are not square | Media3 redraws such a picture on square pixels before encoding it, so the output has another size than its source (1440x720 with 8:9 pixels became 1440x810). All 16 rungs of the December 8 capture that could not be scored were two such files. Media3 is now handed the source's own pixel grid (`ExportInputProbe`), the shape is written into the finished file (`Mp4PixelShape`), and the verifier requires it in every mode (`pixelShapeMatches`) |
| No keyframe near a window | a window with no keyframe within 12 s before or after it cannot be measured, and neither can the file. The windows are spread over the picture when it ends before the file does, and a picture smaller or slower than 4K60 may start up to 60 s before its window for the same decoding work (`ProbeWindowPlanner`). Windows that had a place before keep it exactly |
| A defect in the scorer itself | the self-check: source vs itself and source vs stream copy must decode to byte-identical frames (counted per window), and it prints PASS or FAIL on that count. VMAF v0.6.1 scores identical low-motion frames 97.43-100, so a score below 100 on identical frames is reported, not failed (b184). Its log is exported with the batch it ran next to. It caught one in b166 (next row) |
| Every window's first frame scored with zero motion | libvmaf gives the first frame of a session zero motion, and `vmaf_v0.6.1` then scores even an identical frame 97.43. Each window now feeds one pre-window pair as motion context and drops its score (`MotionContext`); the offline calibration scored whole clips, so this makes the device match it |
| Probe passes that the full encode then fails | selection margin from measured probe-to-encode drift; re-measured in every capture |
| Probe clip encoded differently from the full encode | one request shape (mode, keyframe interval, B-frames) for both |
| Media3 cannot parse the source, and never says so | an extractor error Media3 will not retry stops its loader for good, and during an export nothing reports it: six b167 files idled to the 60 s probe timeout and the 120 s muxer watchdog. The extractors are wrapped (`SourceParseFailure`); the export ends once it stops moving, the ladder stops, and the decision log shows the bytes at the failure. The file is then copied by the platform extractor and muxer (the Remux Only path) and Media3 reads the copy (`Media3InputNormalizer`). Windows, scoring reference, verification and certification stay on the original. A copy that ends early, an HDR source or too little free space keeps the original. b168 showed all six such files are damaged, not malformed: only zero bytes at every failure offset, and platform copies holding 2–16 % of the source's bytes, which cost 74 minutes and two muxing timeouts. A zero-filled failure offset or a copy under half the source's size now ends the attempt at once as a damaged source |
| A later window that cannot be scored erasing earlier ones | b177 F1: the scorer used to return bare "unavailable" as soon as one window failed to score, discarding the windows already scored; at the default ratio (or without a probe basis) the structural fallback could then accept an output whose first window had measured below the bar. Every window is now attempted, the scored ones are kept (`PairScoreOutcome.Incomplete`), a measured failure among them rejects on every basis, too few frames rejects as before, and a clean partial sample is never pixel certification (`CertificationGate`, `PartialScoringTest`). Since the October 1 review a partial sample and an unavailable one keep the original on every basis, at every ratio (`ScientificEvidenceSafetyTest`) |
| A certification that measured nothing keeping a transcode | until the October 1 review an unavailable certification stood at or above the default ratio (probe basis) or always (no probe basis). Only a fully scored, passing sample now lets a PL transcode stand (`dc25a35`); NaN, infinite or negative window scores are absent evidence, not a measurement or a pass, and a window whose per-frame scores are incomplete is unavailable. Sources certification cannot reach at all (HDR, codec downgrade, above the scoring cap, no scorer) are now planned as keep-original instead of being encoded and accepted on structural checks |
| A floor-recovery sample too small to decide teaching a quality failure | b177 F6: a bitrate-floor failure whose recovery pixels measured nothing below the bar (too few frames, partial, or a pass) now teaches nothing; a measured recovery failure steps up (`LearningEvidencePolicy`, `FloorRecoveryLearningTest`). Since the October 1 review the floor alone (no recovery, nothing scored, or misaligned frames) teaches nothing either, and a floor failure beside any other failed check is pipeline evidence. Misalignment still rejects but is not labelled "would degrade" and is not learned. The original is kept in every case |
| A window that runs for minutes looking like a hung row | b177 WP2: per-window wall and CPU time by stage (`WindowTiming`: queue waits, v0, flush, CAMBI, v1, decoder threads, process CPU); a 10-minute wall ceiling per window checked between frame pairs (then "unavailable" with the reason); cooperative cancellation on the scoring thread that closes native sessions on that same thread and never races a running native call |
| A file that was already compressed by this app | certification compares a copy with the file as it is now, so it cannot see what an earlier round took. A replaced original keeps its name, and until December 24 only the name was looked at: all three files that the last December 8 batch compressed were the app's own outputs, and one video went through three rounds (960.1, 727.8, 694.4, then 541.9 MB). The app now keeps a ledger of the files it made (`OutputLedger`: size, content fingerprint, picture and length, no names) and leaves one of them out when it is selected again. Files made before the ledger are read back once from the runs' own records. Compressing one again takes a choice on its own row |
| A metric that is not the definition | Section 4 |

## 6. What the label means on screen

- **Progress is a phase, not a percentage of the item.** A row shows the phase it is in:
  Preparing, Measuring quality, Encoding N % (Media3's own fraction, shown indeterminate when
  Media3 has none), Finalizing output, Verifying output, Certifying pixels *k* of *n* windows,
  Saving. The encoder reaching 100 % is not the item finishing: b169's recorded row 110 read
  "Compressing … 100%" 16 s before certification decided it. The batch fraction counts finished
  items only. While the muxer writes, only the expected size is shown: the file being written runs
  past it and shrinks again when it is closed (Dec 8 recording). The closed file is a *candidate*
  ("Finished copy … not accepted yet") until verification and certification accept it; savings are
  computed from accepted outputs only. The estimate says "before measuring" until the probes have
  chosen a ratio, and afterwards it is the same number the size gate predicted. Sizes are shown in
  binary units (MiB, GiB).
- **Every video that ended is counted once, under the words on its own row** (`BatchTerminalResult.badge`,
  `BatchTally`): the header, the notification, the summary card and the closing message share one set
  of totals. A kept original is not an output and has no before and after.
- **What each badge claims.** *Compressed*: a smaller copy passed every check. *At quality limit*:
  smaller copies of this file were measured and none passed. *Not smaller*: a re-encode at a measured
  ratio was predicted, or came out, no smaller. *Not measured*: the original was kept and nothing says
  how a smaller copy would have looked (HDR, above the scoring limit, no scorer, or a guess from the
  kind of video). *Not verified*: a re-encode ran and could not be shown to be safe. *Kept (learned)*:
  earlier videos like it failed. The row adds the scores: those of the accepted copy, or of the try
  that came closest. *Already compressed*: the file is one of this app's own outputs, by the ledger
  of what it made, or its name ends the way such an output's does; the row says which.
- **A rejected candidate never carries a success verdict.** The job record's `verdict`,
  `verified` and `replacementSafe` are the *final* outcome (`FinalAcceptance`); the structural
  verifier's own verdict is kept as `structuralVerdict` / `structuralVerified`, and a discarded
  candidate's size as `candidateBytes`. Records from before schema 3 can carry the structural
  verdict on a discarded candidate; the summariser flags those as contradictory and never counts
  them as outputs.


- **Perceptually Lossless Verified** — structural parity and sampled pixel measurement both passed
  on this output. Audio is stated separately.
- **Perceptually Lossless — structural checks only (pixels not sampled)** — no longer produced
  for an accepted output since the October 1 review (`dc25a35`): a PL transcode stands only on
  measured, passing windows, and a source that cannot be scored keeps its original. Older records
  carry it for outputs accepted under the previous rules; no perceptual proof was claimed.
- **Kept original, no copy written.** — the file was not re-encoded. The message names the basis:
  a measured rejection, a learned class-level decision, a heuristic, or "cannot be pixel-measured
  on this device" (HDR, above 4K, codec downgrade, scorer unavailable). Only a measurement may say
  "visibly".
