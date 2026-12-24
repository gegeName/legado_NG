package io.legado.features.playback

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import io.legado.features.adskip.UserAdTextRule
import io.legado.features.adskip.UserAdTextRuleFormatException
import io.legado.features.adskip.UserAdTextRuleParser
import io.legado.features.adskip.UserAdTextRuleSet
import io.legado.features.adskip.UserAdTextRuleSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** An app-private, atomic last-valid snapshot. The original document is never edited. */
internal class VideoAdTextRuleStore private constructor(context: Context) {
    private data class Saved(
        val json: ByteArray, val uri: Uri?, val enabled: Boolean, val name: String, val loadedAtMs: Long,
        val hasLocalChanges: Boolean = false,
    )

    data class Status(
        val snapshot: UserAdTextRuleSnapshot,
        val sourceName: String? = null,
        val loadedAtMs: Long? = null,
        val canReload: Boolean = false,
        val editableRules: List<UserAdTextRule> = emptyList(),
        val hasLocalChanges: Boolean = false,
    )

    val playbackRecords = VideoAdPlaybackRecords()
    private val options = context.getSharedPreferences("video_ad_rules_options", Context.MODE_PRIVATE)
    private val mutableFastReuse = MutableStateFlow(options.getBoolean("fast_reuse", false))
    val fastReuse = mutableFastReuse.asStateFlow()
    private val mutableRecordingEnabled = MutableStateFlow(options.getBoolean("recording_enabled", true))
    val recordingEnabled = mutableRecordingEnabled.asStateFlow()
    fun setRecordingEnabled(enabled: Boolean) {
        options.edit().putBoolean("recording_enabled", enabled).apply()
        mutableRecordingEnabled.value = enabled
        playbackRecords.setRecordingEnabled(enabled)
    }

    fun setFastReuse(enabled: Boolean) {
        options.edit().putBoolean("fast_reuse", enabled).apply()
        mutableFastReuse.value = enabled
    }
    private val resolver = context.contentResolver

    private val file = AtomicFile(File(context.noBackupFilesDir, "video-ad-text-rules-v1"))
    private val lock = Mutex()
    private var initialized = false
    private var saved: Saved? = null
    private val mutableStatus = MutableStateFlow(Status(UserAdTextRuleSnapshot(0, UserAdTextRuleSet.EMPTY, false)))
    val status = mutableStatus.asStateFlow()
    val snapshot get() = status.value.snapshot
    internal val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    init {
        playbackRecords.setRecordingEnabled(mutableRecordingEnabled.value)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { lock.withLock { initialize() } }
    }

    suspend fun import(uri: Uri, replaceLocalChanges: Boolean) = update {
        checkReplacement(replaceLocalChanges)
        install(uri)
    }

    suspend fun reload(replaceLocalChanges: Boolean) = update {
        checkReplacement(replaceLocalChanges)
        val uri = saved?.uri ?: throw IllegalArgumentException("请重新选择规则文件")
        install(uri)
    }

    suspend fun saveRule(originalId: String?, rule: UserAdTextRule) = changeRules { rules ->
        if (originalId == null) rules.add(rule) else rules[rules.indexOfRule(originalId)] = rule
    }

    suspend fun setRuleEnabled(id: String, enabled: Boolean) = changeRules { rules ->
        val index = rules.indexOfRule(id)
        rules[index] = rules[index].copy(enabled = enabled)
    }

    suspend fun deleteRule(id: String) = changeRules { rules ->
        rules.removeAt(rules.indexOfRule(id))
    }

    private fun List<UserAdTextRule>.indexOfRule(id: String): Int = indexOfFirst { it.id == id }.also {
        if (it < 0) throw UserAdTextRuleFormatException("规则", "此规则已不存在")
    }

    private suspend fun changeRules(edit: (MutableList<UserAdTextRule>) -> Unit) = update {
        val editable = status.value.editableRules.toMutableList().apply(edit)
        val json = UserAdTextRuleParser.encode(UserAdTextRuleSet(editable))
        val rules = UserAdTextRuleParser.parse(json)
        val bytes = json.toByteArray(Charsets.UTF_8)
        val now = System.currentTimeMillis()
        val value = saved?.copy(json = bytes, loadedAtMs = now, hasLocalChanges = true)
            ?: Saved(bytes, null, false, "应用内规则", now, hasLocalChanges = true)
        persist(value, rules, editable.toList())
    }

    private fun checkReplacement(confirmed: Boolean) {
        if (saved?.hasLocalChanges == true && !confirmed) {
            throw UserAdTextRuleFormatException("规则", "存在应用内修改，请确认后再覆盖")
        }
    }

    suspend fun exportTemplate(uri: Uri) = withContext(Dispatchers.IO) {
        export(uri, UserAdTextRuleParser.TEMPLATE_JSON.toByteArray(Charsets.UTF_8))
    }

    suspend fun exportCurrent(uri: Uri) = update {
        export(uri, saved?.json ?: throw IllegalArgumentException("没有规则可导出"))
    }

    private fun export(uri: Uri, json: ByteArray) {
        resolver.openOutputStream(uri)?.use { it.write(json) }
            ?: throw IllegalArgumentException("无法写入规则文件")
    }

    private suspend fun <T> update(action: () -> T) = withContext(Dispatchers.IO) {
        lock.withLock { initialize(); action() }
    }

    private fun initialize() {
        if (initialized) return
        initialized = true
        try {
            DataInputStream(file.openRead()).use { input ->
                val enabled = input.readBoolean()
                val uri = input.readUTF().takeIf(String::isNotEmpty)?.let(Uri::parse)
                val name = input.readUTF()
                val loadedAtMs = input.readLong()
                val length = input.readInt()
                require(length in 1..UserAdTextRuleParser.MAX_FILE_BYTES)
                val bytes = ByteArray(length).also { input.readFully(it) }
                val json = decode(bytes)
                val rules = UserAdTextRuleParser.parse(json)
                val editable = UserAdTextRuleParser.parseForEditing(json).rules
                val hasLocalChanges = input.read() == 1 // Older snapshots end immediately after the JSON.
                publish(Saved(bytes, uri, enabled, name, loadedAtMs, hasLocalChanges), rules, editable)
            }
        } catch (_: Exception) {
            // A missing or corrupt private snapshot leaves the old playback path untouched.
        }
    }

    private fun install(uri: Uri): Boolean {
        val bytes = resolver.openInputStream(uri)?.use(::readBounded)
            ?: throw FileNotFoundException("规则文件不可读")
        val json = decode(bytes)
        val rules = UserAdTextRuleParser.parse(json)
        val editable = UserAdTextRuleParser.parseForEditing(json).rules
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { row ->
                if (row.moveToFirst()) row.getString(0) else null
            }
        }.getOrNull()?.take(100)?.filterNot(Char::isISOControl)?.takeIf(String::isNotBlank) ?: "所选文件"
        val alreadyGranted = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        val grantTaken = !alreadyGranted && runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.isSuccess
        try {
            val source = uri.takeIf { alreadyGranted || grantTaken }
            persist(Saved(bytes, source, saved?.enabled ?: false, name, System.currentTimeMillis()), rules, editable)
            return source != null
        } catch (error: Exception) {
            if (grantTaken) runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            throw error
        }
    }

    private fun persist(value: Saved, rules: UserAdTextRuleSet, editable: List<UserAdTextRule>) {
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream)
            output.writeBoolean(value.enabled)
            output.writeUTF(value.uri?.toString().orEmpty())
            output.writeUTF(value.name)
            output.writeLong(value.loadedAtMs)
            output.writeInt(value.json.size)
            output.write(value.json)
            output.writeBoolean(value.hasLocalChanges)
            output.flush()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        publish(value, rules, editable)
    }

    private fun publish(value: Saved, rules: UserAdTextRuleSet, editable: List<UserAdTextRule>) {
        saved = value
        mutableStatus.value = Status(
            UserAdTextRuleSnapshot(snapshot.version + 1, rules, value.enabled), value.name, value.loadedAtMs, value.uri != null,
            editable, value.hasLocalChanges,
        )
    }

    private fun readBounded(input: InputStream): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (result.size() + count > UserAdTextRuleParser.MAX_FILE_BYTES) {
                throw UserAdTextRuleFormatException("文件", "超过 64 KiB")
            }
            result.write(buffer, 0, count)
        }
        return result.toByteArray()
    }

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw UserAdTextRuleFormatException("文件", "必须使用 UTF-8 编码")
    }

    companion object {
        @Volatile private var instance: VideoAdTextRuleStore? = null

        fun get(context: Context): VideoAdTextRuleStore = instance ?: synchronized(this) {
            instance ?: VideoAdTextRuleStore(context.applicationContext).also { instance = it }
        }
    }
}
