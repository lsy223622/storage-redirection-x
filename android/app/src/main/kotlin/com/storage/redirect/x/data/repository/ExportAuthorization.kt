package com.storage.redirect.x.data.repository

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle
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

// 授权只存于当前安装的私有目录。每次消费都要重验两端身份和隔离配置。
class ExportAuthorization(context: Context) {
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
        val result = RootService.runCommand("stat -c '%d:%i:%z' '${Paths.appConfigFile(name)}'")
        if (!result.isSuccess || result.stdout.isBlank()) throw IOException("isolation_required")
        return result.stdout.trim()
    }

    private suspend fun binding(name: String, document: JsonObject, config: RedirectConfig): String {
        require(Process.myUserHandle() == UserHandle.getUserHandleForUid(0) && config.userId == 0 && name != app.packageName)
        val profile = requireNotNull(config.getAppConfig(name))
        require(profile.isEnabled && document.get("package_name").asString == name)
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
        return listOf(identity(name), identity(app.packageName), previous, profile.toUserJson(), stored)
            .joinToString("\n").toByteArray().sha256()
    }

    suspend fun prepare(name: String, document: JsonObject, config: RedirectConfig): String =
        withContext(Dispatchers.IO) { binding(name, document, config) }

    suspend fun authorize(name: String, document: JsonObject, config: RedirectConfig, expected: String) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = grant(name)
                require(binding(name, document, config) == expected)
                val data = JsonObject().apply {
                    addProperty("id", UUID.randomUUID().toString())
                    addProperty("binding", expected)
                }
                val stream = file.startWrite()
                try {
                    stream.write(data.toString().toByteArray())
                    file.finishWrite(stream)
                } catch (error: IOException) {
                    file.failWrite(stream)
                    throw error
                }
            }
        }

    suspend fun isAuthorized(name: String, document: JsonObject, config: RedirectConfig): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = grant(name)
                if (!file.baseFile.exists()) return@withLock false
                val expected = try {
                    binding(name, document, config)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (expected != null && JsonParser.parseString(file.readFully().decodeToString()).asJsonObject["binding"]?.asString == expected) {
                    return@withLock true
                }
                remove(file)
                false
            }
        }

    suspend fun revoke(name: String) = withContext(Dispatchers.IO) {
        lock.withLock { remove(grant(name)) }
    }

    private fun remove(file: AtomicFile) {
        file.delete()
        if (file.baseFile.exists()) throw IOException("revoke_failed")
    }

    internal suspend fun invalidateAndSave(name: String, save: suspend () -> Unit) {
        lock.withLock {
            remove(grant(name))
            save()
        }
    }

    private companion object {
        val lock = Mutex()
    }
}

internal fun JsonObject.rules(): List<JsonObject> = getAsJsonObject("users")
    .getAsJsonObject("0").getAsJsonArray("export_rules").map { it.asJsonObject }
