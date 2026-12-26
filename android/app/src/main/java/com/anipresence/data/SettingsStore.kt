package com.anipresence.data

import android.content.Context
import android.content.SharedPreferences
import com.anipresence.presence.CustomPresence
import com.anipresence.presence.HistoryEntry
import com.anipresence.presence.Preset

/** One persisted currently-watching entry for idle/rotating presence. */
data class IdleWatchEntry(
    val title: String,
    val state: String,
    val coverUrl: String,
    val url: String,
    val provider: String,
) {
    fun encode(): String =
        listOf(title, state, coverUrl, url, provider).joinToString(FIELD_SEP)

    companion object {
        private const val FIELD_SEP = "\u001F"

        fun decode(line: String): IdleWatchEntry? {
            val parts = line.split(FIELD_SEP)
            if (parts.size < 5 || parts[0].isBlank()) return null
            return IdleWatchEntry(parts[0], parts[1], parts[2], parts[3], parts[4])
        }
    }
}

/** Plain (non-secret) settings. Tokens live in [TokenVault], never here. */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("anipresence_settings", Context.MODE_PRIVATE)

    var presenceEnabled: Boolean
        get() = prefs.getBoolean("presence_enabled", true)
        set(v) = prefs.edit().putBoolean("presence_enabled", v).apply()

    var musicPresenceEnabled: Boolean
        get() = prefs.getBoolean("music_presence_enabled", true)
        set(v) = prefs.edit().putBoolean("music_presence_enabled", v).apply()

    var genericVideoPresenceEnabled: Boolean
        get() = prefs.getBoolean("generic_video_presence_enabled", true)
        set(v) = prefs.edit().putBoolean("generic_video_presence_enabled", v).apply()

    var syncEnabled: Boolean
        get() = prefs.getBoolean("sync_enabled", true)
        set(v) = prefs.edit().putBoolean("sync_enabled", v).apply()

    /** Show the top AniList/MAL currently-watching anime on Discord
     *  while nothing is playing (idle Watching presence). */
    var idleWatchingPresenceEnabled: Boolean
        get() = prefs.getBoolean("idle_watching_presence_enabled", true)
        set(v) = prefs.edit().putBoolean("idle_watching_presence_enabled", v).apply()

    /** Per-provider "token rejected, please reconnect" flags for the UI. */
    fun needsReauth(provider: String): Boolean = prefs.getBoolean("reauth_$provider", false)
    fun setNeedsReauth(provider: String, v: Boolean) {
        prefs.edit().putBoolean("reauth_$provider", v).apply()
    }

    /** Per-package mode override: "anime" | "music" | "ignore" (null = auto). */
    fun packageMode(packageName: String): String? =
        prefs.getString("pkg_mode_$packageName", null)

    fun setPackageMode(packageName: String, mode: String?) {
        val e = prefs.edit()
        if (mode == null) e.remove("pkg_mode_$packageName") else e.putString("pkg_mode_$packageName", mode)
        e.apply()
    }

    // MAL PKCE session (verifier is not a credential by itself, but keep it
    // out of logs; it is cleared as soon as the exchange completes).
    fun saveMalPkce(verifier: String, state: String) {
        prefs.edit()
            .putString("mal_pkce_verifier", verifier)
            .putString("mal_pkce_state", state)
            .apply()
    }

    fun malPkceVerifier(): String? = prefs.getString("mal_pkce_verifier", null)
    fun malPkceState(): String? = prefs.getString("mal_pkce_state", null)
    fun clearMalPkce() {
        prefs.edit().remove("mal_pkce_verifier").remove("mal_pkce_state").apply()
    }

    fun putString(key: String, value: String?) {
        val e = prefs.edit()
        if (value == null) e.remove(key) else e.putString(key, value)
        e.apply()
    }

    fun saveIdleWatchingList(entries: List<IdleWatchEntry>) {
        val encoded = entries.joinToString("\n") { it.encode() }
        prefs.edit().putString("idle_watch_list", encoded).apply()
    }

    fun loadIdleWatchingList(): List<IdleWatchEntry> =
        prefs.getString("idle_watch_list", null).orEmpty()
            .split("\n").mapNotNull { IdleWatchEntry.decode(it) }

    fun getString(key: String): String? = prefs.getString(key, null)

    // ---- Custom presence (custom RPC) -------------------------------------
    // While active, the custom presence is pinned: PresenceService
    // publishes it instead of (and keeps it across) media/app automation.

    var customActive: Boolean
        get() = prefs.getBoolean("custom_active", false)
        set(v) = prefs.edit().putBoolean("custom_active", v).apply()

    /** Unix seconds when the current custom presence was applied. */
    var customStartSec: Long
        get() = prefs.getLong("custom_start_sec", 0)
        set(v) = prefs.edit().putLong("custom_start_sec", v).apply()

    fun saveCustom(presence: CustomPresence) {
        prefs.edit().putString("custom_presence", presence.encode()).apply()
    }

    fun loadCustom(): CustomPresence =
        CustomPresence.decode(prefs.getString("custom_presence", null))

    // ---- Presets ------------------------------------------------------------

    fun loadPresets(): List<Preset> {
        val raw = prefs.getString("presets", null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n\n").mapNotNull { Preset.decode(it) }
    }

    fun savePresets(presets: List<Preset>) {
        prefs.edit()
            .putString("presets", presets.joinToString("\n\n") { it.encode() })
            .apply()
    }

    fun addPreset(label: String, presence: CustomPresence) {
        savePresets(loadPresets() + Preset(label, presence))
    }

    fun deletePreset(index: Int) {
        val presets = loadPresets().toMutableList()
        if (index in presets.indices) {
            presets.removeAt(index)
            savePresets(presets)
        }
    }

    // ---- Presence history -----------------------------------------------------

    fun loadHistory(): List<HistoryEntry> {
        val raw = prefs.getString("presence_history", null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").mapNotNull { HistoryEntry.decode(it) }
    }

    /** Prepend an entry, newest first, capped at [MAX_HISTORY]. */
    fun addHistory(label: String, kind: String) {
        if (label.isBlank()) return
        val entry = HistoryEntry(label, kind, System.currentTimeMillis() / 1000)
        val merged = (listOf(entry) + loadHistory()).take(MAX_HISTORY)
        prefs.edit()
            .putString("presence_history", merged.joinToString("\n") { it.encode() })
            .apply()
    }

    fun clearHistory() {
        prefs.edit().remove("presence_history").apply()
    }

    // ---- Apps RPC (foreground-app automation) ------------------------------

    var appsRpcEnabled: Boolean
        get() = prefs.getBoolean("apps_rpc_enabled", false)
        set(v) = prefs.edit().putBoolean("apps_rpc_enabled", v).apply()

    fun selectedApps(): Set<String> =
        prefs.getString("selected_apps", null).orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()

    fun saveSelectedApps(packages: Set<String>) {
        prefs.edit().putString("selected_apps", packages.joinToString(",")).apply()
    }

    /** Wipe every plain setting (tokens are wiped separately via TokenVault). */
    fun eraseAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val MAX_HISTORY = 30

        // Persisted top currently-watching entry for idle Discord presence.
        const val IDLE_WATCH_TITLE = "idle_watch_title"
        const val IDLE_WATCH_STATE = "idle_watch_state"
        const val IDLE_WATCH_COVER = "idle_watch_cover"
        const val IDLE_WATCH_URL = "idle_watch_url"
        const val IDLE_WATCH_PROVIDER = "idle_watch_provider"
    }
}
