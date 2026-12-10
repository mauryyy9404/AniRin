package com.anizen.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.anizen.BuildConfig
import com.anizen.ui.torrent.RemoteTorrentTransport
import com.anizen.ui.torrent.TorrentEngine
import java.io.IOException
import java.net.Proxy
import okhttp3.OkHttpClient
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal const val ANIMETOSHO_SCHEME = "anizentorrent"

@OptIn(UnstableApi::class)
internal class AnimeToshoPlayback private constructor(private val context: Context) {
    private var transport: RemoteTorrentTransport? = null
    private var session: Session? = null
    @Volatile private var activeMediaId: String? = null

    private data class Session(
        val torrentKey: String,
        val fileName: String?,
        val jniOnly: Boolean,
        val id: String,
        val engine: TorrentEngine,
        val source: DataSource.Factory,
    )

    @Synchronized
    private fun source(uri: Uri): DataSource {
        if (transport?.disconnected == true) session = null
        val magnet = uri.getQueryParameter("magnet") ?: throw IOException("Falta el enlace magnet")
        val torrentKey = magnet.substringBefore('&')
        val name = uri.getQueryParameter("file")
        val jniOnly = BuildConfig.DEBUG && forceJniForBenchmark
        val existing = session?.takeIf { it.torrentKey == torrentKey }
        if (existing != null) {
            if (existing.fileName == name && existing.jniOnly == jniOnly) return existing.source.createDataSource()
            // The JNI engine cannot safely reconfigure a live package for another file.
            // Retire its private process before opening the next file in a fresh engine.
            session = null
            val worker = transport
            transport = null
            worker?.retire()
        } else {
            close()
        }
        val engine = startEngine()
        val openingActiveItem = activeMediaId == uri.toString()
        var id: String? = null
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            val key = engine.add(magnet)
            id = key
            val deadline = android.os.SystemClock.elapsedRealtime() + 90_000
            var report = engine.status(key)
            while (!report.optBoolean("ready") && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (openingActiveItem && activeMediaId != uri.toString()) {
                    throw IOException("Se cerró la reproducción torrent")
                }
                Thread.sleep(500)
                report = engine.status(key)
            }
            if (!report.optBoolean("ready")) throw IOException("El torrent no devolvió los metadatos")
            val files = engine.files(report)
            val video = files.singleOrNull {
                it.length > 0 && if (name != null) {
                    it.name.substringAfterLast('/') == name
                } else {
                    it.name.substringAfterLast('.').lowercase() in setOf("mkv", "mp4", "m4v", "webm", "mov", "ts", "avi")
                }
            } ?: throw IOException("No se pudo identificar el archivo del episodio")
            engine.configure(key, files.size, listOf(video))
            val endpoint = if (jniOnly) null else try {
                engine.playbackEndpoint(key, video.index)
            } catch (error: IOException) {
                Log.w("AniZenAnimeTosho", "HTTP local no disponible; usando JNI", error)
                null
            }
            Log.i(
                "AniZenAnimeTosho",
                "torrent configured fileIndex=${video.index} " +
                    "peers=${report.optInt("numPeers")} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}",
            )
            val firstBytesRecorded = AtomicBoolean()
            val factory = DataSource.Factory {
                val jni = engine.source(key, listOf(video))
                object : DataSource by jni {
                    private var delegate: DataSource = jni
                    private val listeners = mutableListOf<TransferListener>()
                    private var readOffset = 0L

                    override fun addTransferListener(transferListener: TransferListener) {
                        listeners += transferListener
                    }

                    override fun open(dataSpec: DataSpec): Long {
                        readOffset = dataSpec.position
                        if (endpoint != null) {
                            val http = loopbackHttp.createDataSource()
                            listeners.forEach(http::addTransferListener)
                            try {
                                val length = http.open(dataSpec.buildUpon().setUri(endpoint).build())
                                delegate = http
                                Log.d("AniZenAnimeTosho", "torrent open transport=http offset=$readOffset")
                                return length
                            } catch (error: IOException) {
                                runCatching { http.close() }
                                if (Thread.currentThread().isInterrupted) throw error
                                Log.w("AniZenAnimeTosho", "No se pudo abrir HTTP local; usando JNI", error)
                            }
                        }
                        delegate = jni
                        listeners.forEach(jni::addTransferListener)
                        Log.d("AniZenAnimeTosho", "torrent open transport=jni offset=$readOffset")
                        return jni.open(dataSpec.buildUpon().setUri(video.uri).build())
                    }

                    override fun getUri(): Uri? = delegate.uri

                    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

                    override fun close() = delegate.close()

                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val readStarted = android.os.SystemClock.elapsedRealtime()
                        val count = delegate.read(buffer, offset, length)
                        val readMs = android.os.SystemClock.elapsedRealtime() - readStarted
                        if (readMs >= 1_500) Log.d("AniZenAnimeTosho", "torrent slow_read offset=$readOffset elapsedMs=$readMs bytes=$count")
                        if (count > 0) readOffset += count
                        if (count > 0 && firstBytesRecorded.compareAndSet(false, true)) {
                            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt
                            TorrentStartupHistory.recordFirstBytes(uri, elapsedMs)
                            Log.i("AniZenAnimeTosho", "torrent first_bytes_ms=$elapsedMs fileIndex=${video.index}")
                        }
                        return count
                    }
                }
            }
            session = Session(torrentKey, name, jniOnly, key, engine, factory)
            return factory.createDataSource()
        } catch (error: Exception) {
            id?.let { removeTorrent(engine, it) }
            if (error !is IOException) throw IOException("Falló la apertura del torrent", error)
            throw error
        }
    }

    private fun startEngine(): TorrentEngine {
        transport?.takeUnless { it.disconnected }?.let { return TorrentEngine(it) }
        val worker = RemoteTorrentTransport(context)
        try {
            if (!worker.start()) throw IOException("No se pudo iniciar el motor torrent")
            transport = worker
            return TorrentEngine(worker)
        } catch (error: Exception) {
            worker.disconnect()
            throw error
        }
    }

    fun onMediaItemChanged(mediaId: String?) {
        val previous = activeMediaId
        activeMediaId = mediaId
        if (previous?.startsWith("$ANIMETOSHO_SCHEME:") == true && previous != mediaId) cleanup.execute(::closeInactive)
    }

    companion object {
        @Volatile var forceJniForBenchmark = false
        private val loopbackHttp = OkHttpDataSource.Factory(
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).build(),
        )
        private var instance: AnimeToshoPlayback? = null

        @Synchronized
        fun get(context: Context): AnimeToshoPlayback =
            instance ?: AnimeToshoPlayback(context.applicationContext).also { instance = it }

        private val cleanup = Executors.newSingleThreadExecutor { task ->
            Thread(task, "AnimeTosho cleanup").apply { isDaemon = true }
        }
    }

    @Synchronized
    private fun closeInactive() {
        val activeTorrent = activeMediaId?.let(Uri::parse)?.takeIf { it.scheme == ANIMETOSHO_SCHEME }
            ?.getQueryParameter("magnet")?.substringBefore('&')
        if (session?.torrentKey != activeTorrent) close()
        if (activeTorrent == null) {
            val worker = transport
            transport = null
            // Closing the binder client leaves the native engine and its sockets alive.
            runCatching { worker?.retire() }.onFailure { error ->
                Log.w("AniZenAnimeTosho", "No se pudo cerrar el proceso torrent", error)
            }
        }
    }

    private fun close() {
        val old = session ?: return
        session = null
        removeTorrent(old.engine, old.id)
    }

    private fun removeTorrent(engine: TorrentEngine, id: String) {
        // Shutdown puts the native engine into a terminal state for this process.
        // Removing the torrent closes its connections and releases its piece cache.
        runCatching { engine.remove(id) }.onFailure { error ->
            Log.w("AniZenAnimeTosho", "No se pudo retirar el torrent", error)
        }
    }

    fun routingFactory(fallback: DataSource.Factory): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private val listeners = mutableListOf<TransferListener>()
            private var delegate: DataSource? = null

            override fun addTransferListener(transferListener: TransferListener) {
                listeners.add(transferListener)
                delegate?.addTransferListener(transferListener)
            }

            override fun open(dataSpec: DataSpec): Long {
                val selected = if (dataSpec.uri.scheme == ANIMETOSHO_SCHEME) source(dataSpec.uri)
                else fallback.createDataSource()
                delegate = selected
                listeners.forEach(selected::addTransferListener)
                return selected.open(dataSpec)
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                checkNotNull(delegate).read(buffer, offset, length)

            override fun getUri(): Uri? = delegate?.uri

            override fun getResponseHeaders(): Map<String, List<String>> = delegate?.responseHeaders.orEmpty()

            override fun close() {
                val selected = delegate
                delegate = null
                selected?.close()
            }
        }
    }
}
