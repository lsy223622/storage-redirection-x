package com.storage.redirect.x.ui.page.export

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.storage.redirect.x.data.repository.rules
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
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.JsonParser
import com.storage.redirect.x.data.cache.CloudRulePreferences
import com.storage.redirect.x.data.model.CloudRuleDefaults
import com.storage.redirect.x.data.model.CloudRule
import com.storage.redirect.x.data.repository.ExportAuthorization
import com.storage.redirect.x.data.repository.ExportSuggestions
import com.storage.redirect.x.ui.page.cloudrules.CloudRuleState
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun ExportEntry(open: () -> Unit) {
    Spacer(Modifier.height(PAGE_ITEM_GAP))
    Card(Modifier.fillMaxWidth()) {
        BasicComponent(
            title = stringResource(R.string.export_title),
            modifier = Modifier.clickable(onClick = open),
            endActions = { Icon(AppIcons.ChevronRight, null) },
        )
    }
}

@Composable
internal fun ExportPage(
    packageName: String,
    appName: String,
    config: RedirectConfig,
    cloud: CloudRuleState,
    showAdvice: Boolean,
    onBack: () -> Unit,
    onApply: (RedirectConfig) -> Unit,
) {
    val ready = LocalPageReady.current
    val context = LocalContext.current
    val repo = remember { ExportRuleRepository(context) }
    val consent = remember { ExportAuthorization(context) }
    val scope = rememberCoroutineScope()
    val editor = rememberPageStack<String>()
    var doc by remember { mutableStateOf<JsonObject?>(null) }
    var status by remember(packageName) { mutableStateOf<ExportAuthorization.Status?>(null) }
    var authorized by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<Int?>(null) }
    var confirmation by remember { mutableStateOf<Confirmation?>(null) }
    val cloudEnabled by CloudRulePreferences.enabled.collectAsStateWithLifecycle()
    val catalog = cloud.result?.snapshot?.catalog.takeIf { cloudEnabled }
    val advice = catalog?.rulesByPackage?.get(packageName)
    var suggestions by remember(catalog) { mutableStateOf<List<JsonObject>?>(null) }
    var expanded by remember(catalog) { mutableStateOf(showAdvice) }

    fun perform(error: Int = R.string.export_failure, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        failure = null
        scope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (_: java.util.concurrent.TimeoutException) {
                failure = R.string.export_baseline_timeout
            } catch (_: ExportAuthorization.CapacityException) {
                failure = R.string.export_capacity
            } catch (_: Exception) {
                failure = error
            } finally {
                busy = false
            }
        }
    }

    suspend fun refresh(current: JsonObject) {
        status = null
        authorized = consent.isAuthorized(packageName, current, config)
        if (authorized) status = consent.status(packageName)
    }

    fun reload() = perform {
        val loaded = repo.loadDraft(packageName) ?: document(packageName, emptyList())
        doc = loaded
        refresh(loaded)
    }
    LaunchedEffect(Unit) { ready() }
    LifecycleResumeEffect(config) {
        authorized = false
        reload()
        onPauseOrDispose { }
    }

    fun save(next: JsonObject, close: (() -> Unit)? = null) = perform {
        repo.saveDraft(packageName, next)
        authorized = false
        doc = next
        close?.invoke()
    }
    fun edit(rule: JsonObject, fromCloud: Boolean = false) {
        if (!busy) editor.push((if (fromCloud) "cloud" else "local") + rule.toString())
    }

    LaunchedEffect(expanded, catalog, doc, busy) {
        if (expanded && !busy && failure == null && catalog != null && doc != null && suggestions == null) {
            perform(R.string.export_cloud_error) {
                suggestions = ExportSuggestions.load(context, catalog, packageName)
            }
        }
    }

    val current = doc
    val rules = current?.rules().orEmpty()
    PageStackHost(editor, page = { route, back ->
        if (current != null) {
            val initial = remember(route) { JsonParser.parseString(route.drop(5)).asJsonObject }
            ExportEditor(current, initial, config, repo, route.startsWith("cloud"),
                onSave = { save(it, back) }, onBack = back)
        }
    }) {
        SrxScaffold(topBar = {
            SrxTopAppBar(title = stringResource(R.string.export_title), subtitle = appName,
                navigationIcon = { SrxBackButton(onClick = onBack) })
        }) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(horizontal = PAGE_HORIZONTAL_PADDING, vertical = PAGE_ITEM_GAP),
                verticalArrangement = Arrangement.spacedBy(PAGE_ITEM_GAP),
            ) {
                if (current != null) {
                    Card(Modifier.fillMaxWidth()) {
                        if (rules.isEmpty()) RuleEmptyRow(stringResource(R.string.export_empty))
                        rules.forEachIndexed { index, rule ->
                            BasicComponent(
                                title = rule.text("title").ifBlank { rule.scopeLabel(context) },
                                summary = rule.route(),
                                modifier = Modifier.clickable { edit(rule) },
                                startAction = {
                                    Icon(if (rule.flag("enabled")) AppIcons.CheckCircle else AppIcons.Edit,
                                        stringResource(R.string.export_enable), Modifier.padding(end = 8.dp))
                                },
                                endActions = {
                                    Row {
                                        fun move(offset: Int) {
                                            val updated = rules.toMutableList()
                                            updated.add(index + offset, updated.removeAt(index))
                                            save(document(packageName, updated))
                                        }
                                        if (index > 0) SrxIconButton(onClick = { move(-1) }) {
                                            Icon(AppIcons.ChevronUp, stringResource(R.string.export_up))
                                        }
                                        if (index < rules.lastIndex) SrxIconButton(onClick = { move(1) }) {
                                            Icon(AppIcons.ChevronDown, stringResource(R.string.export_down))
                                        }
                                        SrxIconButton(onClick = {
                                            confirmation = Confirmation(R.string.export_remove, rule.route()) {
                                                save(document(packageName, rules.filterIndexed { i, _ -> i != index }))
                                            }
                                        }) { Icon(AppIcons.Delete, stringResource(R.string.common_delete)) }
                                    }
                                },
                            )
                        }
                        CardActionRow {
                            CardActionButton(AppIcons.Add, stringResource(R.string.export_new),
                                onClick = { edit(newRule(appName)) })
                        }
                    }
                }
                if (advice != null) {
                    Card(Modifier.fillMaxWidth()) {
                        BasicComponent(
                            title = stringResource(R.string.export_cloud),
                            modifier = Modifier.clickable {
                                expanded = !expanded
                            },
                            endActions = { Icon(if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown, null) },
                        )
                        if (expanded) CloudOptions(
                            advice, config, rules, suggestions, busy || current == null,
                            onConflict = { failure = R.string.export_same },
                            onSelect = { edit(newRule(appName, it), true) },
                            onConfirm = { confirmation = it },
                            onApply = onApply,
                        )
                    }
                }
                if (current == null && !busy) {
                    TextButton(text = stringResource(R.string.export_revoke), onClick = {
                        perform { consent.revoke(packageName) }
                    })
                }
                if (current != null && rules.isNotEmpty()) {
                    val enabled = rules.filter { it.flag("enabled") }
                    val canDeliver = enabled.all {
                        val filter = it["match"].takeUnless { value -> value.isJsonNull }?.asJsonObject
                        filter?.text("field") != "media_type" || "other" !in filter.strings("values")
                    }
                    Card(Modifier.fillMaxWidth()) {
                        val summary = stringResource(when {
                            !authorized -> R.string.export_draft
                            status?.includeChanges == true -> R.string.export_authorized_changes
                            else -> R.string.export_authorized
                        })
                        BasicComponent(
                            title = stringResource(R.string.export_authorization),
                            summary = summary,
                            endActions = {
                                TextButton(
                                    text = stringResource(if (authorized) R.string.export_revoke else R.string.export_authorize),
                                    enabled = !busy && (authorized || canDeliver && enabled.isNotEmpty()),
                                    onClick = {
                                        if (authorized) perform {
                                            consent.revoke(packageName)
                                            authorized = false
                                        } else perform(R.string.export_conflict) {
                                            val expected = consent.prepare(packageName, current, config)
                                            val details = enabled.joinToString("\n\n") {
                                                it.route() + "\n" + it.scopeLabel(context)
                                            }
                                            val canIncludeChanges = enabled.any { it.text("on_change") == "new_version" }
                                            confirmation = Confirmation(R.string.export_confirm, details, canIncludeChanges) { includeChanges ->
                                                perform(R.string.export_conflict) {
                                                    consent.authorize(packageName, current, config, expected, includeChanges)
                                                    refresh(current)
                                                }
                                            }
                                        }
                                    },
                                )
                            },
                        )
                        if (authorized) {
                            val snapshot = status
                            BasicComponent(
                                title = stringResource(when (snapshot?.running) {
                                    true -> R.string.export_running
                                    false -> R.string.export_stopped
                                    null -> R.string.export_unavailable
                                }),
                                summary = snapshot?.summary(context),
                                endActions = {
                                    TextButton(text = stringResource(R.string.export_refresh), enabled = !busy,
                                        onClick = { perform { refresh(current) } })
                                },
                            )
                            if (snapshot?.running == true && snapshot.failure.isNotEmpty()) {
                                BasicComponent(
                                    title = stringResource(when (snapshot.failure) {
                                        "notice" -> R.string.export_notice_failed
                                        "read" -> R.string.export_read_failed
                                        "scan" -> R.string.export_scan_failed
                                        "capacity" -> R.string.export_capacity
                                        else -> R.string.export_delivery_failed
                                    }),
                                    summary = stringResource(if (snapshot.requested) R.string.export_requested else R.string.export_backoff),
                                    endActions = {
                                        TextButton(text = stringResource(R.string.common_retry), enabled = !busy && !snapshot.requested,
                                            onClick = { perform { status = consent.retry(packageName) } })
                                    },
                                )
                            }
                        }
                    }
                    if (!canDeliver) Text(stringResource(R.string.export_stage), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    if (authorized) Text(stringResource(R.string.export_reset), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                if (busy) Text(stringResource(R.string.export_loading))
            }
        }
    }
    confirmation?.let { prompt ->
        WindowDialog(show = true, title = stringResource(prompt.title),
            onDismissRequest = { confirmation = null }) {
            var includeChanges by remember(prompt) { mutableStateOf(false) }
            val message = if (prompt.title == R.string.export_confirm) {
                val risk = stringResource(if (includeChanges) R.string.export_changes_risk else R.string.export_risk)
                "$risk\n\n" + prompt.message
            } else prompt.message
            Text(message, Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(bottom = 16.dp))
            if (prompt.canIncludeChanges) {
                Row(Modifier.fillMaxWidth().clickable { includeChanges = !includeChanges }.padding(bottom = 16.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(state = ToggleableState(includeChanges), onClick = null)
                    Text(stringResource(R.string.export_include_changes), Modifier.padding(start = 12.dp))
                }
            }
            Row {
                TextButton(text = stringResource(R.string.common_cancel), modifier = Modifier.weight(1f),
                    onClick = { confirmation = null })
                TextButton(text = stringResource(R.string.common_ok), modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = { confirmation = null; prompt.accept(includeChanges) })
            }
        }
    }
    failure?.let { message ->
        WindowDialog(show = true, title = stringResource(message), onDismissRequest = { failure = null }) {
            TextButton(text = stringResource(R.string.common_ok), modifier = Modifier.fillMaxWidth(),
                onClick = { failure = null })
        }
    }
}

private class Confirmation(
    val title: Int,
    val message: String,
    val canIncludeChanges: Boolean = false,
    val accept: (Boolean) -> Unit,
)

private fun JsonObject.scopeLabel(context: Context): String {
    val filter = get("match").takeUnless { it.isJsonNull }?.asJsonObject
    val selection = when (filter?.text("field")) {
        null -> context.getString(R.string.export_all)
        "media_type" -> filter.strings("values").joinToString { type ->
            when (type) {
                "image" -> context.getString(R.string.export_photo)
                "video" -> context.getString(R.string.export_video)
                "audio" -> context.getString(R.string.export_audio)
                else -> type
            }
        }
        "extensions" -> filter.strings("values").joinToString()
        else -> filter.text("pattern")
    }
    return buildList {
        add(selection)
        add(context.getString(if (flag("recursive")) R.string.export_nested else R.string.export_direct))
        if (!flag("skip_temp")) add(context.getString(R.string.export_include_temp))
        if (flag("recursive") && text("layout") == "flat") add(context.getString(R.string.export_flat))
        if (text("on_conflict") == "skip") add(context.getString(R.string.export_skip))
        if (text("on_change") == "new_version") add(context.getString(R.string.export_new_version))
        for (value in strings("exclude_suffixes") + strings("exclude_contains")) add("− $value")
    }.joinToString(" · ")
}

@Composable
private fun CloudOptions(
    advice: CloudRule,
    config: RedirectConfig,
    rules: List<JsonObject>,
    suggestions: List<JsonObject>?,
    busy: Boolean,
    onConflict: () -> Unit,
    onSelect: (JsonObject) -> Unit,
    onConfirm: (Confirmation) -> Unit,
    onApply: (RedirectConfig) -> Unit,
) {
    val packageName = advice.packageName
    val profile = config.getAppConfig(packageName)
    val alert = stringResource(R.string.export_share_risk)
    val duplicate = stringResource(R.string.export_same)
    val available = suggestions.orEmpty()
    for (item in available) {
        val original = item.getAsJsonObject("original")
        val blocked = item.strings("review").any { it == "unsupported_mask" || it == "invalid_path" }
        BasicComponent(
            title = stringResource(if (blocked) R.string.export_blocked else R.string.export_publish),
            summary = listOf(original.route(), original.text("mask")).filter { it.isNotBlank() }.joinToString("\n"),
            modifier = Modifier.clickable(enabled = !blocked && !busy) {
                if (profile?.pathMappings?.any { it.requestPath == original.text("source") } == true) {
                    onConflict()
                } else onSelect(item)
            },
        )
    }
    for (mapping in advice.pathMappings) {
        val path = mapping.requestPath + " → " + mapping.finalPath
        val conflict = profile?.pathMappings?.any { it.requestPath == mapping.requestPath } == true ||
            rules.any { it.text("source") == mapping.requestPath }
        BasicComponent(
            title = stringResource(R.string.export_share),
            summary = if (conflict) "$path\n$duplicate" else path,
            modifier = Modifier.clickable(enabled = !conflict && !busy) {
                onConfirm(Confirmation(R.string.export_share, "$path\n$alert") {
                    onApply(CloudRuleDefaults.applyMapping(config, packageName, mapping))
                })
            },
        )
    }
    for (path in advice.allowedRealPaths) {
        val conflict = path in profile?.allowedRealPaths.orEmpty() || rules.any {
            val source = it.text("source")
            source == path || source.startsWith("$path/")
        }
        BasicComponent(
            title = stringResource(R.string.export_allow),
            summary = if (conflict) "$path\n$duplicate" else path,
            modifier = Modifier.clickable(enabled = !busy && !conflict) {
                onConfirm(Confirmation(R.string.export_allow, "$path\n$alert") {
                    onApply(config.addAllowedRealPath(packageName, path))
                })
            },
        )
    }
    if (available.isEmpty() && advice.pathMappings.isEmpty() && advice.allowedRealPaths.isEmpty() && !busy) {
        RuleEmptyRow(stringResource(R.string.export_none))
    }
}

private fun ExportAuthorization.Status.summary(context: Context): String = buildList {
    add(context.getString(R.string.export_counts, issued, pending))
    if (updated > 0) add(context.getString(R.string.export_updated_count, updated))
    if (skipped > 0) add(context.getString(R.string.export_skipped_count, skipped))
    if (invalid > 0) add(context.getString(R.string.export_invalid_count, invalid))
    if (conflict > 0) add(context.getString(R.string.export_conflict_count, conflict))
}.joinToString("\n")
