package io.legado.features.playback

import android.annotation.SuppressLint
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import io.legado.features.adskip.HlsAdBreaks
import io.legado.features.adskip.HlsAdDetector
import io.legado.features.adskip.HlsAdSegment
import java.time.Instant

@SuppressLint("UnsafeOptInUsageError")
fun HlsMediaPlaylist.detectAds(): HlsAdBreaks {
    val programStartMs = startTimeUs.takeIf { hasProgramDateTime }?.div(1_000)
    val hlsSegments = segments.map { segment ->
        HlsAdSegment(segment.relativeStartTimeUs / 1_000,
            (segment.relativeStartTimeUs + segment.durationUs) / 1_000, segment.url)
    }
    val interstitialTags = interstitials.mapNotNull { ad ->
        val start = Instant.ofEpochMilli(ad.startDateUnixUs / 1_000).toString()
        val durationUs = ad.durationUs.takeIf { it > 0 }
            ?: ad.plannedDurationUs.takeIf { it > 0 }
            ?: (ad.endDateUnixUs - ad.startDateUnixUs).takeIf { it > 0 }
            ?: return@mapNotNull null
        val id = ad.id.ifBlank { "interstitial" }.replace('"', ' ')
        val resume = ad.resumeOffsetUs.takeIf { it > 0 && it < durationUs }
        val resumeAttr = resume?.let { ",X-RESUME-OFFSET=${it / 1_000_000.0}" }.orEmpty()
        "#EXT-X-DATERANGE:ID=\"$id\",CLASS=\"com.apple.hls.interstitial\"," +
            "START-DATE=\"$start\",DURATION=${durationUs / 1_000_000.0}$resumeAttr"
    }
    return HlsAdDetector.detect(tags + interstitialTags, hlsSegments, programStartMs)
}
