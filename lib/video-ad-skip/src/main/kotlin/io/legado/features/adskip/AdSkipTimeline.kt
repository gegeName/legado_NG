package io.legado.features.adskip

data class AdSegment(val startMs: Long, val endMs: Long) {
    init { require(startMs in 0..<endMs) }
}

fun mergeAdSegments(segments: List<AdSegment>): List<AdSegment> {
    val merged = mutableListOf<AdSegment>()
    for (segment in segments.sortedBy(AdSegment::startMs)) {
        val previous = merged.lastOrNull()
        if (previous != null && segment.startMs <= previous.endMs) {
            merged[merged.lastIndex] = AdSegment(previous.startMs, maxOf(previous.endMs, segment.endMs))
        } else merged += segment
    }
    return merged
}

class AdSkipTimeline(segments: List<AdSegment> = emptyList()) {
    companion object {
        /**
         * 同一段广告在不同检测轮次里起点可能有 1~2 秒抖动（OCR 首帧、音频首帧不一致）。
         * 允许这么大的邻接近似，避免把"延长后的同一段广告"当成新广告再跳一次。
         */
        private const val ADJOIN_TOLERANCE_MS = 2_000L
        private const val MAX_CONSUMED = 32
    }

    private var segments = mergeAdSegments(segments)

    /**
     * 已经兑现过跳转的广告区间。
     *
     * 必须按"区间重叠"记账，不能按 [AdSegment] 的值相等记账：检测会不断把同一段广告的
     * 终点修正得更长，replace() 合并后生成的是值不同的新段，旧的已跳过标记会被丢弃，
     * 于是同一段广告在 20s / 50s / 84s 被反复跳转。区间记账不受段重建影响。
     */
    private val consumed = mutableListOf<AdSegment>()

    /**
     * 用检测到的广告段替换时间线。刻意不清空 [consumed]：段被合并或延长后仍属于
     * 同一次广告跳过，不能重新获得一次跳转机会。
     */
    fun replace(newSegments: List<AdSegment>) {
        segments = mergeAdSegments(newSegments)
    }

    /** 该段是否已被跳过（含相邻抖动）。供直接跳转路径判断是否重复处理同一广告。 */
    fun isConsumed(segment: AdSegment): Boolean = consumed.any { done ->
        done.startMs - ADJOIN_TOLERANCE_MS < segment.endMs &&
            segment.startMs < done.endMs + ADJOIN_TOLERANCE_MS
    }

    /** 只查看覆盖该位置且尚未跳过的段，不消费；用于比较多个跳过来源的终点优先级。 */
    fun peekSegmentAt(positionMs: Long): AdSegment? = segments.firstOrNull {
        positionMs >= it.startMs && positionMs < it.endMs && !isConsumed(it)
    }

    /** 真正兑现跳过时消费该段，避免同一段被后续 tick 再跳一次。 */
    fun consumeAt(positionMs: Long): AdSegment? = segmentAt(positionMs)

    fun segmentAt(positionMs: Long): AdSegment? = peekSegmentAt(positionMs)?.also(::consume)

    /**
     * 把 [startMs, endMs) 整段记为已跳过。之后任何与之重叠（或紧邻）的段都不会
     * 再触发自动跳转，即使检测随后把终点修正得更远。
     */
    fun consume(startMs: Long, endMs: Long) {
        if (endMs <= startMs) return
        consumed += AdSegment(startMs, endMs)
        val merged = mergeAdSegments(consumed)
        if (merged.size != consumed.size) {
            consumed.clear()
            consumed += merged
        }
        while (consumed.size > MAX_CONSUMED) consumed.removeAt(0)
    }

    fun consume(segment: AdSegment) = consume(segment.startMs, segment.endMs)

    fun reset() = consumed.clear()
}
