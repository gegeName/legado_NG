package io.legado.features.adskip

import kotlin.math.abs

/** Both the saved template and the scan describe media content on a fixed time grid. */
object ContentAdDetector {
    const val AUDIO_STEP_MS = 125L
    const val MAX_AD_MS = 45_000L
    private const val MIN_AD_MS = 5_000L
    private const val EDGE_MS = 500L
    private const val HINT_WINDOW_MS = 8_000L
    private const val NO_SOUND = 0
    private const val MISSING_AUDIO = -1
    private val allBands = 0..6

    data class Picture(val positionMs: Long, val black: Boolean, val signature: Long, val brightness: Int = 0)

    fun learn(segment: AdSegment, audio: Map<Long, Int>): List<Int>? {
        if (segment.endMs - segment.startMs !in MIN_AD_MS..MAX_AD_MS) return null
        val start = ((segment.startMs + EDGE_MS + AUDIO_STEP_MS - 1) / AUDIO_STEP_MS) * AUDIO_STEP_MS
        val end = segment.endMs - EDGE_MS
        val template = (start until end step AUDIO_STEP_MS).map { audio[it] ?: MISSING_AUDIO }
        if (!isValidTemplate(template)) return null
        if (template.filter { it > NO_SOUND }.distinct().size < 12) return null
        if (template.count { it == NO_SOUND } > template.size / 5) return null
        if (template.take(8).count { it > NO_SOUND } < 6 || template.takeLast(8).count { it > NO_SOUND } < 6) return null
        return template
    }

    fun isValidTemplate(sample: List<Int>): Boolean =
        sample.size in 32..(MAX_AD_MS / AUDIO_STEP_MS).toInt() &&
            sample.first() != MISSING_AUDIO && sample.last() != MISSING_AUDIO &&
            sample.all { it in MISSING_AUDIO..0x0fffffff } &&
            sample.count { it == MISSING_AUDIO } <= sample.size / 32 &&
            sample.take(8).count { it == MISSING_AUDIO } <= 1 &&
            sample.takeLast(8).count { it == MISSING_AUDIO } <= 1

    fun match(
        templates: List<List<Int>>, audio: Map<Long, Int>, mergeMatches: Boolean = true,
    ): List<AdSegment> {
        if (audio.isEmpty()) return emptyList()
        val matches = mutableListOf<AdSegment>()
        val starts = audio.keys.sorted()
        for (sample in templates) {
            if (!isValidTemplate(sample)) continue
            var nextStart = 0L
            for (start in starts) {
                val last = start + (sample.size - 1) * AUDIO_STEP_MS
                if (last > starts.last()) break
                if (start < nextStart || !agrees(sample.first(), audio.getValue(start)) || last !in audio) continue
                // Reject partial matches, including windows that have not reached the far boundary yet.
                if (!matchesPart(sample, audio, start, 0, 8) ||
                    !matchesPart(sample, audio, start, sample.size - 8, sample.size)) continue
                if (!matchesPart(sample, audio, start, 0, sample.size)) continue
                // learn() trims both edges. The last sample covers a full step, not just its start.
                val aligned = (start until start + AUDIO_STEP_MS step 25L).filter { offset ->
                    offset + (sample.size - 1) * AUDIO_STEP_MS in audio && matchesPart(sample, audio, offset, 0, sample.size)
                }.minByOrNull { offset ->
                    sample.indices.sumOf { index ->
                        val value = audio[offset + index * AUDIO_STEP_MS]
                        if (value == null || sample[index] < 0) 105 else distance(sample[index], value)
                    }
                } ?: start
                val range = AdSegment((aligned - EDGE_MS).coerceAtLeast(0), aligned + sample.size * AUDIO_STEP_MS + EDGE_MS)
                matches += range
                nextStart = range.endMs
            }
        }
        return if (mergeMatches) mergeAdSegments(matches) else matches.distinct()
    }

    fun learnTail(segment: AdSegment, audio: Map<Long, Int>): List<Int> =
        learn(AdSegment(maxOf(segment.startMs, segment.endMs - 6_000L), segment.endMs), audio).orEmpty()

    fun suggest(pictures: List<Picture>, audio: Map<Long, Int>): List<AdSegment> {
        val candidates = mutableListOf<AdSegment>()
        var boundary: Long? = null
        var cuts = 0
        for ((previous, next) in pictures.zipWithNext()) {
            if (next.positionMs - previous.positionMs !in 1..650) {
                boundary = null
                cuts = 0
                continue
            }
            if (!previous.black && !next.black && (previous.signature xor next.signature).countOneBits() >= 20) cuts++
            if (previous.black == next.black || !quietNear(next.positionMs, audio)) continue
            if (next.black) {
                val start = boundary ?: continue
                val length = previous.positionMs - start
                if (length in 6_000..MAX_AD_MS && cuts >= 3) candidates += AdSegment(start, previous.positionMs)
            } else {
                boundary = next.positionMs
                cuts = 0
            }
        }
        return candidates
    }

    /**
     * 已知广告起点时，从画面/音频轨迹里找广告真正的结束边界。
     *
     * 文案识别只能说明「这里是广告」，跳过必须落到广告结束处，否则只跳过文案那几秒，
     * 用户点跳过时仍停在广告后半段。片头广告没有起始黑场，不能复用 [suggest] 的双向边界，
     * 这里只找起点之后的「广告 → 正片」转场：广告片尾黑场（主判据），
     * 或静音结束后伴随明显场景切换（辅佐）。边界必须离起点 5~45 秒，避免抓到正片里的黑场。
     *
     * [hintMs] 是文案从画面消失的时间，只是**下界**，不是终点：文案消失后仍可能是一段
     * 没有切镜的视频广告。有 hint 时只接受严格晚于 hint 的视觉边界，并取窗口内最后一个
     * 可靠边界；找不到就返回 null，绝不再回退到 hint 之前的内部切镜。
     */
    fun findAdEnd(
        startMs: Long,
        pictures: List<Picture>,
        audio: Map<Long, Int>,
        hintMs: Long? = null,
        lastTextMs: Long = startMs,
        expectedEndMs: Long? = null,
    ): Long? {
        val candidates = findAdEndCandidates(startMs, pictures, audio)
        if (expectedEndMs != null) {
            val lower = maxOf(lastTextMs, hintMs ?: startMs, expectedEndMs - 3_000L)
            val cut = findDirectCut(startMs, pictures, lower, limitWindow = false)
            return (candidates + listOfNotNull(cut)).filter { it > lower && abs(it - expectedEndMs) <= 3_000L }
                .minByOrNull { abs(it - expectedEndMs) }
        }
        if (hintMs != null) {
            return candidates.lastOrNull { it > hintMs && it - hintMs <= HINT_WINDOW_MS }
                ?: findDirectCutAfterHint(startMs, pictures, hintMs)
        }
        return candidates.firstOrNull { it > lastTextMs }
            ?: findDirectCut(startMs, pictures, lastTextMs, limitWindow = false)
    }

    /**
     * 无黑场、无静音的「广告视频 → 正片」硬切：广告段签名持续变化，切点之后进入一段
     * 稳定的新画面。只取起点（或文案下界）之后、离下界不超过 [HINT_WINDOW_MS] 的第一个
     * 这种切换，避免把广告内部频繁切镜当成终点。
     */
    private fun findDirectCutAfterHint(startMs: Long, pictures: List<Picture>, hintMs: Long): Long? =
        findDirectCut(startMs, pictures, maxOf(startMs, hintMs), limitWindow = true)

    private fun findDirectCut(
        startMs: Long,
        pictures: List<Picture>,
        afterMs: Long,
        limitWindow: Boolean,
    ): Long? {
        val timeline = pictures.asSequence()
            .filter { it.positionMs >= startMs }
            .sortedBy { it.positionMs }.toList()
        // 切点后要看到至少 3 帧稳定画面，才能把「一次切换」和「广告内部抖动」区分开。
        for (i in 3..timeline.size - 4) {
            val prev = timeline[i - 1]
            val next = timeline[i]
            if (next.positionMs - prev.positionMs !in 1..650) continue
            if (prev.black || next.black) continue
            val diff = (prev.signature xor next.signature).countOneBits()
            if (diff < 28) continue
            val before = timeline.subList(i - 3, i)
            if (before.any { it.black } || before.zipWithNext().any { (a, b) ->
                    b.positionMs - a.positionMs !in 1..650 || (a.signature xor b.signature).countOneBits() < 8
                }) continue
            val after = timeline.subList(i + 1, i + 4)
            if (after.first().positionMs - next.positionMs !in 1..650 ||
                after.any { it.black || (it.signature xor next.signature).countOneBits() >= 12 }) continue
            if (after.zipWithNext().any { (a, b) -> b.positionMs - a.positionMs !in 1..650 }) continue
            // 后续画面彼此接近（稳定），且明显不同于切点前的广告画面。
            if (after.zipWithNext().any { (a, b) -> (a.signature xor b.signature).countOneBits() >= 12 }) continue
            if (after.any { (it.signature xor prev.signature).countOneBits() < 28 }) continue
            val end = next.positionMs
            if (end - startMs !in MIN_AD_MS..MAX_AD_MS) continue
            if (end <= afterMs || limitWindow && end - afterMs > HINT_WINDOW_MS) continue
            return end
        }
        return null
    }

    /**
     * 只有视觉/音频/缓存给出的 [strongEnd] 能作为跳转终点；[lowerBoundMs] 只是文案消失
     * 这类下界信号，只能用来否决早于它的视觉边界，绝不能被提升成终点。
     */
    fun reconcileEnd(
        strongEnd: Long?, lowerBoundMs: Long?, toleranceMs: Long = 1_000L,
    ): Long? {
        val strong = strongEnd ?: return null
        val lowerBound = lowerBoundMs ?: return strong
        return if (lowerBound <= strong + toleranceMs) strong else null
    }

    private fun findAdEndCandidates(startMs: Long, pictures: List<Picture>, audio: Map<Long, Int>): List<Long> {
        val timeline = pictures.asSequence().filter { it.positionMs >= startMs }
            .sortedBy { it.positionMs }.toList()
        if (timeline.size < 3) return emptyList()
        val found = mutableListOf<Long>()

        for (i in 1 until timeline.size) {
            val prev = timeline[i - 1]
            val next = timeline[i]
            if (next.positionMs - prev.positionMs !in 1..650) continue
            if (prev.black || !next.black) continue
            val blackFrom = next.positionMs
            val resumes = timeline.any {
                it.positionMs > blackFrom && !it.black && it.positionMs - blackFrom <= 3_000
            }
            val length = blackFrom - startMs
            if (resumes && length in MIN_AD_MS..MAX_AD_MS) found += blackFrom
        }

        for (i in 1 until timeline.size) {
            val prev = timeline[i - 1]
            val next = timeline[i]
            if (next.positionMs - prev.positionMs !in 1..650) continue
            if (prev.black || next.black) continue
            if ((prev.signature xor next.signature).countOneBits() < 20) continue
            if (!silentThenSound(next.positionMs, audio)) continue
            val end = next.positionMs
            if (end - startMs in MIN_AD_MS..MAX_AD_MS) found += end
        }

        for (i in 2 until timeline.size - 1) {
            val prev = timeline[i - 1]
            val next = timeline[i]
            if (next.positionMs - prev.positionMs !in 1..650) continue
            if (prev.black || next.black) continue
            if (prev.positionMs - timeline[i - 2].positionMs !in 1..650 || timeline[i - 2].black) continue
            val adSignature = timeline[i - 2].signature
            if ((adSignature xor prev.signature).countOneBits() >= 12) continue
            if ((prev.signature xor next.signature).countOneBits() < 20) continue
            val after = timeline.drop(i + 1).take(3)
            if (after.size < 3) continue
            if (after[0].positionMs - next.positionMs !in 1..650) continue
            if (after.zipWithNext().any { (a, b) -> b.positionMs - a.positionMs !in 1..650 }) continue
            if (after.any { it.black || (it.signature xor adSignature).countOneBits() < 20 }) continue
            if (after.zipWithNext().none { (a, b) -> (a.signature xor b.signature).countOneBits() >= 10 }) continue
            val end = next.positionMs
            if (end - startMs in MIN_AD_MS..MAX_AD_MS) found += end
        }
        return found.distinct().sorted()
    }

    private fun silentThenSound(positionMs: Long, audio: Map<Long, Int>): Boolean {
        val center = positionMs / AUDIO_STEP_MS * AUDIO_STEP_MS
        val beforeQuiet = (center - 4 until center).count { audio[it * AUDIO_STEP_MS] == NO_SOUND } >= 2
        val afterSound = (center until center + 4).count {
            val value = audio[it * AUDIO_STEP_MS]
            value != null && value != MISSING_AUDIO && value != NO_SOUND
        } >= 2
        return beforeQuiet && afterSound
    }

    private fun quietNear(positionMs: Long, audio: Map<Long, Int>): Boolean {
        val center = positionMs / AUDIO_STEP_MS * AUDIO_STEP_MS
        return (-2L..2L).count { audio[center + it * AUDIO_STEP_MS] == NO_SOUND } >= 2
    }

    internal fun matchesOpeningFingerprint(sample: List<Int>, audio: Map<Long, Int>, start: Long): Boolean =
        sample.indices.all { audio[start + it * AUDIO_STEP_MS]?.let { value -> value > 0 } == true } &&
            matchesPart(sample, audio, start, 0, sample.size)

    private fun matchesPart(sample: List<Int>, audio: Map<Long, Int>, start: Long, from: Int, to: Int): Boolean {
        var misses = 0
        val allowed = (to - from) / 8
        for (i in from until to) {
            val observed = audio[start + i * AUDIO_STEP_MS]
            val matches = observed != null && sample[i] != MISSING_AUDIO && agrees(sample[i], observed)
            if (!matches && ++misses > allowed) return false
        }
        return true
    }

    private fun agrees(expected: Int, actual: Int): Boolean {
        if (expected == NO_SOUND || actual == NO_SOUND) return expected == actual
        return distance(expected, actual) <= 9
    }

    private fun distance(expected: Int, actual: Int): Int =
        allBands.sumOf { band -> abs((expected shr (4 * band) and 15) - (actual shr (4 * band) and 15)) }
}
