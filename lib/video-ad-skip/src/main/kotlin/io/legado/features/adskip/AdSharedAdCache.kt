package io.legado.features.adskip

/**
 * Cross-source cache of ad lengths, keyed by **content signatures** (ad copy tokens / domain)
 * instead of a video URL.
 *
 * Design notes:
 *  - One entry holds a *set* of aliases (domain + words). A query hits if *any* alias matches,
 *    which tolerates OCR jitter between frames (the caller records the union of keys seen over
 *    the whole ad, so the recorded set is a superset of a later film's first-frame keys).
 *    Domain aliases win only when the *query itself* contains that domain, so a generic word
 *    cannot accidentally inherit an unrelated ad's length just because another record owns a domain.
 *  - Auto verification needs a matching domain plus business words, or a stored audio tail.
 *  - Opening records keep their zero anchor even if OCR first sees the ad halfway through.
 *    Midrolls are matched relative to the current ad instead.
 *  - Entries expire after [DEFAULT_TTL_MS] and are bounded, so changed ad creatives cannot be
 *    inherited forever. Undo forgets the whole alias group.
 */
class AdSharedAdCache(private val maxEntries: Int = 64) {
    data class Record(
        val keys: Set<String>,
        val startHintMs: Long,
        val durationMs: Long,
        val createdAt: Long,
        val hits: Int,
        val tail: List<Int> = emptyList(),
        val manual: Boolean = false,
        val verified: Boolean = false,
    )

    /** Reusable ad length plus the evidence used to find it. */
    data class LengthMatch(
        val durationMs: Long,
        val domainMatched: Boolean,
        val strongKeyMatches: Int,
        val earliestMs: Long,
        val latestMs: Long,
        val tail: List<Int>,
        val manual: Boolean,
        val opening: Boolean,
        val verified: Boolean,
    ) {
        val strongIdentity get() = domainMatched && strongKeyMatches >= 2
        val reusableOpening get() = opening && strongIdentity && unambiguous && (manual || verified)
        fun anchor(firstSeenMs: Long): Long =
            if (opening && canVerify && firstSeenMs < latestMs) 0L else firstSeenMs

        val canVerify get() = (domainMatched && strongKeyMatches >= 1) ||
            (tail.isNotEmpty() && (domainMatched || strongKeyMatches >= 2))
        val unambiguous get() = latestMs - earliestMs <= 750L
    }

    /** One entry per ad creative, addressed by a stable group id derived from its aliases. */
    private val records = LinkedHashMap<String, Record>()
    val openingAudio = AdOpeningAudioProfiles()

    /** 旧版可能把片头中途识别的时刻又加上整段时长。只淘汰同一签名且有片头记录佐证的偏移项。 */
    fun discardShiftedOpenings(intervals: AdSkipCache, now: Long): Boolean {
        val openings = records.values.filter { it.startHintMs == 0L && now - it.createdAt in 0..DEFAULT_TTL_MS }
        return records.entries.removeIf { (_, r) ->
            val shifted = !r.manual && !r.verified && r.startHintMs > 10_000L && openings.any { first ->
                r.startHintMs < first.durationMs && kotlin.math.abs(r.durationMs - first.durationMs) <= 3_000L &&
                    r.keys.any { it.startsWith("d:") && it in first.keys } &&
                    r.keys.count { it.startsWith("w:") && it in first.keys } >= 2
            }
            if (shifted) intervals.discardExact(r.startHintMs, r.startHintMs + r.durationMs, r.createdAt)
            shifted
        }
    }

    /** Load a previously serialized snapshot. Malformed lines are ignored. */
    fun load(raw: String) {
        records.clear()
        openingAudio.clear()
        raw.lineSequence().filter { it.startsWith(AdOpeningAudioProfiles.PREFIX) }
            .take(AdOpeningAudioProfiles.MAX_PROFILES).forEach(openingAudio::loadLine)
        raw.lineSequence().filterNot { it.startsWith(AdOpeningAudioProfiles.PREFIX) }.take(maxEntries).forEach { line ->
            val parts = line.split('|', limit = 5)
            if (parts.size < 3) return@forEach
            val keys = parts[1].split(' ').map(::safeKey).filter { it.isNotBlank() }.toSet()
            if (keys.isEmpty()) return@forEach
            val v = parts[2].split(',').mapNotNull { it.toLongOrNull() }
            if (v.size != 4) return@forEach
            val duration = v[1]
            if (duration !in MIN_AD_MS..MAX_AD_MS || v[0] < 0L) return@forEach
            val tail = parts.getOrNull(3)?.split(',')?.mapNotNull { it.toIntOrNull() }
                ?.takeIf(ContentAdDetector::isValidTemplate).orEmpty()
            records[groupId(keys)] = Record(keys, v[0], duration, v[2], v[3].coerceAtLeast(1).toInt(),
                tail, parts.getOrNull(4) == "manual", parts.getOrNull(4) == "verified")
        }
    }

    fun serialize(): String = buildString {
        records.forEach { (_, r) ->
            if (isNotEmpty()) append('\n')
            append(groupId(r.keys)).append('|')
                .append(r.keys.joinToString(" ")).append('|')
                .append(r.startHintMs).append(',')
                .append(r.durationMs).append(',')
                .append(r.createdAt).append(',')
                .append(r.hits)
            if (r.tail.isNotEmpty() || r.manual || r.verified) {
                append('|').append(r.tail.joinToString(",")).append('|').append(when { r.manual -> "manual"; r.verified -> "verified"; else -> "scan" })
            }
        }
        openingAudio.serializedLines().forEach { line ->
            if (isNotEmpty()) append('\n')
            append(line)
        }
    }

    /**
     * Remember an ad's length under all [keys]. Only an *identical* signature group is refreshed;
     * a different group is stored separately even if the two share a generic word, so one ad
     * cannot overwrite another's length. Returns true if anything was stored. Keys are
     * caller-produced *strong* signatures only.
     */
    fun remember(
        keys: Collection<String>, segment: AdSegment, now: Long,
        tail: List<Int> = emptyList(), manual: Boolean = false, verified: Boolean = false,
    ): Boolean {
        val duration = segment.endMs - segment.startMs
        if (duration !in MIN_AD_MS..MAX_AD_MS) return false
        val usable = keys.map(::safeKey).filter { it.isNotBlank() }.toSet()
        if (usable.isEmpty()) return false

        val id = groupId(usable)
        val old = records[id]
        if (old?.manual == true && !manual && now - old.createdAt in 0..DEFAULT_TTL_MS) return false
        records[id] = Record(
            keys = usable,
            startHintMs = segment.startMs,
            durationMs = duration,
            createdAt = now,
            hits = (old?.hits ?: 0) + 1,
            tail = tail.takeIf(ContentAdDetector::isValidTemplate)
                ?: old?.takeIf { it.durationMs == duration && now - it.createdAt in 0..DEFAULT_TTL_MS }?.tail.orEmpty(),
            manual = manual, verified = verified,
        )
        // Keep freshest at the tail so eviction drops the oldest first.
        records.remove(id)?.let { records[id] = it }
        while (records.size > maxEntries) records.remove(records.keys.first())
        return true
    }

    /** 补采可能晚于用户的下一次修改或清空，仅更新当时标记的那条记录。 */
    fun attachManualTail(keys: Set<String>, markedAt: Long, tail: List<Int>): Boolean {
        val id = groupId(keys.map(::safeKey).filter { it.isNotBlank() }.toSet())
        val record = records[id] ?: return false
        if (!record.manual || record.createdAt != markedAt || !ContentAdDetector.isValidTemplate(tail)) return false
        if (record.tail == tail) return false
        records[id] = record.copy(tail = tail)
        return true
    }

    /**
     * Reusable ad length for any of [keys], or null. The caller must still validate that
     * `detectedStart + length` fits the current video.
     */
    fun findLength(keys: Collection<String>, now: Long, ttlMs: Long = DEFAULT_TTL_MS): Long? =
        findMatch(keys, now, ttlMs)?.durationMs

    /**
     * Same lookup as [findLength], but also reports which aliases actually matched. A domain
     * present in the query outranks word-only evidence; otherwise the record with the most
     * distinct strong words wins. This prevents one ad's domain from stealing another ad's
     * length when both share a generic business word.
     */
    fun findMatch(keys: Collection<String>, now: Long, ttlMs: Long = DEFAULT_TTL_MS): LengthMatch? {
        if (keys.isEmpty()) return null
        val query = keys.map(::safeKey).toSet()
        if (query.isEmpty()) return null
        val domains = query.filter { it.startsWith("d:") }
        val matches = records.values.filter { record ->
            now - record.createdAt in 0..ttlMs && record.keys.any { it in query } &&
                (domains.isEmpty() || domains.any { it in record.keys })
        }
        fun words(record: Record) = record.keys.count { it.startsWith("w:") && it in query }
        fun authority(record: Record) = when {
            domains.isEmpty() || words(record) < 2 -> 0
            record.manual -> 2
            record.verified -> 1
            else -> 0
        }
        val best = matches.maxWithOrNull(compareBy<Record> { authority(it) }.thenBy { words(it) }
            .thenBy { it.manual }.thenBy { it.createdAt }.thenBy { it.hits }) ?: return null
        val peers = matches.filter { authority(it) == authority(best) && it.manual == best.manual &&
            (words(it) == words(best) || domains.isNotEmpty() && words(it) >= 2 && words(best) >= 2) }
        return LengthMatch(best.durationMs, domains.isNotEmpty(), words(best),
            peers.minOf { it.durationMs }, peers.maxOf { it.durationMs }, best.tail, best.manual,
            peers.any { it.startHintMs == 0L }, best.verified)
    }

    /** Forget the whole ad group touched by any of [keys] (user undid a cross-source skip). */
    fun forget(keys: Collection<String>) {
        val query = keys.map(::safeKey).toSet()
        val domains = query.filter { it.startsWith("d:") }
        records.entries.removeIf { entry ->
            if (domains.isNotEmpty()) domains.any { it in entry.value.keys }
            else entry.value.keys anyIntersect query
        }
    }

    fun clear() {
        records.clear()
        openingAudio.clear()
    }

    /** Serialization-safe key: drop the delimiters/whitespace used by the flat file format. */
    private fun safeKey(raw: String): String =
        raw.replace(Regex("[|,;\\s\\r\\n]"), "").take(80)

    private fun groupId(keys: Set<String>): String = keys.sorted().joinToString("+")

    private infix fun Set<String>.anyIntersect(other: Set<String>): Boolean =
        other.any { it in this }

    companion object {
        /** Longer than the URL cache: ad creatives are far more stable than a specific film. */
        const val DEFAULT_TTL_MS = 180L * 24 * 60 * 60 * 1000
        const val MIN_AD_MS = 3_000L
        const val MAX_AD_MS = 45_000L
    }
}
