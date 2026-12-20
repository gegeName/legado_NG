@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.legado.features.runtime.repo

import io.legado.features.runtime.ExtensionException
import io.legado.features.runtime.model.MangaExtension
import io.legado.features.runtime.model.MangaExtensionRepo
import io.legado.features.runtime.model.NetworkExtensionStore
import io.legado.features.runtime.model.NetworkLegacyExtension
import io.legado.features.runtime.model.NetworkRepoInfo
import io.legado.features.runtime.model.toAvailable
import io.legado.features.runtime.runtimeHttpClient
import io.legado.features.runtime.RuntimeFilesJsonStore
import io.legado.features.runtime.RuntimeJson as GSON
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.zip.GZIPInputStream
import io.legado.features.runtime.withRuntimeResponse
import io.legado.features.runtime.readBounded

internal object RepoHelper {

    private const val INDEX_FILE_NAME = "mangaExtensionIndex.json"
    private const val REPO_FILE_SUFFIX = "repo.json"

    private val INDEX_URL_REGEX = Regex("""^https://.*/index\.(min\.json|pb)$""")

    fun normalizeIndexUrl(raw: String): String {
        val input = raw.trim().ifEmpty { throw ExtensionException("仓库地址为空") }
        val parsed = input.toHttpUrlOrNull()
            ?: throw ExtensionException("仓库地址无效: $input")
        val url = if (parsed.encodedPath.endsWith("/repo.json")) {
            parsed.newBuilder().setPathSegment(parsed.pathSize - 1, "index.min.json").build().toString()
        } else parsed.toString()
        if (!INDEX_URL_REGEX.matches(url)) {
            throw ExtensionException("仓库地址须完整指向 repo.json、index.min.json 或 index.pb: $input")
        }
        return url
    }

    suspend fun fetchRepoMeta(indexUrl: String): Pair<String, String> {
        val body = decompressIfGzipped(httpGetBytes(indexUrl))
        val first = body.firstOrNull { !it.toInt().toChar().isWhitespace() }
        if (first == '{'.code.toByte()) {
            val store = decodeJsonStore(body, indexUrl)
            if (store.name.isNotBlank() && store.signingKey.isNotBlank()) {
                return store.name to store.signingKey
            }
        } else if (first != '['.code.toByte()) {
            val store = decodeProtoStore(body, indexUrl)
            if (store.name.isNotBlank() && store.signingKey.isNotBlank()) {
                return store.name to store.signingKey
            }
        }

        val repoJsonUrl = indexUrl.substringBeforeLast('/') + "/" + REPO_FILE_SUFFIX
        val legacyBody = httpGetBytes(repoJsonUrl)
        val info = runCatching { GSON.decodeFromString(NetworkRepoInfo.serializer(), legacyBody.decodeToString()) }
            .getOrElse { throw ExtensionException("仓库元信息解析失败: $repoJsonUrl") }
        info.indexV2?.let { next -> return fetchRepoMeta(normalizeIndexUrl(next)) }
        val meta = info.meta ?: throw ExtensionException("仓库元信息缺失: $repoJsonUrl")
        return meta.name to meta.signingKeyFingerprint
    }

    suspend fun fetchIndex(repo: MangaExtensionRepo): List<MangaExtension.Available> {
        val bytes = decompressIfGzipped(httpGetBytes(repo.indexUrl))
        val first = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() }
        val items = when (first) {
            '['.code.toByte() -> parseLegacyIndex(repo, bytes)
            '{'.code.toByte() -> parseJsonIndex(repo, bytes)
            else -> parseProtoIndex(repo, bytes)
        }
        if (items.isEmpty()) {
            throw ExtensionException("扩展索引为空: ${repo.name}")
        }
        return items
    }

    private fun parseLegacyIndex(
        repo: MangaExtensionRepo,
        bytes: ByteArray,
    ): List<MangaExtension.Available> {
        val items = runCatching {
            GSON.decodeFromString(ListSerializer(NetworkLegacyExtension.serializer()), bytes.decodeToString())
        }.getOrElse { throw ExtensionException("扩展索引解析失败: ${repo.name}") }
        return items.map { it.toAvailable(repo) }
    }

    private suspend fun parseProtoIndex(
        repo: MangaExtensionRepo,
        bytes: ByteArray,
    ): List<MangaExtension.Available> {
        val store = decodeProtoStore(bytes, repo.name)
        return parseStoreIndex(repo, store)
    }

    private suspend fun parseJsonIndex(
        repo: MangaExtensionRepo,
        bytes: ByteArray,
    ): List<MangaExtension.Available> {
        val store = decodeJsonStore(bytes, repo.name)
        return parseStoreIndex(repo, store)
    }

    private suspend fun parseStoreIndex(
        repo: MangaExtensionRepo,
        store: NetworkExtensionStore,
    ): List<MangaExtension.Available> {
        store.extensionList?.let { return it.toAvailable(repo) }
        val listUrl = store.extensionListUrl?.takeIf(String::isNotBlank)
            ?: throw ExtensionException("扩展仓库缺少 extensionList/extensionListUrl: ${repo.name}")
        val bytes = decompressIfGzipped(httpGetBytes(listUrl))
        val first = bytes.firstOrNull { !it.toInt().toChar().isWhitespace() }
        return when (first) {
            '{'.code.toByte() -> {
                val list = runCatching {
                    GSON.decodeFromString(NetworkExtensionStore.ExtensionList.serializer(), bytes.decodeToString())
                }.getOrElse {
                    val nested = decodeJsonStore(bytes, listUrl)
                    nested.extensionList
                }
                list?.toAvailable(repo).orEmpty()
            }
            else -> runCatching {
                ProtoBuf.decodeFromByteArray<NetworkExtensionStore.ExtensionList>(bytes).toAvailable(repo)
            }.getOrElse { throw ExtensionException("扩展列表解析失败: ${repo.name}") }
        }
    }

    private fun decodeJsonStore(bytes: ByteArray, source: String): NetworkExtensionStore = runCatching {
        GSON.decodeFromString(NetworkExtensionStore.serializer(), bytes.decodeToString())
    }.getOrElse { throw ExtensionException("新版 JSON 仓库解析失败: $source") }

    private fun decodeProtoStore(bytes: ByteArray, source: String): NetworkExtensionStore = runCatching {
        ProtoBuf.decodeFromByteArray<NetworkExtensionStore>(bytes)
    }.getOrElse { throw ExtensionException("扩展索引解析失败 (protobuf): $source") }

    private fun decompressIfGzipped(bytes: ByteArray): ByteArray {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return GZIPInputStream(bytes.inputStream()).use { it.readBounded(MAX_INDEX_BYTES) }
    }

    fun loadCachedIndex(): List<MangaExtension.Available> {
        val json = RuntimeFilesJsonStore.readText(INDEX_FILE_NAME) ?: return emptyList()
        return runCatching {
            GSON.decodeFromString(ListSerializer(MangaExtension.Available.serializer()), json)
        }.getOrNull().orEmpty()
    }

    fun saveCachedIndex(list: List<MangaExtension.Available>) {
        RuntimeFilesJsonStore.writeText(
            INDEX_FILE_NAME,
            GSON.encodeToString(ListSerializer(MangaExtension.Available.serializer()), list),
        )
    }

    private const val MAX_INDEX_BYTES = 32 * 1024 * 1024

    private suspend fun httpGetBytes(url: String): ByteArray {
        val request = Request.Builder().url(url).build()
        return withRuntimeResponse(request) { response ->
            response.body.byteStream().use { it.readBounded(MAX_INDEX_BYTES) }
        }
    }
}

