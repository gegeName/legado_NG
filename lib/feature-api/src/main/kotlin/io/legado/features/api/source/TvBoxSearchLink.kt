package io.legado.features.api.source

object TvBoxSearchLink {
    private const val PREFIX = "msearch:"
    private const val SEPARATOR = "###"

    fun isRedirect(id: String): Boolean = id.startsWith(PREFIX)

    fun query(id: String): String? = id.takeIf(::isRedirect)
        ?.removePrefix(PREFIX)
        ?.removePrefix(SEPARATOR)
        ?.substringBefore(SEPARATOR)
        ?.trim()
        ?.takeIf(String::isNotEmpty)

    fun sourceKey(origin: String): SourceKey? {
        if (!origin.startsWith("feature-source://tvbox/") && !origin.startsWith("tvbox://")) {
            return null
        }
        return runCatching { PluginUris.source(origin, ContentKind.VIDEO) }.getOrNull()
    }

    fun redirectId(bookUrl: String, origin: String): String? {
        val key = sourceKey(origin) ?: return null
        return runCatching { PluginUris.original(bookUrl, key) }.getOrNull()?.takeIf(::isRedirect)
    }
}
