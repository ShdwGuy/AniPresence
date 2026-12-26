package com.anipresence.presence

import android.content.Context
import com.anipresence.BuildConfig
import com.anipresence.core.Analyzer
import com.anipresence.data.SettingsStore

/**
 * Single publish/clear gateway to Discord. Serialises all native calls,
 * dedupes unchanged activities, and reports an actionable status string
 * for the UI. Safe to call from any thread.
 */
class PresenceFacade(context: Context) {
    private val settings = SettingsStore(context.applicationContext)

    @Volatile
    var statusMessage: String = defaultStatus()
        private set

    @Volatile
    private var lastSignature: String? = null

    @Volatile
    private var initialized = false

    @Synchronized
    fun publish(req: PresenceRequest): Boolean {
        if (!settings.presenceEnabled) {
            clearLocked()
            statusMessage = "Discord presence is turned off in settings."
            return false
        }
        if (req.name.isBlank() && req.details.isBlank() && req.state.isBlank()) return false

        val sig = req.signature()
        if (sig == lastSignature) {
            statusMessage = "Publishing to Discord."
            return true // already showing this activity
        }

        if (!ensureInitialized()) return false
        val ok = DiscordNative.update(req)
        statusMessage = if (ok) {
            "Publishing to Discord."
        } else {
            "Discord update failed — is the Discord app installed, signed in, " +
                "and activity sharing enabled?"
        }
        if (ok) lastSignature = sig
        return ok
    }

    /** Force the next [publish] through even if the signature is unchanged. */
    @Synchronized
    fun invalidate() {
        lastSignature = null
    }

    @Synchronized
    fun clear() {
        clearLocked()
    }

    private fun clearLocked() {
        // Safe even before init: the native clear is a no-op without a client.
        if (DiscordNative.libraryLoaded) DiscordNative.clear()
        lastSignature = null
    }

    /**
     * Idle presence: show the top AniList/MAL currently-watching anime
     * while nothing is playing. No-op when the toggle is off.
     */
    fun publishIdleWatching(
        title: String,
        state: String,
        coverUrl: String,
        siteUrl: String,
        provider: String,
    ): Boolean {
        if (!settings.idleWatchingPresenceEnabled || title.isBlank()) return false
        val buttons = if (siteUrl.isNotBlank()) {
            listOf(provider.ifBlank { "More" } to siteUrl)
        } else {
            emptyList()
        }
        return publish(
            PresenceRequest(
                type = PresenceRequest.TYPE_WATCHING,
                details = Analyzer.truncateDiscord(title),
                state = Analyzer.truncateDiscord(state),
                largeImage = coverUrl,
                largeText = Analyzer.truncateDiscord(title),
                largeUrl = siteUrl,
                smallImage = if (provider == "AniList") "anilist" else "myanimelist",
                smallText = "Currently watching",
                smallUrl = siteUrl,
                detailsUrl = siteUrl,
                buttons = buttons,
            )
        )
    }

    private fun ensureInitialized(): Boolean {
        if (initialized) return true
        if (!BuildConfig.HAS_DISCORD_SDK) {
            statusMessage = "Built without the Discord Social SDK — presence unavailable. " +
                "Add discord_partner_sdk.aar to android/app/libs (see docs/implementation-plan.md)."
            return false
        }
        if (BuildConfig.DISCORD_APP_ID == 0L) {
            statusMessage = "Discord app ID not set — put discordAppId in android/gradle.properties."
            return false
        }
        if (!DiscordNative.libraryLoaded) {
            statusMessage = "Discord bridge library failed to load."
            return false
        }
        val ok = DiscordNative.init(BuildConfig.DISCORD_APP_ID)
        if (!ok) {
            statusMessage = "Discord SDK init failed — see logcat (anipresence_discord)."
            return false
        }
        initialized = true
        return true
    }

    private fun defaultStatus(): String = when {
        !BuildConfig.HAS_DISCORD_SDK -> "Discord SDK not bundled in this build."
        BuildConfig.DISCORD_APP_ID == 0L -> "Discord app ID not configured."
        else -> "Discord presence ready."
    }
}
