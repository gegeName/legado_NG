package io.legado.features.mihon

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ResolvableSource
import eu.kanade.tachiyomi.source.model.*
import eu.kanade.tachiyomi.source.online.HttpSource
import io.legado.features.api.source.*
import io.legado.features.runtime.ExtensionRuntime
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class MihonProvider(
    private val resolve: suspend (Long) -> Source? = { ExtensionRuntime.awaitInitialized(); ExtensionRuntime.getSource(it) },
    private val list: suspend () -> List<Source> = { ExtensionRuntime.awaitInitialized(); ExtensionRuntime.getAllSources() },
) : SourceProvider {
    override val provider = "mihon"
    private data class UpdateLock(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val locks = mutableMapOf<Pair<Long, String>, UpdateLock>()
    private suspend fun source(key: SourceKey): Source {
        require(key.provider == provider && key.contentKind == ContentKind.MANGA)
        currentCoroutineContext().ensureActive()
        return resolve(key.nativeId.toLong()) ?: error("漫画扩展未加载：${key.nativeId}")
    }
    override suspend fun sources() = list().map { s -> SourceDescriptor(SourceKey(provider, ContentKind.MANGA, s.id.toString()), s.name, (s as? CatalogueSource)?.lang.orEmpty(), ExtensionRuntime.isSourceEnabled(s.id), s.supportsLatest) }
    override suspend fun filters(source: SourceKey): FilterSession = MangaFilters(source, source(source).getFilterList())
    override suspend fun preferences(source: SourceKey): SourcePreferenceSession? {
        val configurable = source(source) as? eu.kanade.tachiyomi.source.ConfigurableSource ?: return null
        return withContext(Dispatchers.Main) {
            io.legado.features.runtime.ExtensionPreferences(io.legado.features.extensioncompat.ExtensionServices.require().application, source, configurable::setupPreferenceScreen)
        }
    }
    private fun filters(key: SourceKey, session: FilterSession): MangaFilters {
        require(session.source == key && session is MangaFilters) { "筛选会话与源不匹配" }
        return session
    }
    override suspend fun search(source: SourceKey, query: String, page: Int, filters: FilterSession): CatalogPage {
        require(page > 0)
        val s = source(source)
        return filters(source, filters).use { s.getSearchManga(page, query, it).catalog(source) }
    }
    override suspend fun discover(source: SourceKey, section: CatalogSection, page: Int, filters: FilterSession): CatalogPage {
        require(page > 0)
        val s = source(source)
        return filters(source, filters).use {
            when (section) {
                CatalogSection.POPULAR -> s.getPopularManga(page)
                CatalogSection.LATEST -> if (s.supportsLatest) s.getLatestUpdates(page) else MangasPage(emptyList(), false)
                CatalogSection.FILTER -> s.getSearchManga(page, "", it)
            }.catalog(source)
        }
    }
    private fun MangasPage.catalog(key: SourceKey) = CatalogPage(mangas.map { it.catalog(key) }, hasNextPage)
    private fun SManga.catalog(key: SourceKey) = CatalogItem(
        id = url,
        title = title,
        author = author,
        cover = thumbnail_url?.let { PluginUris.image(ImageReference(key, 0, "", it)) },
        description = description,
        genre = genre,
        metadata = memo.toString(),
        altTitles = altTitles,
        banner = banner?.let { PluginUris.image(ImageReference(key, 0, "", it)) },
        language = language,
        originalLanguage = originalLanguage,
        contentRating = contentRating?.name,
        rating = rating?.let { SourceRating(it.score, it.votes) },
        genres = genres,
        externalLinks = externalLinks.map { SourceExternalLink(it.label, it.url, it.language) },
        extraInfo = extraInfo.map { SourceExtraInfo(it.label, it.value) },
        trackers = trackers.mapKeys { it.key.name },
        stats = SourceStats(stats.views, stats.likes, stats.followers),
        readingMode = readingMode?.name,
    )
    private fun CatalogItem.manga(key: SourceKey) = SManga.create().also {
        it.url = id; it.title = title; it.author = author; it.description = description; it.genre = genre
        it.thumbnail_url = cover?.let { url -> PluginUris.image(url)?.imageUrl ?: url }
        it.altTitles = altTitles
        it.banner = banner?.let { url -> PluginUris.image(url)?.imageUrl ?: url }
        it.language = language
        it.originalLanguage = originalLanguage
        it.contentRating = contentRating?.let { value -> runCatching { SManga.ContentRating.valueOf(value) }.getOrNull() }
        it.rating = rating?.let { value -> SManga.Rating(value.score, value.votes) }
        it.genres = genres.ifEmpty { genre.orEmpty().split(", ").filter(String::isNotBlank) }
        it.externalLinks = externalLinks.map { value -> SManga.ExternalLink(value.label, value.url, value.language) }
        it.extraInfo = extraInfo.map { value -> SManga.ExtraInfo(value.label, value.value) }
        it.trackers = trackers.mapNotNull { (name, id) -> runCatching { SManga.Tracker.valueOf(name) }.getOrNull()?.let { tracker -> tracker to id } }.toMap()
        it.stats = SManga.Stats(stats.views, stats.likes, stats.followers)
        it.readingMode = readingMode?.let { value -> runCatching { SManga.ReadingMode.valueOf(value) }.getOrNull() }
        it.memo = metadata?.let { value -> Json.parseToJsonElement(value) as JsonObject } ?: JsonObject(emptyMap())
    }
    private suspend fun update(key: SourceKey, item: CatalogItem, details: Boolean, chapters: Boolean): SMangaUpdate {
        val s = source(key)
        val lockKey = s.id to item.id
        val lock = synchronized(locks) { locks.getOrPut(lockKey) { UpdateLock() }.also { it.users++ } }
        try { return lock.mutex.withLock { s.getMangaUpdate(item.manga(key), emptyList(), details, chapters) } }
        finally { synchronized(locks) { if (--lock.users == 0) locks.remove(lockKey, lock) } }
    }
    override suspend fun details(source: SourceKey, item: CatalogItem) = update(source, item, true, false).manga.catalog(source)
    override suspend fun chapters(source: SourceKey, item: CatalogItem) = update(source, item, false, true).chapters.mapIndexed { i, c ->
        ChapterDescriptor(
            id = c.url,
            title = c.name,
            index = i,
            number = c.chapter_number,
            uploadedAt = c.date_upload,
            metadata = c.memo.toString(),
            volume = !c.volume.isNullOrBlank() && c.volume != "nan",
            numberText = c.number,
            volumeName = c.volume,
            scanlators = c.scanlators,
            language = c.language,
            contentAccess = when (c.contentAccess) {
                SChapter.ContentAccess.Open -> "open"
                SChapter.ContentAccess.Unlocked -> "unlocked"
                SChapter.ContentAccess.Locked -> "locked"
                is SChapter.ContentAccess.Scheduled -> "scheduled"
            },
            unlockAt = (c.contentAccess as? SChapter.ContentAccess.Scheduled)?.unlockAt?.toEpochMilliseconds(),
            note = c.note,
            views = c.stats.views,
            likes = c.stats.likes,
            hasMusic = c.hasMusic,
            thumbnail = c.thumbnail?.url,
        )
    }
    override suspend fun content(source: SourceKey, item: CatalogItem, chapter: ChapterDescriptor): ContentResult {
        val s = source(source)
        // Re-resolve the chapter to retain extension-specific fields and detect removed chapters.
        val c = update(source, item, false, true).chapters.firstOrNull { it.url == chapter.id } ?: error("章节已失效，请刷新目录")
        val pages = s.getPageList(c)
        check(pages.isNotEmpty()) { "扩展未返回图片" }
        return ContentResult.Images(pages.mapIndexed { index, page -> ImageReference(source, index, page.url, page.imageUrl) })
    }

    override suspend fun resolve(source: SourceKey, url: String): ResolvedSourceResource? {
        val resolver = source(source) as? ResolvableSource ?: return null
        if (!resolver.isResolvable(url)) return null
        return when (val result = resolver.resolve(url)) {
            is ResolvableSource.Resource.Manga -> {
                val manga = result.manga.catalog(source)
                val chapter = result.chapter?.let { c ->
                    ChapterDescriptor(c.url, c.name, 0, c.chapter_number, c.date_upload, c.memo.toString(), numberText = c.number)
                }
                ResolvedSourceResource(manga, chapter)
            }
        }
    }
    @OptIn(InternalCoroutinesApi::class)
    suspend fun openImage(ref: ImageReference): ImageStream {
        val s = source(ref.source) as? HttpSource ?: error("此扩展不支持 HTTP 图片")
        val context = currentCoroutineContext()
        val page = Page(ref.index, ref.pageUrl, ref.imageUrl)
        if (page.imageUrl.isNullOrBlank()) {
            check(page.url.isNotBlank()) { "扩展图片页地址为空" }
            page.imageUrl = s.getImageUrl(page)
        }
        val response = s.getImage(page)
        val registration = context[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { if (it != null) closeResponseAsync(response) }
        try {
            context.ensureActive()
            check(response.isSuccessful) { "图片 HTTP ${response.code}" }
            return object : ImageStream {
                override val stream = response.body.byteStream()
                override val length = response.body.contentLength()
                override fun close() { registration?.dispose(); closeResponseAsync(response) }
            }
        } catch (e: Throwable) { registration?.dispose(); closeResponseAsync(response); throw e }
    }

    private fun closeResponseAsync(response: okhttp3.Response) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { response.close() }
        }
    }
}
