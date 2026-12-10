package com.anizen.ui.torrent

import android.app.AlertDialog
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

@OptIn(UnstableApi::class)
class TorrentExperimentActivity : ComponentActivity() {
    private lateinit var magnet: EditText
    private lateinit var open: Button
    private lateinit var stop: Button
    private lateinit var status: TextView
    private lateinit var view: PlayerView
    private var run: Job? = null
    private var lookup: Job? = null
    private var recentReleases = emptyList<AnimeToshoSource.Release>()
    private var resultsExpireAtMs = 0L
    private var resultsExpiry: Job? = null
    private var fromAnimeTosho = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        magnet = EditText(this).apply {
            hint = "magnet:?xt=…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            isSaveEnabled = false
        }
        open = Button(this).apply { text = "Abrir magnet"; setOnClickListener { start() } }
        stop = Button(this).apply {
            text = "Cerrar torrent"
            isEnabled = false
            setOnClickListener {
                if (run?.isActive == true) {
                    stopSession()
                } else if (lookup?.isActive == true) {
                    isEnabled = false
                    status.text = "Búsqueda cancelada."
                    lookup?.cancel()
                }
            }
        }
        status = TextView(this).apply { text = "Motor torrent experimental · caché de piezas de 64 MiB" }
        view = PlayerView(this).apply {
            setShowSubtitleButton(true)
            visibility = View.INVISIBLE
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (12 * resources.displayMetrics.density).toInt()
            ViewCompat.setOnApplyWindowInsetsListener(this) { root, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                root.setPadding(safe.left + padding, safe.top + padding, safe.right + padding, safe.bottom + padding)
                insets
            }
            addView(magnet)
            addView(open)
            addView(stop)
            addView(status)
            addView(view, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        val animeId = intent.getIntExtra("anilist_id", 0)
        val title = intent.getStringExtra("anime_title")
        val episode = intent.getStringExtra("episode_number")?.toDoubleOrNull() ?: 0.0
        val movie = intent.getBooleanExtra("torrent_movie", false)
        if (animeId > 0 && !title.isNullOrBlank() && episode.isFinite() && episode > 0) {
            fromAnimeTosho = true
            magnet.visibility = View.GONE
            open.text = "Buscar en AnimeTosho"
            open.setOnClickListener { searchAnimeTosho(animeId, title, episode, movie) }
            searchAnimeTosho(animeId, title, episode, movie)
        }
    }

    override fun onStop() {
        super.onStop()
        lookup?.cancel()
        stopSession()
    }

    private fun searchAnimeTosho(animeId: Int, title: String, episode: Double, movie: Boolean) {
        if (lookup?.isActive == true) return
        val cached = recentReleases.takeIf { SystemClock.elapsedRealtime() < resultsExpireAtMs }
        open.isEnabled = false
        if (cached == null) {
            open.text = "Buscar en AnimeTosho"
            stop.text = "Cancelar búsqueda"
            stop.isEnabled = true
            status.text = "Buscando el episodio en AnimeTosho…"
        }
        lookup = lifecycleScope.launch {
            try {
                val releases = cached ?: AnimeToshoSource().find(animeId, title, episode, movie) { checked, total ->
                    status.text = "Verificando pistas en español latino… · $checked de $total releases revisados"
                }.also { verified ->
                    if (verified.isNotEmpty()) rememberResults(verified)
                }
                if (releases.isEmpty()) {
                    status.text = "No encontré audio ni subtítulos latinos verificables para este episodio."
                    return@launch
                }
                stop.isEnabled = false
                val selection = choose("AnimeTosho · Español latino", releases.map { "${it.label}\n${it.title}" })
                if (selection == null) {
                    if (SystemClock.elapsedRealtime() < resultsExpireAtMs) {
                        open.text = "Volver a ver resultados"
                        status.text = "Releases con pistas latinas verificadas: ${releases.size}."
                    } else {
                        showExpiredResults()
                    }
                } else {
                    start(releases[selection])
                }
            } catch (e: java.io.IOException) {
                status.text = e.message ?: "No se pudo consultar AnimeTosho."
            } finally {
                if (run?.isActive != true) {
                    open.isEnabled = true
                    stop.text = "Cerrar torrent"
                    stop.isEnabled = false
                }
            }
        }
    }

    private fun rememberResults(releases: List<AnimeToshoSource.Release>) {
        recentReleases = releases
        resultsExpireAtMs = SystemClock.elapsedRealtime() + RESULTS_TTL_MS
        resultsExpiry?.cancel()
        resultsExpiry = lifecycleScope.launch {
            delay(RESULTS_TTL_MS)
            recentReleases = emptyList()
            resultsExpireAtMs = 0L
            if (open.isEnabled) showExpiredResults()
        }
    }

    private fun showExpiredResults() {
        open.text = "Buscar en AnimeTosho"
        status.text = "Los resultados caducaron. Vuelve a buscar para actualizar la lista."
    }

    private fun stopSession() {
        val session = run ?: return
        if (!session.isActive) return
        stop.isEnabled = false
        status.text = "Cerrando motor torrent…"
        session.cancel()
    }

    private fun start(release: AnimeToshoSource.Release? = null) {
        val link = release?.magnet ?: magnet.text.toString().trim()
        if (!link.startsWith("magnet:?", ignoreCase = true)) {
            status.text = "Introduce un enlace magnet válido."
            return
        }
        open.isEnabled = false
        stop.text = "Cerrar torrent"
        stop.isEnabled = true
        run = lifecycleScope.launch {
            try {
                playTorrent(link, release)?.let { Toast.makeText(this@TorrentExperimentActivity, it, Toast.LENGTH_LONG).show() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                Log.e(TAG, "JNI unavailable", e)
                Toast.makeText(this@TorrentExperimentActivity, "Biblioteca nativa no disponible.", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e(TAG, "Torrent session failed", e)
                Toast.makeText(this@TorrentExperimentActivity, e.message ?: "Falló el experimento torrent.", Toast.LENGTH_LONG).show()
            } finally {
                finish()
                Log.i(TAG, "session_process_exit pid=${Process.myPid()}")
                Process.killProcess(Process.myPid())
            }
        }
    }

    private suspend fun playTorrent(link: String, release: AnimeToshoSource.Release?): String? {
        var engine: TorrentEngine? = null
        var id: String? = null
        var player: ExoPlayer? = null
        val baseline = Debug.getPss()
        var peak = baseline
        var lastPeers = 0
        status.text = "Iniciando el motor torrent…"
        try {
            withContext(Dispatchers.IO + NonCancellable) {
                val host = webtor.app.EngineHost()
                val storage = File(noBackupFilesDir, "torrent-experiment")
                check(storage.isDirectory || storage.mkdirs()) { "No se pudo crear el directorio del motor." }
                check(host.startEngine(storage.absolutePath.toByteArray(), 24) == 0) { "No arrancó el motor." }
                val active = TorrentEngine(host)
                engine = active
                id = active.add(link)
            }
            val torrent = checkNotNull(engine)
            val key = checkNotNull(id)
            val files = withTimeoutOrNull(90_000) {
                while (true) {
                    val report = withContext(Dispatchers.IO) { torrent.status(key) }
                    lastPeers = report.optInt("numPeers")
                    peak = maxOf(peak, Debug.getPss())
                    if (report.optBoolean("ready")) return@withTimeoutOrNull torrent.files(report)
                    status.text = if (lastPeers == 0) "Buscando pares para obtener los metadatos…"
                    else "Obteniendo metadatos… · $lastPeers pares"
                    delay(700)
                }
                @Suppress("UNREACHABLE_CODE")
                emptyList<TorrentFile>()
            } ?: return "No llegaron los metadatos en 90 s."

            val videos = files.filter {
                it.length > 0 && (it.type == "video" ||
                    it.name.substringAfterLast('.').lowercase() in setOf("mkv", "mp4", "m4v", "webm", "mov", "ts", "avi"))
            }
            if (videos.isEmpty()) return "El torrent no contiene archivos de video reconocidos."
            val video = if (fromAnimeTosho) {
                videos.singleOrNull() ?: return "El torrent tiene varios videos y no pude confirmar cuál contiene la pista latina."
            } else {
                choose("Selecciona un video", videos.map { it.name })?.let(videos::get) ?: return null
            }
            val subtitles = files.filter { it.subtitleMime != null && it.length in 1..(2L * 1024 * 1024) }
            val subtitle = if (subtitles.isEmpty()) null else {
                val choice = choose("Subtítulos externos", listOf("Sólo pistas del video") + subtitles.map { it.name })
                    ?: return null
                subtitles.getOrNull(choice - 1)
            }
            val selected = listOfNotNull(video, subtitle)
            status.text = "Preparando el archivo… · $lastPeers pares"
            withContext(Dispatchers.IO) { torrent.configure(key, files.size, selected) }
            val source = DefaultMediaSourceFactory(DataSource.Factory { torrent.source(key, selected) })
            val item = MediaItem.Builder().setUri(video.uri)
            subtitle?.let {
                item.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(it.uri)
                    .setMimeType(it.subtitleMime).setLabel(it.name).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()))
            }
            val started = SystemClock.elapsedRealtime()
            var firstFrame: Long? = null
            var audio = "Esperando pistas"
            var captions = "Esperando pistas"
            val failure = CompletableDeferred<String>()
            val playback = ExoPlayer.Builder(this).setMediaSourceFactory(source).build()
            player = playback
            var initialTrackSelectionDone = false
            playback.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    if (firstFrame == null) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        firstFrame = elapsed
                        Log.i(TAG, "first_frame_ms=$elapsed")
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                    val textTracks = groups.sumOf { it.length }
                    val enabledTextTracks = groups.count { it.isSelected }
                    audio = activeTrackLabel(tracks, C.TRACK_TYPE_AUDIO, release)
                    captions = activeTrackLabel(tracks, C.TRACK_TYPE_TEXT, release)
                    Log.i(TAG, "text_tracks=$textTracks selected_groups=$enabledTextTracks")
                    if (release != null) {
                        val active = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_TEXT }
                            .flatMap { group ->
                                (0 until group.length).filter(group::isTrackSelected)
                                    .map { index -> "${group.type}:${group.getTrackFormat(index).id}" }
                            }
                        if (active.isNotEmpty()) Log.i(TAG, "active_track_ids=${active.joinToString()}")
                    }
                    if (release != null && !initialTrackSelectionDone && !tracks.isEmpty) {
                        initialTrackSelectionDone = true
                        selectLatinTracks(playback, tracks, release)
                    }
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int,
                ) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        Log.i(TAG, "seek_from_ms=${oldPosition.positionMs} seek_to_ms=${newPosition.positionMs}")
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    failure.complete("Error de reproducción (${error.errorCodeName}).")
                }
            })
            view.visibility = View.VISIBLE
            view.player = playback
            playback.setMediaItem(item.build())
            playback.prepare()
            playback.play()

            while (true) {
                val report = withContext(Dispatchers.IO) { torrent.status(key) }
                lastPeers = report.optInt("numPeers")
                val pss = Debug.getPss()
                peak = maxOf(peak, pss)
                val frame = firstFrame
                val stage = when {
                    frame == null && lastPeers == 0 && playback.bufferedPosition == 0L ->
                        "Buscando pares para iniciar el video…"
                    frame == null -> "Esperando el primer fotograma…"
                    playback.playbackState == Player.STATE_BUFFERING -> "Cargando búfer…"
                    playback.playbackState == Player.STATE_ENDED -> "Reproducción terminada"
                    !playback.playWhenReady -> "En pausa"
                    else -> "Reproduciendo"
                }
                val firstFrameLabel = if (frame == null) "" else " · Primer cuadro $frame ms"
                status.text = "$stage · $lastPeers pares$firstFrameLabel\n" +
                    "Posición ${playback.currentPosition / 1000} s · búfer ${playback.bufferedPosition / 1000} s\n" +
                    "Audio: $audio · Subtítulos: $captions\n" +
                    "PSS ${pss / 1024} MiB · pico ${peak / 1024} MiB"
                val error = withTimeoutOrNull(1_000) { failure.await() }
                if (error != null) return error
            }
        } finally {
            val watchdog = Thread({
                try {
                    Thread.sleep(8_000)
                    Log.e(TAG, "shutdown_timeout pid=${Process.myPid()}")
                    Process.killProcess(Process.myPid())
                } catch (_: InterruptedException) {
                    // Normal shutdown completed.
                }
            }, "torrent-shutdown-watchdog").apply { start() }
            try {
                val active = engine
                val key = id
                if (active != null) withContext(Dispatchers.IO + NonCancellable) {
                    try {
                        if (key != null) {
                            active.remove(key)
                            Log.i(TAG, "torrent_removed=true status_after_close=404 peers_before_close=$lastPeers")
                        }
                    } finally {
                        active.shutdown()
                        Log.i(TAG, "engine_shutdown=true pid=${Process.myPid()}")
                    }
                }
            } finally {
                try {
                    view.player = null
                    view.visibility = View.INVISIBLE
                    player?.release()
                    Log.i(TAG, "pss_baseline_kib=$baseline pss_peak_kib=$peak pss_after_close_kib=${Debug.getPss()}")
                } finally {
                    watchdog.interrupt()
                }
            }
        }
    }

    private fun selectLatinTracks(
        player: ExoPlayer,
        tracks: Tracks,
        release: AnimeToshoSource.Release,
    ) {
        val builder = player.trackSelectionParameters.buildUpon()
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
            val ids = if (type == C.TRACK_TYPE_AUDIO) release.audioTrackIds else release.subtitleTrackIds
            val candidate = tracks.groups.asSequence().filter { it.type == type }
                .flatMap { group -> (0 until group.length).asSequence().map { group to it } }
                .filter { (group, index) ->
                    if (!group.isTrackSupported(index)) return@filter false
                    val format = group.getTrackFormat(index)
                    isLatinTrack(format, ids)
                }
                .minByOrNull { (group, index) ->
                    if (group.getTrackFormat(index).selectionFlags and C.SELECTION_FLAG_FORCED != 0) 1 else 0
                } ?: continue
            val (group, index) = candidate
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index)))
            builder.setTrackTypeDisabled(type, false)
            Log.i(TAG, "latin_track_requested type=$type id=${group.getTrackFormat(index).id}")
        }
        player.trackSelectionParameters = builder.build()
    }

    private fun activeTrackLabel(tracks: Tracks, type: Int, release: AnimeToshoSource.Release?): String {
        if (tracks.isEmpty) return "Esperando pistas"
        val ids = if (type == C.TRACK_TYPE_AUDIO) release?.audioTrackIds.orEmpty()
        else release?.subtitleTrackIds.orEmpty()
        return tracks.groups.asSequence().filter { it.type == type }
            .flatMap { group ->
                (0 until group.length).asSequence().filter(group::isTrackSelected).map(group::getTrackFormat)
            }
            .map { format ->
                val language = format.language.orEmpty()
                when {
                    isLatinTrack(format, ids) -> "Español latino"
                    language.equals("es", ignoreCase = true) || language.equals("spa", ignoreCase = true) ->
                        "Español (variante sin confirmar)"
                    else -> displayTrackLanguage(language) ?: format.label?.takeIf(String::isNotBlank)
                        ?: "Idioma sin identificar"
                }
            }
            .firstOrNull() ?: "Ninguno"
    }

    private fun displayTrackLanguage(tag: String): String? {
        val normalizedTag = when (tag.lowercase()) {
            "jpn" -> "ja"
            "eng" -> "en"
            else -> tag
        }
        val language = Locale.forLanguageTag(normalizedTag)
        if (language.language.isEmpty() || language.language == "und") return null
        val display = language.getDisplayName(spanishLocale)
        return display.takeUnless { it.equals(normalizedTag, ignoreCase = true) }
            ?.replaceFirstChar { it.titlecase(spanishLocale) }
    }

    private fun isLatinTrack(format: Format, ids: Set<String>): Boolean {
        val language = format.language.orEmpty().lowercase()
        val label = format.label.orEmpty()
        val genericSpanish = language == "es" || language == "spa"
        val namedLatin = AnimeToshoSource.isLatinSpanish(label) ||
            AnimeToshoSource.isLatinSpanish(language) || (genericSpanish && AnimeToshoSource.isLatinRegion(label))
        // MediaInfo IDs apply only to the inspected release's embedded Matroska tracks.
        val verifiedMatroskaId = format.containerMimeType == "video/x-matroska" &&
            format.id?.let(ids::contains) == true && genericSpanish
        return namedLatin || verifiedMatroskaId
    }

    private suspend fun choose(title: String, items: List<String>): Int? = suspendCancellableCoroutine { result ->
        val dialog = AlertDialog.Builder(this).setTitle(title)
            .setItems(items.toTypedArray()) { _, index -> result.resume(index) }
            .setNegativeButton("Cancelar") { _, _ -> result.resume(null) }
            .setOnCancelListener { result.resume(null) }
            .create()
        result.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }

    companion object {
        private const val TAG = "AniZenTorrent"
        private const val RESULTS_TTL_MS = 60_000L
        private val spanishLocale = Locale.forLanguageTag("es")
    }
}

