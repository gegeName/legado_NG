package io.legado.features.adskip

import io.legado.features.api.source.VideoAdSkip

/** Converts optional source-provided skip ranges into safe, bounded local ad segments. */
object SourceAdSkipNormalizer {
    private const val MIN_SOURCE_SKIP_MS = 1_000L
    private val allowedTypes = setOf("opening", "middle", "ending")

    fun normalize(skips: List<VideoAdSkip>, durationMs: Long): List<AdSegment> {
        if (durationMs <= 0L) return emptyList()
        return mergeAdSegments(skips.mapNotNull { skip ->
            val type = skip.type.trim().lowercase()
            if (type !in allowedTypes || skip.start < 0L) return@mapNotNull null
            val rawEnd = skip.end ?: durationMs.takeIf { type == "ending" } ?: return@mapNotNull null
            val start = skip.start.coerceAtMost(durationMs)
            val end = rawEnd.coerceIn(0L, durationMs)
            if (end - start < MIN_SOURCE_SKIP_MS) null else AdSegment(start, end)
        })
    }
}
