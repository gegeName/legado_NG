package io.legado.features.playback

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlin.math.abs

/**
 * 进度条拖动预览专用的第二个轻量播放器。
 *
 * 它独立于主播放器：主画面保持不动，这个 player 只在小窗 Surface 上渲染 seek 目标帧。
 * 只解码视频轨（静音、无字幕、无 metadata），常驻 scrubbing mode，
 * 让连续 seek 不 flush 解码器、边拖边出帧。同一 revision 复用实例，避免每次拖动重建解码器。
 */
@OptIn(UnstableApi::class)
class ScrubPreviewPlayer(private val context: Context, private val log: (String) -> Unit) {

    private val handler = Handler(Looper.getMainLooper())
    private val period = Timeline.Period()
    private var player: ExoPlayer? = null
    private var sourceKey: String? = null
    private var revision: Int? = null
    private var surface: Surface? = null
    @Volatile private var surfaceRevision = 0
    private var failed = false
    private var firstFrameRendered = false
    private var framePositionMs: Long? = null
    private var targetMs: Long? = null
    private var lastSeekMs: Long? = null
    private var lastSeekAt = 0L
    private var waitingForFrame = false
    private val dispatchSeek = Runnable { seekLatest() }
    var onAvailableChanged: ((Boolean) -> Unit)? = null
    var onRendered: ((Long?) -> Unit)? = null

    val available get() = player != null && !failed
    var renderedPositionMs: Long? = null
        private set

    /** 同一视频复用播放器和已经准备的媒体源。 */
    fun configure(revision: Int, key: String, item: MediaItem, factory: DataSource.Factory) {
        if (this.revision == revision && sourceKey == key && available) return
        release()
        this.revision = revision
        sourceKey = key
        build(item, factory)
    }

    private fun build(media: MediaItem, source: DataSource.Factory) {
        val created = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(source))
            .build()
        created.playWhenReady = false
        created.trackSelectionParameters = TrackSelectionParameters.Builder()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
            .build()
        created.scrubbingModeParameters = ScrubbingModeParameters.Builder()
            .setDisabledTrackTypes(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT, C.TRACK_TYPE_METADATA))
            .setShouldIncreaseCodecOperatingRate(true)
            .setAllowSkippingMediaCodecFlush(true)
            .setAllowSkippingKeyFrameReset(true)
            .setFractionalSeekTolerance(0.0, 0.0)
            .build()
        created.isScrubbingModeEnabled = true
        created.setSeekParameters(SeekParameters.EXACT)
        created.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
            val outputRevision = surfaceRevision
            handler.post {
                if (player !== created || surface == null || surfaceRevision != outputRevision || failed) return@post
                val timeline = created.currentTimeline
                val index = created.currentPeriodIndex
                val offset = if (index in 0 until timeline.periodCount) {
                    timeline.getPeriod(index, period).positionInWindowMs
                } else 0L
                val position = (presentationTimeUs / 1_000L + offset).coerceAtLeast(0L)
                framePositionMs = position
                publishFrame()
                if (waitingForFrame && lastSeekMs?.let { abs(position - it) <= FRAME_TOLERANCE_MS } == true) {
                    waitingForFrame = false
                    scheduleSeek()
                }
            }
        }
        created.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (player !== created || surface == null || failed) return
                firstFrameRendered = true
                publishFrame()
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== created) return
                failed = true
                handler.removeCallbacks(dispatchSeek)
                publishFrame()
                onAvailableChanged?.invoke(false)
                log("小窗预览播放器出错: ${error.errorCode}")
            }
        })
        player = created
        created.setMediaItem(media)
        created.prepare()
        onAvailableChanged?.invoke(true)
    }

    fun setSurface(value: Surface) {
        if (surface === value || !available) return
        surface = value
        surfaceRevision++
        firstFrameRendered = false
        framePositionMs = null
        player?.setVideoSurface(value)
        publishFrame()
        // First drag events can arrive before Compose attaches the TextureView output.
        // Re-submit the latest target now that the decoder can render.
        lastSeekMs = null
        waitingForFrame = false
        scheduleSeek()
    }

    fun seekTo(positionMs: Long) {
        val at = positionMs.coerceAtLeast(0)
        if (targetMs == at) return
        targetMs = at
        scheduleSeek()
    }

    private fun scheduleSeek() {
        handler.removeCallbacks(dispatchSeek)
        if (failed || targetMs == null || targetMs == lastSeekMs) return
        // Give the decoder a chance to finish an intermediate frame while the finger keeps moving.
        val interval = if (waitingForFrame) FRAME_WAIT_MS else SEEK_INTERVAL_MS
        val remaining = lastSeekAt + interval - SystemClock.uptimeMillis()
        if (lastSeekMs == null || remaining <= 0) seekLatest() else handler.postDelayed(dispatchSeek, remaining)
    }

    private fun seekLatest() {
        val target = targetMs ?: return
        val current = player ?: return
        if (failed || surface == null || lastSeekMs == target) return
        lastSeekMs = target
        lastSeekAt = SystemClock.uptimeMillis()
        waitingForFrame = true
        // 准备或换段缓冲期间也提交目标，避免 READY 后才开始加载目标位置。
        current.seekTo(target)
    }

    private fun publishFrame() {
        val position = framePositionMs.takeIf { firstFrameRendered && !failed && targetMs != null }
        if (renderedPositionMs == position) return
        renderedPositionMs = position
        onRendered?.invoke(position)
    }

    fun detachSurface(output: Surface? = null) {
        if (output != null && surface !== output) return
        handler.removeCallbacks(dispatchSeek)
        targetMs = null
        lastSeekMs = null
        waitingForFrame = false
        surfaceRevision++
        surface = null
        firstFrameRendered = false
        framePositionMs = null
        player?.clearVideoSurface()
        publishFrame()
    }

    fun release() {
        detachSurface()
        val old = player
        player = null
        old?.release()
        sourceKey = null
        revision = null
        failed = false
        onAvailableChanged?.invoke(false)
    }

    companion object {
        private const val SEEK_INTERVAL_MS = 90L
        private const val FRAME_WAIT_MS = 1_200L
        const val FRAME_TOLERANCE_MS = 350L
    }
}
