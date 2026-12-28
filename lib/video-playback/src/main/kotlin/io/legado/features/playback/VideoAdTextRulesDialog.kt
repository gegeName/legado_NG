package io.legado.features.playback

import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.legado.features.adskip.UserAdTextMatchMode
import io.legado.features.adskip.UserAdTextRule
import io.legado.features.adskip.UserAdTextRuleFormatException
import io.legado.features.adskip.UserAdTextRuleMatcher
import io.legado.features.adskip.UserAdTextRuleParser
import io.legado.features.adskip.UserAdTextRuleSnapshot
import io.legado.features.adskip.UserAdTextScope
import io.legado.features.adskip.UserAdTextTestResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.util.Date

private enum class RuleDialogPage { MANAGE, LIST, EDIT, DELETE, REPLACE, GUIDE, TEST, PLAYBACK_RECORDS }
private enum class RuleReplacement { IMPORT, RELOAD }

private data class RuleDialogNotice(val text: String, val error: Boolean = false)
private data class RuleTestRow(val id: String, val name: String, val detail: String, val matched: Boolean)

@Composable
fun VideoAdTextRulesDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { VideoAdTextRuleStore.get(context) }
    val info by store.status.collectAsState()
    val fastReuse by store.fastReuse.collectAsState()
    val recordingEnabled by store.recordingEnabled.collectAsState()
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(RuleDialogPage.MANAGE) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<RuleDialogNotice?>(null) }
    var selectedRule by remember { mutableStateOf<UserAdTextRule?>(null) }
    var replacement by remember { mutableStateOf(RuleReplacement.IMPORT) }
    var allowImportReplacement by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    fun goTo(target: RuleDialogPage) {
        notice = null
        page = target
    }

    fun perform(onSuccess: () -> Unit = {}, action: suspend () -> String) {
        if (busy) return
        busy = true
        notice = RuleDialogNotice("正在处理规则…")
        scope.launch {
            try {
                val message = action()
                onSuccess()
                notice = RuleDialogNotice(message)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = when (error) {
                    is UserAdTextRuleFormatException -> error.message ?: "规则格式无效"
                    is SecurityException, is FileNotFoundException -> "无法读取原文件，请重新导入。"
                    is IllegalArgumentException -> "请先选择有效的规则文件。"
                    else -> "操作未完成，原有规则已保留。"
                }
                notice = RuleDialogNotice(message, error = true)
            } finally {
                busy = false
            }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val confirmed = allowImportReplacement
        allowImportReplacement = false
        if (uri != null) perform {
            if (store.import(uri, confirmed)) "规则已导入。" else "规则已导入；更新时请重新选择文件。"
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) perform {
            store.exportTemplate(uri)
            "填写模板已导出。把示例词改成广告画面里实际出现的字，再导入此文件。"
        }
    }
    val currentExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) perform {
            store.exportCurrent(uri)
            "当前规则已导出，包含应用内修改。"
        }
    }
    fun launchPicker(launch: () -> Unit) {
        runCatching(launch).onFailure {
            notice = RuleDialogNotice("无法打开系统文件选择器。", error = true)
        }
    }

    fun replaceRules(action: RuleReplacement, confirmed: Boolean = false) {
        if (info.hasLocalChanges && !confirmed) {
            replacement = action
            goTo(RuleDialogPage.REPLACE)
            return
        }
        when (action) {
            RuleReplacement.IMPORT -> launchPicker {
                allowImportReplacement = confirmed
                importer.launch(arrayOf("*/*"))
            }
            RuleReplacement.RELOAD -> perform {
                if (store.reload(confirmed)) "规则已重新加载。" else "规则已更新；下次请重新导入。"
            }
        }
    }

    val close: () -> Unit = {
        if (!busy) when (page) {
            RuleDialogPage.MANAGE -> onDismiss()
            RuleDialogPage.EDIT, RuleDialogPage.DELETE -> goTo(RuleDialogPage.LIST)
            else -> goTo(RuleDialogPage.MANAGE)
        }
    }
    val maxDialogHeight = (LocalConfiguration.current.screenHeightDp.dp * 0.8f).coerceAtMost(640.dp)
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .widthIn(max = 446.dp)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .heightIn(max = maxDialogHeight),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            when (page) {
                RuleDialogPage.GUIDE -> RuleFieldGuide(close)
                RuleDialogPage.TEST -> RuleTester(info.snapshot.rules.rules, close)
                RuleDialogPage.PLAYBACK_RECORDS -> {
                    val playbackRecords by store.playbackRecords.state.collectAsState()
                    RulePlaybackRecords(info.snapshot, fastReuse, recordingEnabled, playbackRecords, close)
                }
                RuleDialogPage.LIST -> RuleList(
                    rules = info.editableRules,
                    listState = listState,
                    busy = busy,
                    notice = notice,
                    onBack = close,
                    onNew = { selectedRule = null; goTo(RuleDialogPage.EDIT) },
                    onToggle = { rule, enabled -> perform {
                        store.setRuleEnabled(rule.id, enabled)
                        if (enabled) "规则已启用。" else "规则已停用。"
                    } },
                    onEdit = { selectedRule = it; goTo(RuleDialogPage.EDIT) },
                    onDelete = { selectedRule = it; goTo(RuleDialogPage.DELETE) },
                )
                RuleDialogPage.EDIT -> RuleEditor(selectedRule, busy, notice, close) { draft ->
                    val originalId = selectedRule?.id
                    perform(onSuccess = { goTo(RuleDialogPage.LIST) }) {
                        store.saveRule(originalId, draft)
                        "规则已保存。"
                    }
                }
                RuleDialogPage.DELETE -> selectedRule?.let { rule ->
                    RuleConfirm("删除规则", "删除「${rule.name}」？此操作只影响应用内规则，不会删除原文件。",
                        "删除", busy, notice, close, destructive = true) {
                        perform(onSuccess = { goTo(RuleDialogPage.LIST) }) {
                            store.deleteRule(rule.id)
                            "规则已删除。"
                        }
                    }
                }
                RuleDialogPage.REPLACE -> RuleConfirm(
                    title = if (replacement == RuleReplacement.IMPORT) "导入规则" else "重新加载",
                    detail = "读取的文件会替换当前列表，应用内的修改不会保留。可以先返回并导出当前规则。",
                    confirm = "继续", busy = busy, notice = notice, onCancel = close,
                ) {
                    goTo(RuleDialogPage.MANAGE)
                    replaceRules(replacement, confirmed = true)
                }
                RuleDialogPage.MANAGE -> {
                    val hasFile = info.sourceName != null
                    val ruleCount = info.snapshot.rules.rules.size
                    RuleDialogContent(
                        title = "本地广告文字规则",
                        onClose = close,
                        notice = notice,
                        actions = {
                            OutlinedButton(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp), enabled = !busy,
                                onClick = { launchPicker { exporter.launch("ad-detection-rules.json") } },
                            ) { Text("导出填写模板") }
                            Button(
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp), enabled = !busy,
                                onClick = { replaceRules(RuleReplacement.IMPORT) },
                            ) { Text("导入规则") }
                        },
                    ) {
                        RuleSupportingText("新手照着做：①导出填写模板；②把示例词换成广告画面上真实出现的文字；③导入填写好的文件。也可以点「规则列表」直接添加，不必编辑文件。")
                        RuleSupportingText("注意：文字规则会参与广告识别，不只是记录；命中后不代表广告已经结束，播放器还要继续找结束位置。要用文字规则，只需开启「自动识别并跳过广告」并启用对应规则。下面的播放记录开关只管记录，不影响识别和跳过。")
                        RuleSourceCard(info)
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            RuleActionRow("规则列表", "查看、新建、编辑、启停或删除单条规则。", enabled = !busy) {
                                goTo(RuleDialogPage.LIST)
                            }
                        }
                        RuleToggle(
                            title = "快速复用广告终点", detail = "复用可信片头切点、已学习的本地规则终点或其他已验证终点；没有时继续常规定位。声音模板核验需要开启预扫。",
                            checked = fastReuse, enabled = !busy, onChange = store::setFastReuse,
                        )
                        RuleToggle(
                            title = "记录本次播放", detail = "只控制是否保存规则命中和广告跳转记录；关闭后不影响广告识别或自动跳过。",
                            checked = recordingEnabled, enabled = hasFile && !busy,
                        ) { enabled -> perform {
                            store.setRecordingEnabled(enabled)
                            if (enabled) "播放记录已开启。" else "播放记录已关闭。"
                        } }
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            RuleActionRow("播放记录", "查看规则命中、广告跳转来源和播放器落点。", enabled = !busy) {
                                goTo(RuleDialogPage.PLAYBACK_RECORDS)
                            }
                        }
                        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Column {
                                RuleActionRow("模板怎么填", "用简单例子说明每项设置；想手动编辑文件时再看字段细节。", enabled = true) {
                                    goTo(RuleDialogPage.GUIDE)
                                }
                                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                                RuleActionRow(
                                    title = "重新加载", enabled = info.canReload && !busy,
                                    detail = when {
                                        info.hasLocalChanges && info.canReload -> "从原文件读取，将替换应用内修改。"
                                        hasFile && !info.canReload -> "没有可重新读取的原文件。"
                                        else -> "编辑原文件后，在这里加载修改。"
                                    },
                                ) { replaceRules(RuleReplacement.RELOAD) }
                                if (hasFile) {
                                    HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                                    RuleActionRow("导出当前规则", "将当前列表及修改另存为 JSON。", enabled = !busy) {
                                        launchPicker { currentExporter.launch("ad-detection-rules-current.json") }
                                    }
                                }
                                HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                                RuleActionRow(
                                    title = "测试规则", enabled = ruleCount > 0 && !busy,
                                    detail = if (ruleCount == 0) "导入规则后可测试文案。" else "粘贴一段文字，查看哪些规则会命中。",
                                ) { goTo(RuleDialogPage.TEST) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleDialogContent(
    title: String,
    onClose: (() -> Unit)? = null,
    notice: RuleDialogNotice? = null,
    actions: @Composable RowScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    RuleDialogFrame(title, onClose, notice, actions) {
        Column(
            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
private fun RuleDialogFrame(
    title: String,
    onClose: (() -> Unit)? = null,
    notice: RuleDialogNotice? = null,
    actions: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (onClose != null) TextButton(onClick = onClose) { Text("关闭") }
        }
        content()
        notice?.let { RuleNotice(it, Modifier.padding(top = 8.dp)) }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), content = actions)
    }
}

@Composable
private fun RulePlaybackRecords(
    snapshot: UserAdTextRuleSnapshot,
    fastReuse: Boolean,
    recordingEnabled: Boolean,
    recordState: AdPlaybackRecordState,
    onBack: () -> Unit,
) {
    RuleDialogFrame(title = "播放记录", actions = {
        OutlinedButton(onBack, Modifier.fillMaxWidth()) { Text("返回管理") }
    }) {
        LazyColumn(
            Modifier.weight(1f, fill = false).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    RuleSupportingText("规则命中只确认广告；跳转还需要终点证据。可用片头切点会优先直跳，否则继续终点定位。每条跳转会显示实际采用的证据。")
                    RuleSupportingText(when {
                        !recordingEnabled -> "播放记录已关闭；广告检测仍正常运行，此时不会新增记录。"
                        snapshot.rules.rules.none { it.enabled } -> "没有启用的规则。"
                        recordState.checkedRulesVersion != snapshot.version ->
                            "还没检查到画面。请开启「自动识别并跳过广告」，保持画面可见并正常播放。"
                        recordState.events.any { it is AdPlaybackRecord.RuleHit && it.rulesVersion == snapshot.version && it.ruleCount > 0 } ->
                            "已检查画面；规则命中见下方记录。"
                        recordState.events.any { it is AdPlaybackRecord.RuleHit && it.rulesVersion == snapshot.version } ->
                            "已读到部分关键词，但规则尚未确认。"
                        else -> "已检查画面，当前规则暂未记录到命中。"
                    })
                    if (recordState.events.none { it is AdPlaybackRecord.AdJump }) {
                        RuleSupportingText("本次播放暂无广告跳转记录。")
                    }
                    recordState.endpointCheck?.takeIf { fastReuse && it.rulesVersion == snapshot.version }?.let { check ->
                        RuleSupportingText("${recordTime(check.positionMs)} · ${check.status.label}")
                    }
                    recordState.learnedEndpoints.forEach { learned ->
                        RuleSupportingText("已保存终点 ${recordTime(learned.endMs)} · ${learned.storage.label}")
                    }
                    RuleSupportingText("仅保留本次播放最近 ${VideoAdPlaybackRecords.MAX_RECORDS} 条，不保存 OCR 原文。")
                }
            }
            items(recordState.events, key = { it.id }) { record ->
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        when (record) {
                            is AdPlaybackRecord.RuleHit -> {
                                val title = if (record.ruleCount > 0) "规则命中" else "读到关键词，规则未确认"
                                Text("${recordTime(record.positionMs)} · $title", style = MaterialTheme.typography.titleSmall)
                                RuleSupportingText("命中 ${record.ruleCount} / ${record.enabledRuleCount} 条启用规则")
                                if (record.coverage.isEmpty()) RuleSupportingText(record.names.joinToString("、"))
                                record.coverage.forEach { hit ->
                                    val status = if (hit.confirmed) "已命中" else "未确认"
                                    RuleSupportingText("${hit.name} · ${hit.matchedTerms.size} / ${hit.totalTerms} 个关键词 · $status")
                                    if (hit.matchedTerms.isNotEmpty()) RuleSupportingText(hit.matchedTerms.joinToString("、"))
                                }
                                if (record.rulesVersion != snapshot.version) RuleSupportingText("来自修改前的规则设置。")
                            }
                            is AdPlaybackRecord.AdJump -> {
                                Text("广告跳转 · " + when (record.status) {
                                    AdJumpStatus.REQUESTED -> "已请求，等待确认"
                                    AdJumpStatus.REACHED -> "已到达目标并继续播放"
                                    AdJumpStatus.UNCONFIRMED -> "未确认到达目标"
                                    AdJumpStatus.INTERRUPTED -> "被后续跳转打断"
                                }, style = MaterialTheme.typography.titleSmall)
                                RuleSupportingText("依据：${record.source.label}")
                                RuleSupportingText("${recordTime(record.fromMs)} → 目标 ${recordTime(record.targetMs)}")
                                record.reportedMs?.let { RuleSupportingText("播放器报告落点：${recordTime(it)}") }
                                record.resumedAtMs?.let { RuleSupportingText("确认继续播放：${recordTime(it)}") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun recordTime(positionMs: Long): String {
    val tenths = positionMs.coerceAtLeast(0L) / 100L
    val minutes = (tenths / 600L).toString().padStart(2, '0')
    val seconds = (tenths / 10L % 60L).toString().padStart(2, '0')
    return "$minutes:$seconds.${tenths % 10L}"
}

@Composable
private fun RuleList(
    rules: List<UserAdTextRule>,
    listState: LazyListState,
    busy: Boolean,
    notice: RuleDialogNotice?,
    onBack: () -> Unit,
    onNew: () -> Unit,
    onToggle: (UserAdTextRule, Boolean) -> Unit,
    onEdit: (UserAdTextRule) -> Unit,
    onDelete: (UserAdTextRule) -> Unit,
) {
    RuleDialogFrame(title = "规则列表", notice = notice, actions = {
        OutlinedButton(onBack, Modifier.weight(1f), enabled = !busy) { Text("返回管理") }
        Button(onNew, Modifier.weight(1f), enabled = !busy && rules.size < UserAdTextRuleParser.MAX_RULES) { Text("新建规则") }
    }) {
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                RuleSupportingText(if (rules.isEmpty()) "还没有规则。可以新建一条，或返回管理导入 JSON。"
                    else "共 ${rules.size} 条 · 已启用 ${rules.count { it.enabled }} 条")
            }
            items(rules, key = { it.id }) { rule ->
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(rule.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                RuleSupportingText("${rule.id} · ${if (rule.enabled) "已启用" else "已停用"} · 连续 ${rule.minConsecutiveFrames} 帧" +
                                    (rule.adDurationSeconds?.let { " · 广告 ${it} 秒" } ?: ""))
                            }
                            Switch(
                                checked = rule.enabled,
                                onCheckedChange = { onToggle(rule, it) },
                                modifier = Modifier.semantics { contentDescription = "启用规则：${rule.name}" },
                                enabled = !busy,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { onEdit(rule) }, enabled = !busy) { Text("编辑") }
                            TextButton(
                                onClick = { onDelete(rule) }, enabled = !busy,
                                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            ) { Text("删除") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleEditor(
    original: UserAdTextRule?,
    busy: Boolean,
    notice: RuleDialogNotice?,
    onCancel: () -> Unit,
    onSave: (UserAdTextRule) -> Unit,
) {
    val focus = LocalFocusManager.current
    var id by remember(original) { mutableStateOf(original?.id.orEmpty()) }
    var name by remember(original) { mutableStateOf(original?.name.orEmpty()) }
    val oldTerms = original?.terms?.joinToString("\n").orEmpty()
    val oldExclude = original?.exclude?.joinToString("\n").orEmpty()
    var terms by remember(original) { mutableStateOf(oldTerms) }
    var exclude by remember(original) { mutableStateOf(oldExclude) }
    var mode by remember(original) { mutableStateOf(original?.mode ?: UserAdTextMatchMode.ANY) }
    var scope by remember(original) { mutableStateOf(original?.scope ?: UserAdTextScope.CENTER) }
    var enabled by remember(original) { mutableStateOf(original?.enabled ?: true) }
    var minConsecutiveFrames by remember(original) { mutableStateOf(original?.minConsecutiveFrames ?: 1) }
    var adDurationSeconds by remember(original) { mutableStateOf(original?.adDurationSeconds?.toString().orEmpty()) }

    RuleDialogContent(title = if (original == null) "新建规则" else "编辑规则", notice = notice, actions = {
        OutlinedButton(onCancel, Modifier.weight(1f), enabled = !busy) { Text("取消") }
        Button(
            onClick = {
                focus.clearFocus()
                onSave(UserAdTextRule(
                    id.trim(), name.trim(), enabled, mode,
                    if (original != null && terms == oldTerms) original.terms else terms.lines().map(String::trim).filter(String::isNotEmpty),
                    if (original != null && exclude == oldExclude) original.exclude else exclude.lines().map(String::trim).filter(String::isNotEmpty),
                    scope, minConsecutiveFrames, adDurationSeconds.toIntOrNull(),
                ))
            },
            modifier = Modifier.weight(1f),
            enabled = !busy && name.isNotBlank() && id.isNotBlank() && terms.isNotBlank() &&
                (adDurationSeconds.isBlank() || adDurationSeconds.toIntOrNull()?.let { it in 1..1_800 } == true),
        ) { Text("保存") }
    }) {
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("规则名称") }, singleLine = true)
        OutlinedTextField(id, { id = it }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("规则编号（ID）") }, singleLine = true,
            supportingText = { Text("小写字母和数字，可用短横线分隔，例如 brand-promo。") })
        OutlinedTextField(terms, { terms = it }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("匹配词") }, minLines = 2, maxLines = 5,
            supportingText = { Text("每行一个，最多 ${UserAdTextRuleParser.MAX_TERMS} 个，按字面匹配。") })
        OutlinedTextField(adDurationSeconds, { value ->
            if (value.isEmpty() || value.all(Char::isDigit)) adDurationSeconds = value
        }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("广告时长（秒，可选）") }, singleLine = true,
            supportingText = { Text("填写后命中规则即按规则起点 + 时长直接跳过，不再检测广告结束；留空则沿用自动检测。范围 1–1800 秒。") })
        OutlinedTextField(exclude, { exclude = it }, Modifier.fillMaxWidth(), enabled = !busy,
            label = { Text("排除词（可选）") }, minLines = 2, maxLines = 5,
            supportingText = { Text("每行一个；出现排除词时不命中：任一词/全部词按块，过半关键词按整帧所选范围。") })
        Column {
            RuleSupportingText("匹配方式")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(mode == UserAdTextMatchMode.ANY, { mode = UserAdTextMatchMode.ANY },
                    label = { Text("任一词") }, enabled = !busy)
                FilterChip(mode == UserAdTextMatchMode.ALL, { mode = UserAdTextMatchMode.ALL },
                    label = { Text("全部词") }, enabled = !busy)
            }
            FilterChip(mode == UserAdTextMatchMode.MAJORITY, { mode = UserAdTextMatchMode.MAJORITY },
                label = { Text("过半关键词（可跨文字块）") }, enabled = !busy)
        }
        Column {
            RuleSupportingText("连续确认帧数")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                (1..5).forEach { frames ->
                    FilterChip(minConsecutiveFrames == frames, { minConsecutiveFrames = frames },
                        label = { Text("${frames}帧") }, enabled = !busy)
                }
            }
            RuleSupportingText("连续命中所选帧数后才确认广告；任一帧未命中会重新计数。帧数越多越稳，但确认越慢。")
        }
        Column {
            RuleSupportingText("画面范围")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(scope == UserAdTextScope.CENTER, { scope = UserAdTextScope.CENTER },
                    label = { Text("仅中央") }, enabled = !busy)
                FilterChip(scope == UserAdTextScope.ANY, { scope = UserAdTextScope.ANY },
                    label = { Text("不限位置") }, enabled = !busy)
            }
        }

        RuleToggle("启用此规则", "停用后仍保留在列表中。", enabled, enabled = !busy) { enabled = it }
    }
}

@Composable
private fun RuleConfirm(
    title: String,
    detail: String,
    confirm: String,
    busy: Boolean,
    notice: RuleDialogNotice?,
    onCancel: () -> Unit,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
) {
    RuleDialogContent(title = title, notice = notice, actions = {
        OutlinedButton(onCancel, Modifier.weight(1f), enabled = !busy) { Text("取消") }
        Button(
            onConfirm, Modifier.weight(1f), enabled = !busy,
            colors = if (destructive) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError) else ButtonDefaults.buttonColors(),
        ) { Text(confirm) }
    }) { RuleSupportingText(detail) }
}

@Composable
private fun RuleSourceCard(info: VideoAdTextRuleStore.Status) {
    val context = LocalContext.current
    val loaded = remember(context, info.loadedAtMs) {
        info.loadedAtMs?.let { timestamp ->
            val date = Date(timestamp)
            "${DateFormat.getMediumDateFormat(context).format(date)} ${DateFormat.getTimeFormat(context).format(date)}"
        }
    }
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("规则文件", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                RuleBadge(if (info.sourceName == null) "未导入" else "${info.snapshot.rules.rules.size} 条规则", info.sourceName != null)
            }
            Text(
                info.sourceName ?: "还没有规则文件", style = MaterialTheme.typography.titleMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            RuleSupportingText(when {
                info.hasLocalChanges -> "含应用内修改，未改动原文件。"
                loaded != null -> "上次加载：$loaded"
                else -> "可在规则列表中新建，或导出模板后再导入。"
            })
        }
    }
}

@Composable
private fun RuleFieldGuide(onBack: () -> Unit) {
    RuleDialogContent(
        title = "模板怎么填",
        actions = {
            OutlinedButton(onBack, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("返回规则") }
        },
    ) {
        RuleSupportingText("最简单的办法：返回后点「规则列表」直接新增规则，不用管文件格式。手动编辑时保留必填字段；需要固定广告时长时，可以按下方说明添加可选字段。")
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("先记住这三点", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
                RuleSupportingText("•「terms」填广告画面里能看到的字，不是视频标题或你猜的内容。")
                RuleSupportingText("•「ANY」表示看到任意一个词就算命中；新手先用它最容易理解。")
                RuleSupportingText("• 未填写固定时长时，文字命中只表示“可能是广告”，播放器还会继续定位广告结束位置。")
            }
        }
        RuleFieldSection(
            "文件格式",
            "version" to "规则文件的版本，固定写数字 1，不加引号。",
            "rules" to "规则列表，最多 ${UserAdTextRuleParser.MAX_RULES} 条；没有规则时可写 []。",
        )
        RuleFieldSection(
            "规则基本信息",
            "id" to "规则的唯一编号，例如 \"brand-promo\"。最多 ${UserAdTextRuleParser.MAX_ID_LENGTH} 个字符，只用小写英文字母或数字，短横线用于分隔。",
            "name" to "在界面显示的名称，不能为空，最多 ${UserAdTextRuleParser.MAX_NAME_LENGTH} 个字符。",
            "enabled" to "填 true 启用这条规则、false 停用，两者都不加引号。",
        )
        RuleFieldSection(
            "匹配条件",
            "match" to "把下面的 mode、terms 和 exclude 放在同一个对象里。",
            "match.mode" to "决定关键词怎么判断：ANY（推荐）=看到任意一个词就命中；ALL=列出的词都要出现；MAJORITY=出现一半或以上就命中。",
            "match.terms" to "广告画面上实际出现的字，例如 [\"下载某某客户端\"]。改成你视频里的广告词；只要画面文字包含它就算找到。",
            "match.exclude" to "不想误认成广告时用来排除某些字。暂时不需要就保持 []，不用改。",
            "scope" to "文字出现在哪里：CENTER=画面中间（推荐，较少误认角标）；ANY=画面任何位置。",
            "minConsecutiveFrames" to "连续多少次看到匹配文字才确认。数字越大越不容易误判，但确认会慢一点；先保持模板里的 1 即可。",
        )
        RuleFieldSection(
            "命中后如何跳过",
            "adDurationSeconds" to "广告时长（秒，可选）。模板默认省略；需要时在对应规则里添加，与 minConsecutiveFrames 同级，不要放进 match。例如：\"minConsecutiveFrames\": 1, \"adDurationSeconds\": 30。填写 1–1800 的整数，不加引号。",
            "填写时长" to "规则命中且允许跳过时，跳到规则起点加上所填时长的位置，不再检测广告结束。填 30 表示从规则起点算 30 秒，不是从当前进度再跳 30 秒。",
            "省略时长" to "继续自动定位广告结束位置。有可靠的片头切点时可直接使用；没有时继续检测，开启快速复用后可能更快定位。",
        )
        RuleSupportingText("应用内编辑不会改动原文件，可用「导出当前规则」备份。「测试规则」只检查文字匹配，不会触发广告跳过。")
    }
}

@Composable
private fun RuleFieldSection(title: String, vararg fields: Pair<String, String>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth()) {
                fields.forEachIndexed { index, (field, detail) ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(field, style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace)
                        RuleSupportingText(detail)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RuleTester(rules: List<UserAdTextRule>, onBack: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var center by remember { mutableStateOf(true) }
    var results by remember { mutableStateOf<List<RuleTestRow>?>(null) }
    val focus = LocalFocusManager.current
    val resultLocation = remember { BringIntoViewRequester() }
    LaunchedEffect(results) {
        if (results != null) {
            withFrameNanos { }
            resultLocation.bringIntoView()
        }
    }
    RuleDialogContent(
        title = "测试文字规则",
        actions = {
            OutlinedButton(onBack, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("返回规则") }
            Button(
                onClick = {
                    focus.clearFocus()
                    results = rules.map { rule ->
                        val result = UserAdTextRuleMatcher.test(rule, input, center)
                        val detail = when (result) {
                            UserAdTextTestResult.MATCH -> "当前文字满足单帧条件；播放时还需连续命中 ${rule.minConsecutiveFrames} 帧才确认广告。"
                            UserAdTextTestResult.DISABLED -> "此规则已停用。"
                            UserAdTextTestResult.OUTSIDE_SCOPE -> "文字不在规则要求的中央范围。"
                            UserAdTextTestResult.EXCLUDED -> "同一块文字包含排除词。"
                            UserAdTextTestResult.NO_MATCH -> "没有匹配到所需词语。"
                        }
                        RuleTestRow(rule.id, rule.name, detail, result == UserAdTextTestResult.MATCH)
                    }.sortedByDescending { it.matched }
                },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp), enabled = input.isNotBlank(),
            ) { Text("开始测试") }
        },
    ) {
        RuleSupportingText("输入一段文字，按一个 OCR 文字块测试。结果不代表实际播放时会跳过广告。")
        OutlinedTextField(
            value = input, onValueChange = { input = it.take(UserAdTextRuleMatcher.MAX_TEST_CHARS); results = null },
            modifier = Modifier.fillMaxWidth(), label = { Text("要测试的文字") },
            placeholder = { Text("例如：下载某某客户端") }, minLines = 2, maxLines = 4,
            shape = RoundedCornerShape(14.dp),
        )
        RuleToggle("模拟画面中央", "关闭后按画面边缘测试。", center) { center = it; results = null }
        results?.let { rows ->
            val matches = rows.count { it.matched }
            Text(
                "$matches / ${rows.size} 条规则单次命中",
                Modifier.bringIntoViewRequester(resultLocation).semantics { liveRegion = LiveRegionMode.Polite; heading() },
                style = MaterialTheme.typography.titleSmall,
            )
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.fillMaxWidth()) {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(row.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                RuleBadge(if (row.matched) "命中" else "未命中", row.matched)
                            }
                            RuleSupportingText("${row.id} · ${row.detail}")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleActionRow(title: String, detail: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            RuleSupportingText(detail)
        }
        if (enabled) Text("›", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun RuleToggle(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                RuleSupportingText(detail)
            }
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
private fun RuleBadge(text: String, highlighted: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = if (highlighted) colors.primaryContainer else colors.surfaceContainerHigh,
        contentColor = if (highlighted) colors.onPrimaryContainer else colors.onSurfaceVariant,
    ) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun RuleSupportingText(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun RuleNotice(notice: RuleDialogNotice, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(12.dp),
        color = if (notice.error) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (notice.error) colors.onErrorContainer else colors.onSecondaryContainer,
    ) {
        Text(
            notice.text, Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
        )
    }
}
