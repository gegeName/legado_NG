package io.legado.features.playback

import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import io.legado.features.api.source.VideoThumbnail
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.encodeUtf8

data class VideoFramePreviewState(
    val revision: Int? = null,
    val bitmap: Bitmap? = null,
    val nearby: Boolean = false,
    val active: Boolean = revision != null,
) {
    val visible get() = revision != null && active
}

class VideoFramePreview(
    private val scope: CoroutineScope,
    diskCache: VideoDiskCache,
    private val downloadImage: suspend (Request) -> ByteArray?,
    private val decodeImage: (ByteArray, Rect?) -> Bitmap? = { bytes, crop -> VideoStoryboard.decode(bytes, crop) },
    extractRemoteFrame: ((String, Map<String, String>, Long) -> Bitmap?)? = null,
) {
    constructor(scope: CoroutineScope, diskCache: VideoDiskCache, client: () -> OkHttpClient) :
        this(scope, diskCache, downloadImage = VideoStoryboard.downloader(client))

    private val images = diskCache.timelineImages
    private val frames = VideoTimelineFrames(diskCache)
    private val extractRemoteFrame = extractRemoteFrame ?: frames::remoteFrame
    private val mutableState = MutableStateFlow(VideoFramePreviewState())
    val state = mutableState.asStateFlow()
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val sheets = object : LruCache<HttpUrl, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: HttpUrl, value: ByteArray) = value.size
    }

    private class Media(
        val key: String,
        val local: File?,
        val cachedKey: String?,
        val coarseInterval: Long,
        var storyboard: VideoStoryboard?,
        var loadThumbnails: (suspend () -> List<VideoThumbnail>?)?,
        val address: String,
        val duration: Long,
        val headers: Map<String, String>,
    ) {
        val triedImages = mutableSetOf<HttpUrl>()
        var nextPrefetchAt = 0L
        var coarseCursor = 0L
        var nextGenerationAt = 0L
        var consecutiveFailures = 0
        val failedSegments = mutableMapOf<Long, Int>()
    }

    private var media: Media? = null
    private data class Target(val fine: String, val source: String?, val coarse: String)
    private data class Image(val slot: String, val nearby: Boolean)
    private data class SheetRequest(val image: HttpUrl, val bytes: Deferred<ByteArray?>)

    private var target: Target? = null
    private var previewPosition = 0L
    private var scrubActive = false
    private var refinePosition = 0L
    private var refineRevision: Int? = null
    private var refineMedia: Media? = null
    private var sourceIndex: Job? = null
    private var sheetRequest: SheetRequest? = null
    private var refine: Job? = null
    private var hls: VideoHlsCache? = null
    private var load: Job? = null
    private var save: Job? = null
    private var generate: Job? = null
    private var prefetch: Job? = null
    private val generationWorker = Dispatchers.IO.limitedParallelism(1)
    private val imageReader = Dispatchers.IO.limitedParallelism(1)

    fun open(address: String, headers: Map<String, String>, duration: Long, diskCacheKey: String?,
             thumbnails: List<VideoThumbnail>?, loadThumbnails: (suspend () -> List<VideoThumbnail>?)?) {
        val uri = Uri.parse(address)
        val local = when (uri.scheme) {
            "file" -> uri.path?.let(::File)
            null -> address.takeIf { it.startsWith("/") }?.let(::File)
            else -> null
        }
        val key = buildString {
            append(address)
            append('|').append(duration)
            local?.let { append('|').append(it.lastModified()).append('|').append(it.length()) }
            headers.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (name, value) ->
                append('|').append(name.length).append(':').append(name)
                append('|').append(value.length).append(':').append(value)
            }
        }.encodeUtf8().md5().hex()
        val coarseInterval = maxOf(9_000, (duration / 240 + 2_999) / 3_000 * 3_000)
        if (media?.key != key) {
            clear()
            media = Media(key, local, diskCacheKey, coarseInterval,
                thumbnails?.takeIf { it.isNotEmpty() }?.let { VideoStoryboard(address, it, duration) },
                loadThumbnails, address, duration, headers)
        }
    }

    fun begin(revision: Int, position: Long) {
        cancel()
        generate?.cancel()
        stopPrefetch()
        scrubActive = true
        moveTo(revision, position)
        val current = media ?: return
        if (current.storyboard == null && current.loadThumbnails != null) {
            sourceIndex = scope.launch {
                resolveStoryboard(current) ?: return@launch
                if (media === current && state.value.revision == revision) moveTo(revision, previewPosition)
            }
        }
    }

    fun move(revision: Int, position: Long) {
        if (state.value.revision == revision) moveTo(revision, position)
    }

    fun endScrub(revision: Int) {
        val current = state.value
        if (current.revision != revision) return
        scrubActive = false
        publish(revision, current.bitmap, current.nearby)
    }

    private fun moveTo(revision: Int, position: Long) {
        val current = media
        if (current == null) {
            publish(revision, null, false)
            return
        }
        previewPosition = position
        val fine = fineSlot(position)
        val source = current.storyboard?.at(position)
        val requested = Target(fine, source?.slot, coarseSlot(current, position))
        if (state.value.revision == revision && target == requested) return
        target = requested
        load?.cancel()
        if (refineMedia !== current) {
            refine?.cancel()
            refine = null
            refineMedia = current
        }
        if (sheetRequest?.image != source?.image) stopSheetRequest()

        val primary = listOfNotNull(Image(fine, false), source?.let { Image(it.slot, false) })
        val nearby = nearbySlots(current, position)
        val candidates = primary + nearby
        val memoryIndex = candidates.indexOfFirst { cache[it.slot] != null }
        val cached = candidates.getOrNull(memoryIndex)
        val previous = state.value.takeIf { it.revision == revision && it.bitmap != null }
        val cachedBitmap = cached?.let { cache[it.slot] }
        publish(revision, cachedBitmap ?: previous?.bitmap, cached?.nearby ?: (previous != null))
        if (memoryIndex == 0) {
            refine?.cancel()
            return
        }
        load = scope.launch {
            val better = withContext(imageReader) {
                val diskCandidates = if (memoryIndex < 0) candidates else candidates.take(memoryIndex)
                for (candidate in diskCandidates) {
                    ensureActive()
                    val bitmap = images.read(current.key, candidate.slot) ?: continue
                    return@withContext candidate to bitmap
                }
                null
            }
            if (!isCurrent(current, revision, requested)) return@launch
            if (better != null) {
                val (image, bitmap) = better
                cache.put(image.slot, bitmap)
                publish(revision, bitmap, image.nearby)
            }
            if (source == null || better?.first?.nearby == false || cached?.nearby == false) return@launch
            val storyboard = current.storyboard ?: return@launch
            val bytes = loadSheet(current, storyboard, source.image) ?: return@launch
            val bitmap = withContext(imageReader) { decodeImage(bytes, source.crop) } ?: return@launch
            if (!isCurrent(current, revision, requested)) return@launch
            cache.put(source.slot, bitmap)
            publish(revision, bitmap, false)
            withContext(imageReader) { images.write(current.key, source.slot, bitmap) }
        }
        if (cached?.nearby != false) {
            refinePosition = position
            refineRevision = revision
            if (refine?.isActive != true) {
                refine = scope.launch {
                    var failures = 0
                    refineLoop@ while (isActive) {
                        delay(if (failures == 0) REFINE_SETTLE_MS else REFINE_RETRY_MS)
                        val targetPosition = refinePosition
                        val targetRevision = refineRevision ?: break@refineLoop
                        if (media !== current || state.value.revision != targetRevision) break@refineLoop
                        val frameHls = hls?.frameAt(targetPosition)
                        val bitmap = withContext(generationWorker) {
                            ensureActive()
                            val frame = current.local?.let { frames.fileFrame(it, targetPosition) }
                                ?: current.cachedKey?.let { frames.cachedFrame(it, targetPosition) }
                                ?: frameHls?.let {
                                    frames.diskFrame(it.init, it.segment, targetPosition - it.startMs)
                                }
                                ?: extractRemoteFrame(current.address, current.headers, targetPosition)
                                ?: return@withContext null
                            if (!isActive) {
                                frame.recycle()
                                ensureActive()
                            }
                            images.write(current.key, fineSlot(targetPosition), frame)
                            frame
                        }
                        if (bitmap == null) {
                            failures++
                            if (failures >= 3) break@refineLoop
                            continue@refineLoop
                        }
                        failures = 0
                        if (!isActive || media !== current || state.value.revision != targetRevision) {
                            bitmap.recycle()
                            break@refineLoop
                        }
                        cache.put(fineSlot(targetPosition), bitmap)
                        if (refinePosition == targetPosition || state.value.nearby) {
                            load?.cancel()
                            publish(targetRevision, bitmap, false)
                        }
                        if (refinePosition == targetPosition) break@refineLoop
                    }
                }
            }
        }
    }

    private fun publish(revision: Int, bitmap: Bitmap?, nearby: Boolean) {
        mutableState.value = VideoFramePreviewState(revision, bitmap, nearby, scrubActive)
    }

    private fun isCurrent(current: Media, revision: Int, requested: Target) =
        media === current && state.value.revision == revision && target == requested

    private suspend fun loadSheet(current: Media, storyboard: VideoStoryboard, image: HttpUrl): ByteArray? {
        sheets[image]?.let { return it }
        // Keep a sheet download alive while the finger moves between its tiles.
        val pending = sheetRequest?.takeIf { it.image == image } ?: SheetRequest(image, scope.async {
            downloadImage(storyboardRequest(current, storyboard, image))?.also {
                if (media === current) sheets.put(image, it)
            }
        }).also { sheetRequest = it }
        return pending.bytes.await()
    }

    private fun stopSheetRequest() {
        sheetRequest?.bytes?.cancel()
        sheetRequest = null
    }

    private fun nearbySlots(media: Media, position: Long): List<Image> {
        val candidates = mutableListOf<Pair<String, Long>>()
        val fine = position / FINE_MS
        for (bucket in (fine - 5).coerceAtLeast(0)..fine + 5) {
            if (bucket == fine || bucket * FINE_MS >= media.duration) continue
            val distance = kotlin.math.abs(position - (bucket * FINE_MS + FINE_MS / 2))
            // Include the maximum within-bucket error when enforcing the distance limit.
            if (distance + FINE_MS / 2 <= MAX_NEARBY_MS) candidates += "f$bucket" to distance
        }
        val coarse = position / media.coarseInterval
        for (bucket in (coarse - 1).coerceAtLeast(0)..coarse + 1) {
            val time = bucket * media.coarseInterval
            if (time >= media.duration) continue
            val distance = kotlin.math.abs(position - time)
            if (distance <= MAX_NEARBY_MS) candidates += coarseSlot(media, time) to distance
        }
        return candidates.sortedBy { it.second }.map { Image(it.first, true) }
    }

    val hasMedia get() = media != null

    fun sample(position: Long, capture: () -> Bitmap?) {
        val current = media ?: return
        if (state.value.visible) return
        val slot = fineSlot(position)
        if (cache[slot] != null) return
        val frame = runCatching(capture).getOrNull() ?: return
        cache.put(slot, frame)
        if (save?.isActive != true) {
            save = scope.launch(Dispatchers.IO) {
                images.write(current.key, slot, frame)
            }
        }
    }

    fun fill(duration: Long, segments: Pair<AdPreviewSegments, HlsMediaPlaylist>?, diskHls: VideoHlsCache?) {
        hls = diskHls
        val current = media ?: return
        if (state.value.visible || generate?.isActive == true ||
            (current.consecutiveFailures >= 3 || current.local == null && current.cachedKey == null) && segments == null && diskHls == null) return
        val now = SystemClock.elapsedRealtime()
        if (now < current.nextGenerationAt) return
        current.nextGenerationAt = now + 1_500
        generate = scope.launch {
            val result = withContext(generationWorker) {
                val interval = current.coarseInterval
                if (diskHls != null) {
                    val total = (duration - 1) / interval + 1
                    val groups = minOf(12, total)
                    val stride = (total + groups - 1) / groups
                    val count = groups * stride
                    repeat(count.toInt()) {
                        ensureActive()
                        val cursor = current.coarseCursor++ % count
                        val at = ((cursor % groups) * stride + cursor / groups) * interval
                        if (at >= duration || current.failedSegments.getOrDefault(at, 0) >= 2) return@repeat
                        val slot = coarseSlot(current, at)
                        if (images.contains(current.key, slot)) return@repeat
                        val frame = diskHls.frameAt(at) ?: return@repeat
                        if (!frames.canReadSegment(frame)) return@repeat
                        val bitmap = frames.diskFrame(frame.init, frame.segment, at - frame.startMs)
                        if (bitmap == null) {
                            current.failedSegments[at] = current.failedSegments.getOrDefault(at, 0) + 1
                            return@withContext null
                        }
                        ensureActive()
                        images.write(current.key, slot, bitmap)
                        return@withContext slot to bitmap
                    }
                }
                val segment = segments?.let { (store, playlist) ->
                    store.frameSegment(playlist, 3_000) {
                        current.failedSegments.getOrDefault(it, 0) < 2 &&
                            !images.contains(current.key, fineSlot(it))
                    }
                }
                if (segment != null) {
                    val slot = fineSlot(segment.position)
                    val bitmap = frames.segmentFrame(segment.init, segment.media, segment.offset)
                    if (bitmap == null) {
                        current.failedSegments[segment.position] = (current.failedSegments[segment.position] ?: 0) + 1
                        return@withContext null
                    }
                    ensureActive()
                    images.write(current.key, slot, bitmap)
                    return@withContext slot to bitmap
                }
                if (segments != null || current.consecutiveFailures >= 3 || current.local == null &&
                    (current.cachedKey == null || !frames.canReadCache(current.cachedKey))) return@withContext null
                val total = (duration - 1) / interval + 1
                val groups = minOf(12, total)
                val stride = (total + groups - 1) / groups
                // Visit distant regions first, then fill the gaps.
                while (current.coarseCursor < groups * stride) {
                    val cursor = current.coarseCursor
                    val at = ((cursor % groups) * stride + cursor / groups) * interval
                    if (at >= duration) {
                        current.coarseCursor++
                        continue
                    }
                    val slot = coarseSlot(current, at)
                    if (images.contains(current.key, slot)) {
                        current.coarseCursor++
                        continue
                    }
                    val bitmap = current.local?.let { frames.fileFrame(it, at) }
                        ?: current.cachedKey?.let { frames.cachedFrame(it, at) }
                    ensureActive()
                    current.coarseCursor++
                    if (bitmap == null) {
                        current.consecutiveFailures++
                        return@withContext null
                    }
                    current.consecutiveFailures = 0
                    images.write(current.key, slot, bitmap)
                    return@withContext slot to bitmap
                }
                null
            } ?: return@launch
            if (media === current) cache.put(result.first, result.second)
        }
    }

    fun prefetchSource() {
        val current = media ?: return
        if (current.storyboard == null && current.loadThumbnails == null) return
        if (state.value.visible || prefetch?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now < current.nextPrefetchAt) return
        current.nextPrefetchAt = now + 1_500
        prefetch = scope.launch {
            val storyboard = resolveStoryboard(current) ?: return@launch
            val next = withContext(Dispatchers.IO) {
                storyboard.images.entries.firstOrNull { (image, tiles) ->
                    image !in current.triedImages && tiles.any { !images.contains(current.key, it.slot) }
                }
            } ?: return@launch
            val bytes = sheets[next.key] ?: downloadImage(storyboardRequest(current, storyboard, next.key))
                ?.also { sheets.put(next.key, it) }
            if (bytes != null) withContext(Dispatchers.IO) {
                for (tile in next.value) {
                    ensureActive()
                    if (images.contains(current.key, tile.slot)) continue
                    val decoded = decodeImage(bytes, tile.crop) ?: continue
                    images.write(current.key, tile.slot, decoded)
                    decoded.recycle()
                }
            }
            current.triedImages.add(next.key)
        }
    }

    private suspend fun resolveStoryboard(current: Media): VideoStoryboard? {
        current.storyboard?.let { return it }
        val load = current.loadThumbnails ?: return null
        val thumbnails = try {
            withTimeoutOrNull(8_000) { withContext(Dispatchers.IO) { load() } }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        current.loadThumbnails = null
        return thumbnails?.let { VideoStoryboard(current.address, it, current.duration) }
            ?.also { current.storyboard = it }
    }

    private fun storyboardRequest(current: Media, storyboard: VideoStoryboard, image: HttpUrl): Request {
        val request = Request.Builder().url(image)
        if (storyboard.sameOrigin(image)) {
            current.headers.forEach { (name, value) ->
                if (name.lowercase() in storyboardHeaders) runCatching { request.header(name, value) }
            }
        }
        return request.build()
    }

    fun stopPrefetch() {
        prefetch?.cancel()
    }

    fun cancel(revision: Int? = null) {
        if (revision != null && state.value.revision != revision) return
        load?.cancel()
        load = null
        refine?.cancel()
        refine = null
        refineMedia = null
        refineRevision = null
        scrubActive = false
        sourceIndex?.cancel()
        sourceIndex = null
        stopSheetRequest()
        target = null
        mutableState.value = VideoFramePreviewState()
    }

    fun clear() {
        cancel()
        generate?.cancel()
        stopPrefetch()
        media = null
        hls = null
        cache.evictAll()
        sheets.evictAll()
    }

    private companion object {
        const val FINE_MS = 3_000L
        const val MAX_NEARBY_MS = 15_000L
        const val REFINE_SETTLE_MS = 140L
        const val REFINE_RETRY_MS = 600L
        val storyboardHeaders = setOf("authorization", "cookie", "origin", "referer", "user-agent")
    }

    private fun fineSlot(position: Long) = "f${position / FINE_MS}"
    private fun coarseSlot(media: Media, position: Long) = "c${media.coarseInterval}_${position / media.coarseInterval}"
}
