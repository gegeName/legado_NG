package io.legado.features.adskip

import kotlin.math.abs

/** 片头时长以片头为基准，不能把迟到的识别时间再加到结尾。 */
class CopyAdLocator(
    startMs: Long, nowMs: Long, private val durationHintMs: Long?,
    private val shared: AdSharedAdCache.LengthMatch? = null,
) {
    val startMs = shared?.anchor(startMs) ?: startMs
    private val hint = shared?.takeIf { it.canVerify }
    private val latestEnd = this.startMs + minOf(ContentAdDetector.MAX_AD_MS, hint?.let { it.latestMs + 2_000L } ?: Long.MAX_VALUE)
    private val initialDeadline = nowMs + 12_000L
    private var deadline = initialDeadline
    var revision = 0
        private set
    private var retryAt = 0L
    private var coveredUntil = this.startMs
    private var failures = 0
    @Volatile private var readings: Map<Long, Boolean> = emptyMap()

    fun observe(samples: Map<Long, Boolean>) {
        readings = (readings + samples).toSortedMap()
        if (samples.any { it.value }) deadline = minOf(initialDeadline + ContentAdDetector.MAX_AD_MS, deadline + 5_000L)
        revision++
    }

    /** 自动跳过和点击跳过共用同一组片头证据，预扫发现广告仍在继续时否决旧终点。 */
    fun reusableEnd(lastTextMs: Long): Long? {
        val hit = hint ?: return null
        if (startMs != 0L || !hit.reusableOpening) return null
        return hit.durationMs.takeIf { end -> lastTextMs < end &&
            readings.none { (time, visible) -> visible && time >= end } }
    }

    fun reusableOpeningAt(positionMs: Long, durationMs: Long, lastTextMs: Long): AdSegment? {
        val end = reusableEnd(lastTextMs) ?: return null
        if (end !in 5_000L..durationMs || positionMs < 0 || end <= positionMs) return null
        return AdSegment(0L, end)
    }

    fun locate(
        pictures: List<ContentAdDetector.Picture>, audio: Map<Long, Int>, lastTextMs: Long,
        disappearedMs: Long?, automatic: Boolean, ruleConfirmed: Boolean = false,
    ): Long? = locateEvidence(pictures, audio, lastTextMs, disappearedMs, automatic, ruleConfirmed)?.positionMs

    data class LocatedEnd(val positionMs: Long, val audioVerified: Boolean)

    fun locateEvidence(
        pictures: List<ContentAdDetector.Picture>, audio: Map<Long, Int>, lastTextMs: Long,
        disappearedMs: Long?, automatic: Boolean, ruleConfirmed: Boolean = false,
    ): LocatedEnd? {
        val snapshot = readings
        val last = maxOf(lastTextMs, snapshot.entries.lastOrNull { it.value }?.key ?: startMs)
        val clear = snapshot.entries.filter { !it.value && it.key > last }.map { it.key }
        if (hint != null && hint.tail.isNotEmpty()) {
            val tailEnd = ContentAdDetector.match(listOf(hint.tail), audio).map { it.endMs }
                .singleOrNull { it > last && abs(it - startMs - hint.durationMs) <= 3_000L }
            if (tailEnd != null && tailEnd <= latestEnd) return LocatedEnd(tailEnd, audioVerified = true)
        }
        if (automatic && !ruleConfirmed && (hint == null || !hint.domainMatched || hint.strongKeyMatches < 2)) return null
        val expected = hint?.takeIf { it.unambiguous }?.let { startMs + it.durationMs }
        val observed = clear.size >= 2 && clear[1] - clear[0] <= 2_500L
        // 预扫尚未看到文案连续消失时，用户点击也不能把广告内部黑帧当作结尾。
        if (!observed && (automatic || disappearedMs == null || last > disappearedMs)) return null
        if (ruleConfirmed && (!observed || clear.size < 2)) return null
        val frames = pictures.distinctBy { it.positionMs / 240 }.sortedBy { it.positionMs }
        val cut = if (observed && last > startMs && clear.first() - last <= 1_500L) {
            cutAtTextExit(frames, last, clear.first())
        } else null
        val match = cut ?: ContentAdDetector.findAdEnd(startMs, frames, audio, last, last, expected)
            ?: return null
        // 点击只改变交互方式，不允许绕过时长上限，或在正文中寻找更晚的转场。
        if (match > latestEnd || match <= last) return null
        if (hint != null && (match < startMs + hint.earliestMs - 2_000L ||
                !hint.unambiguous && last < startMs + hint.earliestMs - 3_000L)) return null
        if (observed && match > clear.first() + 2_000L) return null
        return LocatedEnd(match, audioVerified = false)
    }

    /** 只在相邻的末次文案和首次无文案之间找切点，后续至少两帧不能回到原画面。 */
    private fun cutAtTextExit(frames: List<ContentAdDetector.Picture>, last: Long, clear: Long): Long? {
        fun contrast(a: ContentAdDetector.Picture, b: ContentAdDetector.Picture) =
            maxOf((a.signature xor b.signature).countOneBits(), abs(a.brightness - b.brightness) / 2)
        for (i in 1 until frames.size - 2) {
            val previous = frames[i - 1]
            val next = frames[i]
            if (next.positionMs <= last || next.positionMs > clear || previous.black || next.black) continue
            if (next.positionMs - startMs !in 5_000L..ContentAdDetector.MAX_AD_MS) continue
            if ((i..i + 2).any { frames[it].positionMs - frames[it - 1].positionMs !in 1..650 }) continue
            if (contrast(previous, next) >= 18 && (i + 1..i + 2).all { contrast(previous, frames[it]) >= 14 }) {
                return next.positionMs
            }
        }
        return null
    }

    fun needsUpdate(match: AdSharedAdCache.LengthMatch?): Boolean =
        match != shared && (hint != null || match?.canVerify == true)

    fun allowsTimelineJump(segment: AdSegment): Boolean =
        segment.startMs >= latestEnd || segment.endMs <= latestEnd

    fun expired(nowMs: Long) = nowMs >= deadline
    fun canStillSkip(positionMs: Long) = positionMs >= startMs && positionMs + 1_500L < latestEnd

    fun nextWindow(nowMs: Long, positionMs: Long, bufferedMs: Long, durationMs: Long): AdSegment? {
        val remaining = deadline - nowMs
        if (remaining < 2_000L || nowMs < retryAt || failures >= 2) return null
        val expected = shared?.takeIf { it.canVerify && coveredUntil == startMs }
        val focus = if (expected != null) {
            maxOf(expected.latestMs - 9_000L, expected.earliestMs - 7_000L) + startMs
        } else startMs
        val start = maxOf(startMs, focus, positionMs - 2_000L, coveredUntil - 2_000L)
        val limit = minOf(latestEnd + 2_000L, bufferedMs, durationMs)
        val window = minOf(12_000L, (remaining - 1_000L) * 3)
        val hint = (expected?.latestMs ?: durationHintMs)?.let { startMs + it + 4_000L }
        val end = minOf(limit, start + window, hint?.takeIf { it >= start + 6_000L } ?: limit)
        if (end - start < 3_000L || end <= coveredUntil) return null
        return AdSegment(start, end)
    }

    fun scanned(window: AdSegment) {
        coveredUntil = maxOf(coveredUntil, window.endMs)
        // 首次识别较长广告需连续扫描多段。只有实际扫到仍在播放的广告才延长等待。
        if (readings.any { (time, visible) -> visible && time >= coveredUntil - 2_000L }) {
            deadline = minOf(initialDeadline + ContentAdDetector.MAX_AD_MS, deadline + 5_000L)
        }
    }

    fun failed(nowMs: Long) {
        failures++
        retryAt = nowMs + 3_000L
    }

    fun confirmedTarget(nowMs: Long, positionMs: Long, visualEnd: Long?, lastTextMs: Long): Long? =
        visualEnd?.takeIf {
            !expired(nowMs) && positionMs >= startMs && it > positionMs &&
                it > lastTextMs && it in (startMs + 5_000L)..latestEnd
        }
}
