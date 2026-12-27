package io.legado.features.adskip

/** 角标与主体分开判定，固定角标不进入文案、签名或主体倒计时。 */
class AdFrameTextDetector(private val params: AdDetectionParams) {
    private val copyDetector = AdCopyDetector()
    private val countdown = AdCountdownDetector(params)
    private val corners = List(4) { AdCountdownDetector(params, corner = true) }
    private var lastHitAt = 0L
    private val cornerBadges = List(4) { LinkedHashMap<String, AdCopyDetector.PositionedLine>() }

    private fun isBadge(line: AdCopyDetector.PositionedLine, corner: Int): Boolean {
        val badges = cornerBadges[corner]
        val key = line.text.filterNot(Char::isWhitespace).lowercase()
        if (copyDetector.isCornerBadge(line)) {
            badges[key] = line
            if (badges.size > 8) badges.remove(badges.keys.first())
            return true
        }
        // 识别框在边界附近抖动时沿用角标判定，画面中央的同名广告不受影响。
        val badge = badges[key] ?: return false
        return kotlin.math.abs(badge.centerX - line.centerX) <= 0.06f &&
            kotlin.math.abs(badge.centerY - line.centerY) <= 0.06f && line.width <= 0.56f && line.height <= 0.34f
    }

    // 片头文案广告：确认后区间随时间延长，让用户随时能点到跳过按钮。
    private var copyHits = 0
    private var missedOpeningSample = false
    private var lastCopyFrameKeys = emptySet<String>()
    private var copyFirstAt = 0L
    private var copyLastAt = 0L
    private var copyStart = 0L
    private var copyActive = false
    private var previousCopy: Pair<AdSegment, Set<String>>? = null
    // 整个广告会话内累积的内容签名（域名 + 业务词）。记录超集，下游帧数少时也能命中。
    private val copyKeys = linkedSetOf<String>()

    fun hasCandidate(): Boolean = copyHits > 0 || countdown.hasCandidate || corners.any { it.hasCandidate }

    fun sampleDelayMs(positionMs: Long): Long {
        val delay = if (hasCandidate()) params.candidateSampleMs else params.idleSampleMs
        return if (positionMs < OPENING_FAST_WINDOW_MS) minOf(delay, params.openingSampleMs) else delay
    }

    fun inspect(
        positionMs: Long, durationMs: Long, sampledAt: Long,
        blocks: List<List<AdCopyDetector.PositionedLine>>,
        onCopyAd: ((AdSegment, Set<String>) -> Unit)? = null,
        onCopyAdEnd: ((Long) -> Unit)? = null,
        onCopyAdCancel: (() -> Unit)? = null,
        isKnownOpening: ((Long, Set<String>) -> Boolean)? = null,
    ): AdSegment? {
        val body = mutableListOf<AdCopyDetector.PositionedLine>()
        val labels = List(5) { mutableListOf<String>() }
        for (block in blocks) {
            var previous: String? = null
            var lastRegion = -1
            for (line in block) {
                val quadrant = (if (line.centerY < 0.5f) 0 else 2) + (if (line.centerX < 0.5f) 0 else 1)
                val region = if (isBadge(line, quadrant)) quadrant else 4
                if (region == 4) body += line
                labels[region] += line.text
                if (lastRegion == region) labels[region] += "$previous ${line.text}"
                previous = line.text
                lastRegion = region
            }
        }
        if (onCopyAd != null) {
            inspectCopy(positionMs, sampledAt, body, onCopyAd, onCopyAdEnd, onCopyAdCancel, isKnownOpening)
        }
        val main = countdown.inspect(positionMs, durationMs, labels.last())
        val corner = corners.mapIndexedNotNull { index, detector ->
            detector.inspect(positionMs, durationMs, labels[index])
        }.distinct().singleOrNull()
        return main ?: corner
    }

    /**
     * 文案广告需要连续命中才确认，避免单帧 OCR 抖动/正片台词误杀。
     * 命中期间区间右端跟着播放位置延长（留 3s 尾巴），用户随时能点到跳过；
     * 文案消失超过 1.5s 后封口，等待下一次机会。
     */
    private fun inspectCopy(
        positionMs: Long, sampledAt: Long, copyLines: List<AdCopyDetector.PositionedLine>,
        onCopyAd: (AdSegment, Set<String>) -> Unit, onCopyAdEnd: ((Long) -> Unit)?,
        onCopyAdCancel: (() -> Unit)?, isKnownOpening: ((Long, Set<String>) -> Boolean)?,
    ) {
        val match = copyDetector.inspectFrame(copyLines, params.copyMinScore, params.copyRequireStrong)
        if (match == null) {
            if (!copyActive && copyHits > 0) {
                // 已确认过的片头允许漏读一帧。两侧仍须各自具备相同广告的强证据。
                if (!missedOpeningSample && positionMs > copyLastAt &&
                    isKnownOpening?.invoke(positionMs, lastCopyFrameKeys) == true) {
                    missedOpeningSample = true
                } else {
                    copyHits = 0
                    missedOpeningSample = false
                }
            }
            if (copyActive && positionMs - copyLastAt >= COPY_END_GRACE_MS) {
                copyActive = false
                copyHits = 0
                previousCopy = AdSegment(copyStart, copyLastAt + 1L) to copyKeys.toSet()
                onCopyAdEnd?.invoke(copyLastAt)
            }
            return
        }
        if (copyActive && positionMs - copyFirstAt > WATERMARK_PERSIST_MS) {
            copyActive = false
            copyHits = 0
            copyKeys.clear()
            previousCopy = null
            onCopyAdCancel?.invoke()
            return
        }
        if (!copyActive) {
            if (missedOpeningSample && isKnownOpening?.invoke(positionMs, lastCopyFrameKeys intersect match.keys) != true) {
                copyHits = 0
            }
            if (copyHits == 0 || sampledAt - lastHitAt > params.candidateSampleMs + 1_500L || positionMs < copyLastAt) {
                copyHits = 1
                copyFirstAt = positionMs
                copyKeys.clear()
            } else if (positionMs - copyLastAt >= params.copyConfirmGapMs) {
                copyHits++
            } else return
            missedOpeningSample = false
            lastHitAt = sampledAt
            lastCopyFrameKeys = match.keys
            copyKeys += match.keys
            copyLastAt = positionMs
            if (copyHits < params.copyConfirmFrames) return
            copyActive = true
            val previous = previousCopy?.takeIf { (ad, oldKeys) ->
                copyFirstAt >= ad.endMs && positionMs - ad.startMs < ContentAdDetector.MAX_AD_MS &&
                    copyKeys.any { it.startsWith("d:") && it in oldKeys } &&
                    copyKeys.any { it.startsWith("w:") && it in oldKeys }
            }
            previousCopy = null
            if (previous != null) copyKeys += previous.second
            copyStart = previous?.first?.startMs ?: if (copyFirstAt <= 10_000L) 0L else copyFirstAt
            onCopyAd(AdSegment(copyStart, positionMs + COPY_TAIL_MS), copyKeys.toSet())
            return
        }
        copyKeys += match.keys
        if (positionMs <= copyLastAt) return
        copyLastAt = positionMs
        onCopyAd(AdSegment(copyStart, positionMs + COPY_TAIL_MS), copyKeys.toSet())
    }

    private companion object {
        const val OPENING_FAST_WINDOW_MS = 30_000L
        const val COPY_TAIL_MS = 3_000L
        const val COPY_END_GRACE_MS = 1_500L
        // 远超广告最长时长：常驻角标若漏过位置过滤，不会把整段正片圈成广告。
        const val WATERMARK_PERSIST_MS = 60_000L
    }
}
