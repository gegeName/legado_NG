package io.legado.app.help.exoplayer

import io.legado.app.help.http.okHttpClient
import io.legado.app.utils.GSON
import io.legado.features.playback.AudioPlayback
import io.legado.features.playback.VideoDiskCache
import splitties.init.appCtx

internal val audioPlayback by lazy { AudioPlayback(appCtx, GSON) { okHttpClient } }
internal val videoDiskCache by lazy { VideoDiskCache(appCtx) }
