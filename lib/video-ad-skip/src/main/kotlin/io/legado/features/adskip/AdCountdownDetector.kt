package io.legado.features.adskip

import kotlin.math.abs

/**
 * Tunable thresholds for countdown/frame sampling. Three presets map to the UI sensitivity levels.
 * Defaults match the STANDARD preset so existing callers/tests keep their behavior.
 */
data class AdDetectionParams(
    val maxCountdownSeconds: Int,
    val pairingToleranceMs: Long,
    val idleSampleMs: Long,
    val candidateSampleMs: Long,
    val failureSilenceMs: Long,
    // 片头加速采样：首帧前更快抓取，短贴片也能在几秒内采到读数。
    val openingSampleMs: Long = 500L,
    // 文案识别：首次命中后需要连续确认的帧数与最小间隔，避免单帧 OCR 抖动误杀。
    val copyConfirmFrames: Int = 2,
    val copyConfirmGapMs: Long = 400L,
    // 文案命中阈值与是否必须含有业务词（保守/标准必须，激进允许仅弱信号组合）。
    val copyMinScore: Int = 3,
    val copyRequireStrong: Boolean = true,
) {
    companion object {
        /** Fewest false skips: the pre-P0 thresholds. */
        val CONSERVATIVE = AdDetectionParams(
            maxCountdownSeconds = 90, pairingToleranceMs = 1_150,
            idleSampleMs = 2_500, candidateSampleMs = 1_000, failureSilenceMs = 15_000,
            openingSampleMs = 700, copyConfirmFrames = 3, copyConfirmGapMs = 700,
            copyMinScore = 9, copyRequireStrong = true,
        )
        /** Balanced: the P0-2 thresholds. */
        val STANDARD = AdDetectionParams(
            maxCountdownSeconds = 120, pairingToleranceMs = 2_000,
            idleSampleMs = 1_200, candidateSampleMs = 800, failureSilenceMs = 5_000,
            openingSampleMs = 500, copyConfirmFrames = 2, copyConfirmGapMs = 400,
            copyMinScore = 3, copyRequireStrong = true,
        )
        /** Highest recall: looser pairing and denser sampling, still guarded by matchEntire. */
        val AGGRESSIVE = AdDetectionParams(
            maxCountdownSeconds = 120, pairingToleranceMs = 2_800,
            idleSampleMs = 900, candidateSampleMs = 600, failureSilenceMs = 3_000,
            openingSampleMs = 350, copyConfirmFrames = 2, copyConfirmGapMs = 300,
            copyMinScore = 2, copyRequireStrong = false,
        )

        fun forLevel(level: Int): AdDetectionParams = when (level) {
            0 -> CONSERVATIVE
            2 -> AGGRESSIVE
            else -> STANDARD
        }
    }
}

class AdCountdownDetector(
    private var params: AdDetectionParams = AdDetectionParams.STANDARD,
    private val corner: Boolean = false,
) {
    private data class Reading(val positionMs: Long, val seconds: Int)

    fun configure(value: AdDetectionParams) {
        if (params == value) return
        params = value
        reset()
    }

    // 数字位数放宽到 3 位：配合下方秒数上限 120，让 100~120 秒的长贴片能被识别。
    // 仍保持 matchEntire 全匹配，正片台词/多读数矛盾等防误杀语义不变。
    private val countdown = "(\\d{1,2}[:：][0-5]\\d|\\d{1,3}(?:秒|s|secs?|seconds?))"
    private val labels = listOf(
        Regex("^(?:广告|廣告)(?:[:：]|剩余|剩餘|倒计时|倒計時|还剩|還剩)*$countdown$"),
        Regex("^(?:广告|廣告)(?:将于|將於|将在|將在)?${countdown}后(?:结束|結束)$"),
        Regex("^(?:ad|advertisement)(?:endsin|timeleft|remaining|:)?$countdown$", RegexOption.IGNORE_CASE),
    )
    private var previous: Reading? = null
    private var decreasing = false
    val hasCandidate: Boolean get() = previous != null

    fun inspect(positionMs: Long, durationMs: Long, lines: Iterable<String>): AdSegment? {
        val values = lines.mapNotNull(::readSeconds).distinct()
        val seconds = values.singleOrNull()
        if (seconds == null || seconds !in 2..params.maxCountdownSeconds) {
            reset()
            return null
        }
        val first = previous
        val elapsed = positionMs - (first?.positionMs ?: positionMs)
        if (first != null && first.seconds == seconds && elapsed in 1..1_500) return null
        previous = Reading(positionMs, seconds)
        val tolerance = if (corner) 750L else params.pairingToleranceMs
        if (first == null || elapsed !in 700..7_000 || seconds >= first.seconds ||
            abs(elapsed - (first.seconds - seconds) * 1_000L) > tolerance) {
            decreasing = false
            return null
        }
        if (corner && !decreasing) {
            decreasing = true
            return null
        }

        val remainingMs = seconds * 1_000L
        if (positionMs < 0 || positionMs >= durationMs - remainingMs || remainingMs < 2_000) return null
        reset()
        return AdSegment(positionMs, positionMs + remainingMs)
    }

    fun reset() {
        previous = null
        decreasing = false
    }

    private fun readSeconds(line: String): Int? {
        val compact = line.filterNot(Char::isWhitespace)
        val value = labels.firstNotNullOfOrNull { it.matchEntire(compact)?.groupValues?.get(1) } ?: return null
        val parts = value.split(':', '：')
        return if (parts.size == 2) parts[0].toInt() * 60 + parts[1].toInt()
        else value.takeWhile(Char::isDigit).toIntOrNull()
    }
}
