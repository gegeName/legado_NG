package io.legado.app.integration.listresult

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.legado.app.data.appDb
import io.legado.app.data.entities.SearchBook
import io.legado.app.help.CacheManager
import io.legado.app.help.config.AppConfig
import io.legado.app.help.source.SourceInteractionPolicy
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.isWifiConnect
import io.legado.features.api.source.TvBoxSearchLink
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import splitties.init.appCtx
import kotlin.time.Duration.Companion.milliseconds

@Composable
internal fun listResultCover(book: SearchBook): String? {
    book.coverUrl?.takeIf(String::isNotBlank)?.let { return it }
    if (book.bookUrl.isBlank() || book.origin.isBlank() || AppConfig.useDefaultCover ||
        TvBoxSearchLink.redirectId(book.bookUrl, book.origin) != null
    ) return null
    val wifiOnly = AppConfig.loadCoverOnlyWifi
    var cover by remember(book.origin, book.bookUrl) { mutableStateOf<String?>(null) }
    LaunchedEffect(book.origin, book.bookUrl, wifiOnly) {
        cover = loadListCover(book, wifiOnly)
    }
    return cover
}

private val requests = ListCoverRequests(SystemClock::elapsedRealtime)

private suspend fun loadListCover(result: SearchBook, wifiOnly: Boolean): String? = withContext(IO) {
    val key = "listCover:" + MD5Utils.md5Encode(result.origin + '\u0000' + result.bookUrl)
    requests.load(
        key = key,
        read = {
            appDb.searchBookDao.getSearchBook(result.bookUrl)
                ?.takeIf { it.origin == result.origin }?.coverUrl?.takeIf(String::isNotBlank)
                ?: CacheManager.getFile(key)
        },
        mayFetch = { !wifiOnly || appCtx.isWifiConnect },
        fetch = {
            withTimeoutOrNull(15_000L.milliseconds) {
                val source = appDb.bookSourceDao.getBookSource(result.origin) ?: return@withTimeoutOrNull null
                withContext(SourceInteractionPolicy(blockDialogs = true, blockMediaLaunches = true, throwOnBlocked = true)) {
                    ListResultVideoDetails.forCover(source, result).coverUrl
                }
            }
        },
        // List rows are overwritten by new search/discovery pages; keep the fallback separately.
        write = { CacheManager.putFile(key, it, 7 * 24 * 60 * 60) },
    )
}
