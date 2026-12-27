package io.legado.features.adskip

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

/** User-authored OCR text rules. A match is always a candidate, never a seek instruction. */
data class UserAdTextRule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val mode: UserAdTextMatchMode,
    val terms: List<String>,
    val exclude: List<String>,
    val scope: UserAdTextScope,
    val minConsecutiveFrames: Int,
    val adDurationSeconds: Int? = null,
)

enum class UserAdTextMatchMode { ANY, ALL, MAJORITY }
enum class UserAdTextScope { CENTER, ANY }

data class UserAdTextRuleSet(val rules: List<UserAdTextRule>) {
    companion object {
        val EMPTY = UserAdTextRuleSet(emptyList())
    }
}

data class UserAdTextRuleSnapshot(
    val version: Long,
    val rules: UserAdTextRuleSet,
    val enabled: Boolean,
)

data class UserAdTextRuleMatch(
    val ruleId: String,
    val region: Int,
    val positionMs: Long,
    val consecutiveFrames: Int,
    val snapshotVersion: Long,
    val matchedTermIndices: Set<Int> = emptySet(),
    val startMs: Long = positionMs,
    val matchedTerms: Set<String> = emptySet(),
    val adDurationSeconds: Int? = null,
)

class UserAdTextRuleFormatException(
    val fieldPath: String,
    reason: String,
) : IllegalArgumentException("$fieldPath: $reason")

/** Strict, bounded parser for the user-editable v1 JSON format. */
object UserAdTextRuleParser {
    const val MAX_FILE_BYTES = 64 * 1024
    const val MAX_RULES = 100
    const val MAX_TERMS = 8
    const val MAX_TERM_LENGTH = 64
    const val MAX_ID_LENGTH = 40
    const val MAX_NAME_LENGTH = 80
    private val idPattern = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

    fun parse(json: String): UserAdTextRuleSet = parse(json, forEditing = false)

    // Preserve the original spelling and length for edits, including terms expanded by NFKC.
    fun parseForEditing(json: String): UserAdTextRuleSet = parse(json, forEditing = true)

    private fun parse(json: String, forEditing: Boolean): UserAdTextRuleSet {
        if (json.toByteArray(StandardCharsets.UTF_8).size > MAX_FILE_BYTES) {
            throw UserAdTextRuleFormatException("$", "文件超过 64 KiB")
        }
        val source = json.removePrefix("\uFEFF")
        val root = try {
            JsonReader(StringReader(source)).use { reader ->
                reader.strictness = Strictness.STRICT
                val value = readValue(reader, "$", 0)
                if (reader.peek() != JsonToken.END_DOCUMENT) fail("$", "存在 JSON 根对象之后的内容")
                value
            }
        } catch (error: UserAdTextRuleFormatException) {
            throw error
        } catch (error: Exception) {
            throw UserAdTextRuleFormatException("$", "JSON 格式无效")
        }
        val rootObject = root.asObject("$")
        rootObject.onlyKeys(setOf("version", "rules"), "$")
        val version = rootObject.required("version", "$").asInteger("version")
        if (version != 1) fail("version", "仅支持版本 1")
        val rawRules = rootObject.required("rules", "$").asArray("rules")
        if (rawRules.size > MAX_RULES) fail("rules", "规则不能超过 $MAX_RULES 条")

        val ids = hashSetOf<String>()
        val rules = rawRules.mapIndexed { index, value ->
            val path = "rules[$index]"
            val fields = value.asObject(path)
            fields.onlyKeys(setOf("id", "name", "enabled", "match", "scope", "minConsecutiveFrames", "adDurationSeconds"), path)
            val id = fields.required("id", path).asString("$path.id")
            if (id.length > MAX_ID_LENGTH || !idPattern.matches(id)) fail("$path.id", "仅允许最多 40 字符的小写英文、数字和短横线")
            if (!ids.add(id)) fail("$path.id", "规则 ID 重复")
            val name = fields.required("name", path).asString("$path.name")
            if (name.isBlank() || name.codePointCount(0, name.length) > MAX_NAME_LENGTH) {
                fail("$path.name", "名称不能为空且不能超过 80 个 Unicode 字符")
            }
            val enabled = fields.required("enabled", path).asBoolean("$path.enabled")
            val match = fields.required("match", path).asObject("$path.match")
            match.onlyKeys(setOf("mode", "terms", "exclude"), "$path.match")
            val mode = enumValue<UserAdTextMatchMode>(match.required("mode", "$path.match").asString("$path.match.mode"), "$path.match.mode")
            val terms = match.required("terms", "$path.match").asStringArray("$path.match.terms", 1, forEditing)
            val exclude = match.required("exclude", "$path.match").asStringArray("$path.match.exclude", 0, forEditing)
            val scope = enumValue<UserAdTextScope>(fields.required("scope", path).asString("$path.scope"), "$path.scope")
            val frames = fields.required("minConsecutiveFrames", path).asInteger("$path.minConsecutiveFrames")
            if (frames !in 1..5) fail("$path.minConsecutiveFrames", "必须为 1 到 5 的整数")
            val adDurationSeconds = if (fields.containsKey("adDurationSeconds")) {
                fields.getValue("adDurationSeconds").asInteger("$path.adDurationSeconds").also { seconds ->
                    if (seconds !in 1..1_800) fail("$path.adDurationSeconds", "必须为 1 到 1800 的整数")
                }
            } else null
            UserAdTextRule(id, name, enabled, mode, terms, exclude, scope, frames, adDurationSeconds)
        }
        return UserAdTextRuleSet(rules.toList())
    }

    fun encode(rules: UserAdTextRuleSet): String {
        val output = StringWriter()
        JsonWriter(output).use { writer ->
            writer.beginObject().name("version").value(1L).name("rules").beginArray()
            for (rule in rules.rules) {
                writer.beginObject()
                    .name("id").value(rule.id)
                    .name("name").value(rule.name)
                    .name("enabled").value(rule.enabled)
                    .name("match").beginObject()
                    .name("mode").value(rule.mode.name)
                    .name("terms").beginArray()
                rule.terms.forEach { writer.value(it) }
                writer.endArray().name("exclude").beginArray()
                rule.exclude.forEach { writer.value(it) }
                writer.endArray().endObject()
                    .name("scope").value(rule.scope.name)
                    .name("minConsecutiveFrames").value(rule.minConsecutiveFrames.toLong())
                rule.adDurationSeconds?.let { writer.name("adDurationSeconds").value(it.toLong()) }
                writer.endObject()
            }
            writer.endArray().endObject()
        }
        return output.toString()
    }

    const val TEMPLATE_JSON = """{
  "version": 1,
  "rules": [
    {
      "id": "brand-promo",
      "name": "品牌推广词",
      "enabled": true,
      "match": {
        "mode": "ANY",
        "terms": ["下载某某客户端", "某某官方活动"],
        "exclude": []
      },
      "scope": "CENTER",
      "minConsecutiveFrames": 1
    }
  ]
}"""

    private fun readValue(reader: JsonReader, path: String, depth: Int): Any? {
        if (depth > 16) fail(path, "JSON 嵌套层级超限")
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val result = linkedMapOf<String, Any?>()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (result.containsKey(key)) fail("$path.$key", "重复字段")
                    result[key] = readValue(reader, "$path.$key", depth + 1)
                }
                reader.endObject()
                result
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                val result = mutableListOf<Any?>()
                while (reader.hasNext()) result += readValue(reader, "$path[${result.size}]", depth + 1)
                reader.endArray()
                result
            }
            JsonToken.STRING -> reader.nextString()
            JsonToken.NUMBER -> reader.nextString().toIntOrNull() ?: fail(path, "必须是有效整数")
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> { reader.nextNull(); null }
            else -> fail(path, "JSON 值无效")
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asObject(path: String): Map<String, Any?> = this as? Map<String, Any?> ?: fail(path, "必须是对象")
    private fun Any?.asArray(path: String): List<Any?> = this as? List<Any?> ?: fail(path, "必须是数组")
    private fun Any?.asString(path: String): String = this as? String ?: fail(path, "必须是字符串")
    private fun Any?.asBoolean(path: String): Boolean = this as? Boolean ?: fail(path, "必须是布尔值")

    private fun Any?.asInteger(path: String): Int = this as? Int ?: fail(path, "必须是整数")

    private fun Map<String, Any?>.required(key: String, path: String): Any? =
        if (containsKey(key)) get(key) else fail("$path.$key", "缺少必填字段")

    private fun Map<String, Any?>.onlyKeys(allowed: Set<String>, path: String) {
        keys.firstOrNull { it !in allowed }?.let { fail("$path.$it", "不支持的字段") }
    }

    private fun Any?.asStringArray(path: String, minimum: Int, forEditing: Boolean): List<String> {
        val values = asArray(path)
        if (values.size !in minimum..MAX_TERMS) fail(path, "条目数必须在 $minimum 到 $MAX_TERMS 之间")
        val normalized = values.mapIndexed { index, value ->
            val text = value.asString("$path[$index]")
            if (text.codePointCount(0, text.length) !in 1..MAX_TERM_LENGTH) fail("$path[$index]", "文字不能为空且不能超过 $MAX_TERM_LENGTH 个 Unicode 字符")
            normalize(text).also { if (it.isEmpty()) fail("$path[$index]", "规范化后不能为空") }
        }
        if (normalized.distinct().size != normalized.size) fail(path, "规范化后存在重复词")
        return if (forEditing) values.map { it as String } else normalized
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String, path: String): T =
        enumValues<T>().firstOrNull { it.name == value } ?: fail(path, "不支持的值")

    internal fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .filterNot(Char::isWhitespace).lowercase(Locale.ROOT)

    private fun fail(path: String, reason: String): Nothing = throw UserAdTextRuleFormatException(path, reason)
}

enum class UserAdTextTestResult { MATCH, DISABLED, OUTSIDE_SCOPE, EXCLUDED, NO_MATCH }

/** Stateful confirmation over the existing OCR samples; no playback control. */
class UserAdTextRuleMatcher {
    private data class Streak(val region: Int, val count: Int, val startMs: Long)
    private data class Block(val lines: List<String>, val exclusionLines: List<String>, val region: Int)

    private var snapshot = UserAdTextRuleSnapshot(0, UserAdTextRuleSet.EMPTY, false)
    private var rules = emptyList<UserAdTextRule>()
    private var streaks = emptyMap<String, Streak>()
    private var lastPositionMs: Long? = null
    private var lastSampledAtMs: Long? = null

    fun configure(value: UserAdTextRuleSnapshot) {
        if (snapshot === value) return
        snapshot = value
        rules = if (value.enabled) value.rules.rules.filter(UserAdTextRule::enabled) else emptyList()
        reset()
    }

    fun inspect(
        positionMs: Long, sampledAtMs: Long, blocks: List<List<AdCopyDetector.PositionedLine>>,
        onTerms: ((String, Set<Int>) -> Unit)? = null,
    ): List<UserAdTextRuleMatch> {
        if (rules.isEmpty() || positionMs < 0 || sampledAtMs < 0) return emptyList()
        val previous = lastPositionMs
        val previousSample = lastSampledAtMs
        // The same decoded position/timestamp cannot confirm a second frame.
        if (previous == positionMs || previousSample == sampledAtMs) {
            reset()
            lastPositionMs = positionMs
            lastSampledAtMs = sampledAtMs
            return emptyList()
        }
        if (previous != null && previousSample != null &&
            (positionMs < previous || sampledAtMs < previousSample ||
                sampledAtMs - previousSample > MAX_SAMPLE_GAP_MS || positionMs - previous > MAX_SAMPLE_GAP_MS)
        ) reset()
        lastPositionMs = positionMs
        lastSampledAtMs = sampledAtMs
        if (blocks.size > MAX_BLOCKS || blocks.any { block ->
                block.size > MAX_LINES_PER_BLOCK || block.any { it.text.length > MAX_LINE_CHARS }
            }
        ) {
            reset()
            return emptyList()
        }
        val center = if (rules.any { it.scope == UserAdTextScope.CENTER }) blocks.mapNotNull { block ->
            prepare(block, center = true)
        } else emptyList()
        val anywhere = if (rules.any { it.scope == UserAdTextScope.ANY }) blocks.mapNotNull { prepare(it, center = false) }
            else emptyList()
        val next = hashMapOf<String, Streak>()
        val results = mutableListOf<UserAdTextRuleMatch>()
        for (rule in rules) {
            val candidates = if (rule.scope == UserAdTextScope.CENTER) center else anywhere
            val majority = rule.mode == UserAdTextMatchMode.MAJORITY
            val eligible = candidates.filterNot { excluded(rule, if (majority) it.lines else it.exclusionLines) }
            val allHits = termHits(rule, eligible.flatMap(Block::lines))
            if (allHits.isNotEmpty()) onTerms?.invoke(rule.id, allHits)
            val matchingRegions = if (majority) {
                // The brand, domain and slogan can occupy different OCR blocks of the same frame.
                if (candidates.size != eligible.size || !meetsThreshold(rule, allHits.size)) continue
                setOf(4)
            } else eligible.asSequence().filter { meetsThreshold(rule, termHits(rule, it.lines).size) }
                .map(Block::region).toSet()
            val previousStreak = streaks[rule.id]?.takeIf { it.region in matchingRegions }
            val region = previousStreak?.region ?: matchingRegions.firstOrNull { it == 4 }
                ?: matchingRegions.minOrNull() ?: continue
            val count = (previousStreak?.count ?: 0) + 1
            val startMs = previousStreak?.startMs ?: positionMs
            next[rule.id] = Streak(region, count, startMs)
            if (count >= rule.minConsecutiveFrames) {
                results += UserAdTextRuleMatch(
                    rule.id, region, positionMs, count, snapshot.version, allHits, startMs,
                    allHits.mapNotNullTo(linkedSetOf()) { rule.terms.getOrNull(it) },
                    rule.adDurationSeconds,
                )
            }
        }
        streaks = next
        return results
    }

    fun reset() {
        streaks = emptyMap()
        lastPositionMs = null
        lastSampledAtMs = null
    }

    private fun prepare(lines: List<AdCopyDetector.PositionedLine>, center: Boolean): Block? {
        val valid = lines.filter { it.centerX in 0f..1f && it.centerY in 0f..1f }
        val eligible = if (center) valid.filter { it.centerX in 0.30f..0.70f && it.centerY in 0.28f..0.72f } else valid
        if (eligible.isEmpty()) return null
        val x = eligible.map { it.centerX }.average()
        val y = eligible.map { it.centerY }.average()
        val column = when { x < 0.30 -> 0; x > 0.70 -> 2; else -> 1 }
        val row = when { y < 0.28 -> 0; y > 0.72 -> 2; else -> 1 }
        val exclusions = valid.map { UserAdTextRuleParser.normalize(it.text) }
        val terms = if (eligible === valid) exclusions else eligible.map { UserAdTextRuleParser.normalize(it.text) }
        return Block(terms, exclusions, if (center) 4 else row * 3 + column)
    }

    companion object {
        const val MAX_SAMPLE_GAP_MS = 3_000L
        private const val MAX_BLOCKS = 64
        private const val MAX_LINES_PER_BLOCK = 16
        private const val MAX_LINE_CHARS = 256
        const val MAX_TEST_CHARS = 256

        fun test(rule: UserAdTextRule, text: String, central: Boolean): UserAdTextTestResult = when {
            !rule.enabled -> UserAdTextTestResult.DISABLED
            rule.scope == UserAdTextScope.CENTER && !central -> UserAdTextTestResult.OUTSIDE_SCOPE
            else -> text.take(MAX_TEST_CHARS).lineSequence().map(UserAdTextRuleParser::normalize).toList()
                .let { matches(rule, it, it) }
        }

        private fun matches(rule: UserAdTextRule, lines: List<String>, exclusions: List<String>): UserAdTextTestResult {
            if (excluded(rule, exclusions)) return UserAdTextTestResult.EXCLUDED
            return if (meetsThreshold(rule, termHits(rule, lines).size)) UserAdTextTestResult.MATCH else UserAdTextTestResult.NO_MATCH
        }

        private fun excluded(rule: UserAdTextRule, lines: List<String>) =
            rule.exclude.any { word -> lines.any { word in it } }

        private fun termHits(rule: UserAdTextRule, lines: List<String>): Set<Int> =
            rule.terms.indices.filterTo(linkedSetOf()) { index -> lines.any { rule.terms[index] in it } }

        private fun meetsThreshold(rule: UserAdTextRule, hits: Int) = when (rule.mode) {
            UserAdTextMatchMode.ANY -> hits > 0
            UserAdTextMatchMode.ALL -> hits == rule.terms.size
            UserAdTextMatchMode.MAJORITY -> hits * 2 >= rule.terms.size
        }
    }
}
