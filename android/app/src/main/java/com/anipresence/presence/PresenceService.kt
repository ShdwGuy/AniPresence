package com.anipresence.presence

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.anipresence.core.Analyzer
import com.anipresence.core.MediaKind
import com.anipresence.core.PlaybackEvent
import com.anipresence.data.IdleWatchEntry
import com.anipresence.data.SettingsStore
import com.anipresence.detection.PlaybackRepository
import com.anipresence.sync.MatchResolver
import com.anipresence.sync.MediaDbHelper
import com.anipresence.sync.SyncScheduler
import java.util.concurrent.Executors

/**
 * Foreground service (mediaPlayback type) hosting presence publishing and
 * anime matching/sync enqueueing while a session is playing. Detection
 * itself lives in the notification-listener service; this service only
 * runs while something is actually playing.
 */
class PresenceService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var facade: PresenceFacade
    private lateinit var settings: SettingsStore
    private lateinit var db: MediaDbHelper
    private lateinit var resolver: MatchResolver

    @Volatile
    private var lastMeaningfulKey: String? = null

    @Volatile
    private var lastHandledAtMs: Long = 0

    @Volatile
    private var lastHistoryKey: String? = null

    /** True while the shown activity is the idle currently-watching one;
     *  onDestroy must not clear it (the native thread outlives the service). */
    @Volatile
    private var publishedIdleWatching = false

    @Volatile
    private var idleIndex = 0

    @Volatile
    private var lastAppPkg: String? = null

    @Volatile
    private var appSinceSec: Long = 0

    private val clearRunnable = Runnable {
        // A pinned custom presence and Apps RPC outlive media sessions:
        // keep the service (and presence) up instead of clearing/stopping.
        when {
            settings.customActive -> executor.execute { publishCustom() }
            isAppsRpcActive() -> executor.execute { pollForegroundApp() }
            else -> executor.execute {
                // Nothing playing: rotate through the whole currently-
                // watching list on Discord (one activity at a time — Discord
                // replaces same-app updates) instead of clearing.
                if (publishNextIdle(record = true)) {
                    startIdleRotation()
                } else {
                    publishedIdleWatching = false
                    facade.clear()
                    stopSelf()
                }
            }
        }
    }

    /** Periodic foreground-app check for Apps RPC while the service runs. */
    private val appPollRunnable = object : Runnable {
        override fun run() {
            if (settings.customActive) {
                executor.execute { publishCustom() }
            } else if (settings.appsRpcEnabled) {
                executor.execute { pollForegroundApp() }
            }
            main.postDelayed(this, APP_POLL_MS)
        }
    }

    private fun isAppsRpcActive(): Boolean =
        settings.appsRpcEnabled && settings.selectedApps().isNotEmpty()

    /**
     * Idle slideshow: Discord shows one activity per application, so cycle
     * through every currently-watching entry (15s each — Discord's RPC
     * update interval). Re-publishing also resets Discord's elapsed timer.
     */
    private val idleRotateRunnable = object : Runnable {
        override fun run() {
            if (!settings.customActive && !isAppsRpcActive() &&
                PlaybackRepository.activeEvents().isEmpty()
            ) {
                executor.execute { publishNextIdle(record = false) }
            }
            main.postDelayed(this, IDLE_ROTATE_MS)
        }
    }

    private fun startIdleRotation() {
        main.removeCallbacks(idleRotateRunnable)
        main.postDelayed(idleRotateRunnable, IDLE_ROTATE_MS)
    }

    private val playbackListener: (PlaybackEvent?) -> Unit = { event ->
        executor.execute { handle(event) }
    }

    override fun onCreate() {
        super.onCreate()
        facade = PresenceFacade(applicationContext)
        settings = SettingsStore(applicationContext)
        db = MediaDbHelper(applicationContext)
        resolver = MatchResolver(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        PlaybackRepository.addListener(playbackListener)
        main.removeCallbacks(appPollRunnable)
        main.post(appPollRunnable)
        executor.execute {
            if (settings.customActive) {
                publishCustom()
            } else {
                val current = PlaybackRepository.current
                if (current != null) {
                    handle(current)
                } else if (settings.idleWatchingPresenceEnabled &&
                    !isAppsRpcActive() && publishNextIdle(record = true)
                ) {
                    startIdleRotation()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        PlaybackRepository.removeListener(playbackListener)
        main.removeCallbacks(clearRunnable)
        main.removeCallbacks(appPollRunnable)
        main.removeCallbacks(idleRotateRunnable)
        if (!publishedIdleWatching) facade.clear()
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- Event handling (background executor thread) ---------------------

    private fun handle(event: PlaybackEvent?) {
        if (event == null) {
            scheduleClear()
            return
        }
        // Ignore rapid-fire duplicate metadata republication.
        val now = System.currentTimeMillis()
        val key = event.meaningfulKey()
        if (key == lastMeaningfulKey && now - lastHandledAtMs < 5_000) return
        lastMeaningfulKey = key
        lastHandledAtMs = now
        main.removeCallbacks(clearRunnable)
        main.removeCallbacks(idleRotateRunnable)

        // A pinned custom presence wins over media (and app) automation
        // until the user clears it in the UI.
        if (settings.customActive) {
            publishCustom()
            return
        }

        if (event.packageName == packageName) return
        if (settings.packageMode(event.packageName) == "ignore") {
            publishedIdleWatching = false
            facade.clear()
            return
        }

        // First pass: classify + extract series/episode locally.
        val prelim = Analyzer.analyze(event)

        var mapping: com.anipresence.sync.MappingRecord? = null
        var confidence = 0.0
        var confirmed = false
        // Resolve covers/links for presence too, not just sync: the sync
        // enqueue below stays gated on syncEnabled + shouldSync.
        if (prelim.kind == MediaKind.ANIME || prelim.kind == MediaKind.VIDEO) {
            val res = resolver.resolve(event, prelim.series)
            mapping = res.mapping
            confidence = res.confidence
            confirmed = res.userConfirmed
        }

        val currentProgress = when {
            mapping == null -> -1
            mapping.anilistId != 0L -> mapping.anilistProgress
            mapping.malId != 0L -> mapping.malProgress
            else -> -1
        }
        val analysis = if (mapping != null) {
            Analyzer.analyze(
                event,
                currentProviderProgress = currentProgress,
                matchConfidence = confidence,
                userConfirmed = confirmed,
                matchTitle = mapping.seriesTitle,
            )
        } else {
            prelim
        }

        // Presence toggles per kind.
        val presenceAllowed = when (analysis.kind) {
            MediaKind.MUSIC -> settings.musicPresenceEnabled
            MediaKind.VIDEO -> settings.genericVideoPresenceEnabled
            MediaKind.ANIME -> true
            MediaKind.UNKNOWN -> false
        }
        if (!presenceAllowed) {
            publishedIdleWatching = false
            facade.clear()
            return
        }

        val req = buildRequest(event, analysis, mapping)
        if (req != null && facade.publish(req)) {
            publishedIdleWatching = false
            recordHistory(
                analysis.details,
                when (analysis.kind) {
                    MediaKind.ANIME -> "Anime"
                    MediaKind.MUSIC -> "Music"
                    MediaKind.VIDEO -> "Video"
                    MediaKind.UNKNOWN -> "Media"
                },
            )
        }
        updateNotification(event, analysis)

        // Sync enqueue (worker does the actual provider writes).
        if (analysis.shouldSync && settings.syncEnabled && mapping != null) {
            val progress = analysis.syncProgress ?: analysis.episode
            if (progress != null) {
                if (mapping.anilistId != 0L && progress > mapping.anilistProgress) {
                    db.enqueueSync("anilist", mapping.anilistId, progress)
                }
                if (mapping.malId != 0L && progress > mapping.malProgress) {
                    db.enqueueSync("mal", mapping.malId, progress)
                }
                SyncScheduler.enqueue(applicationContext)
            }
        }
    }

    private fun buildRequest(
        event: PlaybackEvent,
        analysis: com.anipresence.core.Analysis,
        mapping: com.anipresence.sync.MappingRecord?,
    ): PresenceRequest? {
        if (analysis.details.isBlank()) return null
        val type = when (analysis.kind) {
            MediaKind.MUSIC -> PresenceRequest.TYPE_LISTENING
            MediaKind.ANIME, MediaKind.VIDEO -> PresenceRequest.TYPE_WATCHING
            MediaKind.UNKNOWN -> return null
        }
        // Paused sessions show presence without ticking timestamps.
        var startSec = 0L
        var endSec = 0L
        if (event.isPlaying && event.durationMs > 0 && event.speed > 0f) {
            val nowSec = System.currentTimeMillis() / 1000
            val elapsedSec = (event.positionMs / event.speed / 1000).toLong()
            val durationSec = (event.durationMs / event.speed / 1000).toLong()
            startSec = (nowSec - elapsedSec).coerceAtLeast(0)
            endSec = startSec + durationSec
        }

        val primaryUrl = mapping?.anilistUrl?.ifBlank { null }
            ?: mapping?.malUrl?.ifBlank { null }
            ?: ""
        // Main photo: matched AniList/MAL cover first, else the player's
        // own poster/album art URI (many players set one; Discord accepts
        // external https image URLs as assets).
        val largeImage = when {
            !mapping?.coverUrl.isNullOrBlank() -> mapping!!.coverUrl
            event.artUri.startsWith("https://") -> event.artUri
            else -> ""
        }
        val buttons = mutableListOf<Pair<String, String>>()
        mapping?.anilistUrl?.takeIf { it.isNotBlank() }?.let { buttons += "AniList" to it }
        mapping?.malUrl?.takeIf { it.isNotBlank() }?.let { buttons += "MyAnimeList" to it }

        return PresenceRequest(
            type = type,
            name = "",
            details = Analyzer.truncateDiscord(analysis.details),
            state = Analyzer.truncateDiscord(analysis.state),
            startSeconds = startSec,
            endSeconds = endSec,
            largeImage = largeImage,
            largeText = Analyzer.truncateDiscord(analysis.details, 128),
            largeUrl = primaryUrl,
            smallImage = when {
                mapping?.anilistId?.let { it != 0L } == true -> "anilist"
                mapping?.malId?.let { it != 0L } == true -> "myanimelist"
                else -> ""
            },
            smallText = Analyzer.sourceLabel(event.packageName),
            smallUrl = primaryUrl,
            detailsUrl = primaryUrl,
            stateUrl = "",
            buttons = buttons.take(2),
        )
    }

    /** Stored currently-watching entries for idle rotation (single-entry
     *  keys are the fallback for data saved before list persistence). */
    private fun idleEntries(): List<IdleWatchEntry> {
        val list = settings.loadIdleWatchingList()
        if (list.isNotEmpty()) return list
        val title = settings.getString(SettingsStore.IDLE_WATCH_TITLE).orEmpty()
        if (title.isBlank()) return emptyList()
        return listOf(
            IdleWatchEntry(
                title = title,
                state = settings.getString(SettingsStore.IDLE_WATCH_STATE).orEmpty(),
                coverUrl = settings.getString(SettingsStore.IDLE_WATCH_COVER).orEmpty(),
                url = settings.getString(SettingsStore.IDLE_WATCH_URL).orEmpty(),
                provider = settings.getString(SettingsStore.IDLE_WATCH_PROVIDER).orEmpty(),
            )
        )
    }

    /** Publish the next entry in the idle rotation. */
    private fun publishNextIdle(record: Boolean): Boolean {
        val entries = idleEntries()
        if (entries.isEmpty()) return false
        val entry = entries[idleIndex % entries.size]
        idleIndex++
        val ok = facade.publishIdleWatching(
            title = entry.title,
            state = entry.state,
            coverUrl = entry.coverUrl,
            siteUrl = entry.url,
            provider = entry.provider,
        )
        if (ok) {
            publishedIdleWatching = true
            if (record) recordHistory(entry.title, "Anime")
            updateNotificationText(entry.title, "Currently watching · ${entry.provider}")
        }
        return ok
    }

    // ---- Custom presence + Apps RPC (background executor thread) ----------

    private fun publishCustom() {
        if (!settings.customActive) return
        val cp = settings.loadCustom()
        val start = settings.customStartSec
        val end = if (start > 0 && cp.endAfterMinutes > 0) {
            start + cp.endAfterMinutes * 60L
        } else {
            0L
        }
        val req = cp.toRequest(startSeconds = start, endSeconds = end)
        if (facade.publish(req)) {
            recordHistory(req.name.ifBlank { req.details }, "Custom")
        }
        updateNotificationText(
            req.name.ifBlank { req.details }.ifBlank { "Custom presence" },
            "Custom presence · ${cp.typeLabel()}",
        )
    }

    /**
     * Apps RPC: when no media session is active and a user-selected app is
     * in the foreground (UsageStats), publish it as a Playing presence
     * with elapsed time since it came to the foreground.
     */
    private fun pollForegroundApp() {
        if (settings.customActive) {
            publishCustom()
            return
        }
        if (!settings.appsRpcEnabled) return
        // Media (playing or paused) keeps priority over Apps RPC.
        if (PlaybackRepository.activeEvents().isNotEmpty()) return
        val pkg = foregroundPackage()
        if (pkg.isNullOrBlank() || pkg == packageName || pkg !in settings.selectedApps()) {
            lastAppPkg = null
            appSinceSec = 0
            facade.clear()
            return
        }
        val nowSec = System.currentTimeMillis() / 1000
        if (pkg != lastAppPkg) {
            lastAppPkg = pkg
            appSinceSec = nowSec
        }
        val label = appLabel(pkg)
        val req = PresenceRequest(
            type = PresenceRequest.TYPE_PLAYING,
            name = label,
            details = label,
            state = "In app",
            startSeconds = appSinceSec,
        )
        if (facade.publish(req)) {
            recordHistory(label, "Apps RPC")
        }
        updateNotificationText(label, "Apps RPC · playing $label")
    }

    private fun foregroundPackage(): String? = try {
        val usm = getSystemService(USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 30_000, now) ?: return null
        val ev = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            if (ev.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                ev.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            ) {
                last = ev.packageName
            }
        }
        last
    } catch (_: Throwable) {
        null
    }

    private fun appLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (_: Throwable) {
        packageName.substringAfterLast('.')
    }

    private fun recordHistory(label: String, kind: String) {
        val clean = label.trim()
        if (clean.isBlank()) return
        val key = "$kind|$clean"
        if (key == lastHistoryKey) return
        lastHistoryKey = key
        settings.addHistory(clean, kind)
    }

    private fun updateNotificationText(title: String, text: String) {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n)
        }
    }

    private fun scheduleClear() {
        main.removeCallbacks(clearRunnable)
        main.postDelayed(clearRunnable, CLEAR_GRACE_MS)
    }

    // ---- Foreground notification ------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Media tracking", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    /** Keep the tracking notification in sync with what's actually playing. */
    private fun updateNotification(event: PlaybackEvent, analysis: com.anipresence.core.Analysis) {
        val title = analysis.details.ifBlank { event.displayTitle.ifBlank { event.title } }
        if (title.isBlank()) return
        val text = listOf(analysis.state, Analyzer.sourceLabel(event.packageName))
            .filter { it.isNotBlank() }
            .joinToString(" · ")
            .ifBlank { "Tracking media playback for presence & sync" }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, n)
        }
    }

    private fun startForegroundCompat() {
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("AniPresence")
            .setContentText("Tracking media playback for presence & sync")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        private const val CHANNEL_ID = "anipresence_tracking"
        private const val NOTIF_ID = 1
        private const val CLEAR_GRACE_MS = 20_000L
        private const val APP_POLL_MS = 5_000L
        private const val IDLE_ROTATE_MS = 15_000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, PresenceService::class.java)
                )
            }
        }
    }
}
