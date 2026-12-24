package io.legado.features.adskip

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Cross-video endpoint cache for confirmed local-rule ad identities. */
class LocalRuleAdEndpointCache(private val maxEntries: Int = 64) {
    data class Endpoint(val offsetMs: Long, val createdAtMs: Long, val observations: Int)

    private val entries = LinkedHashMap<String, Endpoint>()

    fun find(key: String, nowMs: Long): Endpoint? = entries[key]?.takeIf {
        nowMs - it.createdAtMs in 0..TTL_MS && it.offsetMs in MIN_OFFSET_MS..MAX_OFFSET_MS
    }

    fun remember(key: String, offsetMs: Long, nowMs: Long): Boolean {
        if (!key.matches(Regex("[a-f0-9]{64}")) || offsetMs !in MIN_OFFSET_MS..MAX_OFFSET_MS) return false
        val old = find(key, nowMs)
        val next = if (old != null && kotlin.math.abs(old.offsetMs - offsetMs) <= CONFLICT_TOLERANCE_MS) {
            Endpoint((old.offsetMs * old.observations + offsetMs) / (old.observations + 1), nowMs,
                (old.observations + 1).coerceAtMost(MAX_OBSERVATIONS))
        } else Endpoint(offsetMs, nowMs, 1)
        entries.remove(key)
        entries[key] = next
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        return true
    }

    fun forget(key: String) { entries.remove(key) }

    fun clear() { entries.clear() }

    fun load(raw: String) {
        entries.clear()
        raw.lineSequence().take(maxEntries).forEach { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size != 2 || !parts[0].matches(Regex("[a-f0-9]{64}"))) return@forEach
            val values = parts[1].split(',').mapNotNull { it.toLongOrNull() }
            if (values.size != 3 || values[0] !in MIN_OFFSET_MS..MAX_OFFSET_MS || values[1] < 0) return@forEach
            entries[parts[0]] = Endpoint(values[0], values[1], values[2].toInt().coerceIn(1, MAX_OBSERVATIONS))
        }
    }

    fun serialize(): String = entries.entries.joinToString("\n") { (key, value) ->
        "$key|${value.offsetMs},${value.createdAtMs},${value.observations}"
    }

    companion object {
        const val MIN_OFFSET_MS = 3_000L
        const val MAX_OFFSET_MS = 45_000L
        const val TTL_MS = 180L * 24 * 60 * 60 * 1000
        private const val MAX_OBSERVATIONS = 100
        private const val CONFLICT_TOLERANCE_MS = 1_500L

        /** Require at least two distinct OCR phrases so a broad one-word rule cannot share a duration. */
        fun signature(matches: Collection<UserAdTextRuleMatch>): String? {
            val identity = matches.mapNotNull { match ->
                val terms = match.matchedTerms.map(::normalize).filter(String::isNotBlank).toSortedSet()
                if (terms.isEmpty()) null else "${match.ruleId}:${terms.joinToString("~")}"
            }.distinct().sorted()
            val distinctTerms = matches.flatMap { it.matchedTerms }.map(::normalize).filter(String::isNotBlank).toSet()
            if (identity.isEmpty() || distinctTerms.size < 2) return null
            val normalized = identity.joinToString("|")
            return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }

        private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()
    }
}