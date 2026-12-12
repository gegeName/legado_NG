package io.legado.features.adskip

/**
 * 片头/贴片广告「文案」识别，不依赖倒计时读数。
 *
 * 补的是 AdCountdownDetector 的盲区：像博彩/棋牌推广这种画面只有固定广告话术
 * （「开元棋牌娱乐城 注册送彩金」「线上最刺激的PG游戏」「233864.COM」），
 * 没有「广告剩余 X 秒」，倒计时检测永远配对不上，要等音频指纹学完才能识别。
 *
 * 这里只判断「这一帧文字像不像广告」并给出证据，区间、连续帧确认和跳过时机
 * 交给调用方（VideoFrameAdScanner）结合播放位置决定，便于单独测试与调档。
 */
class AdCopyDetector {
    /**
     * @param keys stable, content-derived signatures for cross-source reuse: a `d:` domain and
     *   `w:` business words. Sorted/deduped so that the same ad on a different film produces the
     *   same keys regardless of OCR word order. Default keeps existing constructor callers valid.
     */
    data class Match(val score: Int, val label: String, val keys: Set<String> = emptySet())

    /** 一行带归一化位置（0..1）的 OCR 文本，坐标来自 ML Kit 的 boundingBox。 */
    data class PositionedLine(
        val text: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /**
     * 过滤画面四角的小块静止文字（台标、水印、站点角标 logo）。
     *
     * 正片里这类 logo 每帧都在，全文拼接后会和真正的广告文案一起命中，且天然满足
     * 「连续多帧确认」，导致把正常播放误判为广告并跳过。只有同时满足「靠边角」和
     * 「面积小」才过滤：片头广告的主体文案是大字，居中或占幅较大，不受影响。
     */
    fun filterCornerText(lines: Iterable<PositionedLine>): List<String> =
        lines.filterNot(::isCornerBadge).map { it.text }

    fun isCornerBadge(line: PositionedLine): Boolean {
        if (line.width <= 0f || line.height <= 0f) return false
        if (line.width > 0.50f || line.height > 0.30f) return false
        val nearSide = line.centerX <= 0.30f || line.centerX >= 0.70f
        val nearEdge = line.centerY <= 0.28f || line.centerY >= 0.72f
        return nearSide && nearEdge
    }

    // 博彩/推广业务词：正片字幕几乎不会出现，单条即为强证据。
    private val strong = Regex(
        "棋牌|娱乐城|博彩|彩票|百家乐|德州扑克|老虎机|真人娱乐|线上娱乐|网络娱乐|" +
            "PG游戏|PG电子|游戏城|注册送|送彩金|首充送|时时彩|六合彩|分分彩|" +
            "casino|poker|slots?|lottery|gambling|jackpot",
        RegexOption.IGNORE_CASE,
    )
    // 次级业务词：单独出现可能来自正片对白（如「代理」「下注」），只作加权。
    private val weak = Regex(
        "返水|返佣|代理|投注|下注|赔率|庄闲|龙虎斗|捕鱼|现金网|彩金|福利|红包|" +
            "bonus|odds|wager|betting",
        RegexOption.IGNORE_CASE,
    )
    // 网址：正片也可能带站标，只作加权，不能单独定性。
    private val url = Regex(
        "[a-z0-9][a-z0-9-]*(?:\\.[a-z0-9-]+)*\\.(?:com|cn|net|org|xyz|top|cc|io|me|tv|co)(?:\\b|$)",
        RegexOption.IGNORE_CASE,
    )
    // 下载/引流话术：只作加权。
    private val promo = Regex(
        "立即下载|点击下载|扫码|二维码|加微信|免费领|限时|优惠|礼包|客服|热线|" +
            "联系我们|注册|登录送|官方网站|点击进入|更多请|了解详情",
        RegexOption.IGNORE_CASE,
    )

    /** 实时识别与预扫共用。只让画面主体的推广文案参与评分和跨视频签名。 */
    fun inspectFrame(lines: Iterable<PositionedLine>, minScore: Int, requireStrong: Boolean = true): Match? {
        val central = lines.filter { line ->
            line.centerX in 0.30f..0.70f && line.centerY in 0.28f..0.72f &&
                line.width in 0.15f..1f && line.height in 0.04f..1f && !isCornerBadge(line)
        }
        inspectTitleCard(central, minScore)?.let { return it }
        val body = central.filter { line ->
            line.width >= 0.25f && line.height >= 0.07f &&
                (strong.containsMatchIn(line.text) || weak.containsMatchIn(line.text) ||
                    promo.containsMatchIn(line.text) || url.containsMatchIn(line.text))
        }
        val dominant = body.any { line ->
            val business = strong.containsMatchIn(line.text) || (!requireStrong && weak.containsMatchIn(line.text))
            business && (line.isHeadline() || body.any { other -> line.formsPanelWith(other) })
        }
        if (!dominant) return null
        return inspect(body.map { it.text }, minScore, requireStrong)
    }

    // 弧形标题的外框可能与下方网址重叠。用两行的中心对齐关系确认，避免依赖小字口号。
    private fun inspectTitleCard(lines: List<PositionedLine>, minScore: Int): Match? {
        val title = lines.firstOrNull {
            it.centerX in 0.38f..0.62f && it.width >= 0.40f && it.height >= 0.14f &&
                !url.containsMatchIn(it.text) && strong.containsMatchIn(it.text)
        } ?: return null
        val domain = lines.filter {
            it.centerY in 0.36f..0.66f && it.centerY - title.centerY in 0.08f..0.26f &&
                kotlin.math.abs(it.centerX - title.centerX) <= 0.10f && it.height < title.height
        }.map { it.text.trim().lowercase().replace('．', '.') }.filter(url::matches).distinct().singleOrNull()
            ?: return null
        val match = inspect(listOf(title.text, domain), minScore = 0) ?: return null
        if (match.keys.count { it.startsWith("w:") } < 2) return null
        // 两个不同强词与独立网址组成主体，额外的布局证据可通过保守档。
        return match.copy(score = match.score + 2).takeIf { it.score >= minScore }
    }

    // 单行须是居中大字。多行须在纵向展开，不能把横幅拆出的多个识别框累加。
    private fun PositionedLine.isHeadline() = width >= 0.50f && height >= 0.16f && centerY in 0.36f..0.64f

    private fun PositionedLine.formsPanelWith(other: PositionedLine): Boolean =
        kotlin.math.abs(centerY - other.centerY) >= 0.18f &&
            (bottom <= other.top || other.bottom <= top) &&
            maxOf(width, other.width) >= 0.45f && width * height + other.width * other.height >= 0.09f

    /**
     * @param minScore 命中阈值，由灵敏度档位给出。
     * @param requireStrong 是否必须包含一条 [strong] 业务词（保守/标准档为真）。
     */
    fun inspect(lines: Iterable<String>, minScore: Int, requireStrong: Boolean = true): Match? {
        val text = lines.joinToString(" ")
        val strongHits = strong.findAll(text).take(3).map { it.value }.toList()
        val weakCount = weak.findAll(text).count().coerceAtMost(3)
        val urlHit = url.find(text)?.value
        val promoHit = promo.find(text)?.value

        val strongScore = strongHits.size * 3
        val score = strongScore + weakCount + (if (urlHit == null) 0 else 1) + (if (promoHit == null) 0 else 1)
        val hasStrong = strongHits.isNotEmpty()
        if (requireStrong && !hasStrong) return null
        if (!requireStrong && !hasStrong && weakCount < 2) return null
        if (score < minScore) return null

        val label = (strongHits + listOfNotNull(urlHit, promoHit)).take(3).joinToString(" / ")
        return Match(score, label, signatureKeys(strongHits, urlHit))
    }

    /**
     * Content signatures that survive OCR jitter and translate across films. The domain is the
     * strongest anchor (a specific gambling site is repeated verbatim); business words are the
     * fallback. Normalized to lowercase so casing differences in OCR do not split an identity.
     */
    private fun signatureKeys(strongHits: List<String>, urlHit: String?): Set<String> = buildSet {
        urlHit?.let { add("d:${it.lowercase()}") }
        strongHits.forEach { add("w:${it.lowercase()}") }
    }
}
