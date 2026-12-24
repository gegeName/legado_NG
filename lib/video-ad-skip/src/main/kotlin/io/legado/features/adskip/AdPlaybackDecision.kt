package io.legado.features.adskip

enum class AdJumpSource(val label: String) {
    LEGACY("原有检测或手动跳过"), MANUAL("手动标记"), HLS("片单标记"),
    HLS_COPY("广告文案与片单切点"), HLS_REUSE("已验证的片头片单"), AUDIO("完整声音模板"), AUDIO_REUSE("片头声音短验证"),
    SAME_VIDEO("同一视频缓存"), COPY_VERIFIED("广告画面与片尾核验"), COUNTDOWN("画面倒计时"),
}

data class AdJumpEvidence(val segment: AdSegment, val source: AdJumpSource)

/** A conflicting endpoint blocks the new automatic path; no union or extension of ranges. */
object AdPlaybackDecision {
    fun select(positionMs: Long, durationMs: Long, evidence: List<AdJumpEvidence>): AdJumpEvidence? {
        val valid = evidence.filter { it.segment.endMs <= durationMs }
        val atPosition = valid.filter { positionMs in it.segment.startMs until it.segment.endMs }
        atPosition.firstOrNull { it.source == AdJumpSource.MANUAL }?.let { return it }
        val confirmed = atPosition.filter { it.source != AdJumpSource.COUNTDOWN }
        val active = confirmed.ifEmpty { atPosition }
        val chosen = agree(active) ?: return null
        // Do not jump to a longer overlapping cut just because playback has passed the shorter bound.
        if (valid.any {
                it.source != AdJumpSource.COUNTDOWN && it.segment.endMs <= positionMs &&
                    chosen.segment.startMs < it.segment.endMs && it.segment.startMs < chosen.segment.endMs
            }) return null
        return chosen
    }

    /** Reuse is optional; live detection supplies the endpoint on a miss. Contradictions do not fall through. */
    fun select(
        positionMs: Long, durationMs: Long, reusable: List<AdJumpEvidence>, live: List<AdJumpEvidence>,
    ): AdJumpEvidence? {
        // Prefer independently revalidated reuse at the same bound. A same-video
        // entry just learned from a live detector should not mask that detector in the record.
        val (verified, versioned) = reusable.partition { it.source != AdJumpSource.SAME_VIDEO }
        return select(positionMs, durationMs, verified + live + versioned)
    }

    private fun agree(values: List<AdJumpEvidence>): AdJumpEvidence? {
        val first = values.minByOrNull { it.segment.endMs } ?: return null
        if (values.any { it.segment.endMs - first.segment.endMs > ContentAdDetector.AUDIO_STEP_MS }) return null
        // Keep the shorter bound when independently confirmed ends differ by at most one audio step.
        return values.firstOrNull { it.segment.endMs == first.segment.endMs &&
            (it.source == AdJumpSource.HLS_REUSE || it.source == AdJumpSource.AUDIO_REUSE) } ?: first
    }
}
