package io.legado.app.help.video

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
import io.legado.app.constant.AppLog
import splitties.init.appCtx

/**
 * 进度条拖动预览专用的第二个轻量播放器。
 *
 * 它独立于主播放器：主画面保持不动，这个 player 只在小窗 Surface 上渲染 seek 目标帧。
 * 只解码视频轨（静音、无字幕、无 metadata），常驻 scrubbing mode，
 * 让连续 seek 不 flush 解码器、边拖边出帧。同一 revision 复用实例，避免每次拖动重建解码器。
 */
@OptIn(UnstableApi::class)
internal class ScrubPreviewPlayer {

    private var player: ExoPlayer? = null
    private var item: MediaItem? = null
    private var factory: DataSource.Factory? = null
    private var revision: Int? = null
    private var surface: Surface? = null
    private var prepared = false
    private var failed = false
    var onReadyChanged: ((Boolean) -> Unit)? = null

    val hasSurface get() = surface != null
    val ready get() = player?.playbackState == Player.STATE_READY && prepared && !failed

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
        build()
    }

    private var sourceKey: String? = null

    private fun build() {
        val source = factory ?: return
        val media = item ?: return
        val created = ExoPlayer.Builder(appCtx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(appCtx).setDataSourceFactory(source))
            .build()
        created.playWhenReady = false
        created.trackSelectionParameters = TrackSelectionParameters.Builder()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
            .build()
        // 加速与精度的分工：
        // - 两个 skip 开关只缩短 seek 的解码路径（同一 GoP 内前向 seek 不回关键帧、不 flush
        //   解码器），最终渲染的仍是“目标帧”本身，不影响落点精度，是纯提速，必须开——
        //   关掉它们就是上一轮“不跟手”的根因。
        // - 真正会让画面与主播放器不一致的是分数容差：它让 seek 落在目标附近的时间点。
        //   设 0.0 禁用容差，配合 bridge 里的 SeekParameters.EXACT，落点与主播放器的
        //   EXACT seek 完全一致，画面自然对齐。
        // 结论：skip 加速全开 + 零容差 + EXACT，同时拿到跟手与一致。
        created.scrubbingModeParameters = ScrubbingModeParameters.Builder()
            .setDisabledTrackTypes(setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT, C.TRACK_TYPE_METADATA))
            .setShouldIncreaseCodecOperatingRate(true)
            .setAllowSkippingMediaCodecFlush(true)
            .setAllowSkippingKeyFrameReset(true)
            // 禁用分数容差：只落到精确目标帧，与主播放器 EXACT seek 对齐。
            .setFractionalSeekTolerance(0.0, 0.0)
            .build()
        created.isScrubbingModeEnabled = true
        created.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== created) return
                if (state == Player.STATE_READY) {
                    prepared = true
                    onReadyChanged?.invoke(true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== created) return
                failed = true
                AppLog.put("小窗预览播放器出错: ${error.errorCode}")
            }
        })
        player = created
        surface?.let(created::setVideoSurface)
        created.setMediaItem(media)
        created.prepare()
    }

    /** UI 的 TextureView 就绪/销毁时调用。Surface 延迟就绪时补一次 seek 立刻出帧。 */
    fun setSurface(value: Surface?) {
        surface = value
        player?.setVideoSurface(value)
        if (value != null && prepared && lastSeek >= 0L) player?.seekTo(lastSeek)
    }

    private var lastSeek = -1L

    /** 拖动到目标位置。scrubbing mode 下会跳过多余的关键帧回退，实时出帧。 */
    fun seekTo(positionMs: Long) {
        val current = player ?: return
        val at = positionMs.coerceAtLeast(0)
        lastSeek = at
        if (!prepared || failed) return
        current.seekTo(at)
    }

    fun seekParameters(parameters: SeekParameters) {
        player?.setSeekParameters(parameters)
    }

    /** 手势结束：保留 player 供下次复用，仅清空 Surface 让小窗释放纹理。 */
    fun detachSurface() {
        player?.clearVideoSurface()
        surface = null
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
        lastSeek = -1L
        onReadyChanged?.invoke(false)
    }

    fun release() {
        releasePlayer()
        revision = null
    }
}
