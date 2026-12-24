package com.storage.redirect.x.data.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Uri
import android.os.PersistableBundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.AtomicFile
import android.util.Log
import com.storage.redirect.x.data.repository.ExportAuthorization
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

class ExportNotice : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token") ?: return
        if (!token.matches(Regex("[0-9a-f-]{36}"))) return
        val job = JobInfo.Builder(2703, ComponentName(context, ExportJob::class.java))
            .setExtras(PersistableBundle().apply { putString("token", token) })
            .setOverrideDeadline(0)
            .build()
        if (context.getSystemService(JobScheduler::class.java).schedule(job) != JobScheduler.RESULT_SUCCESS) {
            Log.w("SRXExport", "schedule failed")
        }
    }
}

class ExportJob : JobService() {
    private companion object {
        val receiving = AtomicBoolean()
    }

    private var worker: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val token = params.extras.getString("token") ?: return false
        worker = CoroutineScope(Dispatchers.IO).launch {
            // JobScheduler 的取消可能先于阻塞写入返回，避免重试同时打开同一待发布行。
            if (!receiving.compareAndSet(false, true)) {
                jobFinished(params, false)
                return@launch
            }
            try {
                receive(token)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                Log.w("SRXExport", "delivery interrupted", e)
            } finally {
                receiving.set(false)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.cancel()
        return false
    }

    private suspend fun receive(token: String) {
        LocalServerSocket("srx.export.$token").use { server ->
            val poll = StructPollfd().apply {
                fd = server.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            if (Os.poll(arrayOf(poll), 5000) < 1) return
            server.accept().use { socket ->
                check(socket.peerCredentials.uid == 0)
                socket.soTimeout = 120000
                val input = DataInputStream(socket.inputStream)
                val operation = input.read()
                if (operation == 5) {
                    val task = UUID.fromString(input.readUTF())
                    val grant = input.readUTF()
                    val source = input.readUTF()
                    val authorization = ExportAuthorization(this)
                    authorization.withGrant(source, grant) { authorization.discardPending(grant, task) }
                    socket.outputStream.write(1)
                    return
                }
                check(operation == 6)
                val fd = requireNotNull(socket.ancillaryFileDescriptors?.singleOrNull())
                try {
                    publish(socket, fd, input)
                } finally {
                    Os.close(fd)
                }
            }
        }
    }

    private suspend fun copy(fd: FileDescriptor, uri: Uri, size: Long): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(262144)
        var offset = 0L
        requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { stream ->
            while (offset < size) {
                coroutineContext.ensureActive()
                val n = Os.read(fd, buffer, 0, minOf(size - offset, buffer.size.toLong()).toInt())
                if (n <= 0) throw IOException("short_read")
                stream.write(buffer, 0, n)
                sha.update(buffer, 0, n)
                offset += n
            }
        }
        val expected = sha.digest()
        check(MessageDigest.isEqual(expected, digest(uri)))
        return expected
    }

    private suspend fun digest(uri: Uri): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(262144)
        requireNotNull(contentResolver.openInputStream(uri)).use { stream ->
            while (true) {
                coroutineContext.ensureActive()
                val n = stream.read(buffer)
                if (n == -1) break
                sha.update(buffer, 0, n)
            }
        }
        return sha.digest()
    }

    private fun owned(uri: Uri, folder: String, pending: Boolean): Boolean {
        val columns = arrayOf(MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.IS_PENDING)
        return contentResolver.query(uri, columns, null, null, null)?.use {
            it.moveToFirst() && it.getString(0) == packageName && it.getString(1) == folder &&
                (it.getInt(2) != 0) == pending
        } == true
    }

    private fun displayName(uri: Uri, folder: String): String? {
        val columns = arrayOf(MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.RELATIVE_PATH,
            MediaColumns.IS_PENDING, MediaColumns.DISPLAY_NAME, MediaColumns.IS_TRASHED)
        return contentResolver.query(uri, columns, null, null, null)?.use {
            if (it.moveToFirst() && it.getString(0) == packageName && it.getString(1) == folder &&
                it.getInt(2) == 0 && it.getInt(4) == 0) it.getString(3) else null
        }
    }

    private suspend fun unchanged(previous: JSONObject, folder: String, mime: String): Boolean {
        val uri = Uri.parse(previous.getString("uri"))
        if (!uri.toString().startsWith("${collection(folder, mime)}/")) return false
        val name = previous.getString("name")
        return try {
            if (displayName(uri, folder) != name) return false
            val hash = digest(uri).joinToString("") { "%02x".format(it) }
            hash == previous.getString("digest") && displayName(uri, folder) == name
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }

    private fun matchesMedia(fd: FileDescriptor, mime: String): Boolean {
        if (mime.isEmpty()) return true
        if (mime.startsWith("image/")) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd, null, options)
            return options.outWidth > 0 && options.outHeight > 0 && options.outMimeType == mime
        }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(fd)
            val tracks = (0 until extractor.trackCount).mapNotNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
            }
            val hasVideo = tracks.any { it.startsWith("video/") }
            when (mime) {
                "video/webm", "video/mp4" -> hasVideo
                "audio/mp4" -> !hasVideo && tracks.any { it.startsWith("audio/") }
                "audio/x-wav" -> !hasVideo && "audio/raw" in tracks
                else -> !hasVideo && mime in tracks
            }
        } catch (_: IOException) {
            false
        } finally {
            extractor.release()
        }
    }

    private fun collection(folder: String, mime: String): Uri {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        return when (folder.substringBefore('/')) {
            "Download" -> MediaStore.Downloads.getContentUri(volume)
            "Documents" -> MediaStore.Files.getContentUri(volume)
            "Pictures", "DCIM", "Movies", "Music" -> when {
                mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(volume)
                mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(volume)
                mime.startsWith("audio/") -> MediaStore.Audio.Media.getContentUri(volume)
                else -> throw IllegalArgumentException("media")
            }
            else -> throw IllegalArgumentException("collection")
        }
    }

    private fun savePending(record: AtomicFile, saved: JSONObject) {
        val stream = record.startWrite()
        try {
            stream.write(saved.toString().toByteArray())
            record.finishWrite(stream)
        } catch (e: IOException) {
            record.failWrite(stream)
            throw e
        }
        check(record.readFully().decodeToString() == saved.toString())
    }

    private fun pending(record: AtomicFile, grant: String, target: String, folder: String, mime: String): Uri {
        val collection = collection(folder, mime)
        if (record.baseFile.exists()) {
            val saved = JSONObject(record.readFully().decodeToString())
            check(saved.getString("grant") == grant && saved.getString("target") == target)
            if (saved.has("uri")) {
                val uri = Uri.parse(saved.getString("uri"))
                check(uri.toString().startsWith("$collection/") && owned(uri, folder, true))
                return uri
            }
            ExportAuthorization(this).discardPending(grant, UUID.fromString(record.baseFile.nameWithoutExtension))
        }
        // 插入前持久化任务名，进程在取得 URI 前退出也可定位唯一待发布行。
        val suffix = target.substringAfterLast('/').substringAfterLast('.', "")
        val temporary = "srx-${record.baseFile.nameWithoutExtension}" + if (suffix.isEmpty()) "" else ".$suffix"
        val saved = JSONObject().put("grant", grant).put("target", target).put("temporary", temporary)
        savePending(record, saved)
        val values = ContentValues().apply {
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.DISPLAY_NAME, temporary)
            if (mime.isNotEmpty()) put(MediaColumns.MIME_TYPE, mime)
            put(MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(contentResolver.insert(collection, values))
        try {
            savePending(record, saved.put("uri", uri.toString()))
            return uri
        } catch (e: Exception) {
            discard(record, uri, folder)
            throw e
        }
    }

    private fun discard(record: AtomicFile, uri: Uri, folder: String) {
        if (owned(uri, folder, true)) {
            check(contentResolver.delete(uri, "is_pending=1", null) == 1)
            record.delete()
        }
    }

    private suspend fun publish(socket: LocalSocket, fd: FileDescriptor, input: DataInputStream) {
        val stat = Os.fstat(fd)
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size > 0)
        check(Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE == OsConstants.O_RDONLY)
        val task = UUID.fromString(input.readUTF())
        val grant = input.readUTF()
        val source = input.readUTF()
        val target = input.readUTF()
        val mime = input.readUTF()
        val proposal = input.readUTF()
        val previous = input.readUTF().takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
        val skip = input.readBoolean()
        val folder = target.substringBeforeLast('/') + "/"
        require(folder.count { it == '/' } >= 2 && ".." !in target.split('/'))
        coroutineContext.ensureActive()
        val authorization = ExportAuthorization(this)
        val output = DataOutputStream(socket.outputStream)
        if (!matchesMedia(fd, mime)) {
            output.writeByte(0)
            return
        }
        if (previous != null && !unchanged(previous, folder, mime)) {
            output.writeByte(2)
            return
        }
        Os.lseek(fd, 0, OsConstants.SEEK_SET)
        val record = AtomicFile(File(noBackupFilesDir, "export_pending/$task.json"))
        val uri = authorization.withGrant(source, grant) {
            if (proposal.isEmpty()) {
                pending(record, grant, target, folder, mime)
            } else {
                Uri.parse(proposal).also { check(proposal.startsWith("${collection(folder, mime)}/")) }
            }
        }
        val isPending = owned(uri, folder, true)
        if (!isPending && (proposal.isEmpty() || !owned(uri, folder, false))) {
            output.writeByte(2)
            return
        }
        output.writeByte(if (isPending) 1 else 4)
        // 模块已记录的副本只读复核，禁止重写或另建一份。
        var canDiscard = proposal.isEmpty()
        try {
            val hash = if (proposal.isEmpty()) copy(fd, uri, stat.st_size) else digest(uri)
            output.write(hash)
            // 发出 URI 后断线无法判断许可是否已落盘，保留副本等待复核。
            canDiscard = false
            output.writeUTF(uri.toString())
            val decision = input.read()
            canDiscard = decision == 0 && proposal.isEmpty()
            if (decision == 0) return
            check(decision == 1)
            coroutineContext.ensureActive()
        } finally {
            if (isPending && canDiscard) {
                authorization.withGrant(source, grant) { discard(record, uri, folder) }
            }
        }
        if (isPending && previous != null && !unchanged(previous, folder, mime)) {
            output.writeByte(2)
            return
        }
        val requested = target.substringAfterLast('/')
        val name = authorization.withGrant(source, grant) {
            if (isPending) {
                check(owned(uri, folder, true))
                val saved = JSONObject(record.readFully().decodeToString())
                check(saved.getString("uri") == uri.toString() && saved.getString("grant") == grant)
                if (skip) {
                    val reserve = ContentValues().apply { put(MediaColumns.DISPLAY_NAME, requested) }
                    check(contentResolver.update(uri, reserve, "is_pending=1", null) == 1)
                    val exact = contentResolver.query(uri, arrayOf(MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                        it.moveToFirst() && it.getString(0) == requested
                    }
                    if (exact != true) {
                        discard(record, uri, folder)
                        return@withGrant null
                    }
                }
                val values = ContentValues().apply {
                    if (saved.has("temporary") && !skip) put(MediaColumns.DISPLAY_NAME, requested)
                    put(MediaColumns.IS_PENDING, 0)
                }
                check(contentResolver.update(uri, values, "is_pending=1", null) == 1)
            }
            val actual = requireNotNull(displayName(uri, folder))
            record.delete()
            actual
        }
        if (name == null || (skip && name != requested)) {
            output.writeByte(if (name == null) 3 else 2)
            return
        }
        output.writeByte(1)
        output.writeUTF(name)
    }
}
