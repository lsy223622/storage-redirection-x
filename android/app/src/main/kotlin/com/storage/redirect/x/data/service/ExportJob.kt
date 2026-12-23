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
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Uri
import android.os.PersistableBundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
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
    private var worker: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val token = params.extras.getString("token") ?: return false
        worker = CoroutineScope(Dispatchers.IO).launch {
            try {
                receive(token)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                Log.w("SRXExport", "delivery interrupted", e)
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
                check(input.read() == 1)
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
        requireNotNull(contentResolver.openInputStream(uri)).use { stream ->
            while (true) {
                coroutineContext.ensureActive()
                val n = stream.read(buffer)
                if (n == -1) break
                sha.update(buffer, 0, n)
            }
        }
        check(MessageDigest.isEqual(expected, sha.digest()))
        return expected
    }

    private fun owned(uri: Uri, folder: String, pending: Boolean): Boolean {
        val columns = arrayOf(MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.IS_PENDING)
        return contentResolver.query(uri, columns, null, null, null)?.use {
            it.moveToFirst() && it.getString(0) == packageName && it.getString(1) == folder &&
                (it.getInt(2) != 0) == pending
        } == true
    }

    private suspend fun publish(socket: LocalSocket, fd: FileDescriptor, input: DataInputStream) {
        val stat = Os.fstat(fd)
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size > 0)
        check(Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE == OsConstants.O_RDONLY)
        val target = input.readUTF()
        val folder = target.substringBeforeLast('/') + "/"
        require(folder.startsWith("Download/") && folder != "Download/" && ".." !in target.split('/'))
        val values = ContentValues().apply {
            put(MediaColumns.RELATIVE_PATH, folder)
            put(MediaColumns.DISPLAY_NAME, target.substringAfterLast('/'))
            put(MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        coroutineContext.ensureActive()
        val uri = requireNotNull(contentResolver.insert(collection, values))
        var published = false
        try {
            check(owned(uri, folder, true))
            val output = DataOutputStream(socket.outputStream)
            output.write(copy(fd, uri, stat.st_size))
            output.writeUTF(uri.toString())
            check(input.read() == 1)
            coroutineContext.ensureActive()
            check(owned(uri, folder, true))
            values.clear()
            values.put(MediaColumns.IS_PENDING, 0)
            check(contentResolver.update(uri, values, null, null) == 1)
            published = true
            check(owned(uri, folder, false))
            output.writeByte(1)
        } finally {
            if (!published && owned(uri, folder, true)) {
                check(contentResolver.delete(uri, "is_pending=1", null) == 1)
            }
        }
    }
}
