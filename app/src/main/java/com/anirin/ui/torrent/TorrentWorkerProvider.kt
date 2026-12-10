package com.anirin.ui.torrent

import android.content.ContentProvider
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.RemoteException
import java.io.File
import java.io.IOException
import webtor.app.EngineHost

/** Owns the JNI engine in a process whose failure cannot terminate the player. */
class TorrentWorkerProvider : ContentProvider() {
    private val host by lazy { EngineHost() }
    private var started = false

    override fun onCreate() = true

    @Synchronized
    private fun start(): Boolean {
        if (started) return true
        val storage = File(checkNotNull(context).noBackupFilesDir, "animetosho")
        if (!storage.isDirectory && !storage.mkdirs()) return false
        started = host.startEngine(storage.absolutePath.toByteArray(), 24) == 0
        return started
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val input = extras ?: Bundle.EMPTY
        return Bundle().apply {
            when (method) {
                "start" -> putBoolean("ok", start())
                "request" -> putByteArray("bytes", host.requestEngine(
                    checkNotNull(arg), checkNotNull(input.getString("path")), input.getByteArray("body") ?: ByteArray(0),
                ))
                "open" -> putLong("handle", host.openPlayback(checkNotNull(arg), input.getInt("index")))
                "read" -> {
                    val size = input.getInt("size")
                    require(size in 1..64 * 1024)
                    val bytes = ByteArray(size)
                    val count = host.readPlayback(input.getLong("handle"), input.getLong("offset"), size, bytes)
                    putInt("count", count)
                    if (count in 1..size) putByteArray("bytes", if (count == size) bytes else bytes.copyOf(count))
                }
                "close" -> host.closePlayback(input.getLong("handle"))
                "retire" -> Process.killProcess(Process.myPid())
                else -> throw IllegalArgumentException("Unknown torrent operation")
            }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

internal class RemoteTorrentTransport(context: Context) : TorrentTransport {
    private val client: ContentProviderClient = context.contentResolver.acquireUnstableContentProviderClient(
        "${context.packageName}.torrentworker",
    ) ?: throw IOException("No se pudo conectar con el motor torrent")

    @Volatile
    var disconnected = false
        private set

    fun start(): Boolean = call("start").getBoolean("ok")

    fun retire() {
        try {
            call("retire")
        } catch (error: IOException) {
            // The worker normally dies before replying to this call.
            if (!disconnected) throw error
        } finally {
            disconnect()
        }
    }

    private fun call(method: String, value: String? = null, data: Bundle? = null): Bundle {
        if (disconnected) throw IOException("Se cerró el proceso torrent")
        return try {
            client.call(method, value, data) ?: throw IOException("Respuesta vacía del motor torrent")
        } catch (error: RemoteException) {
            disconnect()
            throw IOException("Se interrumpió la conexión con el motor torrent", error)
        } catch (error: RuntimeException) {
            throw IOException("Falló la operación torrent $method", error)
        }
    }

    @Synchronized
    fun disconnect() {
        if (disconnected) return
        disconnected = true
        client.close()
    }

    override fun requestEngine(method: String, path: String, body: ByteArray): ByteArray =
        call("request", method, Bundle().apply {
            putString("path", path)
            putByteArray("body", body)
        }).getByteArray("bytes") ?: throw IOException("El motor torrent devolvió una respuesta inválida")

    override fun openPlayback(id: String, fileIndex: Int): Long =
        call("open", id, Bundle().apply { putInt("index", fileIndex) }).getLong("handle")

    override fun readPlayback(handle: Long, offset: Long, size: Int, target: ByteArray): Int {
        val reply = call("read", data = Bundle().apply {
            putLong("handle", handle)
            putLong("offset", offset)
            putInt("size", size)
        })
        val count = reply.getInt("count")
        if (count > 0) {
            val bytes = reply.getByteArray("bytes")
            if (bytes == null || count != bytes.size || count > size) throw IOException("Lectura torrent inválida")
            bytes.copyInto(target)
        }
        return count
    }

    override fun closePlayback(handle: Long) {
        if (!disconnected) call("close", data = Bundle().apply { putLong("handle", handle) })
    }
}
