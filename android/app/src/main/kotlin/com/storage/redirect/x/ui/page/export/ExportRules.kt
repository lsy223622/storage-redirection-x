package com.storage.redirect.x.ui.page.export

import android.webkit.MimeTypeMap
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.storage.redirect.x.data.repository.rules
import java.util.UUID

internal fun JsonObject.text(key: String) = get(key)?.takeUnless { it.isJsonNull }?.asString.orEmpty()

internal fun JsonObject.flag(key: String) = get(key)?.takeUnless { it.isJsonNull }?.asBoolean == true

internal fun JsonObject.strings(key: String) = getAsJsonArray(key)?.map { it.asString }.orEmpty()

internal fun List<String>.array() = JsonArray().also { array -> forEach { array.add(it) } }

internal fun document(name: String, rules: List<JsonObject>) = JsonObject().apply {
    addProperty("schema_version", 1)
    addProperty("package_name", name)
    val profile = JsonObject().apply {
        addProperty("volume", "external_primary")
        add("export_rules", JsonArray().also { array -> rules.forEach { array.add(it) } })
    }
    add("users", JsonObject().apply { add("0", profile) })
}

internal fun newRule(appName: String, suggestion: JsonObject? = null): JsonObject {
    val original = suggestion?.getAsJsonObject("original")
    val folder = appName.filterNot { it in "/\\:*?\"<>|" || it.isISOControl() }.trim(' ', '.')
    return JsonObject().apply {
        addProperty("id", UUID.randomUUID().toString())
        addProperty("title", "")
        addProperty("enabled", true)
        addProperty("source", original?.text("source") ?: "Download")
        addProperty("target", original?.text("target") ?: "Download/$folder")
        addProperty("recursive", suggestion?.flag("recursive") ?: false)
        addProperty("skip_temp", suggestion?.get("skip_temp")?.takeUnless { it.isJsonNull }?.asBoolean ?: true)
        addProperty("layout", "preserve")
        addProperty("on_conflict", "keep_both")
        addProperty("on_change", "keep_first")
        add("match", suggestion?.get("suggested_filter") ?: JsonNull.INSTANCE)
        for (key in listOf("exclude_suffixes", "exclude_contains")) {
            add(key, suggestion?.get(key) ?: JsonArray())
        }
    }
}

internal fun JsonObject.withRule(rule: JsonObject): JsonObject {
    val next = rules().toMutableList()
    val index = next.indexOfFirst { it.text("id") == rule.text("id") }
    if (index < 0) next.add(rule) else next[index] = rule
    return document(text("package_name"), next)
}

internal fun JsonObject.route() = text("source") + " → " + text("target")

internal fun sample(source: String, filename: String) = JsonObject().apply {
    val extension = filename.substringAfterLast('.', "").lowercase()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.substringBefore('/')
    addProperty("path", "$source/$filename")
    addProperty("media_type", mime?.takeIf { it in listOf("image", "video", "audio") } ?: "other")
    addProperty("pending", false)
}
