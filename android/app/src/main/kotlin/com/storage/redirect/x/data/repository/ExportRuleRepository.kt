package com.storage.redirect.x.data.repository

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.util.Paths
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// 草稿和预览不产生本机授权，不写入应用隔离配置。
class ExportRuleRepository(context: Context) {
    private val app = context.applicationContext
    private val gson = Gson()

    suspend fun importDraft(raw: String): JsonObject = withContext(Dispatchers.IO) {
        request("""{"import":{"document":$raw}}""").getAsJsonObject("document")
    }

    suspend fun reviewSuggestions(originals: List<JsonObject>): List<JsonObject> =
        withContext(Dispatchers.IO) {
            val result = request("""{"review":{"suggestions":${gson.toJson(originals)}}}""")
            result.getAsJsonArray("suggestions").map { it.asJsonObject }
        }

    suspend fun saveDraft(packageName: String, draft: JsonObject) = withContext(Dispatchers.IO) {
        val validated = validate(packageName, draft.toString())
        val bytes = validated.toString().toByteArray()
        ExportAuthorization(app).invalidateAndSave(packageName) {
            lock.withLock { write(draftFile(packageName), bytes) }
        }
    }

    private fun write(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: IOException) {
            file.failWrite(stream)
            throw error
        }
    }

    suspend fun loadDraft(packageName: String): JsonObject? = withContext(Dispatchers.IO) {
        val raw = lock.withLock {
            val file = draftFile(packageName)
            if (!file.baseFile.exists()) return@withContext null
            file.readFully().decodeToString(throwOnInvalidSequence = true)
        }
        validate(packageName, raw)
    }

    suspend fun preview(
        document: JsonObject,
        config: RedirectConfig,
        samples: List<JsonObject>,
    ): List<JsonObject> = withContext(Dispatchers.IO) {
        require(config.userId == 0)
        val packageName = document.get("package_name").asString
        val profile = requireNotNull(config.getAppConfig(packageName))
        val isolation = mapOf(
            "package_name" to packageName,
            "enabled" to profile.isEnabled,
            "allowed_real_paths" to profile.allowedRealPaths,
            "path_mappings" to profile.pathMappings.map { listOf(it.requestPath, it.finalPath) },
        )
        val input = JsonObject().apply {
            add("document", document)
            add("isolation", gson.toJsonTree(isolation))
            add("samples", gson.toJsonTree(samples))
        }
        request("""{"preview":$input}""").getAsJsonArray("results").map { it.asJsonObject }
    }

    private fun draftFile(packageName: String): AtomicFile {
        require(packageName.isNotEmpty() && packageName.all { it.isLetterOrDigit() || it in "._" })
        return AtomicFile(File(app.noBackupFilesDir, "export_rules/$packageName.json"))
    }

    private fun validate(packageName: String, raw: String): JsonObject {
        val result = request("""{"validate":{"document":$raw}}""").getAsJsonObject("document")
        require(result.get("package_name").asString == packageName)
        return result
    }

    // 规则经标准输入传递，避免表达式进入命令行或 Root 命令日志。
    private fun request(input: String): JsonObject {
        val bytes = input.toByteArray()
        require(bytes.size <= 1024 * 1024)
        val abi = Build.SUPPORTED_ABIS.first()
        require(abi == "arm64-v8a" || abi == "x86_64")
        val binary = "${Paths.MODULE_DIR}/bin/$abi/srx_export"
        val process = ProcessBuilder("su", "-c", binary).redirectErrorStream(true).start()
        try {
            process.outputStream.use { it.write(bytes) }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() != 0) throw IOException(output.trim())
            return JsonParser.parseString(output).asJsonObject
        } finally {
            process.destroy()
        }
    }

    private companion object {
        val lock = Mutex()
    }
}
