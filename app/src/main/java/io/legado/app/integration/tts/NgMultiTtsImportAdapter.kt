package io.legado.app.integration.tts

import android.content.Context
import android.net.Uri
import io.legado.app.help.tts.TtsEngineSetting
import io.legado.app.help.tts.TtsEngineStore
import io.legado.app.help.tts.TtsEngineType
import io.legado.app.help.tts.TtsEngineImportConflictAction
import io.legado.app.help.tts.TtsVoice
import io.legado.app.integration.FeatureBootstrap
import io.legado.app.utils.GSON
import io.legado.features.api.tts.ImportedVoice
import io.legado.features.api.tts.MultiTtsImportFile
import kotlinx.coroutines.ensureActive
import io.legado.features.api.tts.MultiTtsImportResult
import io.legado.features.api.tts.ScriptEngineDraft
import kotlin.coroutines.CoroutineContext

/** Host URI access and app persistence mapping; parsing and import policy live in lib. */
object NgMultiTtsImportAdapter {
    fun readUri(uri: Uri, host: Context, context: CoroutineContext): MultiTtsImportFile {
        val input = if (uri.scheme == "content") host.contentResolver.openInputStream(uri)
        else io.legado.app.utils.RealPathUtil.getPath(host, uri)?.let { java.io.FileInputStream(it) }
        return (input ?: error("打开文件失败")).use { stream ->
            FeatureBootstrap.features.readMultiTtsImport(stream, checkCancelled = { context.ensureActive() })
        }
    }

    data class ImportPayload(val content: String, val conflictAction: TtsEngineImportConflictAction)

    fun importPayload(preview: MultiTtsImportResult, mergeExisting: Boolean): ImportPayload {
        val drafts = FeatureBootstrap.features.prepareMultiTtsImport(
            preview = preview,
            mergeExisting = mergeExisting,
            independentNamespace = java.util.UUID.randomUUID().toString(),
            existingVoices = { engineId ->
                TtsEngineStore.engine(engineId)?.effectiveVoices().orEmpty().map(::toImportedVoice)
            },
        )
        val content = GSON.toJson(drafts.map(::toSetting))
        return ImportPayload(
            content = content,
            conflictAction = if (mergeExisting) TtsEngineImportConflictAction.OVERWRITE else TtsEngineImportConflictAction.ASK,
        )
    }

    fun projectCatalog(engines: List<TtsEngineSetting>) {
        engines.filter { it.id.startsWith("multitts:") && it.voices.isNotEmpty() }.forEach {
            TtsEngineStore.upsertVoiceList(it.id, it.voices, restartReadAloud = false)
        }
    }

    internal fun toSetting(draft: ScriptEngineDraft) = TtsEngineSetting(
        id = draft.id,
        name = draft.name,
        type = TtsEngineType.SCRIPT,
        script = draft.script,
        contentType = draft.contentType,
        voices = draft.voices.map { voice -> TtsVoice(voice.id, voice.name, voice.language, voice.gender, extra = GSON.toJsonTree(voice.extra).asJsonObject) },
    )

    private fun toImportedVoice(voice: TtsVoice): ImportedVoice = ImportedVoice(
        voice.id, voice.name, voice.language, voice.gender,
        voice.extra?.entrySet()?.associate { it.key to GSON.fromJson(it.value, Any::class.java) }.orEmpty(),
    )
}
