package io.legado.features.adapter

import io.legado.features.api.source.SourceKey
import io.legado.features.api.source.SourceProvider
import io.legado.features.api.source.FilterSession
import io.legado.features.api.source.ResolvedSourceResource
import io.legado.features.api.host.ConfigPort
import io.legado.features.runtime.SourceFilterStore
import io.legado.features.mihon.translateSourceLabelToChinese

/** One source router serves all existing NG hooks. */
object SourceFeatures {
    private var config: ConfigPort? = null
    fun configure(config: ConfigPort) { this.config = config }
    fun translateLabel(text: String): String = translateSourceLabelToChinese(text)
    suspend fun filters(key: SourceKey, search: Boolean = false): FilterSession {
        val provider = provider(key)
        val session = if (search) provider.searchFilters(key) else provider.filters(key)
        try { return config?.let { SourceFilterStore(it).apply(session) } ?: session }
        catch (e: Throwable) { session.close(); throw e }
    }
    fun saveFilters(session: FilterSession) = SourceFilterStore(checkNotNull(config)).save(session)
    suspend fun resolve(key: SourceKey, url: String): ResolvedSourceResource? = provider(key).resolve(key, url)
    fun provider(key: SourceKey): SourceProvider = when (key.provider) {
        "tvbox" -> TvBoxFeatures.provider()
        else -> ExtensionFeatures.provider(key)
    }
}
