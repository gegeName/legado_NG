package io.legado.app.help.video

import android.content.SharedPreferences
import io.legado.features.adskip.ContentAdDetector

/**
 * Stores only audio signatures. Playback positions are always taken from the current scan.
 *
 * Two layers:
 *  - a global pool (legacy `audio_templates_v1`) shared by every source;
 *  - a per-source pool keyed by a source hash, so a signature learned once is reused when the
 *    same series is played again. Both are capped independently.
 */
internal class AdAudioTemplates(private val preferences: SharedPreferences) {
    private val key = "audio_templates_v1"
    private val scopedKey = "audio_templates_scoped_v1"
    private val maxGlobal = 16
    private val maxPerSource = 8
    private val maxSources = 24

    private var templates = preferences.getString(key, null).orEmpty().lineSequence().take(maxGlobal).mapNotNull(::parse)
        .toList()

    private var scoped: Map<String, List<List<Int>>> =
        parseScoped(preferences.getString(scopedKey, null).orEmpty())

    fun read(): List<List<Int>> = templates

    /** Global pool plus signatures learned from this specific source. */
    fun read(sourceKey: String?): List<List<Int>> {
        if (sourceKey == null) return templates
        val local = scoped[sourceKey].orEmpty()
        return (templates + local).distinct()
    }

    fun add(template: List<Int>, sourceKey: String? = null) {
        templates = (listOf(template) + templates.filterNot { it == template }).take(maxGlobal)
        preferences.edit().putString(key, templates.joinToString("\n") { serialize(it) }).apply()
        if (sourceKey != null) {
            val local = (listOf(template) + scoped[sourceKey].orEmpty().filterNot { it == template }).take(maxPerSource)
            val updated = LinkedHashMap(scoped)
            updated[sourceKey] = local
            if (updated.size > maxSources) {
                val oldest = updated.keys.first { it != sourceKey }
                updated.remove(oldest)
            }
            scoped = updated
            preferences.edit().putString(scopedKey, serializeScoped(scoped)).apply()
        }
    }

    fun clear() {
        templates = emptyList()
        scoped = emptyMap()
        preferences.edit().remove(key).remove(scopedKey).apply()
    }

    private fun parse(line: String): List<Int>? {
        val values = line.split(',').map { it.toIntOrNull() ?: return null }
        return values.takeIf(ContentAdDetector::isValidTemplate)
    }

    private fun serialize(template: List<Int>): String = template.joinToString(",")

    private fun parseScoped(raw: String): Map<String, List<List<Int>>> = buildMap<String, List<List<Int>>> {
        raw.lineSequence().take(maxSources).forEach { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size != 2) return@forEach
            val values = parse(parts[1]) ?: return@forEach
            val bucket: List<List<Int>> = getOrPut(parts[0]) { emptyList<List<Int>>() }
            if (bucket.size < maxPerSource && values !in bucket) put(parts[0], bucket + listOf(values))
        }
    }

    private fun serializeScoped(map: Map<String, List<List<Int>>>): String = buildString {
        map.forEach { (source, values) ->
            values.forEach { template ->
                if (isNotEmpty()) append('\n')
                append(source).append('|').append(serialize(template))
            }
        }
    }
}
