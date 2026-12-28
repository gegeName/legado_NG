package io.legado.features.api.video

import io.legado.features.api.source.MediaTrack
import io.legado.features.api.source.VideoAdSkip
import io.legado.features.api.source.VideoResource
import io.legado.features.api.source.VideoThumbnail

data class VideoLine(val id: String, val title: String, val resources: List<VideoResource>, val expiresAt: Long? = null)
data class VideoResolveResult(val episodeId: String, val lines: List<VideoLine>)
data class PlaybackRequest(val episodeId: String, val lineId: String, val quality: Int, val url: String,
    val headers: Map<String, String>, val subtitles: List<MediaTrack>, val audio: List<MediaTrack>, val position: Long,
    val thumbnails: List<VideoThumbnail>? = null, val skips: List<VideoAdSkip>? = null)
data class PlaybackSelection(val episodeId: String = "", val lineId: String? = null, val qualityTitle: String? = null, val position: Long = 0,
    val subtitle: Int? = 0, val audio: Int? = null)
enum class VideoEnhancement(val id: Int, val title: String) {
    NONE(0, "原画（不做处理）"), AMD_CAS(1, "画面锐化（让轮廓更清晰）"), ANIME_4K(2, "动漫增强（强化线条）"), SHADOW_BOOST(3, "暗部提亮（看清暗处细节）"), SMART_COMBO(4, "锐化 + 提亮（通用增强）"), LANCZOS_3(5, "平滑缩放（减少锯齿）"),
    AMD_RCAS(6, "低清视频锐化（减少噪点放大）");
    companion object { fun fromId(id: Int) = entries.find { it.id == id } ?: NONE }
}
