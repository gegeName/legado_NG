package io.legado.features.playback

import android.os.SystemClock
import master.flame.danmaku.danmaku.model.AbsDanmakuSync

const val DEFAULT_DANMAKU_SCROLL_DURATION_FACTOR = VideoDanmakuSync.DEFAULT_SCROLL_DURATION_FACTOR

/** Corrects the timeline using DFM's soft sync, which keeps the already visible comments moving. */
class VideoDanmakuSync(private val nowMs: () -> Long = SystemClock::uptimeMillis) : AbsDanmakuSync() {
    companion object {
        const val DEFAULT_SCROLL_DURATION_FACTOR = 2.2f
    }

    @Volatile
    private var sample = Sample(0, 0, 1f, false)

    fun update(positionMs: Long, speed: Float, playing: Boolean) {
        sample = Sample(positionMs, nowMs(), speed, playing)
    }

    override fun getUptimeMillis(): Long {
        val current = sample
        if (!current.playing) return current.positionMs
        return current.positionMs + ((nowMs() - current.updatedAtMs).coerceAtLeast(0) * current.speed).toLong()
    }

    override fun getSyncState(): Int = if (sample.playing) SYNC_STATE_PLAYING else SYNC_STATE_HALT

    override fun getThresholdTimeMills(): Long = 750L

    private data class Sample(val positionMs: Long, val updatedAtMs: Long, val speed: Float, val playing: Boolean)
}
