package io.legado.features.playback

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.legado.features.adskip.AdCopyDetector
import io.legado.features.adskip.AdEvidenceSource
import io.legado.features.adskip.AdJumpSource
import io.legado.features.adskip.AdObservation
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.AdShadowDecisionEngine
import io.legado.features.adskip.ContentAdDetector
import io.legado.features.adskip.HlsAdBreaks
import io.legado.features.adskip.UserAdTextRuleMatch
import io.legado.features.adskip.UserAdTextRuleMatcher
import io.legado.features.adskip.UserAdTextRuleSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reuses existing OCR frames. A matched rule may prioritize verification, never supply a seek target. */
class VideoAdDiagnostics private constructor(private val store: VideoAdTextRuleStore) {
    internal data class Ticket(
        val session: Long, val seekEpoch: Long, val continuity: Long, val sequence: Long,
        val rules: UserAdTextRuleSnapshot,
    ) {
        fun follows(previous: Ticket): Boolean = session == previous.session && seekEpoch == previous.seekEpoch &&
            continuity == previous.continuity && sequence == previous.sequence + 1 && rules === previous.rules
    }

    private data class Frame(
        val ticket: Ticket, val positionMs: Long, val sampledAtMs: Long,
        val blocks: List<List<AdCopyDetector.PositionedLine>>, val canReport: (() -> Boolean)?,
        val onRuleEvidence: ((Long, List<UserAdTextRuleMatch>, Boolean) -> Unit)?,
    )

    private data class Hit(val ticket: Ticket, val positionMs: Long, val sampledAtMs: Long, val terms: Map<String, Set<Int>>)
    private var openingTextHit: Ticket? = null
    private var session = 0L
    private var seekEpoch = 0L
    private var continuity = 0L
    private var sequence = 0L
    private var lastOcr = ""
    private var lastDecision = ""
    private var activeHit: Hit? = null
    private var lastTermCoverage = emptyMap<String, Set<Int>>()
    private var wasFrameObservable = false
    private val records = store.playbackRecords
    private var lastHint = false
    private var prioritySource: UserAdTextRuleSnapshot? = null
    private var prioritySnapshot: UserAdTextRuleSnapshot? = null
    val fastReuseEnabled get() = store.fastReuse.value
    internal val wantsFrames get() = store.debuggable || fastReuseEnabled || store.snapshot.enabled

    private fun effectiveRules(): UserAdTextRuleSnapshot {
        val current = store.snapshot
        if (current.enabled || !fastReuseEnabled) return current
        if (prioritySource !== current) {
            prioritySource = current
            prioritySnapshot = current.copy(enabled = true)
        }
        return checkNotNull(prioritySnapshot)
    }
    private val frames = Channel<Frame>(capacity = 1)

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            val matcher = UserAdTextRuleMatcher()
            var previous: Ticket? = null
            for (frame in frames) {
                val ticket = frame.ticket
                if (!isCurrent(ticket)) continue
                val (result, coverageById) = withContext(Dispatchers.Default) {
                    val coverage = linkedMapOf<String, Set<Int>>()
                    try {
                        matcher.configure(ticket.rules)
                        if (previous?.let(ticket::follows) != true) matcher.reset()
                        previous = ticket
                        matcher.inspect(frame.positionMs, frame.sampledAtMs, frame.blocks) { id, terms -> coverage[id] = terms } to coverage
                    } catch (_: RuntimeException) {
                        matcher.reset()
                        emptyList<UserAdTextRuleMatch>() to emptyMap<String, Set<Int>>()
                    }
                }
                if (!isCurrent(ticket)) continue
                if (frame.canReport?.invoke() == false) {
                    unavailable(ticket, frame.positionMs, "not_observable")
                    continue
                }
                records.rulesChecked(ticket.rules.version)
                val hits = result.associate { it.ruleId to it.matchedTermIndices }
                frame.onRuleEvidence?.invoke(frame.positionMs, result, coverageById.values.any { it.isNotEmpty() })
                if (coverageById.isNotEmpty() && (coverageById != lastTermCoverage ||
                        hits.keys != activeHit?.terms.orEmpty().keys)) {
                    val enabled = ticket.rules.rules.rules.filter { it.enabled }
                    val coverage = enabled.mapNotNull { rule -> coverageById[rule.id]?.let { indices ->
                        AdRuleCoverage(rule.name, indices.map(rule.terms::get), rule.terms.size, rule.id in hits)
                    } }
                    records.ruleHit(frame.positionMs, enabled.filter { it.id in hits }.map { it.name }, hits.size,
                        ticket.rules.version, enabled.size, coverage)
                    if (hits.isNotEmpty()) log("rule_candidate at=${frame.positionMs} count=${hits.size}/${enabled.size} ids=${hits.keys.joinToString(",")}")
                }
                lastTermCoverage = coverageById
                if (hits.isNotEmpty() && frame.positionMs <= 5_000L) openingTextHit = ticket
                activeHit = if (hits.isEmpty()) null else Hit(ticket, frame.positionMs, frame.sampledAtMs, hits)
            }
        }
    }

    internal fun beginFrame() = Ticket(session, seekEpoch, continuity, ++sequence, effectiveRules())

    fun hasFreshRuleCandidate(positionMs: Long): Boolean = fastReuseEnabled && currentHit(positionMs) != null

    fun sawTextAtOpening(): Boolean = openingTextHit?.let { ticket ->
        ticket.session == session && ticket.seekEpoch == seekEpoch && ticket.rules === effectiveRules()
    } == true

    fun endpointChecked(positionMs: Long, status: AdEndpointStatus) {
        val openingHit = sawTextAtOpening() && positionMs in 0..ContentAdDetector.MAX_AD_MS
        if (currentHit(positionMs) == null && !openingHit) return
        records.endpointChecked(positionMs, status, effectiveRules().version)
    }

    fun endpointLearned(endMs: Long, storage: AdEndpointStorage) = records.endpointLearned(endMs, storage)

    fun clearLearnedEndpoints() = records.clearLearnedEndpoints()

    private fun currentHit(positionMs: Long): Hit? = activeHit?.takeIf {
        isCurrent(it.ticket) && positionMs - it.positionMs in 0L..UserAdTextRuleMatcher.MAX_SAMPLE_GAP_MS &&
            SystemClock.elapsedRealtime() - it.sampledAtMs in 0L..UserAdTextRuleMatcher.MAX_SAMPLE_GAP_MS
    }

    internal fun sampled(
        ticket: Ticket, positionMs: Long, sampledAtMs: Long,
        blocks: List<List<AdCopyDetector.PositionedLine>>,
        countdownMatched: Boolean, copyMatched: Boolean, canReport: (() -> Boolean)?,
        onRuleEvidence: ((Long, List<UserAdTextRuleMatch>, Boolean) -> Unit)?,
    ) {
        if (!isCurrent(ticket)) return
        ocr(positionMs, when {
            countdownMatched -> "countdown_estimate"
            copyMatched -> "copy_candidate"
            blocks.none { it.isNotEmpty() } -> "no_text"
            else -> "text_no_confirmed_legacy_match"
        })
        if (!ticket.rules.enabled || ticket.rules.rules.rules.isEmpty()) return
        if (frames.trySend(Frame(ticket, positionMs, sampledAtMs, blocks, canReport, onRuleEvidence)).isFailure) {
            invalidateFrames()
            ocr(positionMs, "rule_worker_busy")
        }
    }

    internal fun unavailable(ticket: Ticket, positionMs: Long, reason: String) {
        if (!isCurrent(ticket)) return
        invalidateFrames()
        ocr(positionMs, reason)
    }

    fun invalidateFrames() {
        continuity++
        activeHit = null
        lastTermCoverage = emptyMap()
        frames.tryReceive()
    }

    fun newMedia() {
        session++
        seekEpoch = 0
        lastDecision = ""
        lastOcr = ""
        lastHint = false
        wasFrameObservable = false
        records.newMedia()
        invalidateFrames()
    }

    fun observePlayback(
        positionMs: Long, durationMs: Long, automatic: Boolean, frameObservable: Boolean,
        hlsSnapshotAvailable: Boolean, previewSamplesAvailable: Boolean,
        hls: HlsAdBreaks, confirmedOpening: AdSegment?, countdowns: List<AdSegment>, copy: List<AdSegment>,
        previewMatches: List<AdSegment>, previewSuspicions: List<AdSegment>,
        playbackMatches: List<AdSegment>, playbackSuspicions: List<AdSegment>,
        manual: List<AdSegment>, cache: List<AdSegment>,
    ) {
        if (!frameObservable && wasFrameObservable) invalidateFrames()
        wasFrameObservable = frameObservable
        if (!store.debuggable || positionMs !in 0 until durationMs) return
        val evidence = buildList {
            fun addAt(source: AdEvidenceSource, ranges: List<AdSegment>) {
                ranges.forEach { if (positionMs in it.startMs until it.endMs) add(AdObservation(source, it)) }
            }
            addAt(AdEvidenceSource.MANUAL, manual)
            if (automatic) {
                addAt(AdEvidenceSource.HLS_CONFIRMED, hls.confirmed)
                if (confirmedOpening != null && positionMs in confirmedOpening.startMs until confirmedOpening.endMs) {
                    add(AdObservation(AdEvidenceSource.HLS_CORROBORATED_OPENING, confirmedOpening))
                }
                addAt(AdEvidenceSource.HLS_SUSPECTED, hls.suspected)
                addAt(AdEvidenceSource.OCR_COUNTDOWN, countdowns)
                addAt(AdEvidenceSource.OCR_COPY, copy)
                addAt(AdEvidenceSource.AUDIO_TEMPLATE, previewMatches)
                addAt(AdEvidenceSource.AUDIO_TEMPLATE, playbackMatches)
                addAt(AdEvidenceSource.AUDIO_VISUAL_BOUNDARY, previewSuspicions)
                addAt(AdEvidenceSource.AUDIO_VISUAL_BOUNDARY, playbackSuspicions)
                addAt(AdEvidenceSource.SAME_MEDIA_CACHE, cache)
            }
        }
        val hit = if (frameObservable) currentHit(positionMs) else null
        if (hit == null) activeHit = null
        val baseline = AdShadowDecisionEngine.evaluate(positionMs, durationMs, evidence, false)
        val custom = if (hit != null) AdShadowDecisionEngine.evaluate(positionMs, durationMs, evidence, true) else baseline
        val state = "b=${baseline.sources} c=${custom.sources} counts=${baseline.independentSourceCount}/${custom.independentSourceCount}" +
            " end=${baseline.observedEndMs} estimate=${baseline.estimatedEndMs} conflict=${baseline.conflictingEnds}" +
            " ocr_eligible=$frameObservable hls_snapshot=$hlsSnapshotAvailable" +
            " preview_samples=$previewSamplesAvailable rules=${store.snapshot.version}"
        if (state != lastDecision) log("shadow at=$positionMs $state")
        lastDecision = state
    }

    fun legacyHint(positionMs: Long, active: Boolean) {
        if (lastHint == active) return
        lastHint = active
        log("legacy_hint at=$positionMs active=$active")
    }

    fun seekRequested(fromMs: Long, targetMs: Long, legacyAd: Boolean, source: AdJumpSource = AdJumpSource.LEGACY) {
        invalidateFrames()
        seekEpoch++
        lastDecision = ""
        lastOcr = ""
        records.seekRequested(fromMs, targetMs, legacyAd, SystemClock.elapsedRealtime(), source)
        if (legacyAd) log("legacy_seek from=$fromMs target=$targetMs source=$source skipped_window_unobserved=true")
    }

    fun seekPositionReported(positionMs: Long, adjusted: Boolean) {
        val record = records.seekReported(positionMs, SystemClock.elapsedRealtime()) ?: return
        log("legacy_seek_reported position=$positionMs target=${record.targetMs} delta=${positionMs - record.targetMs} adjusted=$adjusted")
    }

    fun observeSeekProgress(positionMs: Long, playing: Boolean) {
        records.observeProgress(positionMs, playing, SystemClock.elapsedRealtime())
    }

    private fun isCurrent(ticket: Ticket): Boolean = ticket.session == session && ticket.seekEpoch == seekEpoch &&
        ticket.continuity == continuity && ticket.rules === effectiveRules()

    private fun ocr(positionMs: Long, reason: String) {
        if (lastOcr == reason) return
        lastOcr = reason
        log("ocr at=$positionMs reason=$reason")
    }

    private fun log(message: String) {
        if (store.debuggable) Log.d("VideoAdShadow", "session=$session seek=$seekEpoch $message")
    }

    companion object {
        fun create(context: Context) = VideoAdDiagnostics(VideoAdTextRuleStore.get(context))
    }
}
