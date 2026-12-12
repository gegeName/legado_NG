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

    private fun isCornerBadge(line: PositionedLine): Boolean {
        if (line.width <= 0f || line.height <= 0f) return false
        if (line.width > MAX_BADGE_WIDTH || line.height > MAX_BADGE_HEIGHT) return false
        val nearSide = line.centerX <= EDGE_RATIO || line.centerX >= 1f - EDGE_RATIO
        val nearEdge = line.centerY <= EDGE_RATIO || line.centerY >= 1f - EDGE_RATIO
        return nearSide && nearEdge
    }

    private companion object {
        const val MAX_BADGE_WIDTH = 0.36f
        const val MAX_BADGE_HEIGHT = 0.22f
        const val EDGE_RATIO = 0.22f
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
