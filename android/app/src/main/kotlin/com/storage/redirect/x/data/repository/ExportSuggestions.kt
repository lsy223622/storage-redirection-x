package com.storage.redirect.x.data.repository

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.storage.redirect.x.data.cache.CloudRulePreferences
import com.storage.redirect.x.data.model.CloudRuleCatalog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// 原始筛选条件必须与已审查的目录版本对应，不能由映射反推。
internal object ExportSuggestions {
    private const val REVISION = "d193ff6ea5c77512de5534e3ae354d55bfbdc3d3896434b56e58ed71d4682994"
    private const val DIGEST = "4cde1b68ec19a956905e540bc747b0d45c12e530dc02bb235135a8bc0b36bcd1"

    suspend fun load(context: Context, catalog: CloudRuleCatalog, name: String): List<JsonObject> =
        withContext(Dispatchers.IO) {
            val rule = catalog.rulesByPackage[name] ?: return@withContext emptyList()
            require(CloudRulePreferences.isEnabled && catalog.revision == REVISION)
            val cache = File(context.cacheDir, "export-$DIGEST.json")
            val cached = if (cache.exists()) cache.readBytes() else null
            val bytes = if (cached != null && cached.sha256() == DIGEST) cached else {
                val downloaded = CloudRuleSource().downloadSuggestions()
                require(downloaded.sha256() == DIGEST)
                cache.writeBytes(downloaded)
                downloaded
            }
            val record = JsonParser.parseString(bytes.decodeToString()).asJsonObject
                .getAsJsonObject("apps").getAsJsonObject(name)
            require(record.get("source_file").asString == rule.upstreamFile)
            val data = record.getAsJsonObject("source_metadata")?.getAsJsonObject("export_folders")
                ?.getAsJsonObject("data") ?: return@withContext emptyList()
            val originals = data.entrySet().map { it.value.asJsonObject }
            ExportRuleRepository(context).reviewSuggestions(originals)
        }
}
