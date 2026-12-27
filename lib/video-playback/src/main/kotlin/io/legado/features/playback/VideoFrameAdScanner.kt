package io.legado.features.playback

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
        val captureSize = when {
            !recognizeText -> 48
            detector.hasCandidate() -> CANDIDATE_CAPTURE_EDGE
            else -> DEFAULT_CAPTURE_EDGE
        }
        val bitmap = runCatching { capture(captureSize) }.getOrNull() ?: run {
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
        const val DEFAULT_CAPTURE_EDGE = 720
        const val CANDIDATE_CAPTURE_EDGE = 960
    }
}

internal fun Text.adTextBlocks(frameW: Float, frameH: Float): List<List<AdCopyDetector.PositionedLine>> =
    textBlocks.map { block ->
        val blockBox = block.boundingBox?.takeUnless { it.isEmpty }?.let {
            OcrBounds(it.left, it.top, it.right, it.bottom)
        }
        if (block.lines.isEmpty()) {
            val text = block.text.trim()
            val box = blockBox
            if (text.isEmpty() || box == null) emptyList()
            else listOf(box.toPositionedLine(text, frameW, frameH))
        } else {
            block.lines.mapIndexedNotNull { index, line ->
                val text = line.text.trim()
                if (text.isEmpty()) return@mapIndexedNotNull null
                val lineBox = line.boundingBox?.takeUnless { it.isEmpty }?.let {
                    OcrBounds(it.left, it.top, it.right, it.bottom)
                } ?: blockBox?.let { fallbackLineBounds(it, index, block.lines.size) }
                    ?: return@mapIndexedNotNull null
                lineBox.toPositionedLine(text, frameW, frameH)
            }
        }
    }

internal data class OcrBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val isEmpty: Boolean get() = right <= left || bottom <= top

    fun toPositionedLine(text: String, frameW: Float, frameH: Float) = AdCopyDetector.PositionedLine(
        text, left / frameW, top / frameH, right / frameW, bottom / frameH,
    )
}

internal fun fallbackLineBounds(block: OcrBounds, lineIndex: Int, lineCount: Int): OcrBounds? {
    if (block.isEmpty || lineCount <= 0 || lineIndex !in 0 until lineCount) return null
    if (lineCount == 1) return block
    val height = block.bottom - block.top
    val top = block.top + height * lineIndex / lineCount
    val bottom = block.top + height * (lineIndex + 1) / lineCount
    return OcrBounds(block.left, top, block.right, bottom).takeUnless { it.isEmpty }
}
