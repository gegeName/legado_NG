package io.legado.features.playback

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.video.VideoSink

@OptIn(UnstableApi::class)
open class AdaptiveVideoRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        if (extensionRendererMode != EXTENSION_RENDERER_MODE_OFF) {
            super.buildVideoRenderers(context, extensionRendererMode, mediaCodecSelector,
                enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out)
            return
        }
        val events = VideoRendererEventListener.EventDispatcher(eventHandler, eventListener)
        out += AdaptiveVideoEffectRenderer(MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(getCodecAdapterFactory())
            .setMediaCodecSelector(mediaCodecSelector)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
            events::videoSizeChanged)
    }
}

@OptIn(UnstableApi::class)
internal open class AdaptiveVideoEffectRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val reportSize: (VideoSize) -> Unit,
) : MediaCodecVideoRenderer(builder) {
    private class Registration(val sink: VideoSink, val format: Format)

    private var registration: Registration? = null

    override fun changeVideoSinkInputStream(sink: VideoSink, inputType: Int, format: Format, firstFrameInstruction: Int) {
        super.changeVideoSinkInputStream(sink, inputType, format, firstFrameInstruction)
        registration = Registration(sink, format)
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        val previous = registration
        super.onOutputFormatChanged(format, mediaFormat)
        // A decoder format can change within an HLS stream without re-registering its effect input.
        // Do not register twice if Media3 already handled the stream change, or touch direct output.
        if (previous == null || previous !== registration) return
        val input = changedEffectInput(previous.format, format, mediaFormat) ?: return
        changeVideoSinkInputStream(previous.sink, VideoSink.INPUT_TYPE_SURFACE, input,
            VideoSink.RELEASE_FIRST_FRAME_WHEN_PREVIOUS_STREAM_PROCESSED)
        reportSize(VideoSize(input.width, input.height, input.pixelWidthHeightRatio))
    }

    override fun onDisabled() {
        registration = null
        super.onDisabled()
    }
}

@OptIn(UnstableApi::class)
internal fun changedEffectInput(registered: Format, decoded: Format, output: MediaFormat?): Format? {
    val cropped = output?.takeIf { it.containsKey(MediaFormat.KEY_CROP_LEFT) &&
        it.containsKey(MediaFormat.KEY_CROP_RIGHT) && it.containsKey(MediaFormat.KEY_CROP_TOP) &&
        it.containsKey(MediaFormat.KEY_CROP_BOTTOM) }
    val width = if (cropped != null) {
        cropped.getInteger(MediaFormat.KEY_CROP_RIGHT) - cropped.getInteger(MediaFormat.KEY_CROP_LEFT) + 1
    } else if (output?.containsKey(MediaFormat.KEY_WIDTH) == true) output.getInteger(MediaFormat.KEY_WIDTH)
    else decoded.width
    val height = if (cropped != null) {
        cropped.getInteger(MediaFormat.KEY_CROP_BOTTOM) - cropped.getInteger(MediaFormat.KEY_CROP_TOP) + 1
    } else if (output?.containsKey(MediaFormat.KEY_HEIGHT) == true) output.getInteger(MediaFormat.KEY_HEIGHT)
    else decoded.height
    if (width <= 0 || height <= 0) return null

    val swap = decoded.rotationDegrees % 180 != 0
    val displayWidth = if (swap) height else width
    val displayHeight = if (swap) width else height
    val pixelRatio = decoded.pixelWidthHeightRatio
    if (registered.width == displayWidth && registered.height == displayHeight &&
        registered.pixelWidthHeightRatio == pixelRatio) return null
    return decoded.buildUpon().setWidth(displayWidth).setHeight(displayHeight).setRotationDegrees(0).build()
}
