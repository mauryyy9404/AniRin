package com.anizen

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.anizen.data.AppGraph
import com.anizen.data.auth.AuthManager
import com.anizen.data.auth.MalAuthManager
import com.anizen.diagnostics.CrashReporter
import com.anizen.data.library.LibraryStore
import com.anizen.data.profiles.Profiles
import com.anizen.data.settings.SettingsStore
import com.anizen.data.reminder.ReminderManager
import com.anizen.data.reminder.AutomaticReleaseManager
import com.anizen.data.reminder.AniListNotificationPushManager
import com.anizen.data.reminder.AiringPollScheduler
import com.anizen.data.reminder.ReleaseSyncScheduler
import com.anizen.diagnostics.DiagnosticsLog
import com.anizen.diagnostics.DiagnosticsPerformanceMonitor
import com.anizen.diagnostics.DiagnosticsSystemMonitor
import com.anizen.diagnostics.DiagnosticsShareManager
import com.anizen.playback.EpisodeDownloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Dispatcher

class AniZenApp : Application(), ImageLoaderFactory {
    /** Lives as long as the process; only used for work deliberately kept out of onCreate. */
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var appImageLoader: ImageLoader? = null

    /**
     * Whether this is the app's own process rather than a child one the engine started. A child
     * process always carries a `:suffix`; an unreadable name is treated as main, which is the
     * behaviour that predates the engine.
     */
    private fun isMainProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getProcessName()
        } else {
            currentProcessName()
        }
        return name.isNullOrEmpty() || name == packageName
    }

    override fun onCreate() {
        super.onCreate()
        // Application.onCreate runs in EVERY process, and a browser engine brings its own: the
        // WebView the embed player and the AnimePahe bridge use runs its renderer in
        // :sandboxed_process*. Full init there is not merely wasteful, it is fatal:
        // ReleaseSyncScheduler asks for WorkManager, which is only initialized in the main
        // process, so the child dies with "WorkManager is not initialized properly" and takes the
        // engine down with it -- a blank page and no load events, which looks exactly like a
        // network failure. (The rule predates the OkHttp pipe, when GeckoView started :gpu, :tab*
        // and :crashhelper of its own; it still holds for the same reason.)
        if (isDiagnosticsProcess()) {
            if (!Profiles.hasLocalProfiles(this)) {
                DiagnosticsLog.init(this)
                CrashReporter.init(this)
            }
            return
        }
        if (!isMainProcess()) return
        // Apply any pending switch before binding profile-specific logs or opening account stores.
        Profiles.init(this)
        com.anizen.playback.TorrentStartupHistory.initialize(this)
        DiagnosticsLog.init(this)
        // Install before any other app work so initialization failures are captured synchronously.
        CrashReporter.init(this)
        DiagnosticsLog.event("AniZenApp.onCreate start")
        DiagnosticsLog.installLifecycleCallbacks(this)
        DiagnosticsLog.startMainThreadWatchdog()
        DiagnosticsLog.installApplicationStartInfoListener(this)
        DiagnosticsLog.snapshot(this, "AniZenApp.onCreate")
        DiagnosticsLog.event(
            "AniZenApp process=${currentProcessName() ?: "unknown"} pid=${Process.myPid()} " +
                "thread=${Thread.currentThread().name} abis=${Build.SUPPORTED_ABIS.joinToString()}",
        )
        // Do not query WebView during ordinary startup. Some provider builds initialize the
        // Chromium process even for metadata-looking calls. The actual resolver/login/player
        // factories record the provider after a WebView is genuinely needed.
        DiagnosticsSystemMonitor.install(this)
        DiagnosticsPerformanceMonitor.install(this)
        // Off the startup path deliberately. Opening Media3's download index scans the cache
        // directory and opens SQLite — measured at 211ms of the 440ms spent in onCreate on a TV
        // stick, with an empty cache, and it grows with the number of downloads. Nothing during
        // startup reads it: the first real consumer is the Library screen, and every entry point
        // into EpisodeDownloads initializes on demand behind the same lock, so a caller that
        // arrives early simply waits for this to finish rather than racing it.
        startupScope.launch {
            // First, so a report from a device that "just closed" opens with the reason it closed.
            DiagnosticsLog.deviceProfile(this@AniZenApp)
            DiagnosticsLog.logPreviousExits(this@AniZenApp)
            runCatching { EpisodeDownloads.initialize(this@AniZenApp) }
                .onFailure { DiagnosticsLog.throwable("EpisodeDownloads initialization failed", it) }
            // Downloads and exports enqueue one uniquely-named work request per episode, so a
            // batch leaves a long tail of finished rows behind. A device on Android 10 died
            // reading that table — CursorWindowAllocationException, error -12 (out of memory) —
            // so keep it from growing without bound.
            runCatching { androidx.work.WorkManager.getInstance(this@AniZenApp).pruneWork() }
                .onFailure { DiagnosticsLog.throwable("WorkManager prune failed", it) }
        }
        if (BuildConfig.DEBUG) configureStrictMode()
        // Warmed on a background thread; the first challenged request is many seconds away and a
        // request that arrives before this lands simply finds no stored clearance and asks again.
        diagnosticsStep("CloudflareClearanceStore.init") {
            com.anizen.data.remote.CloudflareClearanceStore.init(this, startupScope)
        }
        diagnosticsStep("AppGraph.init") { AppGraph.init(this) }
        diagnosticsStep("LibraryStore.init") { LibraryStore.init(this) }
        diagnosticsStep("SearchHistoryStore.init") { com.anizen.data.library.SearchHistoryStore.init(this) }
        diagnosticsStep("NetworkIdentity.init") { com.anizen.data.NetworkIdentity.init(this) }
        diagnosticsStep("ProviderSpeed.init") { com.anizen.data.ProviderSpeed.init(this) }
        diagnosticsStep("SettingsSearchHistory.init") {
            com.anizen.data.settings.SettingsSearchHistory.init(this)
        }
        diagnosticsStep("AuthManager.init") { AuthManager.init(this) }
        diagnosticsStep("MalAuthManager.init") { MalAuthManager.init(this, AppGraph.httpClient) }
        diagnosticsStep("SimklAuthManager.init") {
            com.anizen.data.auth.SimklAuthManager.init(this, AppGraph.httpClient)
            com.anizen.data.remote.SimklTracker.init(this)
        }
        diagnosticsStep("OpenSubtitlesAuthManager.init") {
            com.anizen.data.auth.OpenSubtitlesAuthManager.init(this, AppGraph.openSubtitles)
        }
        diagnosticsStep("SettingsStore.init") { SettingsStore.init(this) }
        diagnosticsStep("DiscordAuthManager.init") {
            com.anizen.data.discord.DiscordAuthManager.init(this, AppGraph.httpClient)
        }
        // After SettingsStore, whose switch it observes to decide whether to publish at all.
        diagnosticsStep("DiscordPresence.init") { com.anizen.data.discord.DiscordPresence.init(this) }
        diagnosticsStep("ReminderManager.init") { ReminderManager.init(this) }
        diagnosticsStep("AutomaticReleaseManager.init") { AutomaticReleaseManager.init(this) }
        diagnosticsStep("AniListNotificationPushManager.init") { AniListNotificationPushManager.init(this) }
        diagnosticsStep("ReleaseSyncScheduler.schedule") { ReleaseSyncScheduler.schedule(this) }
        // After SettingsStore, whose switch decides whether the poll is scheduled at all.
        diagnosticsStep("AiringPollScheduler.sync") { AiringPollScheduler.sync(this) }
        // A profile switch is a change of account, so it gets what a fresh sign-in gets.
        if (com.anizen.data.profiles.Profiles.justSwitched) {
            diagnosticsStep("Profiles account refresh") {
                AniListNotificationPushManager.clearDelivered(this)
                ReleaseSyncScheduler.runNow(this)
                AiringPollScheduler.runNow(this)
            }
        }
        DiagnosticsLog.event("AniZenApp.onCreate complete")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        appImageLoader?.memoryCache?.trimMemory(level)
        DiagnosticsLog.event("AniZenApp.onTrimMemory level=$level")
        DiagnosticsLog.snapshot(this, "trimMemory")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        appImageLoader?.memoryCache?.clear()
        DiagnosticsLog.event("AniZenApp.onLowMemory")
        DiagnosticsLog.snapshot(this, "lowMemory")
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        // Share connections and app networking policy, but give images their own modest request
        // queue. OkHttp's default five-per-host limit left poster and episode art waiting behind
        // one another; images do not need to occupy slots used by AniList and provider requests.
        // Coil keeps its own disk cache below, so do not attach the API cache and store posters twice.
        .okHttpClient {
            val imageDispatcher = Dispatcher().apply {
                maxRequests = 16
                maxRequestsPerHost = 8
            }
            AppGraph.httpClient.newBuilder()
                .dispatcher(imageDispatcher)
                .cache(null)
                .build()
        }
        .memoryCache {
            MemoryCache.Builder(this)
                // Posters are cheap to fetch again. Keep their decoded bitmaps from crowding out
                // the player, WebView and Compose on phones with modest memory.
                .maxSizePercent(if (AppGraph.isTv) 0.08 else 0.12)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("images"))
                .maxSizeBytes(imageDiskCacheBytes())
                .build()
        }
        // Avoid animating every poster decode at once: this makes rows settle sooner and keeps
        // scrolling from spending extra frames compositing dozens of incoming images.
        .crossfade(false)
        .respectCacheHeaders(false)
        .build()
        .also { appImageLoader = it }

    /**
     * Poster disk cache: 128 MB on a television, 256 MB elsewhere, and on a device nearly out of
     * space no more than a twentieth of what is free — posters re-download cheaply, and a full disk
     * is what stops downloads and installs. Measured once, when Coil first opens the cache.
     */
    private fun imageDiskCacheBytes(): Long {
        val ceiling = if (AppGraph.isTv) 128L * 1024 * 1024 else 256L * 1024 * 1024
        val free = runCatching { android.os.StatFs(cacheDir.absolutePath).availableBytes }.getOrNull()
            ?: return ceiling
        return (free / 20).coerceIn(32L * 1024 * 1024, ceiling)
    }

    private inline fun diagnosticsStep(name: String, block: () -> Unit) {
        val startedAt = SystemClock.elapsedRealtime()
        DiagnosticsLog.event("$name start")
        try {
            block()
            DiagnosticsLog.event("$name complete in ${SystemClock.elapsedRealtime() - startedAt}ms")
        } catch (throwable: Throwable) {
            DiagnosticsLog.throwable("$name failed after ${SystemClock.elapsedRealtime() - startedAt}ms", throwable)
            throw throwable
        }
    }

    private fun configureStrictMode() {
        val threadPolicy = StrictMode.ThreadPolicy.Builder().detectAll()
        val vmPolicy = StrictMode.VmPolicy.Builder().detectLeakedClosableObjects()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "anizen-strict-mode").apply { isDaemon = true }
            }
            threadPolicy.penaltyListener(executor) { violation ->
                DiagnosticsLog.throwable("StrictMode thread violation", violation)
            }
            vmPolicy.penaltyListener(executor) { violation ->
                DiagnosticsLog.throwable("StrictMode VM violation", violation)
            }
        } else {
            threadPolicy.penaltyLog()
            vmPolicy.penaltyLog()
        }
        StrictMode.setThreadPolicy(threadPolicy.build())
        StrictMode.setVmPolicy(vmPolicy.build())
    }

    private fun isDiagnosticsProcess(): Boolean = currentProcessName() == "$packageName:diagnostics"

    private fun currentProcessName(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            val pid = Process.myPid()
            @Suppress("DEPRECATION")
            (getSystemService(ACTIVITY_SERVICE) as? ActivityManager)
                ?.runningAppProcesses
                ?.firstOrNull { it.pid == pid }
                ?.processName
        }
}
