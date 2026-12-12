package io.legado.features.playback

import android.content.Context
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * 进度条拖动预览专用的第二个轻量播放器。
 *
 * 它独立于主播放器：主画面保持不动，这个 player 只在小窗 Surface 上渲染 seek 目标帧。
 * 只解码视频轨（静音、无字幕、无 metadata），常驻 scrubbing mode，
 * 让连续 seek 不 flush 解码器、边拖边出帧。同一 revision 复用实例，避免每次拖动重建解码器。
 */
@OptIn(UnstableApi::class)
class ScrubPreviewPlayer(private val context: Context, private val log: (String) -> Unit) {

    private var player: ExoPlayer? = null
    private var item: MediaItem? = null
    private var factory: DataSource.Factory? = null
    private var revision: Int? = null
    private var surface: Surface? = null
    private var prepared = false
    private var failed = false
    private var rendered = false
    var onReadyChanged: ((Boolean) -> Unit)? = null
    var onRendered: ((Boolean) -> Unit)? = null

    val hasSurface get() = surface != null
    val ready get() = player?.playbackState == Player.STATE_READY && prepared && !failed
    /** 是否真的有帧画到 Surface 上。STATE_READY 不代表已经出帧，UI 用它决定何时撤掉占位图。 */
    val frameRendered get() = rendered && !failed

    /**
     * 绑定数据源。同一 revision 且数据源未变时直接复用现有 player。
     * @param key 用于判断是否需要重建（通常是 address + headers 的指纹）
     */
    fun configure(revision: Int, key: String, item: MediaItem, factory: DataSource.Factory) {
        val unchanged = this.revision == revision && this.sourceKey == key && player != null && !failed
        this.revision = revision
        if (unchanged) return
        releasePlayer()
        this.item = item
        this.factory = factory
        this.sourceKey = key
        this.prepared = false
        this.failed = false
        this.rendered = false
        this.lastSeek = -1L
        onRendered?.invoke(false)
        build()
    }

    private var sourceKey: String? = null

    private fun build() {
        val source = factory ?: return
        val media = item ?: return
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
        created.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== created) return
                if (state == Player.STATE_READY) {
                    prepared = true
                    onReadyChanged?.invoke(true)
                    if (surface != null && lastSeek >= 0L) created.seekTo(lastSeek)
                }
            }

            override fun onRenderedFirstFrame() {
                if (player !== created || rendered) return
                rendered = true
                onRendered?.invoke(true)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== created) return
                failed = true
                onReadyChanged?.invoke(false)
                onRendered?.invoke(false)
                log("小窗预览播放器出错: ${error.errorCode}")
            }
        })
        player = created
        surface?.let(created::setVideoSurface)
        created.setMediaItem(media)
        created.prepare()
    }

    /** UI 的 TextureView 就绪/销毁时调用。Surface 延迟就绪时补一次 seek 立刻出帧。 */
    fun setSurface(value: Surface?) {
        if (surface === value) return
        val hadSurface = surface != null
        surface = value
        if (value == null) {
            player?.clearVideoSurface()
            markNotRendered()
            return
        }
        // 重新绑定 Surface 后必须等新帧真正画出，否则 UI 会误以为已有画面而露出黑框。
        if (!hadSurface) markNotRendered()
        player?.setVideoSurface(value)
        if (prepared && lastSeek >= 0L) player?.seekTo(lastSeek)
    }

    private fun markNotRendered() {
        if (!rendered) return
        rendered = false
        onRendered?.invoke(false)
    }

    private var lastSeek = -1L

    /** 拖动到目标位置。scrubbing mode 下会跳过多余的关键帧回退，实时出帧。 */
    fun seekTo(positionMs: Long) {
        val at = positionMs.coerceAtLeast(0)
        lastSeek = at
        val current = player ?: return
        if (!prepared || failed || surface == null) return
        current.seekTo(at)
    }

    /**
     * 强制重新渲染当前帧。用于 Surface 刚绑定、或 seek 落到相同位置（Media3 对同位置
     * seek 可能不做任何事）时，保证小窗一定有一帧画面。
     */
    fun refresh() {
        val current = player ?: return
        if (!prepared || failed || surface == null) return
        if (rendered && lastSeek >= 0L) current.seekTo(lastSeek)
    }

    fun seekParameters(parameters: SeekParameters) {
        player?.setSeekParameters(parameters)
    }

    /** 手势结束：保留 player 供下次复用，仅清空 Surface 让小窗释放纹理。 */
    fun detachSurface() {
        player?.clearVideoSurface()
        surface = null
        markNotRendered()
    }

    fun releasePlayer() {
        player?.let { old ->
            old.isScrubbingModeEnabled = false
            old.clearVideoSurface()
            old.release()
        }
        player = null
        item = null
        factory = null
        sourceKey = null
        surface = null
        prepared = false
        failed = false
        rendered = false
        lastSeek = -1L
        onReadyChanged?.invoke(false)
        onRendered?.invoke(false)
    }

    fun release() {
        releasePlayer()
        revision = null
    }
}
