package io.legado.features.playback

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.media3.datasource.DataSpec
import java.io.File

@SuppressLint("UnsafeOptInUsageError")
internal class VideoTimelineFrames(private val diskCache: VideoDiskCache) {
    fun fileFrame(file: File, position: Long, exact: Boolean = false): Bitmap? =
        extract(position, exact) { setDataSource(file.path) }

    fun remoteFrame(address: String, headers: Map<String, String>, position: Long): Bitmap? {
        val uri = Uri.parse(address)
        if (uri.scheme !in setOf("http", "https")) return null
        return extract(position, exact = true) { setDataSource(address, headers) }
    }

    fun canReadCache(key: String) = diskCache.completeLength(key) != null

    fun cachedFrame(key: String, position: Long, exact: Boolean = false): Bitmap? {
        val spec = DataSpec.Builder().setUri("video-cache:/").setKey(key).build()
        return diskFrame(null, spec, position, exact)
    }

    fun canReadSegment(frame: VideoHlsCache.Frame): Boolean =
        diskCache.cachedLength(frame.segment) != null &&
            (frame.init == null || diskCache.cachedLength(frame.init) != null)

    fun diskFrame(init: DataSpec?, media: DataSpec, position: Long, exact: Boolean = false): Bitmap? {
        val mediaSize = diskCache.cachedLength(media) ?: return null
        val initSize = if (init == null) 0 else diskCache.cachedLength(init) ?: return null
        return extract(position, exact) {
            setDataSource(object : MediaDataSource() {
                override fun getSize() = initSize + mediaSize
                override fun close() = Unit

                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (size == 0) return 0
                    if (position < 0 || position >= getSize()) return -1
                    val inInit = position < initSize
                    val spec = if (inInit) checkNotNull(init) else media
                    val start = if (inInit) position else position - initSize
                    val length = minOf(size.toLong(), (if (inInit) initSize else mediaSize) - start)
                    val reader = diskCache.reader() ?: return -1
                    try {
                        reader.open(spec.subrange(start, length))
                        var read = 0
                        while (read < length) {
                            val count = reader.read(buffer, offset + read, length.toInt() - read)
                            if (count <= 0) break
                            read += count
                        }
                        return if (read == 0) -1 else read
                    } finally {
                        reader.close()
                    }
                }
            })
        }
    }

    fun segmentFrame(init: ByteArray?, media: ByteArray, position: Long): Bitmap? = extract(position) {
        setDataSource(object : MediaDataSource() {
            private val initSize = init?.size ?: 0
            override fun getSize() = (initSize + media.size).toLong()
            override fun close() = Unit
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position >= getSize()) return -1
                val data = if (position < initSize) checkNotNull(init) else media
                val start = (if (position < initSize) position else position - initSize).toInt()
                val count = minOf(size, data.size - start)
                data.copyInto(buffer, offset, start, start + count)
                return count
            }
        })
    }

    private fun extract(position: Long, exact: Boolean = false, setup: MediaMetadataRetriever.() -> Unit): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setup()
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val largest = maxOf(width, height)
            if (width <= 0 || height <= 0 || width.toLong() * height > 4096L * 2160) return null
            val scale = (240f / largest).coerceAtMost(1f)
            val targetWidth = (width * scale).toInt().coerceAtLeast(1)
            val targetHeight = (height * scale).toInt().coerceAtLeast(1)
            val option = if (exact) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            if (Build.VERSION.SDK_INT >= 27) {
                retriever.getScaledFrameAtTime(position * 1_000, option, targetWidth, targetHeight)
            } else if (largest <= 1920) {
                retriever.getFrameAtTime(position * 1_000, option)?.let {
                    Bitmap.createScaledBitmap(it, targetWidth, targetHeight, true).also { small ->
                        if (small !== it) it.recycle()
                    }
                }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching(retriever::release)
        }
    }
}
