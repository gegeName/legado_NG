package io.legado.features.adskip

/**
 * Cross-source cache of ad lengths, keyed by **content signatures** (ad copy tokens / domain)
 * instead of a video URL.
 *
 * Many short promos (gambling banners, "棋牌/娱乐城" cards) are the *same clip* prepended to
 * many different films. A URL-keyed cache ([AdSkipCache] lives in the app layer) cannot reuse
 * the learned end time across those films, so every new film has to be recognized and its end
 * located again. This cache closes that gap: once the user confirms a skip, the ad's length is
 * remembered under each strong signature (domain + business words); on any other source whose
 * opening shows the same signature, the length is reused and the ad is skipped immediately —
 * no countdown matching, no forward scan, no "locating end" wait.
 *
 * Design notes:
 *  - One entry holds a *set* of aliases (domain + words). A query hits if *any* alias matches,
 *    which tolerates OCR jitter between frames (the caller records the union of keys seen over
 *    the whole ad, so the recorded set is a superset of a later film's first-frame keys).
 *    Domain aliases win only when the *query itself* contains that domain, so a generic word
 *    cannot accidentally inherit an unrelated ad's length just because another record owns a domain.
 *  - [findMatch] reports match confidence: a matched domain or two distinct strong words is
 *    reliable enough for callers to skip automatically; a single generic word only supports a
 *    manual skip prompt.
 *  - Only the *length* is stored, not an absolute end time: the same clip starts at ~0 on every
 *    film, so end = detectedStart + length. This keeps records portable across sources.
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
    )

    /** Reusable ad length plus the evidence used to find it. */
    data class LengthMatch(
        val durationMs: Long,
        val domainMatched: Boolean,
        val strongKeyMatches: Int,
    ) {
        /** Domain or two distinct business words is specific enough to skip without asking. */
        val canAutoSkip: Boolean get() = domainMatched || strongKeyMatches >= 2
    }

    /** One entry per ad creative, addressed by a stable group id derived from its aliases. */
    private val records = LinkedHashMap<String, Record>()

    /** Load a previously serialized snapshot. Malformed lines are ignored. */
    fun load(raw: String) {
        records.clear()
        raw.lineSequence().take(maxEntries).forEach { line ->
            val parts = line.split('|', limit = 3)
            if (parts.size != 3) return@forEach
            val keys = parts[1].split(' ').map(::safeKey).filter { it.isNotBlank() }.toSet()
            if (keys.isEmpty()) return@forEach
            val v = parts[2].split(',').mapNotNull { it.toLongOrNull() }
            if (v.size != 4) return@forEach
            val duration = v[1]
            if (duration !in MIN_AD_MS..MAX_AD_MS || v[0] !in 0L..<duration) return@forEach
            records[groupId(keys)] = Record(keys, v[0], duration, v[2], v[3].coerceAtLeast(1).toInt())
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
        }
    }

    /**
     * Remember an ad's length under all [keys]. Only an *identical* signature group is refreshed;
     * a different group is stored separately even if the two share a generic word, so one ad
     * cannot overwrite another's length. Returns true if anything was stored. Keys are
     * caller-produced *strong* signatures only.
     */
    fun remember(keys: Collection<String>, segment: AdSegment, now: Long): Boolean {
        val duration = segment.endMs - segment.startMs
        if (duration !in MIN_AD_MS..MAX_AD_MS) return false
        val usable = keys.map(::safeKey).filter { it.isNotBlank() }.toSet()
        if (usable.isEmpty()) return false

        val id = groupId(usable)
        val old = records[id]
        records[id] = Record(
            keys = usable,
            startHintMs = segment.startMs,
            durationMs = duration,
            createdAt = now,
            hits = (old?.hits ?: 0) + 1,
        )
        // Keep freshest at the tail so eviction drops the oldest first.
        records.remove(id)?.let { records[id] = it }
        while (records.size > maxEntries) records.remove(records.keys.first())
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
        return records.values.asSequence()
            .mapNotNull { record ->
                val matched = query.filter { it in record.keys }
                if (matched.isEmpty()) {
                    null
                } else {
                    LengthMatch(
                        durationMs = record.durationMs,
                        domainMatched = matched.any { it.startsWith("d:") },
                        strongKeyMatches = matched.count { it.startsWith("w:") },
                    ) to record
                }
            }
            .filter { (_, record) ->
                now - record.createdAt in 0..ttlMs && record.durationMs in MIN_AD_MS..MAX_AD_MS
            }
            .maxWithOrNull(
                compareBy<Pair<LengthMatch, Record>> { (match, _) -> match.domainMatched }
                    .thenBy { (match, _) -> match.strongKeyMatches }
                    .thenBy { (_, record) -> record.hits }
            )?.first
    }

    /** Forget the whole ad group touched by any of [keys] (user undid a cross-source skip). */
    fun forget(keys: Collection<String>) {
        val query = keys.map(::safeKey).toSet()
        records.entries.removeIf { it.value.keys anyIntersect query }
    }

    fun clear() = records.clear()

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
