package com.storage.redirect.x.ui.page.export

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonObject
import com.storage.redirect.x.R
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.repository.ExportRuleRepository
import com.storage.redirect.x.ui.component.*
import com.storage.redirect.x.ui.icon.AppIcons
import com.storage.redirect.x.ui.navigation.*
import com.storage.redirect.x.ui.page.*
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.google.gson.JsonNull
import com.storage.redirect.x.data.repository.PathBrowserRepository
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.preference.SwitchPreference

private enum class Folder { Source, Target }

@Composable
internal fun ExportEditor(
    doc: JsonObject,
    initial: JsonObject,
    config: RedirectConfig,
    repository: ExportRuleRepository,
    fromCloud: Boolean,
    onSave: (JsonObject) -> Unit,
    onBack: () -> Unit,
) {
    var rule by remember { mutableStateOf(initial) }
    var advanced by remember { mutableStateOf(fromCloud) }
    var filename by remember {
        val filter = initial.get("match").takeUnless { it.isJsonNull }?.asJsonObject
        val values = filter?.strings("values").orEmpty()
        val extension = when {
            filter?.text("field") == "extensions" -> values.firstOrNull() ?: "jpg"
            "video" in values -> "mp4"
            "audio" in values -> "mp3"
            else -> "jpg"
        }
        mutableStateOf("example.$extension")
    }
    val stack = rememberPageStack<Folder>()
    val browser = remember { PathBrowserRepository() }
    val ready = LocalPageReady.current
    LaunchedEffect(Unit) { ready() }
    fun edit(change: JsonObject.() -> Unit) { rule = rule.deepCopy().apply(change) }
    fun field(key: String, value: String) = edit { addProperty(key, value) }
    val next = remember(rule, doc) { doc.withRule(rule) }
    val preview = key(next, filename, config) {
        produceState<JsonObject?>(null) {
            delay(300)
            value = try {
                repository.preview(next, config, listOf(sample(rule.text("source"), filename))).single()
            } catch (error: CancellationException) {
                throw error
            } catch (_: java.io.IOException) {
                JsonObject().apply { addProperty("reason", "invalid") }
            }
        }.value
    }
    PageStackHost(stack, page = { folder, back ->
        val source = folder == Folder.Source
        PathBrowserPage(
            browser, 0, if (source) doc.text("package_name") else null,
            onBack = back,
            onPathSelect = {
                field(if (source) "source" else "target", it)
                back()
            },
        )
    }) {
        SrxScaffold(topBar = {
            SrxTopAppBar(
                title = stringResource(R.string.export_edit),
                navigationIcon = { SrxBackButton(onClick = onBack) },
                actions = {
                    TextButton(
                        text = stringResource(R.string.common_save),
                        enabled = preview != null && preview.text("reason") != "invalid",
                        onClick = { onSave(next) },
                    )
                },
            )
        }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = PAGE_HORIZONTAL_PADDING, vertical = PAGE_ITEM_GAP),
                verticalArrangement = Arrangement.spacedBy(PAGE_ITEM_GAP),
            ) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        RulePathField(rule.text("source"), { field("source", it) },
                            stringResource(R.string.export_source), onBrowse = { stack.push(Folder.Source) })
                        MappingDirectionArrow()
                        RulePathField(rule.text("target"), { field("target", it) },
                            stringResource(R.string.export_target), onBrowse = { stack.push(Folder.Target) })
                    }
                }
                FilterCard(rule, { filter -> edit { add("match", filter ?: JsonNull.INSTANCE) } },
                    { filename = it })
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        RulePathField(filename, { filename = it }, stringResource(R.string.export_example))
                        Text(
                            text = previewLabel(preview, rule),
                            color = if (preview?.text("reason") == "matched") MiuixTheme.colorScheme.primary
                                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    SwitchPreference(title = stringResource(R.string.export_enable), checked = rule.flag("enabled"),
                        onCheckedChange = { edit { addProperty("enabled", it) } })
                    SwitchPreference(title = stringResource(R.string.export_nested), checked = rule.flag("recursive"),
                        onCheckedChange = { edit { addProperty("recursive", it) } })
                    if (rule.flag("recursive")) {
                        SwitchPreference(title = stringResource(R.string.export_preserve), checked = rule.text("layout") == "preserve",
                            onCheckedChange = { field("layout", if (it) "preserve" else "flat") })
                    }
                    BasicComponent(
                        title = stringResource(R.string.export_advanced),
                        modifier = Modifier.clickable { advanced = !advanced },
                        endActions = { Icon(if (advanced) AppIcons.ChevronUp else AppIcons.ChevronDown, null) },
                    )
                    if (advanced) {
                        if (fromCloud) Text(stringResource(R.string.export_cloud_review), Modifier.padding(16.dp))
                        RulePathField(rule.text("title"), { field("title", it) },
                            stringResource(R.string.export_name), Modifier.padding(12.dp))
                        SwitchPreference(title = stringResource(R.string.export_temp), checked = rule.flag("skip_temp"),
                            onCheckedChange = { edit { addProperty("skip_temp", it) } })
                        for ((name, label) in listOf("exclude_suffixes" to R.string.export_suffix,
                            "exclude_contains" to R.string.export_contains)) {
                            ListField(rule.strings(name), label) { list -> edit { add(name, list.array()) } }
                        }
                        SwitchPreference(title = stringResource(R.string.export_skip), checked = rule.text("on_conflict") == "skip",
                            onCheckedChange = { field("on_conflict", if (it) "skip" else "keep_both") })
                        SwitchPreference(title = stringResource(R.string.export_new_version), checked = rule.text("on_change") == "new_version",
                            onCheckedChange = { field("on_change", if (it) "new_version" else "keep_first") })
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ListField(values: List<String>, label: Int, change: (List<String>) -> Unit) {
    var text by remember { mutableStateOf(values.joinToString(", ")) }
    RulePathField(text, {
        text = it
        change(it.split(',', '，').map(String::trim).filter(String::isNotEmpty))
    }, stringResource(label), Modifier.padding(12.dp))
}

@Composable
private fun FilterCard(rule: JsonObject, change: (JsonObject?) -> Unit, example: (String) -> Unit) {
    val filter = rule["match"].takeUnless { it.isJsonNull }?.asJsonObject
    val field = filter?.text("field") ?: "all"
    val selected = if (field == "media_type") filter?.strings("values")?.singleOrNull() else field
    var more by remember { mutableStateOf(field !in listOf("all", "media_type")) }
    val options = listOf(
        "all" to R.string.export_all, "image" to R.string.export_photo,
        "video" to R.string.export_video, "audio" to R.string.export_audio,
        "extensions" to R.string.export_extensions, "filename" to R.string.export_regex,
        "relative_path" to R.string.export_relative,
    )
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((type, label) in options.take(4)) {
                TextButton(
                    text = stringResource(label),
                    modifier = Modifier.weight(if (type == "all") 1.5f else 1f),
                    insideMargin = PaddingValues(horizontal = 2.dp, vertical = 10.dp),
                    colors = if (selected == type) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
                    onClick = {
                        more = false
                        change(if (type == "all") null else JsonObject().apply {
                            addProperty("field", "media_type")
                            add("values", listOf(type).array())
                        })
                        example(when (type) {
                            "video" -> "example.mp4"
                            "audio" -> "example.mp3"
                            else -> "example.jpg"
                        })
                    },
                )
            }
            SrxIconButton(onClick = { more = !more }) {
                Icon(AppIcons.More, stringResource(R.string.export_more))
            }
        }
        if (more) Row(Modifier.horizontalScroll(rememberScrollState()).padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((type, label) in options.drop(4)) {
                TextButton(
                    text = stringResource(label),
                    colors = if (selected == type) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
                    onClick = {
                        if (selected != type) {
                            change(JsonObject().apply {
                                addProperty("field", type)
                                if (type == "extensions") {
                                    add("values", listOf("pdf").array())
                                } else {
                                    addProperty("ignore_case", true)
                                    addProperty("pattern", "")
                                }
                            })
                            example(if (type == "extensions") "example.pdf" else "example.jpg")
                        }
                    },
                )
            }
        }
        if (filter != null) when (field) {
            "extensions" -> ListField(filter.strings("values"), R.string.export_ext) {
                change(filter.deepCopy().apply { add("values", it.array()) })
            }
            "media_type" -> if (selected == null) {
                Text(filter.strings("values").joinToString(), Modifier.padding(12.dp))
            }
            else -> {
                RulePathField(filter.text("pattern"), {
                    change(filter.deepCopy().apply { addProperty("pattern", it) })
                }, stringResource(when (field) {
                    "legacy_filename" -> R.string.export_legacy
                    "relative_path" -> R.string.export_relative
                    else -> R.string.export_regex
                }), Modifier.padding(12.dp))
                if (field != "legacy_filename") {
                    SwitchPreference(title = stringResource(R.string.export_case), checked = filter.flag("ignore_case"),
                        onCheckedChange = { change(filter.deepCopy().apply { addProperty("ignore_case", it) }) })
                }
            }
        }
    }
}

@Composable
private fun previewLabel(result: JsonObject?, rule: JsonObject): String {
    val reason = result?.text("reason") ?: return stringResource(R.string.export_loading)
    if (reason == "matched" && result.text("id") == rule.text("id")) {
        val warning = if (result.flag("target_access")) "\n" + stringResource(R.string.export_visible) else ""
        return "→ " + result.text("target") + warning
    }
    return stringResource(when (reason) {
        "matched" -> R.string.export_other
        "filtered" -> if (result.getAsJsonArray("skipped").any {
            it.asJsonObject.text("reason") == "temporary"
        }) R.string.export_temporary else R.string.export_filtered
        "mapped" -> R.string.export_mapped
        "allowed" -> R.string.export_allowed
        "readonly" -> R.string.export_readonly
        "outside" -> R.string.export_outside
        "unsafe_path", "invalid_target" -> R.string.export_unsafe
        "incompatible" -> R.string.export_incompatible
        else -> R.string.export_invalid
    })
}
