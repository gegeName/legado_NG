package io.legado.app.ui.video

import android.annotation.SuppressLint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import io.legado.app.help.video.VideoPlaybackBridge
import io.legado.app.help.video.VideoPlaybackState
import io.legado.app.model.VideoPlay
import kotlin.math.abs

@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
internal fun VideoProgress(state: VideoPlaybackState, onTouch: () -> Unit, onScrubbing: (Boolean) -> Unit) {
    val preview by VideoPlaybackBridge.framePreviewState.collectAsState()
    val framePreviewEnabled by VideoPlay.framePreviewEnabledFlow.collectAsState()
    var seeking by remember(state.mediaRevision) { mutableStateOf<Long?>(null) }
    var pulseActive by remember(state.mediaRevision) { mutableStateOf(false) }
    var showSeekPreview by remember(state.mediaRevision) { mutableStateOf(false) }
    val latestState by rememberUpdatedState(state)
    val touch by rememberUpdatedState(onTouch)
    val scrubbing by rememberUpdatedState(onScrubbing)
    val enabled = state.prepared && !state.resolvingEpisode && state.error == null && state.duration > 0
    val range = 0f..state.duration.coerceAtLeast(1).toFloat()
    val position = (seeking ?: state.position).coerceIn(0, state.duration.coerceAtLeast(0))
    val progress = if (enabled) position.toFloat() / state.duration else 0f
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val accent = videoTimelineAccent(videoContentColors().accent)
    val highlight = remember(accent) { lerp(accent, Color.White, .42f) }
    val playedBrush = remember(accent, highlight, rtl) {
        val tones = listOf(lerp(accent, Color.Black, .18f), accent, highlight)
        Brush.horizontalGradient(if (rtl) tones.asReversed() else tones)
    }
    val glowRadius = with(LocalDensity.current) { 13.dp.toPx() }
    val thumbGlow = remember(accent, glowRadius) {
        Brush.radialGradient(
            0f to accent.copy(alpha = .62f),
            .52f to accent.copy(alpha = .32f),
            1f to accent.copy(alpha = 0f),
            center = Offset.Zero,
            radius = glowRadius,
        )
    }
    val pulse by animateFloatAsState(
        targetValue = if (enabled && pulseActive) 1f else 0f,
        animationSpec = tween(if (pulseActive) 120 else 180),
        label = "Video progress pulse",
    )

    DisposableEffect(state.mediaRevision) {
        onDispose {
            scrubbing(false)
            VideoPlaybackBridge.cancelFramePreview(state.mediaRevision)
        }
    }

    val timeStyle = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(contentAlignment = Alignment.CenterEnd) {
            Text(
                videoTime(state.duration),
                modifier = Modifier.alpha(0f).clearAndSetSemantics { },
                fontSize = 11.sp,
                style = timeStyle,
            )
            Text(videoTime(state.position), color = Color.White, fontSize = 11.sp, style = timeStyle)
        }
        BoxWithConstraints(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            val trackInset = 7.dp.coerceAtMost(maxWidth / 2)
            Canvas(
                Modifier.fillMaxWidth().height(40.dp)
                    .semantics {
                        progressBarRangeInfo = ProgressBarRangeInfo(position.toFloat(), range)
                        if (enabled) setProgress { target ->
                            val adjusted = target.coerceIn(range).toLong()
                            if (adjusted == position) false else {
                                touch()
                                VideoPlaybackBridge.finishFrameScrub(state.mediaRevision, adjusted)
                                true
                            }
                        }
                    }
                    .pointerInput(state.mediaRevision, enabled, rtl, framePreviewEnabled) {
                        if (!enabled) return@pointerInput
                        val revision = state.mediaRevision
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            val duration = latestState.duration
                            val inset = 7.dp.toPx().coerceAtMost(size.width / 2f)
                            val trackWidth = (size.width - 2 * inset).coerceAtLeast(1f)
                            fun target(x: Float): Long {
                                val fraction = ((x - inset) / trackWidth).coerceIn(0f, 1f)
                                return ((if (rtl) 1f - fraction else fraction) * duration).toLong()
                            }

                            fun track(change: PointerInputChange): Boolean {
                                if (change.isConsumed) return false
                                val next = target(change.position.x)
                                if (change.changedToUp()) {
                                    change.consume()
                                    VideoPlaybackBridge.finishFrameScrub(revision, next)
                                    return false
                                }
                                if (!change.pressed) return false
                                change.consume()
                                seeking = next
                                if (showSeekPreview && framePreviewEnabled) {
                                    VideoPlaybackBridge.updateFramePreview(revision, next)
                                }
                                return true
                            }

                            scrubbing(true)
                            touch()
                            seeking = target(down.position.x)
                            try {
                                val movedBeforeLongPress = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                    var moved = false
                                    while (!moved) {
                                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                            ?: return@withTimeoutOrNull false
                                        if (!track(change)) return@withTimeoutOrNull false
                                        moved = (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                                    }
                                    true
                                }
                                if (movedBeforeLongPress == false) return@awaitEachGesture
                                pulseActive = true
                                if (movedBeforeLongPress == null || framePreviewEnabled) {
                                    showSeekPreview = true
                                    if (framePreviewEnabled) {
                                        VideoPlaybackBridge.beginFramePreview(revision, checkNotNull(seeking))
                                    }
                                }
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (!track(change)) break
                                }
                            } finally {
                                pulseActive = false
                                showSeekPreview = false
                                VideoPlaybackBridge.endFrameScrub(revision)
                                seeking = null
                                scrubbing(false)
                                touch()
                            }
                        }
                    },
            ) {
                val inset = trackInset.toPx()
                val start = if (rtl) size.width - inset else inset
                val end = if (rtl) inset else size.width - inset
                val y = center.y
                val stroke = (3f + 4f * pulse).dp.toPx()
                val origin = Offset(start, y)
                val thumb = Offset(start + (end - start) * progress, y)
                drawLine(VideoTimelineTrack, origin, Offset(end, y), stroke, StrokeCap.Round)
                if (enabled && state.buffered > 0) {
                    val buffered = start + (end - start) * (state.buffered.coerceAtMost(100) / 100f)
                    drawLine(VideoTimelineBuffer, origin, Offset(buffered, y), stroke, StrokeCap.Round)
                }
                if (progress > 0f) {
                    drawLine(playedBrush, origin, thumb, stroke, StrokeCap.Round)
                }
                if (enabled) {
                    if (pulse > 0f) {
                        translate(thumb.x, thumb.y) {
                            drawCircle(thumbGlow, radius = glowRadius, center = Offset.Zero, alpha = pulse)
                        }
                        drawCircle(accent.copy(alpha = .26f * pulse), (4f + 6f * pulse).dp.toPx(), thumb)
                    }
                    drawCircle(lerp(highlight, Color.White, pulse), (4f + 3f * pulse).dp.toPx(), thumb)
                }
            }

            if (showSeekPreview) {
                val bitmap = preview.bitmap.takeIf { framePreviewEnabled && preview.revision == state.mediaRevision }
                val scrubAvailable by VideoPlaybackBridge.scrubPreviewAvailable.collectAsState()
                val renderedPosition by VideoPlaybackBridge.scrubFramePosition.collectAsState()
                val livePosition = renderedPosition.takeIf { framePreviewEnabled && scrubAvailable }
                val atTarget = livePosition != null && abs(livePosition - position) <= VideoPlaybackBridge.SCRUB_FRAME_TOLERANCE_MS
                val showBitmap = bitmap != null && (!atTarget && (!preview.nearby || livePosition == null))

                val previewTime = when {
                    showBitmap && preview.nearby -> "${videoTime(position)} · 附近画面"
                    !showBitmap && livePosition != null && !atTarget -> "${videoTime(livePosition)} → ${videoTime(position)}"
                    else -> videoTime(position)
                }
                val previewWidth = 160.dp.coerceAtMost(maxWidth)
                val halfTravel = (maxWidth - previewWidth) / 2
                val previewShape = RoundedCornerShape(6.dp)
                val offset = ((maxWidth - trackInset * 2) * (progress - .5f))
                    .coerceIn(-halfTravel, halfTravel)
                Box(Modifier.matchParentSize(), contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier.offset(x = offset, y = (-36).dp)
                            .wrapContentSize(Alignment.BottomCenter, unbounded = true)
                            .width(previewWidth)
                            .then(if (!framePreviewEnabled) Modifier else Modifier.height(
                                (previewWidth / state.aspect.coerceIn(9f / 16f, 16f / 9f)).coerceAtMost(96.dp),
                            ))
                            .clip(previewShape)
                            .border(1.dp, highlight.copy(alpha = .7f), previewShape)
                            .background(Color.Black),
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        if (scrubAvailable && framePreviewEnabled) {
                            AndroidView(
                                factory = { ctx ->
                                    TextureView(ctx).apply {
                                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                            private var output: Surface? = null

                                            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                                                output = Surface(s).also { VideoPlaybackBridge.attachScrubSurface(it, state.mediaRevision) }
                                            }
                                            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = Unit
                                            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                                                output?.let {
                                                    VideoPlaybackBridge.detachScrubSurface(it)
                                                    it.release()
                                                }
                                                output = null
                                                return true
                                            }
                                            override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        if (framePreviewEnabled && (showBitmap || livePosition == null)) {
                            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                                if (showBitmap && bitmap != null) {
                                    val image = remember(bitmap) { bitmap.asImageBitmap() }
                                    Image(image, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                } else {
                                    Text("加载预览…", color = Color.White.copy(alpha = .7f), fontSize = 11.sp)
                                }
                            }
                        }
                        Text(
                            previewTime,
                            color = Color.White,
                            fontSize = 11.sp,
                            modifier = Modifier.background(Color.Black.copy(alpha = .7f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        Text(videoTime(state.duration), color = Color.White, fontSize = 11.sp)
    }
}

internal val VideoTimelineTrack = Color.White.copy(alpha = .20f)
private val VideoTimelineBuffer = Color.White.copy(alpha = .42f)

@Composable
internal fun videoTimelineAccent(primary: Color): Color = remember(primary) {
    if (primary.luminance() >= .2f) return@remember primary
    var low = 0f
    var high = 1f
    repeat(8) {
        val midpoint = (low + high) / 2f
        if (lerp(primary, Color.White, midpoint).luminance() < .2f) low = midpoint else high = midpoint
    }
    lerp(primary, Color.White, high)
}
