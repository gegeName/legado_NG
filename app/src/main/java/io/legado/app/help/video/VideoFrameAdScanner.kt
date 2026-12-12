package io.legado.app.help.video

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.legado.features.adskip.AdCountdownDetector
import io.legado.features.adskip.AdCopyDetector
import io.legado.features.adskip.AdDetectionParams
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.ContentAdDetector
import androidx.core.graphics.get

/** Samples the attached player output. ML Kit runs recognition off the playback thread. */
internal class VideoFrameAdScanner {
    private var params = AdDetectionParams.STANDARD
    private val detector = AdCountdownDetector(params)
    private val copyDetector = AdCopyDetector()
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var inFlight = false
    private var nextSampleAt = 0L
    private var generation = 0L
    private var sampling = false

    // 片头文案广告：确认后区间随时间延长，让用户随时能点到跳过按钮。
    private var copyHits = 0
    private var copyFirstAt = 0L
    private var copyLastAt = 0L
    private var copyStart = 0L
    private var copyEnd = 0L
    private var copyActive = false
    // 整个广告会话内累积的内容签名（域名 + 业务词）。记录超集，下游帧数少时也能命中。
    private val copyKeys = linkedSetOf<String>()

    fun inspect(
        positionMs: Long, durationMs: Long, capture: (Int) -> Bitmap?,
        onPicture: ((ContentAdDetector.Picture) -> Unit)?,
        onAd: (AdSegment) -> Unit,
        onCopyAd: ((AdSegment, Set<String>) -> Unit)? = null,
        onCopyAdEnd: ((Long) -> Unit)? = null,
        onCopyAdCancel: (() -> Unit)? = null,
    ) {
        sampling = true
        val now = SystemClock.elapsedRealtime()
        val recognizeText = !inFlight && now >= nextSampleAt
        if (!recognizeText && onPicture == null) return
        if (recognizeText) scheduleNext(now, positionMs)
        val bitmap = runCatching { capture(if (recognizeText) 720 else 48) }.getOrNull() ?: return
        if (onPicture != null) runCatching {
            adPicture(positionMs) { x, y ->
                val color =
                    bitmap[(x * 2 + 1) * bitmap.width / 18, (y * 2 + 1) * bitmap.height / 16]
                adLuma(Color.red(color), Color.green(color), Color.blue(color))
            }
        }.getOrNull()?.let(onPicture)
        if (!recognizeText) {
            bitmap.recycle()
            return
        }
        val sampleGeneration = generation
        val frameW = bitmap.width.toFloat().coerceAtLeast(1f)
        val frameH = bitmap.height.toFloat().coerceAtLeast(1f)
        inFlight = true
        try {
            recognizer.process(InputImage.fromBitmap(bitmap, 0)).addOnCompleteListener { task ->
                inFlight = false
                bitmap.recycle()
                if (sampleGeneration != generation) return@addOnCompleteListener
                if (!task.isSuccessful) {
                    detector.reset()
                    nextSampleAt = SystemClock.elapsedRealtime() + params.failureSilenceMs
                    return@addOnCompleteListener
                }
                val allLines = task.result.textBlocks.flatMap { block ->
                    val text = block.lines.map { it.text }
                    text + text.zipWithNext { first, second -> "$first $second" }
                }
                if (onCopyAd != null) {
                    val positioned = task.result.textBlocks.flatMap { block ->
                        block.lines.map { line ->
                            val box = line.boundingBox
                            AdCopyDetector.PositionedLine(
                                line.text,
                                (box?.left ?: 0).toFloat() / frameW,
                                (box?.top ?: 0).toFloat() / frameH,
                                (box?.right ?: frameW.toInt()).toFloat() / frameW,
                                (box?.bottom ?: frameH.toInt()).toFloat() / frameH,
                            )
                        }
                    }
                    val copyLines = copyDetector.filterCornerText(positioned)
                    inspectCopy(positionMs, copyLines, onCopyAd, onCopyAdEnd, onCopyAdCancel)
                }
                val segment = detector.inspect(positionMs, durationMs, allLines)
                scheduleNext(now, positionMs)
                segment?.let(onAd)
            }
        } catch (_: RuntimeException) {
            bitmap.recycle()
            inFlight = false
            detector.reset()
            nextSampleAt = now + params.failureSilenceMs
        }
    }

    /**
     * 文案广告需要连续命中才确认，避免单帧 OCR 抖动/正片台词误杀。
     * 命中期间区间右端跟着播放位置延长（留 3s 尾巴），用户随时能点到跳过；
     * 文案消失超过 1.5s 后封口，等待下一次机会。
     */
    private fun inspectCopy(
        positionMs: Long, copyLines: List<String>,
        onCopyAd: (AdSegment, Set<String>) -> Unit, onCopyAdEnd: ((Long) -> Unit)?,
        onCopyAdCancel: (() -> Unit)? = null,
    ) {
        val match = copyDetector.inspect(copyLines, params.copyMinScore, params.copyRequireStrong)
        val hasCopyText = copyLines.isNotEmpty()
        if (match == null) {
            if (copyActive && (!hasCopyText || positionMs - copyLastAt > COPY_END_GRACE_MS)) {
                copyActive = false
                copyHits = 0
                if (hasCopyText) onCopyAdEnd?.invoke(copyLastAt + COPY_END_BUFFER_MS) else onCopyAdCancel?.invoke()
            }
            return
        }
        if (copyActive && positionMs - copyFirstAt > WATERMARK_PERSIST_MS) {
            copyActive = false
            copyHits = 0
            copyKeys.clear()
            onCopyAdCancel?.invoke()
            return
        }
        copyKeys += match.keys
        if (!copyActive) {
            if (copyHits == 0 || positionMs - copyLastAt > params.copyConfirmGapMs * 3) {
                copyHits = 1
                copyFirstAt = positionMs
                copyKeys.clear()
                copyKeys += match.keys
            } else if (positionMs - copyLastAt >= params.copyConfirmGapMs) {
                copyHits++
            }
            copyLastAt = positionMs
            if (copyHits < params.copyConfirmFrames) return
            copyActive = true
            copyStart = if (copyFirstAt <= 10_000L) 0L else copyFirstAt
            copyEnd = positionMs + COPY_TAIL_MS
            onCopyAd(AdSegment(copyStart, copyEnd), copyKeys.toSet())
            return
        }
        val proposed = positionMs + COPY_TAIL_MS
        if (proposed - copyEnd >= 800L) {
            copyEnd = proposed
            onCopyAd(AdSegment(copyStart, copyEnd), copyKeys.toSet())
        }
        copyLastAt = positionMs
    }

    private fun scheduleNext(sampledAt: Long, positionMs: Long) {
        val base = if (positionMs < OPENING_FAST_WINDOW_MS) params.openingSampleMs
        else if (detector.hasCandidate || copyActive) params.candidateSampleMs else params.idleSampleMs
        nextSampleAt = sampledAt + base
    }

    /** 切换检测灵敏度档位（保守/标准/激进），即时生效。 */
    fun configure(value: AdDetectionParams) {
        if (params == value) return
        params = value
        detector.configure(value)
        reset()
    }

    fun suspendSampling() {
        if (sampling) reset()
    }

    fun reset() {
        sampling = false
        generation++
        nextSampleAt = SystemClock.elapsedRealtime() + 200L
        copyHits = 0
        copyActive = false
        copyKeys.clear()
        detector.reset()
    }

    private companion object {
        const val OPENING_FAST_WINDOW_MS = 30_000L
        const val COPY_TAIL_MS = 3_000L
        const val COPY_END_GRACE_MS = 1_500L
        const val COPY_END_BUFFER_MS = 700L
        // 远超广告最长时长：常驻角标若漏过位置过滤，不会把整段正片圈成广告。
        const val WATERMARK_PERSIST_MS = 60_000L
    }
}
