package io.legado.features.playback

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import io.legado.features.adskip.AdFrameTextDetector
import io.legado.features.adskip.AdCopyDetector
import io.legado.features.adskip.AdDetectionParams
import io.legado.features.adskip.AdSegment
import io.legado.features.adskip.ContentAdDetector
import androidx.core.graphics.get

/** Samples the attached player output. ML Kit runs recognition off the playback thread. */
class VideoFrameAdScanner {
    var diagnostics: VideoAdDiagnostics? = null
    private var params = AdDetectionParams.STANDARD
    private var detector = AdFrameTextDetector(params)
    private val copyDetector = AdCopyDetector()
    private val recognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var previousOcrFailed = false
    private var inFlight = false
    private var nextSampleAt = 0L
    private var generation = 0L
    private var sampling = false

    fun inspect(
        positionMs: Long, durationMs: Long, capture: (Int) -> Bitmap?,
        onPicture: ((ContentAdDetector.Picture) -> Unit)?,
        onAd: (AdSegment) -> Unit,
        onCopyAd: ((AdSegment, Set<String>) -> Unit)? = null,
        onCopyAdEnd: ((Long) -> Unit)? = null,
        onCopyAdCancel: (() -> Unit)? = null,
        isKnownOpening: ((Long, Set<String>) -> Boolean)? = null,
        canReportDiagnostics: (() -> Boolean)? = null,
        onRuleEvidence: ((Long, List<io.legado.features.adskip.UserAdTextRuleMatch>, Boolean) -> Unit)? = null,
        onCopySample: ((Long, Boolean) -> Unit)? = null,
    ) {
        sampling = true
        val now = SystemClock.elapsedRealtime()
        val recognizeText = !inFlight && now >= nextSampleAt
        if (!recognizeText && onPicture == null) return
        if (recognizeText) scheduleNext(now, positionMs)
        val observer = if (recognizeText) diagnostics?.takeIf { it.wantsFrames } else null
        val ticket = observer?.takeIf { canReportDiagnostics?.invoke() != false }?.beginFrame()
        val bitmap = runCatching { capture(if (recognizeText) 720 else 48) }.getOrNull() ?: run {
            if (ticket != null) observer.unavailable(ticket, positionMs, "capture_unavailable")
            return
        }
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
                    if (ticket != null) observer.unavailable(ticket, positionMs, "ocr_failed")
                    onRecognitionFailure(positionMs)
                    return@addOnCompleteListener
                }
                previousOcrFailed = false
                val blocks = task.result.adTextBlocks(frameW, frameH)
                val copySampleMatched = copyDetector.inspectFrame(blocks.flatten(), params.copyMinScore, params.copyRequireStrong) != null
                var copyMatched = false
                val copy = if (ticket != null && onCopyAd != null) { range: AdSegment, keys: Set<String> ->
                    copyMatched = true
                    onCopyAd(range, keys)
                } else onCopyAd
                val segment = detector.inspect(
                    positionMs, durationMs, now, blocks, copy, onCopyAdEnd, onCopyAdCancel, isKnownOpening,
                )
                onCopySample?.invoke(positionMs, copySampleMatched)
                scheduleNext(now, positionMs)
                if (ticket != null) {
                    if (canReportDiagnostics?.invoke() == false) observer.unavailable(ticket, positionMs, "not_observable")
                    else observer.sampled(ticket, positionMs, now, blocks, segment != null, copyMatched, canReportDiagnostics,
                        onRuleEvidence)
                }
                segment?.let(onAd)
            }
        } catch (_: RuntimeException) {
            bitmap.recycle()
            inFlight = false
            if (ticket != null) observer.unavailable(ticket, positionMs, "ocr_failed")
            onRecognitionFailure(positionMs)
        }
    }

    private fun onRecognitionFailure(positionMs: Long) {
        val retrySoon = positionMs < OPENING_RETRY_WINDOW_MS && !previousOcrFailed
        previousOcrFailed = true
        if (retrySoon) {
            nextSampleAt = SystemClock.elapsedRealtime() + params.openingSampleMs
            return
        }
        detector = AdFrameTextDetector(params)
        nextSampleAt = SystemClock.elapsedRealtime() + params.failureSilenceMs
    }

    private fun scheduleNext(sampledAt: Long, positionMs: Long) {
        nextSampleAt = sampledAt + detector.sampleDelayMs(positionMs)
    }

    /** 切换检测灵敏度档位（保守/标准/激进），即时生效。 */
    fun configure(value: AdDetectionParams) {
        if (params == value) return
        params = value
        reset()
    }

    fun suspendSampling() {
        if (sampling) reset()
    }

    fun reset() {
        diagnostics?.invalidateFrames()
        sampling = false
        previousOcrFailed = false
        generation++
        nextSampleAt = SystemClock.elapsedRealtime() + 200L
        detector = AdFrameTextDetector(params)
    }

    private companion object {
        const val OPENING_RETRY_WINDOW_MS = 30_000L
    }
}

internal fun Text.adTextBlocks(frameW: Float, frameH: Float): List<List<AdCopyDetector.PositionedLine>> =
    textBlocks.map { block ->
        block.lines.mapNotNull { line ->
            // 多行共用整块范围会把细横幅放大成主体文案。
            val box = line.boundingBox ?: block.boundingBox?.takeIf { block.lines.size == 1 }
                ?: return@mapNotNull null
            if (box.isEmpty) return@mapNotNull null
            AdCopyDetector.PositionedLine(
                line.text, box.left / frameW, box.top / frameH, box.right / frameW, box.bottom / frameH,
            )
        }
    }
