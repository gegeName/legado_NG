package io.legado.features.adskip

enum class AdEvidenceSource(internal val family: Int, internal val hasReliableEnd: Boolean = false) {
    OCR_COUNTDOWN(0), OCR_COPY(0), USER_TEXT_RULE(0),
    HLS_CONFIRMED(1, true), HLS_SUSPECTED(1), HLS_CORROBORATED_OPENING(1),
    AUDIO_TEMPLATE(2, true), AUDIO_VISUAL_BOUNDARY(2),
    MANUAL(3, true), SAME_MEDIA_CACHE(4),
}

data class AdObservation(val source: AdEvidenceSource, val range: AdSegment)

data class AdShadowDecision(
    val sources: Set<AdEvidenceSource>,
    val independentSourceCount: Int,
    val observedEndMs: Long? = null,
    val estimatedEndMs: Long? = null,
    val conflictingEnds: Boolean = false,
) {
    val hasCandidate: Boolean get() = sources.isNotEmpty()
}

/** Computes diagnostic results for identical inputs with and without user text rules. */
object AdShadowDecisionEngine {
    fun evaluate(
        positionMs: Long, durationMs: Long, observations: List<AdObservation>, userTextMatched: Boolean,
    ): AdShadowDecision {
        if (positionMs !in 0 until durationMs) return AdShadowDecision(emptySet(), 0)
        val relevant = observations.filter { positionMs in it.range.startMs until it.range.endMs }
        val sources = relevant.mapTo(linkedSetOf(), AdObservation::source)
        if (userTextMatched) sources += AdEvidenceSource.USER_TEXT_RULE
        val ends = relevant.filter { it.source.hasReliableEnd }.map { it.range.endMs }.distinct()
        val estimates = relevant.filter { it.source == AdEvidenceSource.OCR_COUNTDOWN }
            .map { it.range.endMs }.distinct()
        // No widening, no union with weak candidates; conflicting reliable ends stay unresolved.
        return AdShadowDecision(
            sources, sources.map(AdEvidenceSource::family).distinct().size,
            observedEndMs = ends.singleOrNull()?.takeIf { it <= durationMs },
            estimatedEndMs = if (ends.isEmpty()) estimates.singleOrNull()?.takeIf { it <= durationMs } else null,
            conflictingEnds = ends.size > 1,
        )
    }
}
