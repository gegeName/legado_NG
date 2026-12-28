package io.legado.features.adskip

enum class AdJumpSource(val label: String) {
    LEGACY("原有检测或手动跳过"), MANUAL("手动标记"), HLS("片单标记"),
    SOURCE_SKIP("源接口广告区间"), HLS_COPY("广告文案与片单切点"), LOCAL_RULE_HLS("本地规则与片单切点"),
    LOCAL_RULE_REUSE("本地规则已学习终点"),
    HLS_REUSE("已验证的片头片单"), AUDIO("完整声音模板"), AUDIO_REUSE("片头声音短验证"),
    SAME_VIDEO("同一视频缓存"), COPY_VERIFIED("广告画面与片尾核验"), COPY_REUSE("已验证广告时长复用"), COUNTDOWN("画面倒计时"),
    LOCAL_RULE("本地规则与广告片尾核验"), LOCAL_RULE_AUDIO("本地规则确认 + 声音终点"),
}

data class AdJumpEvidence(val segment: AdSegment, val source: AdJumpSource)

enum class AdJumpBlock { NO_ENDPOINT, CONFLICTING_ENDPOINTS, ENDPOINT_PASSED }

sealed interface AdJumpDecision {
    data class Ready(val evidence: AdJumpEvidence) : AdJumpDecision
    data class Blocked(val reason: AdJumpBlock) : AdJumpDecision
}

/** A conflicting endpoint blocks the new automatic path; no union or extension of ranges. */
object AdPlaybackDecision {
    private const val RULE_AUDIO_MAX_LEAD_MS = 10_000L
    private const val RULE_AUDIO_START_TOLERANCE_MS = 1_500L
    private const val RULE_AUDIO_MAX_HIT_AGE_MS = 3_000L

    /** Associate independent audio end evidence with a recently confirmed rule in the same ad interval. */
    fun localRuleMatchesAudio(
        positionMs: Long, ruleStartMs: Long, lastRuleHitMs: Long, audio: AdSegment,
    ): Boolean = positionMs in audio.startMs until audio.endMs &&
        lastRuleHitMs in (audio.startMs - RULE_AUDIO_START_TOLERANCE_MS) until audio.endMs &&
        lastRuleHitMs <= positionMs && positionMs - lastRuleHitMs <= RULE_AUDIO_MAX_HIT_AGE_MS &&
        ruleStartMs >= audio.startMs - RULE_AUDIO_START_TOLERANCE_MS &&
        ruleStartMs - audio.startMs <= RULE_AUDIO_MAX_LEAD_MS
    fun select(positionMs: Long, durationMs: Long, evidence: List<AdJumpEvidence>): AdJumpEvidence? =
        (evaluate(positionMs, durationMs, emptyList(), evidence) as? AdJumpDecision.Ready)?.evidence

    fun select(
        positionMs: Long, durationMs: Long, reusable: List<AdJumpEvidence>, live: List<AdJumpEvidence>,
    ): AdJumpEvidence? = (evaluate(positionMs, durationMs, reusable, live) as? AdJumpDecision.Ready)?.evidence

    fun evaluate(
        positionMs: Long, durationMs: Long, reusable: List<AdJumpEvidence>, live: List<AdJumpEvidence>,
    ): AdJumpDecision {
        // A same-video entry just learned from a live detector must not mask that detector in the record.
        val (verified, versioned) = reusable.partition { it.source != AdJumpSource.SAME_VIDEO }
        val valid = (verified + live + versioned).filter { it.segment.endMs <= durationMs }
        val atPosition = valid.filter { positionMs in it.segment.startMs until it.segment.endMs }
        atPosition.firstOrNull { it.source == AdJumpSource.MANUAL }?.let { return AdJumpDecision.Ready(it) }
        atPosition.firstOrNull { it.source == AdJumpSource.COPY_REUSE }?.let { return AdJumpDecision.Ready(it) }
        val confirmed = atPosition.filter { it.source != AdJumpSource.COUNTDOWN }
        val active = confirmed.ifEmpty { atPosition }
        if (active.isEmpty()) return AdJumpDecision.Blocked(
            if (valid.any { positionMs - it.segment.endMs in 0..UserAdTextRuleMatcher.MAX_SAMPLE_GAP_MS }) AdJumpBlock.ENDPOINT_PASSED else AdJumpBlock.NO_ENDPOINT,
        )
        val selected = active.minBy { priority(it.source) }
        val sameEndpointLive = active.firstOrNull { it.segment == selected.segment && it.source !in reusableSources }
        return AdJumpDecision.Ready(sameEndpointLive ?: selected)
    }

    private val reusableSources = setOf(AdJumpSource.COPY_REUSE, AdJumpSource.LOCAL_RULE_REUSE,
        AdJumpSource.HLS_REUSE, AdJumpSource.AUDIO_REUSE, AdJumpSource.SAME_VIDEO)

    private fun priority(source: AdJumpSource): Int = when (source) {
        AdJumpSource.MANUAL -> 0
        AdJumpSource.COPY_REUSE -> 1
        AdJumpSource.LOCAL_RULE_REUSE -> 2
        AdJumpSource.HLS_REUSE -> 3
        AdJumpSource.AUDIO_REUSE -> 4
        AdJumpSource.SAME_VIDEO -> 5
        AdJumpSource.HLS_COPY, AdJumpSource.LOCAL_RULE_HLS -> 6
        AdJumpSource.LOCAL_RULE_AUDIO, AdJumpSource.COPY_VERIFIED, AdJumpSource.LOCAL_RULE -> 7
        AdJumpSource.HLS, AdJumpSource.AUDIO -> 8
        AdJumpSource.SOURCE_SKIP -> 9
        AdJumpSource.LEGACY -> 9
        AdJumpSource.COUNTDOWN -> 10
    }
}
