package io.legado.features.adskip

import java.net.URI
import java.security.MessageDigest
import java.time.Instant

/** The segment boundaries supplied by the actual HLS media playlist used for playback. */
data class HlsAdSegment(
    val startMs: Long,
    val endMs: Long,
    val uri: String,
    val openingResource: String? = null,
)

data class HlsOpeningSplice(val segment: AdSegment, val cacheKey: String)

data class HlsAdBreaks(
    val confirmed: List<AdSegment> = emptyList(),
    val suspected: List<AdSegment> = emptyList(),
    val openingSplice: HlsOpeningSplice? = null,
)

object HlsAdDetector {
    private data class Cue(val startMs: Long, val durationMs: Long?)

    private val attribute = Regex("(?:^|,)\\s*([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))")
    private val adPath = Regex(
        "(?:^|[/._-])(?:ad|ads|advert|advertisement|guanggao|tuiguang|sponsor|gg|promo|promotion|duanzi)(?:[/._-]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val hashedAdPath = Regex("(?:^|[/._-])ad[a-f0-9]{4,}(?:[/._-]|$)", RegexOption.IGNORE_CASE)
    private val adHosts = setOf(
        "g.doubleclick.net", "googleads.g.doubleclick.net", "ad.doubleclick.net",
        "pagead2.googlesyndication.com", "publishermedia.net",
    )
    private val adClasses = setOf(
        "ad", "ads", "advertisement", "com.apple.hls.ad", "com.apple.hls.interstitial",
    )

    fun detect(tags: List<String>, segments: List<HlsAdSegment>, programStartMs: Long?): HlsAdBreaks {
        val duration = segments.lastOrNull()?.endMs ?: return HlsAdBreaks()
        val hasCueTags = tags.count { it.startsWith("#EXTINF:") } == segments.size
        val ranges = linkedMapOf<String, Map<String, String>>()
        val confirmed = mutableListOf<AdSegment>()
        val suspected = mutableListOf<AdSegment>()
        val discontinuities = mutableSetOf<Long>()
        var segmentIndex = 0
        var cue: Cue? = null
        for (tag in tags) {
            val position = segments.getOrNull(segmentIndex)?.startMs ?: duration
            when {
                tag.startsWith("#EXTINF:") -> segmentIndex++
                tag == "#EXT-X-DISCONTINUITY" -> discontinuities += position
                tag.startsWith("#EXT-X-DATERANGE:") && programStartMs != null -> {
                    val fields = attributes(tag.substringAfter(':'))
                    fields["ID"]?.takeIf(String::isNotBlank)?.let { id -> ranges[id] = ranges[id].orEmpty() + fields }
                }
                hasCueTags && (tag == "#EXT-X-CUE-OUT" || tag.startsWith("#EXT-X-CUE-OUT:")) -> {
                    cue?.let { addUnpairedCue(it, duration, suspected) }
                    val value = tag.substringAfter(':', "")
                    cue = Cue(position, seconds(attributes(value)["DURATION"] ?: value))
                }
                hasCueTags && tag == "#EXT-X-CUE-IN" -> {
                    cue?.let { marker ->
                        val declaredEnd = marker.durationMs?.let { end ->
                            boundedEnd(marker.startMs, end, duration).takeIf { it != Long.MAX_VALUE } ?: duration
                        }
                        val range = interval(marker.startMs, position, duration)
                        if (range != null) {
                            if (declaredEnd == null || kotlin.math.abs(declaredEnd - position) <= 2_000) confirmed += range
                            else interval(marker.startMs, minOf(declaredEnd, position), duration)?.let(suspected::add)
                        }
                    }
                    cue = null
                }
            }
        }
        cue?.let { addUnpairedCue(it, duration, suspected) }

        if (programStartMs != null) {
            for (fields in ranges.values) {
                if ("SCTE35-OUT" !in fields && fields["CLASS"]?.lowercase() !in adClasses) continue
                val start = date(fields["START-DATE"])?.minus(programStartMs) ?: continue
                val length = seconds(fields["X-RESUME-OFFSET"]) ?: seconds(fields["DURATION"])
                val end = date(fields["END-DATE"])?.minus(programStartMs)
                    ?: length?.let { boundedEnd(start, it, duration) }
                if (end != null) interval(start, end, duration)?.let(confirmed::add)
                else seconds(fields["PLANNED-DURATION"])?.let {
                    interval(start, boundedEnd(start, it, duration), duration)?.let(suspected::add)
                }
            }
        }

        val keywordRanges = segments.asSequence().filter { segment ->
            val path = segmentPath(segment.uri)
            val authorityAndPath = segment.uri.substringBefore('?').substringBefore('#').substringAfter("://", "")
            adPath.containsMatchIn(path) || hashedAdPath.containsMatchIn(path) ||
                authorityAndPath.substringBefore('/').lowercase() in adHosts
        }.mapNotNull { interval(it.startMs, it.endMs, duration) }.toList()

        val hashedAdBlocks = segments.groupBy { segmentPath(it.uri).substringBeforeLast('/') }
            .filterKeys(hashedAdPath::containsMatchIn).values
            .mapNotNull { block ->
                val start = block.first().startMs
                val end = block.last().endMs
                val range = interval(start, end, duration)?.takeIf {
                    block.zipWithNext().all { (first, next) -> first.endMs == next.startMs } &&
                        end - start in 3_000..180_000
                } ?: return@mapNotNull null
                val startMarked = start == 0L || start in discontinuities
                val endMarked = end in discontinuities
                when {
                    startMarked && endMarked -> range to true
                    startMarked || endMarked -> range to false
                    else -> null
                }
            }
        confirmed += hashedAdBlocks.filter { it.second }.map { it.first }
        suspected += hashedAdBlocks.filterNot { it.second }.map { it.first }
        val verified = mergeAdSegments(confirmed)
        val candidates = mergeAdSegments(suspected + keywordRanges).filter { candidate ->
            (candidate.startMs > 0 || candidate.endMs < duration) &&
                verified.none { it.startMs < candidate.endMs && candidate.startMs < it.endMs }
        }
        val openingSplice = openingSplice(segments, discontinuities.minOrNull())
        return HlsAdBreaks(verified, candidates, openingSplice)
    }

    /** A splice gives a precise endpoint. Its prefix still needs independent ad evidence. */
    private fun openingSplice(segments: List<HlsAdSegment>, end: Long?): HlsOpeningSplice? {
        if (end == null || end !in 5_000L..ContentAdDetector.MAX_AD_MS) return null
        val opening = segments.takeWhile { it.startMs < end }
        if (opening.size < 2 || opening.first().startMs != 0L || opening.last().endMs != end ||
            !opening.zipWithNext().all { (first, next) -> first.endMs == next.startMs }) return null
        val urls = opening.map { it.openingResource ?: return null }
        if (urls.toSet().size != urls.size) return null
        val directory = resourceDirectory(urls.first()) ?: return null
        if (urls.any { resourceDirectory(it) != directory }) return null
        val next = segments.getOrNull(opening.size)?.takeIf { it.startMs == end } ?: return null
        val contentDirectory = next.openingResource?.let(::resourceDirectory) ?: return null
        if (contentDirectory == directory) return null
        val prefix = opening.zip(urls).joinToString("\n") { (segment, url) ->
            "${segment.endMs - segment.startMs}:$url"
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(prefix.toByteArray())
        val key = digest.joinToString("") { "%02x".format(it) }
        return HlsOpeningSplice(AdSegment(0L, end), "hls-opening:$key")
    }

    private fun resourceDirectory(address: String): String? {
        val uri = runCatching { URI(address) }.getOrNull() ?: return null
        val path = uri.rawPath?.substringBeforeLast('/') ?: return null
        if (uri.scheme !in setOf("http", "https") || uri.host == null || path.isEmpty()) return null
        return "${uri.scheme}://${uri.rawAuthority}$path"
    }

    private fun addUnpairedCue(cue: Cue, duration: Long, suspected: MutableList<AdSegment>) {
        val length = cue.durationMs ?: return
        interval(cue.startMs, boundedEnd(cue.startMs, length, duration), duration)?.let(suspected::add)
    }

    private fun interval(start: Long, end: Long, duration: Long): AdSegment? {
        val first = start.coerceAtLeast(0)
        val boundedEnd = minOf(end, duration)
        return if (boundedEnd > first && !(first == 0L && boundedEnd >= duration)) {
            AdSegment(first, boundedEnd)
        } else null
    }

    private fun boundedEnd(start: Long, length: Long, duration: Long): Long =
        if (start <= duration && start >= -duration && length <= duration - start) start + length
        else Long.MAX_VALUE

    private fun segmentPath(uri: String): String {
        val location = uri.substringBefore('?').substringBefore('#')
        val authorityAndPath = location.substringAfter("://", "")
        return if (authorityAndPath.isEmpty()) location else authorityAndPath.substringAfter('/', "")
    }

    private fun attributes(value: String): Map<String, String> = attribute.findAll(value).associate {
        it.groupValues[1] to (it.groups[2]?.value ?: it.groupValues[3].trim())
    }

    private fun seconds(value: String?): Long? = value?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE / 1000.0 }
        ?.let { (it * 1_000).toLong() }

    private fun date(value: String?): Long? = value?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
}
