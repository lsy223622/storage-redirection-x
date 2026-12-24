package com.storage.redirect.x.data.repository

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.net.Uri
import android.provider.MediaStore
import android.util.AtomicFile
import com.google.gson.JsonParser
import com.google.gson.JsonObject
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Paths
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
    .digest(this).joinToString("") { "%02x".format(it) }

// 每次消费都要重验两端身份和隔离配置。
class ExportAuthorization(context: Context) {
    class CapacityException : IOException()

    private val app = context.applicationContext
    private val repository = ExportRuleRepository(app)

    private fun grant(packageName: String): AtomicFile {
        require(packageName.matches(Regex("[A-Za-z0-9_.]+")))
        return AtomicFile(File(app.noBackupFilesDir, "export_grants/$packageName.json"))
    }

    @Suppress("DEPRECATION")
    private fun identity(name: String): String {
        val manager = app.packageManager
        val info = manager.getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
        val uid = requireNotNull(info.applicationInfo).uid
        require(uid in 10000..19999 && info.sharedUserId == null)
        require(manager.getPackagesForUid(uid)?.singleOrNull() == name)
        val signatures = requireNotNull(info.signingInfo).apkContentsSigners
        require(signatures.isNotEmpty() && info.firstInstallTime > 0)
        val hashes = signatures.map { it.toByteArray().sha256() }.sorted()
        return "$name/$uid/${info.firstInstallTime}/$hashes"
    }

    private suspend fun revision(name: String): String {
        val result = RootService.runCommand("stat -c '%d:%i:%y' '${Paths.appConfigFile(name)}'")
        if (!result.isSuccess || result.stdout.isBlank()) throw IOException("isolation_required")
        return result.stdout.trim()
    }

    private fun module(action: String, name: String, id: String = ""): String {
        require(name.matches(Regex("[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+")))
        if (id.isNotEmpty()) require(UUID.fromString(id).toString() == id)
        val command = "CLASSPATH=${Paths.MODULE_DIR}/export.dex app_process /system/bin " +
            "org.srx.export.ExportRegistry $action ${app.packageName} $name $id"
        // 应用挂载视图看不到来源的 CE 目录，注册与开机服务必须使用同一视图。
        val process = ProcessBuilder("su", "-M", "-c", command).redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val result = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (process.waitFor() != 0) throw IOException("export_registry")
            return result
        } finally {
            process.destroy()
        }
    }

    data class Approval(val binding: String, val snapshot: String)

    private suspend fun binding(name: String, document: JsonObject, config: RedirectConfig): Approval {
        require(Process.myUserHandle() == UserHandle.getUserHandleForUid(0) && config.userId == 0 && name != app.packageName)
        val profile = requireNotNull(config.getAppConfig(name))
        require(profile.isEnabled && document.get("package_name").asString == name)
        val snapshot = module("snapshot", name)
        require(snapshot.matches(Regex("[0-9a-f]{64}")))
        val previous = revision(name)
        val current = ConfigRepository().loadPackages(0, listOf(name)).getAppConfig(name)
        require(profile == current && previous == revision(name))
        val stored = repository.loadDraft(name)
        require(stored == document)
        val enabled = document.rules().filter { it["enabled"].asBoolean }
        require(enabled.isNotEmpty())
        // 对整棵子树已放行的来源，要求先缩小到排除放行的实际隔离目录。
        val roots = enabled.map { rule ->
            JsonObject().apply {
                addProperty("path", rule["source"].asString)
                addProperty("media_type", "other")
                addProperty("pending", false)
            }
        }
        val results = repository.preview(document, config, roots)
        require(results.size == roots.size && results.none {
            it["reason"].asString in setOf("mapped", "allowed", "readonly", "unsafe_path")
        })
        val hash = listOf(identity(name), identity(app.packageName), previous, profile.toUserJson(), stored)
            .joinToString("\n").toByteArray().sha256()
        return Approval(hash, snapshot)
    }

    suspend fun prepare(name: String, document: JsonObject, config: RedirectConfig): Approval =
        withContext(Dispatchers.IO) { binding(name, document, config) }

    suspend fun authorize(
        name: String,
        document: JsonObject,
        config: RedirectConfig,
        expected: Approval,
        includeChanges: Boolean,
    ) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = grant(name)
                require(binding(name, document, config) == expected)
                remove(name)
                val id = UUID.randomUUID().toString()
                val data = JsonObject().apply {
                    addProperty("id", id)
                    addProperty("delivery", 1)
                    addProperty("includeChanges", includeChanges)
                    addProperty("snapshot", expected.snapshot)
                    addProperty("binding", expected.binding)
                }
                val stream = file.startWrite()
                try {
                    stream.write(data.toString().toByteArray())
                    file.finishWrite(stream)
                } catch (error: IOException) {
                    file.failWrite(stream)
                    throw error
                }
                try {
                    when (module("register", name, id)) {
                        "ok" -> Unit
                        "baseline_timeout" -> throw java.util.concurrent.TimeoutException()
                        "capacity" -> throw CapacityException()
                        else -> throw IOException("register_failed")
                    }
                } catch (error: Exception) {
                    remove(name)
                    throw error
                }
            }
        }

    suspend fun isAuthorized(name: String, document: JsonObject, config: RedirectConfig): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = grant(name)
                if (!file.baseFile.exists()) {
                    remove(name)
                    return@withLock false
                }
                val data = JsonParser.parseString(file.readFully().decodeToString()).asJsonObject
                if (data["delivery"]?.asInt != 1) return@withLock false
                val expected = try {
                    binding(name, document, config)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (expected != null && data["binding"]?.asString == expected.binding &&
                    data["snapshot"]?.asString == expected.snapshot && module("check", name, data["id"].asString) == "true"
                ) return@withLock true
                remove(name)
                false
            }
        }

    data class Status(
        val running: Boolean,
        val issued: Int,
        val pending: Int,
        val updated: Int,
        val conflict: Int,
        val skipped: Int,
        val invalid: Int,
        val failure: String,
        val requested: Boolean,
        val includeChanges: Boolean,
    )

    suspend fun status(name: String) = query(name, "status")

    suspend fun retry(name: String) = query(name, "retry")

    private suspend fun query(name: String, action: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val data = JsonParser.parseString(grant(name).readFully().decodeToString()).asJsonObject
            val result = JsonParser.parseString(module(action, name, data["id"].asString)).asJsonObject
            Status(
                result["running"].asBoolean, result["issued"].asInt, result["pending"].asInt,
                result["updated"].asInt, result["conflict"].asInt, result["skipped"].asInt,
                result["invalid"].asInt, result["failure"].asString, result["requested"].asBoolean,
                data["includeChanges"]?.asBoolean == true,
            )
        }
    }

    suspend fun revoke(name: String) = withContext(Dispatchers.IO) {
        lock.withLock { remove(name) }
    }

    // 与撤销串行化，只保护创建和发布，不在复制或等待模块时持锁。
    internal suspend fun <T> withGrant(name: String, id: String, action: () -> T): T = lock.withLock {
        val data = JsonParser.parseString(grant(name).readFully().decodeToString()).asJsonObject
        check(data["id"].asString == id)
        action()
    }

    private fun remove(name: String) {
        val file = grant(name)
        val revoked = File(file.baseFile.parentFile, "$name.revoked")
        if (revoked.exists()) finishRemoval(name, revoked)
        if (!file.baseFile.exists()) return
        if (!file.baseFile.renameTo(revoked)) throw IOException("revoke_failed")
        finishRemoval(name, revoked)
    }

    private fun finishRemoval(name: String, revoked: File) {
        val data = JsonParser.parseString(revoked.readText()).asJsonObject
        if (data.has("snapshot")) {
            if (module("revoke", name) != "ok") throw IOException("revoke_failed")
            discardPending(data["id"].asString)
        }
        if (!revoked.delete()) throw IOException("revoke_failed")
    }

    internal fun discardPending(id: String, task: UUID? = null) {
        val directory = File(app.noBackupFilesDir, "export_pending")
        if (!directory.exists()) return
        val records = if (task == null) {
            directory.listFiles() ?: throw IOException("pending_list")
        } else {
            val file = File(directory, "$task.json")
            if (!file.exists()) return
            arrayOf(file)
        }
        for (file in records) {
            if (file.extension != "json") continue
            val record = AtomicFile(file)
            val saved = JsonParser.parseString(record.readFully().decodeToString()).asJsonObject
            if (saved["grant"].asString != id) continue
            val folder = saved["target"].asString.substringBeforeLast('/') + "/"
            val selection = "is_pending=1 AND owner_package_name=? AND relative_path=?"
            if (saved.has("uri")) {
                val uri = Uri.parse(saved["uri"].asString)
                require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY &&
                    uri.pathSegments.first() == MediaStore.VOLUME_EXTERNAL_PRIMARY && uri.lastPathSegment?.toLongOrNull() != null)
                app.contentResolver.delete(uri, selection, arrayOf(app.packageName, folder))
            } else {
                val temporary = saved["temporary"].asString
                val prefix = "srx-${UUID.fromString(file.nameWithoutExtension)}"
                require(temporary == prefix || temporary.startsWith("$prefix."))
                // 只回收插入窗口中的临时名称，不能按最终文件名猜测归属。
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val filter = "$selection AND _display_name=?"
                val args = arrayOf(app.packageName, folder, temporary)
                val query = Bundle().apply {
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, filter)
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                }
                val resolver = app.contentResolver
                requireNotNull(resolver.query(collection, arrayOf("_id"), query, null)).use { rows ->
                    if (rows.moveToFirst()) {
                        check(rows.count == 1)
                        val item = ContentUris.withAppendedId(collection, rows.getLong(0))
                        check(resolver.delete(item, filter, args) == 1)
                    }
                }
            }
            record.delete()
            if (file.exists()) throw IOException("pending_delete")
        }
    }

    internal suspend fun invalidateAndSave(name: String, save: suspend () -> Unit) {
        lock.withLock {
            remove(name)
            save()
        }
    }

    private companion object {
        val lock = Mutex()
    }
}

internal fun JsonObject.rules(): List<JsonObject> = getAsJsonObject("users")
    .getAsJsonObject("0").getAsJsonArray("export_rules").map { it.asJsonObject }
