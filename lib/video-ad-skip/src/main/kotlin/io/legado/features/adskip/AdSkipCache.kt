package io.legado.features.adskip

/**
 * Persistent, per-video cache of ad intervals the user has confirmed by skipping or manual marking.
 *
 * Unlike [ContentAdDetector] audio templates (keyed by a source hash without query so a
 * signature is reused across episodes), an ad interval is episode-specific: the end second
 * of episode 1 must never be applied to episode 2. Callers therefore key this cache by a
 * hash of the *full* video URL (query included), which distinguishes episodes.
 *
 * On the next playback of the same video the cached intervals are injected into the skip
 * timeline directly, so no OCR / audio / forward scan is needed — the skip happens as soon
 * as playback reaches the interval. Only intervals the user actually skipped or manually
 * marked are remembered, and an undone skip removes its interval. Entries are validated against the current video
 * duration and expire after [DEFAULT_TTL_MS] so changed content cannot inherit a stale end.
 */
class AdSkipCache(
    private val maxPerSource: Int = 8,
    private val maxSources: Int = 64,
) {
    data class Record(val startMs: Long, val endMs: Long, val createdAt: Long) {
        fun segment(): AdSegment = AdSegment(startMs, endMs)
    }

    private val sources = LinkedHashMap<String, MutableList<Record>>()

    /** Load a previously serialized snapshot. Malformed lines are ignored. */
    fun load(raw: String) {
        sources.clear()
        raw.lineSequence().take(maxSources).forEach { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size != 2 || parts[0].isBlank()) return@forEach
            val records = parts[1].split(';').mapNotNull(::parseRecord).take(maxPerSource)
            if (records.isNotEmpty()) sources[parts[0]] = records.toMutableList()
        }
    }

    fun serialize(): String = buildString {
        sources.forEach { (key, records) ->
            if (isNotEmpty()) append('\n')
            append(key).append('|').append(
                records.joinToString(";") { "${it.startMs},${it.endMs},${it.createdAt}" }
            )
        }
    }

    /**
     * Remember a confirmed ad interval. Overlapping / adjacent intervals of the same source
     * are merged (earliest start, latest end); the most recent confirmation refreshes the
     * timestamp so an actively used cache entry never expires while the video is still watched.
     */
    fun remember(key: String, segment: AdSegment, now: Long): Boolean {
        if (key.isBlank() || segment.endMs - segment.startMs < MIN_AD_MS) return false
        val existing = sources.getOrPut(key) { mutableListOf() }
        val combined = mergeAdSegments(existing.map { it.segment() } + segment)
        val refreshed = combined.map { seg ->
            val old = existing.firstOrNull { it.startMs == seg.startMs && it.endMs == seg.endMs }
            old?.copy(createdAt = now) ?: Record(seg.startMs, seg.endMs, now)
        }.take(maxPerSource).toMutableList()
        sources[key] = refreshed
        if (sources.size > maxSources) sources.remove(sources.keys.first())
        return true
    }

    /** Versioned evidence keeps competing bounds separate so playback can reject conflicts. */
    fun rememberExact(key: String, segment: AdSegment, now: Long): Boolean {
        if (key.isBlank() || segment.endMs - segment.startMs < MIN_AD_MS) return false
        val existing = sources.getOrPut(key) { mutableListOf() }
        val old = existing.firstOrNull { it.startMs == segment.startMs && it.endMs == segment.endMs }
        if (old != null && now - old.createdAt in 0L..60_000L) return false
        if (old != null) existing.remove(old)
        existing.add(Record(segment.startMs, segment.endMs, now))
        if (existing.size > maxPerSource) existing.removeAt(0)
        if (sources.size > maxSources) sources.remove(sources.keys.first())
        return true
    }

    internal fun discardExact(startMs: Long, endMs: Long, createdAt: Long) {
        val stale = Record(startMs, endMs, createdAt)
        sources.values.forEach { it.remove(stale) }
        sources.entries.removeIf { it.value.isEmpty() }
    }

    /** Remove the cached interval containing [positionMs] (the user undid a skip). */
    fun forget(key: String, positionMs: Long) {
        val kept = sources[key]?.filterNot { positionMs in it.startMs until it.endMs } ?: return
        if (kept.isEmpty()) sources.remove(key) else sources[key] = kept.toMutableList()
    }

    /**
     * Cached intervals that are still valid for the current video: not expired, and fully
     * inside [durationMs] (a different cut of the same URL simply misses instead of
     * jumping past the end).
     */
    fun segmentsFor(
        key: String, durationMs: Long, now: Long, ttlMs: Long = DEFAULT_TTL_MS,
    ): List<AdSegment> {
        if (key.isBlank() || durationMs <= 0) return emptyList()
        return sources[key].orEmpty()
            .filter { now - it.createdAt in 0..ttlMs && it.endMs > it.startMs && it.endMs <= durationMs }
            .map { AdSegment(it.startMs, it.endMs) }
    }

    fun clear(key: String? = null) {
        if (key == null) sources.clear() else sources.remove(key)
    }

    private fun parseRecord(raw: String): Record? {
        val p = raw.split(',')
        if (p.size != 3) return null
        val start = p[0].toLongOrNull() ?: return null
        val end = p[1].toLongOrNull() ?: return null
        val time = p[2].toLongOrNull() ?: return null
        return if (start in 0..<end) Record(start, end, time) else null
    }

    companion object {
        const val DEFAULT_TTL_MS = 30L * 24 * 60 * 60 * 1000
        const val MIN_AD_MS = 3_000L
    }
}
