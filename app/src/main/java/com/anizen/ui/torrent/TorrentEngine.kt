package com.anizen.ui.torrent

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import webtor.app.EngineHost

internal data class TorrentFile(val index: Int, val name: String, val length: Long, val type: String) {
    val uri: Uri get() = Uri.Builder().scheme("torrent").authority("file")
        .appendPath(index.toString()).appendPath(name.substringAfterLast('/')).build()

    val subtitleMime: String?
        get() = when (name.substringAfterLast('.').lowercase()) {
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa" -> "text/x-ssa"
            "ttml" -> "application/ttml+xml"
            else -> null
        }
}

internal class TorrentEngine(private val host: TorrentTransport) {
    constructor(host: EngineHost) : this(LocalTorrentTransport(host))
    fun add(magnet: String): String = request("/add", JSONObject()
        .put("torrentId", magnet).put("prepare", true)).getString("id")

    fun status(id: String): JSONObject = request("/torrent/$id")

    fun playbackEndpoint(id: String, fileIndex: Int): Uri {
        val response = request("/play", JSONObject().put("id", id).put("fileIndex", fileIndex))
        val uri = Uri.parse(response.optString("streamUrl").ifBlank { response.optString("stream_url") })
        if (uri.scheme != "http" || uri.host != "127.0.0.1" || uri.port !in 1..65535 ||
            uri.userInfo != null || uri.query != null || uri.fragment != null ||
            uri.pathSegments != listOf("torrent", id, "file", fileIndex.toString())
        ) throw IOException("El motor devolvió una dirección local inválida")
        return uri
    }

    fun files(status: JSONObject): List<TorrentFile> {
        val files = status.getJSONArray("files")
        return List(files.length()) { position ->
            val file = files.getJSONObject(position)
            TorrentFile(file.getInt("index"), file.getString("name"), file.getLong("length"), file.optString("type"))
        }
    }

    fun configure(id: String, totalFiles: Int, selectedFiles: List<TorrentFile>) {
        // Direct Play requires one null descriptor per file in the torrent.
        val descriptors = JSONArray().apply {
            repeat(totalFiles) { put(JSONObject.NULL) }
        }
        request("/configure", JSONObject().put("id", id)
            .put("descriptors", descriptors)
            .put("selected", JSONArray(selectedFiles.map { it.index }))
            .put("storageMode", "stream").put("streamCacheBytes", 64L * 1024 * 1024))
    }

    fun remove(id: String) {
        request("/remove", JSONObject().put("id", id).put("destroyStore", true), allowMissing = true)
        if (request("/torrent/$id", allowMissing = true) != null) {
            throw IOException("El torrent sigue registrado después de cerrarlo.")
        }
    }

    fun shutdown() {
        request("/shutdown", JSONObject())
    }

    private fun request(path: String, body: JSONObject? = null): JSONObject =
        checkNotNull(request(path, body, allowMissing = false))

    private fun request(path: String, body: JSONObject? = null, allowMissing: Boolean): JSONObject? {
        val response = host.requestEngine(
            if (body == null) "GET" else "POST", path, body?.toString()?.toByteArray() ?: ByteArray(0),
        )
        val separator = response.indexOf('\n'.code.toByte())
        if (separator < 0) throw IOException("Respuesta JNI inválida")
        val status = String(response, 0, separator, Charsets.UTF_8).toIntOrNull()
        if (allowMissing && status == 404) return null
        val payload = String(response, separator + 1, response.size - separator - 1, Charsets.UTF_8)
        if (status == null || status !in 200..299) {
            val detail = runCatching { JSONObject(payload).optString("error") }.getOrDefault("")
            throw IOException("Motor $path (HTTP $status)" + if (detail.isBlank()) "" else ": $detail")
        }
        return JSONObject(payload)
    }

    @OptIn(UnstableApi::class)
    fun source(id: String, files: List<TorrentFile>): BaseDataSource = object : BaseDataSource(true) {
        private val scratch = ByteArray(64 * 1024)
        private var uri: Uri? = null
        private var handle = 0L
        private var position = 0L
        private var remaining = 0L

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val file = files.firstOrNull { it.uri == dataSpec.uri } ?: throw IOException("Archivo desconocido")
            if (dataSpec.position > file.length) throw IOException("Posición fuera del archivo")
            position = dataSpec.position
            remaining = file.length - position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
            handle = host.openPlayback(id, file.index)
            if (handle == 0L) throw IOException("No se pudo abrir el archivo torrent")
            uri = dataSpec.uri
            transferStarted(dataSpec)
            return remaining
        }

        override fun getUri(): Uri? = uri

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return C.RESULT_END_OF_INPUT
            val size = minOf(remaining, length.toLong(), scratch.size.toLong()).toInt()
            val count = host.readPlayback(handle, position, size, scratch)
            if (count !in 1..size) throw IOException("Lectura de torrent interrumpida en $position")
            scratch.copyInto(buffer, offset, 0, count)
            position += count
            remaining -= count
            bytesTransferred(count)
            return count
        }

        override fun close() {
            if (handle == 0L) return
            try {
                host.closePlayback(handle)
            } finally {
                handle = 0
                uri = null
                transferEnded()
            }
        }
    }
}

