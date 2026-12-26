package com.anipresence

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.anipresence.core.Analysis
import com.anipresence.core.Analyzer
import com.anipresence.core.MediaKind
import com.anipresence.core.PlaybackEvent
import com.anipresence.data.IdleWatchEntry
import com.anipresence.data.SettingsStore
import com.anipresence.detection.PlaybackRepository
import com.anipresence.presence.CustomPresence
import com.anipresence.presence.DiscordNative
import com.anipresence.presence.PresenceFacade
import com.anipresence.presence.PresenceRequest
import com.anipresence.presence.PresenceService
import com.anipresence.sync.AniListClient
import com.anipresence.sync.MalClient
import com.anipresence.sync.MediaDbHelper
import com.anipresence.sync.ProviderException
import com.anipresence.sync.TokenVault
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Cloudflare Worker OAuth broker (worker/index.js). Client secrets live
 *  there, never in the APK; tokens return via the anipresence:// scheme. */
private const val WORKER_BASE_URL = "https://anipresence.farseen.workers.dev"

/**
 * Single-activity UI (framework views — no Compose dependency in this
 * build). Dark, logo-derived theme: header with the AniPresence mark and
 * a live indicator, a Discord presence preview (Discord itself can only
 * show one activity — the currently playing item), a "Now watching" list
 * with *every* active media session, plus presence/sync settings and
 * provider linking (AniList implicit / MAL PKCE deep-link returns).
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val imageExecutor = Executors.newCachedThreadPool()
    private val coverCache = HashMap<String, Bitmap>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settings: SettingsStore
    private lateinit var vault: TokenVault

    // Containers rebuilt/populated by refresh passes.
    private lateinit var headerLive: TextView
    private lateinit var accessCard: LinearLayout
    private lateinit var presenceCard: LinearLayout
    private lateinit var nowTitle: TextView
    private lateinit var nowList: LinearLayout
    private lateinit var watchingTitle: TextView
    private lateinit var watchingList: LinearLayout
    private lateinit var presetsCard: LinearLayout
    private lateinit var appsCard: LinearLayout
    private lateinit var historyCard: LinearLayout
    private lateinit var customStatusView: TextView
    private val customFields = HashMap<String, EditText>()
    private val customTypeChips = HashMap<Int, Button>()
    private var customType: Int = PresenceRequest.TYPE_PLAYING
    private lateinit var customElapsedSwitch: Switch
    private lateinit var presetNameField: EditText

    /** One row of the provider "currently watching" list (AniList/MAL). */
    private data class WatchingUiEntry(
        val title: String,
        val progress: Int,
        val totalEpisodes: Int,
        val provider: String,
        val siteUrl: String,
        /** Main cover art URL (AniList coverImage / MAL main_picture). */
        val coverUrl: String = "",
    )

    private var watchingEntries: List<WatchingUiEntry> = emptyList()
    private var watchingLoading = false
    private var watchingError: String? = null

    /** Token fingerprint the loaded watching list belongs to (null = reload). */
    private var watchingLoadedKey: String? = null
    private val discordValueViews = HashMap<String, TextView>()
    private val accountValueViews = HashMap<String, TextView>()

    /** Live-updating bits (progress bars / clocks), keyed by session. */
    private data class DynRef(
        val event: PlaybackEvent,
        val bar: ProgressBar?,
        val timeText: TextView?,
    )
    private val dynRefs = HashMap<String, DynRef>()
    private var previewRef: DynRef? = null
    private var previewTimer: TextView? = null

    private val ticker = object : Runnable {
        override fun run() {
            tickDynamic()
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    private val snapshotListener: (List<PlaybackEvent>) -> Unit = { events ->
        runOnUiThread {
            rebuildNowList(events)
            rebuildPresencePreview(events)
            refreshHeader(events)
            rebuildHistoryList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsStore(this)
        vault = TokenVault(this)
        initDiscordSdkIfBundled()
        setContentView(buildUi())
        requestNotificationPermissionIfNeeded()
        handleDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        PlaybackRepository.addSnapshotListener(snapshotListener)
        refreshAll()
        mainHandler.removeCallbacks(ticker)
        mainHandler.post(ticker)
    }

    override fun onPause() {
        PlaybackRepository.removeSnapshotListener(snapshotListener)
        mainHandler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        imageExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    // ---- Styling helpers ----------------------------------------------------

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun roundRect(fill: Int, stroke: Int? = null, radiusDp: Int = 20): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun text(
        value: String,
        sizeSp: Float,
        colorRes: Int = R.color.ap_text_primary,
        bold: Boolean = false,
    ): TextView = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color(colorRes))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun sectionLabel(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setLetterSpacing(0.14f)
        setTextColor(color(R.color.ap_violet_light))
        setPadding(0, dp(20), 0, dp(10))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundRect(color(R.color.ap_card), color(R.color.ap_card_stroke))
        setPadding(dp(18), dp(16), dp(18), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(14) }
    }

    private fun pill(value: String, textColor: Int, bgColor: Int): TextView =
        TextView(this).apply {
            text = value
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            background = roundRect(bgColor, radiusDp = 999)
            setPadding(dp(10), dp(4), dp(10), dp(5))
        }

    private fun primaryButton(value: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = value
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color(R.color.ap_text_primary))
            background = roundRect(color(R.color.ap_violet), radiusDp = 14)
            setPadding(0, dp(6), 0, dp(6))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }

    private fun connectButton(value: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = value
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color(R.color.ap_text_primary))
            background = roundRect(color(R.color.ap_violet), radiusDp = 10)
            setPadding(dp(16), dp(2), dp(16), dp(2))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    private fun statusDot(colorRes: Int): TextView = TextView(this).apply {
        text = "●"
        textSize = 10f
        setTextColor(color(colorRes))
        setPadding(0, 0, dp(8), 0)
    }

    private fun switchRow(
        label: String,
        get: () -> Boolean,
        onChanged: (Boolean) -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val tv = text(label, 15f)
        tv.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        val sw = Switch(this).apply {
            isChecked = get()
            setOnCheckedChangeListener { _, v -> onChanged(v) }
        }
        row.addView(tv)
        row.addView(sw)
        return row
    }

    /** Label (muted, left) + value (right, coloured later) status row. */
    private fun statusRow(key: String, store: MutableMap<String, TextView>, label: String): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, dp(5))
        }
        val labelView = text(label, 14f, R.color.ap_text_secondary)
        labelView.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        val valueView = text("…", 14f, bold = true).apply { gravity = Gravity.END }
        store[key] = valueView
        row.addView(labelView)
        row.addView(valueView)
        return row
    }

    // ---- Layout ---------------------------------------------------------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.ap_bg))
            setPadding(dp(20), dp(28), dp(20), dp(32))
        }

        // Header: logo, wordmark, live indicator.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        titles.addView(text("AniPresence", 26f, bold = true))
        titles.addView(
            text("Anime sync + Discord presence", 13f, R.color.ap_text_secondary)
        )
        headerLive = pill("IDLE", color(R.color.ap_text_secondary), color(R.color.ap_card))
        header.addView(logo)
        header.addView(titles)
        header.addView(headerLive)
        root.addView(header)

        root.addView(text(
            "Detects what's playing across your apps, syncs anime progress " +
                "to AniList / MyAnimeList, and publishes it on Discord.",
            14f, R.color.ap_text_secondary,
        ).apply { setPadding(0, dp(16), 0, 0) })

        // Notification-access status / CTA.
        root.addView(sectionLabel("ACCESS"))
        accessCard = card()
        root.addView(accessCard)

        // Discord presence preview.
        root.addView(sectionLabel("LIVE PRESENCE"))
        presenceCard = card()
        root.addView(presenceCard)

        // Every active session.
        nowTitle = sectionLabel("NOW WATCHING")
        root.addView(nowTitle)
        nowList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(nowList)

        // Provider lists: anime marked CURRENT/watching on AniList/MAL.
        // Unlike "Now watching" (live playback sessions, empty when
        // nothing is playing) this is the user's watching list itself.
        watchingTitle = sectionLabel("CURRENTLY WATCHING")
        root.addView(watchingTitle)
        watchingList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(watchingList)

        // Custom presence editor (custom RPC): published via the Social
        // SDK bridge; while applied it stays pinned over automation.
        root.addView(sectionLabel("CUSTOM PRESENCE"))
        val customCard = card()
        customStatusView = text("", 13f, R.color.ap_text_secondary)
        customCard.addView(customStatusView)
        val savedCustom = settings.loadCustom()
        customType = savedCustom.type
        val typeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        listOf(
            PresenceRequest.TYPE_PLAYING to "Playing",
            PresenceRequest.TYPE_LISTENING to "Listening",
            PresenceRequest.TYPE_WATCHING to "Watching",
        ).forEach { (type, label) ->
            val chip = Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setTextColor(color(R.color.ap_text_primary))
                setPadding(dp(12), dp(4), dp(12), dp(4))
                setOnClickListener {
                    customType = type
                    refreshCustomTypeChips()
                }
            }
            chip.layoutParams = LinearLayout.LayoutParams(-2, -2).apply {
                if (customTypeChips.isNotEmpty()) leftMargin = dp(8)
            }
            customTypeChips[type] = chip
            typeRow.addView(chip)
        }
        customCard.addView(typeRow)
        refreshCustomTypeChips()
        addCustomField(customCard, "name", "Activity name", savedCustom.name)
        addCustomField(customCard, "details", "Details (main line)", savedCustom.details)
        addCustomField(customCard, "state", "State (second line)", savedCustom.state)
        addCustomField(customCard, "emoji", "Status emoji (optional, e.g. 🎮)", savedCustom.emoji)
        addCustomField(
            customCard, "largeImage",
            "Large image asset key or URL", savedCustom.largeImage,
        )
        addCustomField(customCard, "largeText", "Large image hover text", savedCustom.largeText)
        addCustomField(customCard, "largeUrl", "Large image link URL", savedCustom.largeUrl)
        addCustomField(
            customCard, "smallImage",
            "Small image asset key or URL", savedCustom.smallImage,
        )
        addCustomField(customCard, "smallText", "Small image hover text", savedCustom.smallText)
        addCustomField(customCard, "smallUrl", "Small image link URL", savedCustom.smallUrl)
        addCustomField(customCard, "btn1Label", "Button 1 label", savedCustom.button1Label)
        addCustomField(customCard, "btn1Url", "Button 1 URL", savedCustom.button1Url)
        addCustomField(customCard, "btn2Label", "Button 2 label", savedCustom.button2Label)
        addCustomField(customCard, "btn2Url", "Button 2 URL", savedCustom.button2Url)
        addCustomField(
            customCard, "endMinutes",
            "Countdown ends after minutes (0 = none)",
            savedCustom.endAfterMinutes.takeIf { it > 0 }?.toString().orEmpty(),
        )
        customElapsedSwitch = Switch(this).apply {
            text = "Show elapsed time"
            textSize = 14f
            isChecked = savedCustom.showElapsed
        }
        customCard.addView(customElapsedSwitch)
        customCard.addView(primaryButton("Apply presence") { applyCustomPresence() })
        customCard.addView(connectButton("Clear custom presence") { clearCustomPresence() })
        customCard.addView(text(
            "Images are Discord asset keys (from your app's Rich Presence " +
                "assets) or image URLs. Buttons need a label and a URL.",
            12f, R.color.ap_text_muted,
        ).apply { setPadding(0, dp(10), 0, 0) })
        root.addView(customCard)

        // Saved presence configurations.
        root.addView(sectionLabel("PRESETS"))
        presetsCard = card()
        root.addView(presetsCard)

        // Foreground-app automation.
        root.addView(sectionLabel("APPS RPC"))
        appsCard = card()
        root.addView(appsCard)

        // Recently published presences.
        root.addView(sectionLabel("HISTORY"))
        historyCard = card()
        root.addView(historyCard)

        // Discord settings + diagnostics.
        root.addView(sectionLabel("DISCORD"))
        val discordCard = card()
        discordCard.addView(statusRow("installed", discordValueViews, "Discord app installed"))
        discordCard.addView(statusRow("sdk", discordValueViews, "Social SDK bundled"))
        discordCard.addView(statusRow("appid", discordValueViews, "App ID configured"))
        discordCard.addView(statusRow("bridge", discordValueViews, "Native bridge")
        )
        discordCard.addView(switchRow("Publish presence", { settings.presenceEnabled }) { v ->
            settings.presenceEnabled = v
            if (!v) {
                stopIdleWatchingPresence()
            } else {
                publishIdleWatchingIfIdle()
            }
            rebuildPresencePreview(PlaybackRepository.activeEvents())
        })
        discordCard.addView(switchRow(
            "Show currently watching when idle",
            { settings.idleWatchingPresenceEnabled },
        ) { v ->
            settings.idleWatchingPresenceEnabled = v
            if (v) {
                publishIdleWatchingIfIdle()
            } else {
                stopIdleWatchingPresence()
            }
            rebuildPresencePreview(PlaybackRepository.activeEvents())
        })
        discordCard.addView(switchRow("Music presence (Listening)", { settings.musicPresenceEnabled }) { v ->
            settings.musicPresenceEnabled = v
            rebuildPresencePreview(PlaybackRepository.activeEvents())
        })
        discordCard.addView(
            switchRow("Generic video presence (Watching)", { settings.genericVideoPresenceEnabled }) { v ->
                settings.genericVideoPresenceEnabled = v
                rebuildPresencePreview(PlaybackRepository.activeEvents())
            }
        )
        root.addView(discordCard)

        // List sync.
        root.addView(sectionLabel("LIST SYNC"))
        val syncCard = card()
        val anilistRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val anilistLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        anilistLabels.addView(text("AniList", 15f, bold = true))
        val anilistValue = text("…", 13f, R.color.ap_text_secondary)
        accountValueViews["anilist"] = anilistValue
        anilistLabels.addView(anilistValue)
        anilistRow.addView(anilistLabels)
        anilistRow.addView(connectButton("Connect") { connectAniList() })
        syncCard.addView(anilistRow)

        val malRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val malLabels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        malLabels.addView(text("MyAnimeList", 15f, bold = true))
        val malValue = text("…", 13f, R.color.ap_text_secondary)
        accountValueViews["mal"] = malValue
        malLabels.addView(malValue)
        malRow.addView(malLabels)
        malRow.addView(connectButton("Connect") { connectMal() })
        syncCard.addView(malRow)

        syncCard.addView(switchRow("Sync anime progress", { settings.syncEnabled }) { v ->
            settings.syncEnabled = v
        })
        syncCard.addView(text(
            "Login runs through the AniPresence Cloudflare Worker (OAuth broker): " +
                "client secrets stay server-side, tokens return to the app and are " +
                "stored in the Android Keystore. Provider apps must register the " +
                "Worker callback URLs — see docs/cloudflare-worker.md. Progress syncs " +
                "at ≥80% watched and never downgrades.",
            12f, R.color.ap_text_muted,
        ).apply { setPadding(0, dp(10), 0, 0) })
        root.addView(syncCard)

        // In-app release notes / service info.
        root.addView(sectionLabel("WHAT'S NEW"))
        val newsCard = card()
        newsCard.addView(text("v1.1.3", 15f, bold = true))
        newsCard.addView(text(
            "• Idle presence now cycles through your whole currently-" +
                "watching list on Discord (15s each, cover art included) " +
                "when nothing is playing.\n" +
                "• Presence fix: sessions from unlisted players now publish " +
                "instead of being silently dropped.\n" +
                "• Currently watching: your AniList (Current) and MyAnimeList " +
                "(watching) anime now show in the app.\n" +
                "• Custom Presence editor: name, details, state, emoji, type, " +
                "images, buttons and timers, published via the official " +
                "Discord Social SDK.\n" +
                "• Presets, Apps RPC (publish when a selected app is in the " +
                "foreground), presence history, restart after reboot, and " +
                "battery-optimisation guidance.",
            13f, R.color.ap_text_secondary,
        ).apply { setPadding(0, dp(6), 0, 0) })
        root.addView(newsCard)

        // Device-data controls.
        root.addView(sectionLabel("DATA"))
        val dataCard = card()
        dataCard.addView(text(
            "If presence stops when the screen locks, exclude AniPresence " +
                "from battery optimisation so the background service and " +
                "automation can keep running.",
            13f, R.color.ap_text_secondary,
        ))
        dataCard.addView(connectButton("Exclude from battery optimisation") {
            requestBatteryExemption()
        })
        dataCard.addView(connectButton("Erase all local data") {
            confirmEraseAll()
        })
        dataCard.addView(text(
            "Erases provider tokens, presets, history, anime mappings and " +
                "settings stored on this device.",
            12f, R.color.ap_text_muted,
        ).apply { setPadding(0, dp(10), 0, 0) })
        root.addView(dataCard)

        root.addView(text(
            "AniPresence v${BuildConfig.VERSION_NAME} · Presence via the official " +
                "Discord Social SDK (unauthenticated RPC to the Discord app).",
            11f, R.color.ap_text_muted,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, 0)
        })

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(color(R.color.ap_bg))
        scroll.addView(root)
        return scroll
    }

    // ---- Refresh passes -------------------------------------------------------

    private fun refreshAll() {
        if (!::accessCard.isInitialized) return
        val events = PlaybackRepository.activeEvents()
        refreshHeader(events)
        rebuildAccessCard()
        rebuildPresencePreview(events)
        rebuildNowList(events)
        rebuildWatchingList()
        loadWatchingListIfNeeded()
        rebuildCustomStatus()
        rebuildPresets()
        rebuildAppsCard()
        rebuildHistoryList()
        refreshStatusRows()
    }

    private fun refreshHeader(events: List<PlaybackEvent>) {
        if (!::headerLive.isInitialized) return
        val anyPlaying = events.any { it.isPlaying }
        headerLive.text = if (anyPlaying) "● LIVE" else "IDLE"
        headerLive.setTextColor(
            color(if (anyPlaying) R.color.ap_live_green else R.color.ap_text_muted)
        )
    }

    private fun rebuildAccessCard() {
        accessCard.removeAllViews()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (isNotificationAccessGranted()) {
            row.addView(statusDot(R.color.ap_live_green))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text("Detection on", 15f, bold = true))
            col.addView(text("Reading media sessions from your apps", 13f, R.color.ap_text_secondary))
            row.addView(col)
            accessCard.addView(row)
        } else {
            row.addView(statusDot(R.color.ap_warn))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text("Notification access needed", 15f, bold = true))
            col.addView(
                text(
                    "AniPresence can only see what's playing if you grant " +
                        "Notification access. Only media fields are read.",
                    13f, R.color.ap_text_secondary,
                )
            )
            row.addView(col)
            accessCard.addView(row)
            accessCard.addView(primaryButton("Grant notification access") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            })
        }
    }

    // ---- "Now watching" list ----------------------------------------------------

    private fun rebuildNowList(events: List<PlaybackEvent>) {
        if (!::nowList.isInitialized) return
        nowList.removeAllViews()
        dynRefs.clear()
        val count = events.size
        nowTitle.text = if (count == 1) "NOW WATCHING — 1 ACTIVE" else "NOW WATCHING — $count ACTIVE"

        if (events.isEmpty()) {
            val empty = card()
            empty.addView(text("Nothing playing right now", 15f, bold = true))
            empty.addView(text(
                if (isNotificationAccessGranted()) {
                    "Play an episode or a track in any app and it will show up here " +
                        "automatically. Your AniList/MAL watching list is under " +
                        "Currently watching below."
                } else {
                    "Grant notification access above, then play something — it will appear here."
                },
                13f, R.color.ap_text_secondary,
            ).apply { setPadding(0, dp(6), 0, 0) })
            nowList.addView(empty)
            return
        }
        events.forEach { event -> nowList.addView(sessionCard(event)) }
    }

    // ---- "Currently watching" provider list --------------------------------------

    private fun watchingTokenKey(): String {
        val a = vault.get(TokenVault.ANILIST_TOKEN).orEmpty()
        val m = vault.get(TokenVault.MAL_ACCESS_TOKEN).orEmpty()
        return "${a.hashCode()}:${m.hashCode()}"
    }

    private fun isWatchingConnected(): Boolean =
        !vault.get(TokenVault.ANILIST_TOKEN).isNullOrBlank() ||
            !vault.get(TokenVault.MAL_ACCESS_TOKEN).isNullOrBlank()

    /** Mirror SyncWorker's MAL refresh so an expired token still loads the list. */
    private fun ensureMalAccessToken(): String? {
        val access = vault.get(TokenVault.MAL_ACCESS_TOKEN) ?: return null
        val expirySec = vault.get(TokenVault.MAL_EXPIRY_EPOCH_SEC)?.toLongOrNull() ?: 0L
        val nowSec = System.currentTimeMillis() / 1000
        if (expirySec > nowSec + 60) return access
        val refresh = vault.get(TokenVault.MAL_REFRESH_TOKEN) ?: return access
        return try {
            val tokens = MalClient(BuildConfig.MAL_CLIENT_ID).refresh(refresh)
            vault.put(TokenVault.MAL_ACCESS_TOKEN, tokens.accessToken)
            // MAL rotates refresh tokens: always store the newest one.
            vault.put(TokenVault.MAL_REFRESH_TOKEN, tokens.refreshToken)
            vault.put(
                TokenVault.MAL_EXPIRY_EPOCH_SEC,
                (nowSec + tokens.expiresInSeconds).toString(),
            )
            tokens.accessToken
        } catch (_: Throwable) {
            access
        }
    }

    /** Fetch AniList CURRENT + MAL watching once per connected token set. */
    private fun loadWatchingListIfNeeded() {
        if (!::watchingList.isInitialized || watchingLoading) return
        if (!isWatchingConnected()) {
            watchingEntries = emptyList()
            watchingError = null
            watchingLoadedKey = watchingTokenKey()
            rebuildWatchingList()
            return
        }
        if (watchingTokenKey() == watchingLoadedKey) return
        val anilistToken = vault.get(TokenVault.ANILIST_TOKEN)
        val malToken = vault.get(TokenVault.MAL_ACCESS_TOKEN)
        watchingLoading = true
        watchingError = null
        rebuildWatchingList()
        executor.execute {
            val entries = mutableListOf<WatchingUiEntry>()
            var error: String? = null
            if (!anilistToken.isNullOrBlank()) {
                try {
                    AniListClient().currentlyWatching(anilistToken).forEach { e ->
                        entries += WatchingUiEntry(
                            title = e.titles.firstOrNull().orEmpty(),
                            progress = e.progress,
                            totalEpisodes = e.totalEpisodes,
                            provider = "AniList",
                            siteUrl = e.siteUrl,
                            coverUrl = e.coverUrl,
                        )
                    }
                } catch (t: Throwable) {
                    if (t is ProviderException && (t.code == 401 || t.code == 403)) {
                        settings.setNeedsReauth("anilist", true)
                    }
                    if (error == null) error = t.message ?: "AniList load failed"
                }
            }
            if (!malToken.isNullOrBlank()) {
                try {
                    val token = ensureMalAccessToken() ?: malToken
                    MalClient(BuildConfig.MAL_CLIENT_ID).currentlyWatching(token).forEach { e ->
                        entries += WatchingUiEntry(
                            title = e.title,
                            progress = e.progress,
                            totalEpisodes = e.totalEpisodes,
                            provider = "MyAnimeList",
                            siteUrl = "https://myanimelist.net/anime/${e.id}",
                            coverUrl = e.pictureUrl,
                        )
                    }
                } catch (t: Throwable) {
                    if (t is ProviderException && (t.code == 401 || t.code == 403)) {
                        settings.setNeedsReauth("mal", true)
                    }
                    if (error == null) error = t.message ?: "MyAnimeList load failed"
                }
            }
            runOnUiThread {
                watchingLoading = false
                watchingEntries = entries.toList()
                watchingError = if (entries.isEmpty()) error else null
                // MAL refresh may have rotated the stored token; key on the
                // tokens as they stand now so we don't immediately refetch.
                watchingLoadedKey = watchingTokenKey()
                rebuildWatchingList()
                refreshStatusRows()
                // Persist the top entry + show it on Discord while idle.
                persistAndPublishIdleWatching()
                rebuildPresencePreview(PlaybackRepository.activeEvents())
            }
        }
    }

    private fun rebuildWatchingList() {
        if (!::watchingList.isInitialized) return
        watchingList.removeAllViews()
        when {
            watchingLoading -> {
                watchingTitle.text = "CURRENTLY WATCHING — LOADING…"
                val c = card()
                c.addView(text("Loading your watching list…", 15f, bold = true))
                watchingList.addView(c)
            }
            !isWatchingConnected() -> {
                watchingTitle.text = "CURRENTLY WATCHING"
                val c = card()
                c.addView(text("No watching list connected yet", 15f, bold = true))
                c.addView(text(
                    "Connect AniList or MyAnimeList under List sync below and the " +
                        "anime you're currently watching will show up here — even " +
                        "when nothing is playing.",
                    13f, R.color.ap_text_secondary,
                ).apply { setPadding(0, dp(6), 0, 0) })
                watchingList.addView(c)
            }
            watchingEntries.isEmpty() && watchingError != null -> {
                watchingTitle.text = "CURRENTLY WATCHING"
                val c = card()
                c.addView(text("Couldn't load your watching list", 15f, bold = true))
                c.addView(text(
                    watchingError.orEmpty(),
                    13f, R.color.ap_text_secondary,
                ).apply { setPadding(0, dp(6), 0, 0) })
                c.addView(connectButton("Retry") {
                    watchingLoadedKey = null
                    loadWatchingListIfNeeded()
                })
                watchingList.addView(c)
            }
            watchingEntries.isEmpty() -> {
                watchingTitle.text = "CURRENTLY WATCHING — 0"
                val c = card()
                c.addView(text("Nothing marked as watching yet", 15f, bold = true))
                c.addView(text(
                    "Mark anime as Current on AniList or Watching on MyAnimeList " +
                        "and they will appear here.",
                    13f, R.color.ap_text_secondary,
                ).apply { setPadding(0, dp(6), 0, 0) })
                watchingList.addView(c)
            }
            else -> {
                val n = watchingEntries.size
                watchingTitle.text =
                    if (n == 1) "CURRENTLY WATCHING — 1 ANIME" else "CURRENTLY WATCHING — $n ANIME"
                watchingEntries.forEach { watchingList.addView(watchingEntryCard(it)) }
            }
        }
    }

    /** Load a remote cover/poster into [view] (placeholder shows until it lands). */
    private fun loadRemoteImage(view: ImageView, url: String) {
        view.tag = url
        synchronized(coverCache) { coverCache[url] }?.let { bmp ->
            view.scaleType = ImageView.ScaleType.CENTER_CROP
            view.setImageBitmap(bmp)
            return
        }
        imageExecutor.execute {
            val bmp = fetchCoverBitmap(url) ?: return@execute
            synchronized(coverCache) {
                if (coverCache.size > 96) coverCache.clear()
                coverCache[url] = bmp
            }
            runOnUiThread {
                if (view.tag == url) {
                    view.scaleType = ImageView.ScaleType.CENTER_CROP
                    view.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun fetchCoverBitmap(url: String): Bitmap? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "AniPresence Android")
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 320 || bounds.outHeight / sample > 320) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun roundedClip(view: View, radiusDp: Int) {
        view.clipToOutline = true
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(
                v: View,
                outline: android.graphics.Outline,
            ) {
                outline.setRoundRect(0, 0, v.width, v.height, dp(radiusDp).toFloat())
            }
        }
    }

    private fun watchingSubtitle(entry: WatchingUiEntry): String = when {
        entry.totalEpisodes > 0 && entry.progress > 0 ->
            "${entry.progress} / ${entry.totalEpisodes} episodes watched"
        entry.progress > 0 -> "${entry.progress} episodes watched"
        entry.totalEpisodes > 0 -> "${entry.totalEpisodes} episodes · not started yet"
        else -> "On your ${entry.provider} watching list"
    }

    /** Persist the whole watching list; PresenceService rotates it on
     *  Discord while idle (live playback always takes precedence). */
    private fun persistAndPublishIdleWatching() {
        val first = watchingEntries.firstOrNull() ?: return
        settings.saveIdleWatchingList(watchingEntries.map { e ->
            IdleWatchEntry(
                title = e.title,
                state = watchingSubtitle(e),
                coverUrl = e.coverUrl,
                url = e.siteUrl,
                provider = e.provider,
            )
        })
        // Single-entry keys kept for the preview/fallback path.
        settings.putString(SettingsStore.IDLE_WATCH_TITLE, first.title)
        settings.putString(SettingsStore.IDLE_WATCH_STATE, watchingSubtitle(first))
        settings.putString(SettingsStore.IDLE_WATCH_COVER, first.coverUrl)
        settings.putString(SettingsStore.IDLE_WATCH_URL, first.siteUrl)
        settings.putString(SettingsStore.IDLE_WATCH_PROVIDER, first.provider)
        publishIdleWatchingIfIdle()
    }

    private fun publishIdleWatchingIfIdle() {
        if (!settings.idleWatchingPresenceEnabled || !settings.presenceEnabled) return
        if (settings.customActive) return
        if (PlaybackRepository.activeEvents().isNotEmpty()) return
        if (settings.loadIdleWatchingList().isEmpty() &&
            settings.getString(SettingsStore.IDLE_WATCH_TITLE).isNullOrBlank()
        ) {
            return
        }
        PresenceService.start(this)
    }

    private fun stopIdleWatchingPresence() {
        PresenceFacade(this).clear()
        stopService(Intent(this, PresenceService::class.java))
    }

    private fun watchingEntryCard(entry: WatchingUiEntry): View {
        val c = card()
        if (entry.siteUrl.isNotBlank()) {
            c.setOnClickListener { openBrowser(entry.siteUrl) }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Main cover art (AniList coverImage.extraLarge / MAL main_picture).
        val cover = ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundRect(color(R.color.ap_bg), color(R.color.ap_card_stroke), 12)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            roundedClip(this, 12)
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(84))
        }
        if (entry.coverUrl.startsWith("https://")) loadRemoteImage(cover, entry.coverUrl)
        row.addView(cover)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        col.addView(text(
            entry.title.ifBlank { "(unknown anime)" }, 15f, bold = true,
        ).apply { maxLines = 2 })
        val subtitle = watchingSubtitle(entry)
        col.addView(text(subtitle, 13f, R.color.ap_text_secondary).apply {
            setPadding(0, dp(4), 0, 0)
            maxLines = 1
        })
        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        pillsRow.addView(pill(
            entry.provider,
            color(R.color.ap_text_primary),
            color(R.color.ap_violet),
        ))
        col.addView(pillsRow)
        row.addView(col)
        c.addView(row)
        if (entry.totalEpisodes > 0) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = (entry.progress * 1000 / entry.totalEpisodes).coerceIn(0, 1000)
                progressTintList = ColorStateList.valueOf(color(R.color.ap_violet_light))
                progressBackgroundTintList =
                    ColorStateList.valueOf(color(R.color.ap_card_stroke))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(5),
                ).apply { topMargin = dp(12) }
            }
            c.addView(bar)
        }
        return c
    }

    // ---- Custom presence editor / presets / Apps RPC / history -------------------

    private fun addCustomField(
        container: LinearLayout,
        key: String,
        hintText: String,
        initial: String,
    ) {
        val et = EditText(this).apply {
            hint = hintText
            setText(initial)
            textSize = 14f
            setTextColor(color(R.color.ap_text_primary))
            setHintTextColor(color(R.color.ap_text_muted))
            background = roundRect(color(R.color.ap_bg), color(R.color.ap_card_stroke), 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, -2,
            ).apply { topMargin = dp(10) }
        }
        customFields[key] = et
        container.addView(et)
    }

    private fun refreshCustomTypeChips() {
        for ((type, chip) in customTypeChips) {
            val selected = type == customType
            chip.background = roundRect(
                color(if (selected) R.color.ap_violet else R.color.ap_bg),
                color(if (selected) R.color.ap_violet else R.color.ap_card_stroke),
                999,
            )
            chip.setTextColor(color(
                if (selected) R.color.ap_text_primary else R.color.ap_text_secondary
            ))
        }
    }

    private fun customFieldValue(key: String): String =
        customFields[key]?.text?.toString().orEmpty()

    private fun readCustomEditor(): CustomPresence = CustomPresence(
        name = customFieldValue("name"),
        details = customFieldValue("details"),
        state = customFieldValue("state"),
        emoji = customFieldValue("emoji"),
        type = customType,
        largeImage = customFieldValue("largeImage"),
        largeText = customFieldValue("largeText"),
        largeUrl = customFieldValue("largeUrl"),
        smallImage = customFieldValue("smallImage"),
        smallText = customFieldValue("smallText"),
        smallUrl = customFieldValue("smallUrl"),
        button1Label = customFieldValue("btn1Label"),
        button1Url = customFieldValue("btn1Url"),
        button2Label = customFieldValue("btn2Label"),
        button2Url = customFieldValue("btn2Url"),
        showElapsed = if (::customElapsedSwitch.isInitialized) {
            customElapsedSwitch.isChecked
        } else {
            true
        },
        endAfterMinutes = customFieldValue("endMinutes").toIntOrNull() ?: 0,
    )

    private fun setCustomEditor(presence: CustomPresence) {
        fun set(key: String, value: String) {
            customFields[key]?.setText(value)
        }
        set("name", presence.name)
        set("details", presence.details)
        set("state", presence.state)
        set("emoji", presence.emoji)
        set("largeImage", presence.largeImage)
        set("largeText", presence.largeText)
        set("largeUrl", presence.largeUrl)
        set("smallImage", presence.smallImage)
        set("smallText", presence.smallText)
        set("smallUrl", presence.smallUrl)
        set("btn1Label", presence.button1Label)
        set("btn1Url", presence.button1Url)
        set("btn2Label", presence.button2Label)
        set("btn2Url", presence.button2Url)
        set(
            "endMinutes",
            presence.endAfterMinutes.takeIf { it > 0 }?.toString().orEmpty(),
        )
        customType = presence.type
        refreshCustomTypeChips()
        if (::customElapsedSwitch.isInitialized) {
            customElapsedSwitch.isChecked = presence.showElapsed
        }
    }

    private fun applyCustomPresence() {
        val presence = readCustomEditor()
        if (presence.displayName().isBlank() && presence.details.isBlank() &&
            presence.state.isBlank()
        ) {
            toast("Add a name, details or state first")
            return
        }
        settings.saveCustom(presence)
        settings.customActive = true
        settings.customStartSec = System.currentTimeMillis() / 1000
        PresenceService.start(this)
        rebuildCustomStatus()
        toast("Custom presence applied")
    }

    private fun clearCustomPresence() {
        settings.customActive = false
        PresenceFacade(this).clear()
        stopService(Intent(this, PresenceService::class.java))
        rebuildCustomStatus()
        toast("Custom presence cleared")
    }

    private fun rebuildCustomStatus() {
        if (!::customStatusView.isInitialized) return
        customStatusView.text = if (settings.customActive) {
            val fmt = SimpleDateFormat("HH:mm", Locale.US)
            val since = fmt.format(Date(settings.customStartSec * 1000))
            "● Custom presence pinned since $since — it stays until you " +
                "clear it, even when nothing is playing."
        } else {
            "No custom presence active. Apply one and it stays pinned " +
                "until you clear it."
        }
    }

    private fun rebuildPresets() {
        if (!::presetsCard.isInitialized) return
        presetsCard.removeAllViews()
        presetsCard.addView(text(
            "Save the editor above as a preset, then re-apply it with one tap.",
            12f, R.color.ap_text_muted,
        ))
        val presets = settings.loadPresets()
        if (presets.isEmpty()) {
            presetsCard.addView(text(
                "No presets saved yet.",
                13f, R.color.ap_text_secondary,
            ).apply { setPadding(0, dp(10), 0, 0) })
        }
        presets.forEachIndexed { index, preset ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, 0)
                setOnClickListener { applyPreset(index) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            }
            col.addView(text(preset.label, 14f, bold = true).apply { maxLines = 1 })
            val subtitle = listOf(
                preset.presence.typeLabel(),
                preset.presence.details,
                preset.presence.state,
            ).filter { it.isNotBlank() }.joinToString(" · ")
            col.addView(text(
                subtitle.ifBlank { "(empty presence)" },
                12f, R.color.ap_text_secondary,
            ).apply { maxLines = 1 })
            row.addView(col)
            row.addView(connectButton("Delete") {
                settings.deletePreset(index)
                rebuildPresets()
            })
            presetsCard.addView(row)
        }
        val saveRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        presetNameField = EditText(this).apply {
            hint = "Preset name (optional)"
            textSize = 14f
            setTextColor(color(R.color.ap_text_primary))
            setHintTextColor(color(R.color.ap_text_muted))
            background = roundRect(color(R.color.ap_bg), color(R.color.ap_card_stroke), 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                rightMargin = dp(10)
            }
        }
        saveRow.addView(presetNameField)
        saveRow.addView(connectButton("Save preset") { savePresetFromEditor() })
        presetsCard.addView(saveRow)
    }

    private fun savePresetFromEditor() {
        val presence = readCustomEditor()
        val typed = if (::presetNameField.isInitialized) {
            presetNameField.text.toString().trim()
        } else {
            ""
        }
        val label = typed.ifBlank {
            presence.displayName().ifBlank { presence.details.ifBlank { "Preset" } }
        }
        settings.addPreset(label, presence)
        rebuildPresets()
        toast("Preset saved")
    }

    private fun applyPreset(index: Int) {
        val preset = settings.loadPresets().getOrNull(index) ?: return
        setCustomEditor(preset.presence)
        applyCustomPresence()
    }

    private fun rebuildAppsCard() {
        if (!::appsCard.isInitialized) return
        appsCard.removeAllViews()
        appsCard.addView(switchRow(
            "Apps RPC (foreground app)",
            { settings.appsRpcEnabled },
        ) { v ->
            settings.appsRpcEnabled = v
            if (v) {
                if (!hasUsageAccess()) {
                    toast("Grant Usage access so AniPresence can detect the foreground app")
                    openUsageAccessSettings()
                } else if (settings.selectedApps().isNotEmpty()) {
                    PresenceService.start(this)
                }
            }
            rebuildAppsCard()
        })
        val selected = settings.selectedApps()
        val usageText = if (hasUsageAccess()) {
            "Usage access granted."
        } else {
            "Usage access not granted."
        }
        val selectedText = if (selected.isEmpty()) {
            "No apps selected yet."
        } else {
            val names = selected.take(3).map { appLabel(it) }
            val extra = if (selected.size > 3) " +${selected.size - 3} more" else ""
            "${selected.size} selected: ${names.joinToString(", ")}$extra"
        }
        appsCard.addView(text(
            "$usageText $selectedText",
            13f, R.color.ap_text_secondary,
        ).apply { setPadding(0, dp(6), 0, 0) })
        if (!hasUsageAccess()) {
            appsCard.addView(primaryButton("Grant usage access") {
                openUsageAccessSettings()
            })
        }
        appsCard.addView(connectButton("Choose apps…") { showAppPicker() })
        appsCard.addView(text(
            "Publishes a Playing presence while a selected app is in the " +
                "foreground and no media is playing. Elapsed time counts " +
                "from when the app was opened.",
            12f, R.color.ap_text_muted,
        ).apply { setPadding(0, dp(10), 0, 0) })
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), packageName,
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), packageName,
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun openUsageAccessSettings() {
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            true
        }.getOrDefault(false)
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun showAppPicker() {
        executor.execute {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = packageManager.queryIntentActivities(intent, 0)
            val apps = resolved
                .mapNotNull { r ->
                    val pkg = r.activityInfo?.packageName ?: return@mapNotNull null
                    pkg to r.loadLabel(packageManager).toString()
                }
                .distinctBy { it.first }
                .sortedBy { it.second.lowercase(Locale.US) }
            runOnUiThread {
                if (apps.isEmpty()) {
                    toast("No launchable apps found")
                    return@runOnUiThread
                }
                val labels = apps.map { it.second }.toTypedArray()
                val packages = apps.map { it.first }
                val selected = settings.selectedApps()
                val checked = BooleanArray(apps.size) { packages[it] in selected }
                AlertDialog.Builder(this)
                    .setTitle("Apps for Apps RPC")
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        checked[which] = isChecked
                    }
                    .setPositiveButton("Save") { _, _ ->
                        val chosen = packages.filterIndexed { i, _ -> checked[i] }.toSet()
                        settings.saveSelectedApps(chosen)
                        rebuildAppsCard()
                        if (settings.appsRpcEnabled && chosen.isNotEmpty()) {
                            PresenceService.start(this)
                        }
                        toast("Saved ${chosen.size} app(s)")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun rebuildHistoryList() {
        if (!::historyCard.isInitialized) return
        historyCard.removeAllViews()
        val entries = settings.loadHistory()
        if (entries.isEmpty()) {
            historyCard.addView(text(
                "Nothing published yet. Anime, music, custom and app " +
                    "presences you publish will appear here.",
                13f, R.color.ap_text_secondary,
            ))
            return
        }
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.US)
        entries.forEach { entry ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(8), 0, 0)
            }
            col.addView(text("● ${entry.label}", 14f, bold = true).apply { maxLines = 1 })
            col.addView(text(
                "${entry.kind} · ${fmt.format(Date(entry.epochSec * 1000))}",
                12f, R.color.ap_text_secondary,
            ))
            historyCard.addView(col)
        }
        historyCard.addView(connectButton("Clear history") {
            settings.clearHistory()
            rebuildHistoryList()
        })
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
            toast("Already excluded from battery optimisation")
            return
        }
        val opened = runCatching {
            startActivity(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            ))
            true
        }.getOrDefault(false)
        if (!opened) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun confirmEraseAll() {
        AlertDialog.Builder(this)
            .setTitle("Erase all local data?")
            .setMessage(
                "This removes provider tokens, presets, history, anime " +
                    "mappings and settings stored on this device. " +
                    "This cannot be undone."
            )
            .setPositiveButton("Erase") { _, _ -> eraseAllData() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun eraseAllData() {
        PresenceFacade(this).clear()
        stopService(Intent(this, PresenceService::class.java))
        listOf(
            TokenVault.ANILIST_TOKEN,
            TokenVault.ANILIST_REFRESH_TOKEN,
            TokenVault.MAL_ACCESS_TOKEN,
            TokenVault.MAL_REFRESH_TOKEN,
            TokenVault.MAL_EXPIRY_EPOCH_SEC,
        ).forEach { vault.remove(it) }
        runCatching { MediaDbHelper(this).clearAllData() }
        settings.eraseAll()
        watchingLoadedKey = null
        watchingEntries = emptyList()
        watchingError = null
        setCustomEditor(CustomPresence())
        refreshAll()
        toast("All local AniPresence data erased")
    }

    private fun sessionCard(event: PlaybackEvent): View {
        val analysis = Analyzer.analyze(event)
        val card = card()

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Source-app icon tile (falls back to the AniPresence mark).
        val badge = ImageView(this).apply {
            val icon = appIcon(event.packageName)
            if (icon != null) {
                setImageDrawable(icon)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(
                        v: View,
                        outline: android.graphics.Outline,
                    ) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(12).toFloat())
                    }
                }
            } else {
                setImageResource(R.drawable.ic_logo)
                background = roundRect(color(R.color.ap_bg), radiusDp = 12)
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }
        // Player poster/album art replaces the app icon when available.
        if (event.artUri.startsWith("https://")) loadRemoteImage(badge, event.artUri)
        row.addView(badge)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        // Headline hierarchy: anime name first, then episode; for music
        // the track first, then artist/album.
        val rawTitle = event.displayTitle.ifBlank { event.title }
        val (headline, subtitle) = when (analysis.kind) {
            MediaKind.ANIME -> {
                val name = analysis.series.ifBlank { rawTitle }
                    .ifBlank { analysis.details }
                    .ifBlank { "(unknown anime)" }
                val episodeLabel = analysis.episode?.let { "Episode $it" }.orEmpty()
                val detail = rawTitle.takeIf { it.isNotBlank() && it != name }
                name to listOfNotNull(
                    episodeLabel.takeIf { it.isNotBlank() },
                    detail,
                ).joinToString(" · ").ifBlank { analysis.state }
            }
            MediaKind.MUSIC -> {
                val name = rawTitle.ifBlank { analysis.details }.ifBlank { "(untitled track)" }
                val artistLine = listOf(event.artist, event.album)
                    .filter { it.isNotBlank() }
                    .joinToString(" — ")
                name to artistLine.ifBlank { analysis.state }
            }
            else -> {
                val name = rawTitle.ifBlank { analysis.details }.ifBlank { "(untitled)" }
                name to analysis.state
            }
        }
        val titleView = text(headline, 16f, bold = true).apply { maxLines = 2 }
        col.addView(titleView)
        if (subtitle.isNotBlank()) {
            col.addView(text(subtitle, 13f, R.color.ap_text_secondary).apply { maxLines = 1 })
        }

        val source = Analyzer.sourceLabel(event.packageName).ifBlank {
            appLabel(event.packageName)
        }
        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        pillsRow.addView(pill(
            kindLabel(analysis.kind),
            color(R.color.ap_text_primary),
            color(R.color.ap_violet),
        ))
        val statePill = pill(
            stateLabel(event),
            color(
                when (event.state) {
                    "playing" -> R.color.ap_live_green
                    "paused" -> R.color.ap_warn
                    else -> R.color.ap_violet_light
                }
            ),
            color(R.color.ap_bg),
        )
        statePill.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
        pillsRow.addView(statePill)
        if (source.isNotBlank()) {
            val sourcePill = pill(
                source,
                color(R.color.ap_text_secondary),
                color(R.color.ap_bg),
            )
            sourcePill.layoutParams =
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) }
            pillsRow.addView(sourcePill)
        }
        col.addView(pillsRow)
        row.addView(col)
        card.addView(row)

        // Progress + clocks (updated live by the ticker).
        var bar: ProgressBar? = null
        var timeText: TextView? = null
        if (event.durationMs > 0) {
            bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList =
                    ColorStateList.valueOf(color(R.color.ap_violet_light))
                progressBackgroundTintList =
                    ColorStateList.valueOf(color(R.color.ap_card_stroke))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(5),
                ).apply { topMargin = dp(14) }
            }
            card.addView(bar)
            timeText = text("", 12f, R.color.ap_text_muted).apply {
                setPadding(0, dp(6), 0, 0)
            }
            card.addView(timeText)
        }
        dynRefs[sessionKey(event)] = DynRef(event, bar, timeText)
        return card
    }

    private fun sessionKey(event: PlaybackEvent): String =
        "${event.packageName}|${event.source}"

    // ---- Discord presence preview -----------------------------------------------

    /** Mirrors the eligibility rules in PresenceService. */
    private fun presenceEligible(analysis: Analysis): Boolean {
        if (!settings.presenceEnabled) return false
        return when (analysis.kind) {
            MediaKind.ANIME -> true
            MediaKind.MUSIC -> settings.musicPresenceEnabled
            MediaKind.VIDEO -> settings.genericVideoPresenceEnabled
            MediaKind.UNKNOWN -> false
        }
    }

    private fun rebuildPresencePreview(events: List<PlaybackEvent>) {
        if (!::presenceCard.isInitialized) return
        presenceCard.removeAllViews()
        previewRef = null
        previewTimer = null

        // Discord can display exactly one activity: PresenceService
        // publishes the highest-priority eligible session.
        val chosen = events.firstOrNull { presenceEligible(Analyzer.analyze(it)) }
            ?: events.firstOrNull()
        if (chosen == null) {
            // Idle: the top currently-watching anime is on Discord instead.
            val idleTitle = settings.getString(SettingsStore.IDLE_WATCH_TITLE).orEmpty()
            val idleCover = settings.getString(SettingsStore.IDLE_WATCH_COVER).orEmpty()
            val idleState = settings.getString(SettingsStore.IDLE_WATCH_STATE).orEmpty()
            if (settings.idleWatchingPresenceEnabled && settings.presenceEnabled &&
                !settings.customActive && idleTitle.isNotBlank()
            ) {
                val headRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(statusDot(R.color.ap_live_green))
                val headTitle = text(
                    "SHOWING CURRENTLY WATCHING", 12f, R.color.ap_violet_light, bold = true,
                ).apply { setLetterSpacing(0.12f) }
                headTitle.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                headRow.addView(headTitle)
                headRow.addView(pill(
                    "Watching",
                    color(R.color.ap_text_primary),
                    color(R.color.ap_violet),
                ))
                presenceCard.addView(headRow)

                val bodyRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(14), 0, 0)
                }
                val thumb = ImageView(this).apply {
                    setImageResource(R.drawable.ic_logo)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundRect(color(R.color.ap_bg), radiusDp = 14)
                    roundedClip(this, 14)
                    layoutParams = LinearLayout.LayoutParams(dp(62), dp(62))
                }
                if (idleCover.startsWith("https://")) loadRemoteImage(thumb, idleCover)
                bodyRow.addView(thumb)
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14), 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                }
                col.addView(text(idleTitle, 16f, bold = true).apply { maxLines = 2 })
                if (idleState.isNotBlank()) {
                    col.addView(text(
                        idleState, 13f, R.color.ap_text_secondary,
                    ).apply { maxLines = 1 })
                }
                bodyRow.addView(col)
                presenceCard.addView(bodyRow)
                presenceCard.addView(text(
                    "Nothing is playing right now — Discord cycles through " +
                        "your whole currently-watching list (15s each). Play " +
                        "something and live presence takes over.",
                    11f, R.color.ap_text_muted,
                ).apply { setPadding(0, dp(12), 0, 0) })
                return
            }
            presenceCard.addView(text("Nothing to show yet", 15f, bold = true))
            presenceCard.addView(text(
                "When something plays, this preview shows exactly what appears " +
                    "on your Discord profile.",
                13f, R.color.ap_text_secondary,
            ).apply { setPadding(0, dp(6), 0, 0) })
            return
        }

        val analysis = Analyzer.analyze(chosen)
        val eligible = presenceEligible(analysis)
        val discordInstalled = isDiscordInstalled()

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headRow.addView(statusDot(if (eligible) R.color.ap_live_green else R.color.ap_text_muted))
        val headTitle = text(
            when {
                !eligible -> "PRESENCE OFF FOR THIS ITEM"
                chosen.isPlaying -> "LIVE ON DISCORD"
                else -> "READY TO PUBLISH"
            },
            12f,
            if (eligible) R.color.ap_violet_light else R.color.ap_text_muted,
            bold = true,
        ).apply { setLetterSpacing(0.12f) }
        headTitle.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        headRow.addView(headTitle)
        headRow.addView(pill(
            when (analysis.kind) {
                MediaKind.MUSIC -> "Listening"
                MediaKind.ANIME, MediaKind.VIDEO -> "Watching"
                MediaKind.UNKNOWN -> "—"
            },
            color(R.color.ap_text_primary),
            color(R.color.ap_violet),
        ))
        presenceCard.addView(headRow)

        val bodyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        val thumb = ImageView(this).apply {
            val icon = appIcon(chosen.packageName)
            if (icon != null) {
                setImageDrawable(icon)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(
                        v: View,
                        outline: android.graphics.Outline,
                    ) {
                        outline.setRoundRect(0, 0, v.width, v.height, dp(14).toFloat())
                    }
                }
            } else {
                setImageResource(R.drawable.ic_logo)
                background = roundRect(color(R.color.ap_bg), radiusDp = 14)
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            layoutParams = LinearLayout.LayoutParams(dp(62), dp(62))
        }
        if (chosen.artUri.startsWith("https://")) loadRemoteImage(thumb, chosen.artUri)
        bodyRow.addView(thumb)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val details = analysis.details.ifBlank { chosen.displayTitle.ifBlank { chosen.title } }
        col.addView(text(details.ifBlank { "(untitled)" }, 16f, bold = true).apply { maxLines = 2 })
        if (analysis.state.isNotBlank()) {
            col.addView(text(analysis.state, 13f, R.color.ap_text_secondary).apply { maxLines = 1 })
        }
        val timer = text("", 12f, R.color.ap_text_muted).apply { setPadding(0, dp(4), 0, 0) }
        previewTimer = timer
        previewRef = DynRef(chosen, null, null)
        col.addView(timer)
        bodyRow.addView(col)
        presenceCard.addView(bodyRow)

        if (!eligible) {
            presenceCard.addView(text(
                if (!settings.presenceEnabled) {
                    "Presence is turned off above — toggle it on to publish."
                } else {
                    "This kind of media has presence turned off in settings."
                },
                12f, R.color.ap_warn,
            ).apply { setPadding(0, dp(12), 0, 0) })
        } else if (!discordInstalled) {
            presenceCard.addView(text(
                "Discord app not installed — presence needs it signed in on this device.",
                12f, R.color.ap_warn,
            ).apply { setPadding(0, dp(12), 0, 0) })
        } else if (!BuildConfig.HAS_DISCORD_SDK) {
            presenceCard.addView(text(
                "Discord SDK not bundled in this build — presence is unavailable.",
                12f, R.color.ap_warn,
            ).apply { setPadding(0, dp(12), 0, 0) })
        }

        presenceCard.addView(text(
            "Discord shows the top (playing) item here. Everything else " +
                "detected is listed under Now watching.",
            11f, R.color.ap_text_muted,
        ).apply { setPadding(0, dp(12), 0, 0) })
    }

    // ---- Status rows --------------------------------------------------------------

    private fun setValue(store: Map<String, TextView>, key: String, value: String, colorRes: Int) {
        val view = store[key] ?: return
        view.text = value
        view.setTextColor(color(colorRes))
    }

    private fun refreshStatusRows() {
        setValue(
            discordValueViews, "installed",
            if (isDiscordInstalled()) "Installed" else "Not found",
            if (isDiscordInstalled()) R.color.ap_live_green else R.color.ap_warn,
        )
        setValue(
            discordValueViews, "sdk",
            if (BuildConfig.HAS_DISCORD_SDK) "Bundled" else "Missing AAR",
            if (BuildConfig.HAS_DISCORD_SDK) R.color.ap_live_green else R.color.ap_warn,
        )
        setValue(
            discordValueViews, "appid",
            if (BuildConfig.DISCORD_APP_ID != 0L) "Configured" else "Not set",
            if (BuildConfig.DISCORD_APP_ID != 0L) R.color.ap_live_green else R.color.ap_warn,
        )
        setValue(
            discordValueViews, "bridge",
            if (DiscordNative.libraryLoaded) "Loaded" else "Failed to load",
            if (DiscordNative.libraryLoaded) R.color.ap_live_green else R.color.ap_warn,
        )

        val (anilistText, anilistColor) = accountState(
            "anilist", TokenVault.ANILIST_TOKEN,
        )
        setValue(accountValueViews, "anilist", anilistText, anilistColor)
        val (malText, malColor) = accountState(
            "mal", TokenVault.MAL_ACCESS_TOKEN,
        )
        setValue(accountValueViews, "mal", malText, malColor)
    }

    private fun accountState(provider: String, tokenKey: String): Pair<String, Int> {
        if (vault.get(tokenKey) != null) {
            val user = settings.getString(
                if (provider == "anilist") "anilist_username" else "mal_username"
            )
            val label = if (!user.isNullOrBlank()) "Connected ✓ @$user" else "Connected ✓"
            return label to R.color.ap_live_green
        }
        if (settings.needsReauth(provider)) {
            return "Expired — tap Connect to re-link" to R.color.ap_warn
        }
        return "Not connected" to R.color.ap_text_secondary
    }

    // ---- Live clocks ---------------------------------------------------------------

    private fun effectivePositionMs(event: PlaybackEvent, nowMs: Long): Long {
        if (!event.isPlaying || event.speed <= 0f) return event.positionMs.coerceAtLeast(0)
        val advanced = event.positionMs + ((nowMs - event.updatedAtMs) * event.speed).toLong()
        val clamped = advanced.coerceAtLeast(0)
        return if (event.durationMs > 0) clamped.coerceAtMost(event.durationMs) else clamped
    }

    private fun fmtTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    private fun tickDynamic() {
        val now = System.currentTimeMillis()
        for (ref in dynRefs.values) {
            val event = ref.event
            val pos = effectivePositionMs(event, now)
            ref.bar?.progress = if (event.durationMs > 0) {
                (pos * 1000 / event.durationMs).toInt().coerceIn(0, 1000)
            } else 0
            ref.timeText?.text = if (event.durationMs > 0) {
                val pct = (pos * 100 / event.durationMs).toInt().coerceIn(0, 100)
                "${fmtTime(pos)} / ${fmtTime(event.durationMs)} · $pct%"
            } else {
                fmtTime(pos)
            }
        }
        val preview = previewRef
        val timer = previewTimer
        if (preview != null && timer != null) {
            val event = preview.event
            timer.text = when {
                !event.isPlaying -> "Paused"
                event.durationMs > 0 && event.speed > 0f -> {
                    val pos = effectivePositionMs(event, now)
                    "${fmtTime(pos)} elapsed · ${fmtTime(event.durationMs - pos)} left"
                }
                else -> "Playing now"
            }
        }
    }

    // ---- Small helpers -----------------------------------------------------------

    private fun kindLabel(kind: MediaKind): String = when (kind) {
        MediaKind.ANIME -> "ANIME"
        MediaKind.MUSIC -> "MUSIC"
        MediaKind.VIDEO -> "VIDEO"
        MediaKind.UNKNOWN -> "MEDIA"
    }

    private fun stateLabel(event: PlaybackEvent): String = when (event.state) {
        "playing" -> "Playing"
        "paused" -> "Paused"
        "buffering" -> "Buffering"
        else -> event.state.replaceFirstChar { it.titlecase(Locale.US) }
    }

    private fun appIcon(packageName: String): android.graphics.drawable.Drawable? =
        runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()

    private fun appLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (_: Throwable) {
        packageName.substringAfterLast('.')
    }

    private fun isDiscordInstalled(): Boolean = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo("com.discord", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun isNotificationAccessGranted(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners"
        ).orEmpty()
        return enabled.split(":").any {
            it.contains(packageName) && it.contains("MediaNotificationListenerService")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    // ---- Provider linking -----------------------------------------------------------

    private fun openBrowser(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("No browser available") }
    }

    private fun connectAniList() {
        // AniList 403s token exchange from Cloudflare egress, so its
        // official mobile flow is used instead: implicit grant straight
        // from AniList to anipresence://anilist-auth (no secret anywhere).
        // The AniList app must register that exact redirect URI.
        val id = BuildConfig.ANILIST_CLIENT_ID
        if (id.isBlank()) {
            toast("Set anilistClientId in android/gradle.properties first")
            return
        }
        openBrowser(AniListClient.authorizeUrl(id))
    }

    private fun connectMal() {
        // Same broker pattern; PKCE (plain) state/verifier are managed
        // server-side by the Worker for this flow.
        openBrowser("$WORKER_BASE_URL/auth/mal/start")
    }

    /** Query/fragment params of a deep link as a map (values URL-decoded). */
    private fun linkParams(data: Uri): Map<String, String> {
        fun parse(raw: String?): Map<String, String> =
            raw?.split("&")?.mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to Uri.decode(part.substring(idx + 1))
            }?.toMap().orEmpty()
        return parse(data.fragment) + parse(data.encodedQuery)
    }

    private fun handleDeepLink(intent: Intent?) {
        val data: Uri = intent?.data ?: return
        when (data.host) {
            // Worker broker: tokens arrive in the fragment after the
            // server-side code exchange (anipresence://anilist-auth#...).
            "anilist-auth" -> {
                val params = linkParams(data)
                val token = params["access_token"]
                if (token.isNullOrBlank()) {
                    toast("AniList login failed (${params["error"] ?: "no token returned"})")
                    return
                }
                executor.execute {
                    try {
                        val viewer = AniListClient().viewer(token)
                        vault.put(TokenVault.ANILIST_TOKEN, token)
                        params["refresh_token"]?.takeIf { it.isNotBlank() }?.let {
                            vault.put(TokenVault.ANILIST_REFRESH_TOKEN, it)
                        }
                        settings.setNeedsReauth("anilist", false)
                        if (viewer.second.isNotBlank()) {
                            settings.putString("anilist_username", viewer.second)
                        }
                        runOnUiThread {
                            toast("AniList connected as ${viewer.second}")
                            refreshAll()
                        }
                    } catch (t: Throwable) {
                        runOnUiThread { toast("AniList login failed: ${t.message}") }
                    }
                }
            }
            "mal-auth" -> {
                val params = linkParams(data)
                val accessToken = params["access_token"]
                if (!accessToken.isNullOrBlank()) {
                    // Worker broker flow (primary): tokens already exchanged.
                    vault.put(TokenVault.MAL_ACCESS_TOKEN, accessToken)
                    params["refresh_token"]?.takeIf { it.isNotBlank() }?.let {
                        vault.put(TokenVault.MAL_REFRESH_TOKEN, it)
                    }
                    val expiresIn = params["expires_in"]?.toLongOrNull() ?: 3600L
                    vault.put(
                        TokenVault.MAL_EXPIRY_EPOCH_SEC,
                        (System.currentTimeMillis() / 1000 + expiresIn).toString(),
                    )
                    settings.setNeedsReauth("mal", false)
                    val malToken = accessToken
                    executor.execute {
                        runCatching {
                            MalClient(BuildConfig.MAL_CLIENT_ID).me(malToken)
                        }.onSuccess { me ->
                            if (me.name.isNotBlank()) {
                                settings.putString("mal_username", me.name)
                            }
                            runOnUiThread { refreshAll() }
                        }
                    }
                    toast("MyAnimeList connected")
                    refreshAll()
                    return
                }
                // Legacy direct flow (only if the MAL app is registered with
                // the anipresence://mal-auth redirect instead of the Worker):
                // exchange the code on-device with the PKCE verifier we kept.
                val code = data.getQueryParameter("code")
                val state = data.getQueryParameter("state")
                val expectedState = settings.malPkceState()
                val verifier = settings.malPkceVerifier()
                if (code.isNullOrBlank() || verifier.isNullOrBlank() || state != expectedState) {
                    toast("MAL login failed (${params["error"] ?: "bad or missing state/code"})")
                    return
                }
                settings.clearMalPkce()
                executor.execute {
                    try {
                        val tokens = MalClient(BuildConfig.MAL_CLIENT_ID)
                            .exchangeCode(code, verifier)
                        vault.put(TokenVault.MAL_ACCESS_TOKEN, tokens.accessToken)
                        vault.put(TokenVault.MAL_REFRESH_TOKEN, tokens.refreshToken)
                        vault.put(
                            TokenVault.MAL_EXPIRY_EPOCH_SEC,
                            (System.currentTimeMillis() / 1000 + tokens.expiresInSeconds).toString()
                        )
                        settings.setNeedsReauth("mal", false)
                        runCatching {
                            MalClient(BuildConfig.MAL_CLIENT_ID).me(tokens.accessToken)
                        }.onSuccess { me ->
                            if (me.name.isNotBlank()) {
                                settings.putString("mal_username", me.name)
                            }
                        }
                        runOnUiThread {
                            toast("MyAnimeList connected")
                            refreshAll()
                        }
                    } catch (t: Throwable) {
                        runOnUiThread { toast("MAL login failed: ${t.message}") }
                    }
                }
            }
            "auth-error" -> {
                val params = linkParams(data)
                val provider = when (params["provider"]) {
                    "anilist" -> "AniList"
                    "mal" -> "MyAnimeList"
                    else -> "Login"
                }
                toast("$provider login failed or was cancelled — tap Connect to try again")
            }
        }
    }

    /**
     * The Discord Social SDK AAR (when bundled) needs its init hook called
     * with the host Activity. Referenced reflectively so the app compiles
     * and runs in builds without the AAR (stub bridge).
     */
    private fun initDiscordSdkIfBundled() {
        if (!BuildConfig.HAS_DISCORD_SDK) return
        runCatching {
            val cls = Class.forName("com.discord.socialsdk.DiscordSocialSdkInit")
            cls.getMethod("setEngineActivity", Activity::class.java)
                .invoke(null, this)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
