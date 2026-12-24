package io.legado.features.adskip

/** Bounded, verified zero-anchored cuts. Text is a lookup trigger, never part of the proof. */
class AdOpeningAudioProfiles {
    @ConsistentCopyVisibility
    data class Profile internal constructor(
        val endMs: Long, val head: List<Int>, val tail: List<Int>, val learnedAt: Long, val spliceKey: String?,
    ) {
        val segment get() = AdSegment(0, endMs)
        val tailStartMs get() = tailStart(endMs)
        val tailWindow get() = AdSegment(tailStartMs - 250L, minOf(endMs, tailStartMs + WINDOW_MS + 250L))

        internal fun sameCut(other: Profile) = endMs == other.endMs && head == other.head && tail == other.tail
    }

    private val entries = mutableListOf<Profile>()
    val isEmpty get() = entries.isEmpty()

    /** Caller must supply an independent, verified end (manual mark or matched splice). */
    fun remember(segment: AdSegment, audio: Map<Long, Int>, now: Long, spliceKey: String? = null): Boolean {
        if (segment.startMs != 0L || segment.endMs !in MIN_END_MS..ContentAdDetector.MAX_AD_MS) return false
        val head = extract(audio, HEAD_START_MS) ?: return false
        val tail = extract(audio, tailStart(segment.endMs)) ?: return false
        return add(Profile(segment.endMs, head, tail, now, spliceKey?.takeIf { splicePattern.matches(it) }))
    }

    /** Requires a complete template or a matched audio tail; text alone never supplies the end. */
    fun rememberDetectedOpening(
        matches: List<AdSegment>, audio: Map<Long, Int>, now: Long, sawOpeningText: Boolean,
        splice: HlsOpeningSplice?,
    ): Boolean {
        val endings = matches.filter { it.startMs <= STEP && it.endMs >= MIN_END_MS }
            .map(AdSegment::endMs).distinct()
        val end = endings.singleOrNull() ?: return false
        if (splice != null) {
            return kotlin.math.abs(splice.segment.endMs - end) <= STEP && remember(splice.segment, audio, now, splice.cacheKey)
        }
        return sawOpeningText && remember(AdSegment(0, end), audio, now)
    }

    fun candidates(audio: Map<Long, Int>, now: Long, durationMs: Long, positionMs: Long): List<Profile> =
        entries.filter { it.endMs < durationMs && positionMs in 0L until (it.endMs - MIN_REMAINING_MS) &&
            now - it.learnedAt in 0..AdSharedAdCache.DEFAULT_TTL_MS &&
            ContentAdDetector.matchesOpeningFingerprint(it.head, audio, HEAD_START_MS) }

    fun confirmed(candidates: List<Profile>, audio: Map<Long, Int>): Profile? {
        val first = candidates.firstOrNull() ?: return null
        if (candidates.any { it.endMs != first.endMs }) return null
        return candidates.firstOrNull { ContentAdDetector.matchesOpeningFingerprint(it.tail, audio, it.tailStartMs) }
    }

    fun usedAt(segment: AdSegment, audio: Map<Long, Int>): Profile? {
        if (segment.startMs > STEP) return null
        val head = extract(audio, HEAD_START_MS) ?: return null
        val tail = extract(audio, tailStart(segment.endMs)) ?: return null
        return entries.firstOrNull { it.endMs == segment.endMs && it.head == head && it.tail == tail }
    }

    fun contains(profile: Profile) = entries.any { it.sameCut(profile) }
    fun forget(profile: Profile) = entries.removeAll { it.sameCut(profile) }
    fun forgetSplice(key: String) = entries.removeAll { it.spliceKey == key }
    internal fun clear() = entries.clear()

    internal fun serializedLines() = entries.asSequence().map { p ->
        "$PREFIX${p.endMs}|${p.learnedAt}|${p.spliceKey.orEmpty()}|${p.head.joinToString(",")}|${p.tail.joinToString(",")}"
    }

    internal fun loadLine(line: String) {
        if (line.length > 600) return
        val parts = line.removePrefix(PREFIX).split('|', limit = 5)
        if (parts.size != 5) return
        val end = parts[0].toLongOrNull()?.takeIf { it in MIN_END_MS..ContentAdDetector.MAX_AD_MS } ?: return
        val at = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return
        val key = parts[2].takeIf { splicePattern.matches(it) }
        val head = parseFingerprint(parts[3]) ?: return
        val tail = parseFingerprint(parts[4]) ?: return
        add(Profile(end, head, tail, at, key))
    }

    private fun add(profile: Profile): Boolean {
        val old = entries.firstOrNull { it.sameCut(profile) }
        if (old != null && profile.learnedAt - old.learnedAt in 0..60_000L &&
            (profile.spliceKey == null || old.spliceKey == profile.spliceKey)) return false
        entries.removeAll { it.sameCut(profile) }
        entries += profile.copy(spliceKey = profile.spliceKey ?: old?.spliceKey)
        if (entries.size > MAX_PROFILES) entries.removeAt(0)
        return true
    }

    private fun extract(audio: Map<Long, Int>, at: Long): List<Int>? =
        List(SAMPLE_COUNT) { audio[at + it * STEP] ?: -1 }.takeIf(::validFingerprint)

    private fun parseFingerprint(raw: String): List<Int>? =
        raw.split(',').map { it.toIntOrNull() ?: return null }.takeIf(::validFingerprint)

    private fun validFingerprint(values: List<Int>) = values.size == SAMPLE_COUNT &&
        values.all { it in 1..0x0fffffff } && values.toSet().size >= 8

    companion object {
        internal const val PREFIX = "opening-audio-v1|"
        internal const val MAX_PROFILES = 12
        const val MIN_REMAINING_MS = 1_500L
        private const val STEP = ContentAdDetector.AUDIO_STEP_MS
        private const val SAMPLE_COUNT = 20
        private const val WINDOW_MS = SAMPLE_COUNT * STEP
        private const val HEAD_START_MS = 500L
        private const val MIN_END_MS = 7_000L
        private val splicePattern = Regex("hls-opening:[0-9a-f]{64}")

        private fun tailStart(endMs: Long) = (endMs - 500L - WINDOW_MS) / STEP * STEP
    }
}
