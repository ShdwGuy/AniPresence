package com.anipresence.presence

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * A user-authored Discord activity ("custom RPC"), equivalent to the
 * custom-presence editor in other RPC apps. Everything here maps onto
 * [PresenceRequest] and is published through the Discord Social SDK
 * bridge — no Discord user token or gateway connection is involved.
 *
 * Storage encoding is pure Kotlin (URL-encoded fields joined by `|`,
 * records joined by `\n`) so it round-trips in host unit tests without
 * Android stubs.
 */
data class CustomPresence(
    val name: String = "",
    val details: String = "",
    val state: String = "",
    val emoji: String = "",
    val type: Int = PresenceRequest.TYPE_PLAYING,
    val largeImage: String = "",
    val largeText: String = "",
    val largeUrl: String = "",
    val smallImage: String = "",
    val smallText: String = "",
    val smallUrl: String = "",
    val button1Label: String = "",
    val button1Url: String = "",
    val button2Label: String = "",
    val button2Url: String = "",
    val showElapsed: Boolean = true,
    val endAfterMinutes: Int = 0,
) {
    fun typeLabel(): String = when (type) {
        PresenceRequest.TYPE_LISTENING -> "Listening"
        PresenceRequest.TYPE_WATCHING -> "Watching"
        else -> "Playing"
    }

    /** Display name with the optional status emoji prepended. */
    fun displayName(): String =
        listOf(emoji.trim(), name.trim()).filter { it.isNotBlank() }.joinToString(" ")

    fun toRequest(startSeconds: Long = 0, endSeconds: Long = 0): PresenceRequest =
        PresenceRequest(
            type = type,
            name = displayName(),
            details = details.trim(),
            state = state.trim(),
            startSeconds = if (showElapsed) startSeconds else 0,
            endSeconds = if (showElapsed) endSeconds else 0,
            largeImage = largeImage.trim(),
            largeText = largeText.trim(),
            largeUrl = largeUrl.trim(),
            smallImage = smallImage.trim(),
            smallText = smallText.trim(),
            smallUrl = smallUrl.trim(),
            buttons = listOf(
                button1Label.trim() to button1Url.trim(),
                button2Label.trim() to button2Url.trim(),
            ).filter { it.first.isNotBlank() && it.second.isNotBlank() },
        )

    fun encode(): String = listOf(
        name, details, state, emoji, type.toString(),
        largeImage, largeText, largeUrl, smallImage, smallText, smallUrl,
        button1Label, button1Url, button2Label, button2Url,
        if (showElapsed) "1" else "0", endAfterMinutes.toString(),
    ).joinToString("|") { URLEncoder.encode(it, "UTF-8") }

    companion object {
        fun decode(raw: String?): CustomPresence {
            if (raw.isNullOrBlank()) return CustomPresence()
            val f = raw.split("|").map { URLDecoder.decode(it, "UTF-8") }
            fun at(i: Int) = f.getOrElse(i) { "" }
            return CustomPresence(
                name = at(0),
                details = at(1),
                state = at(2),
                emoji = at(3),
                type = at(4).toIntOrNull() ?: PresenceRequest.TYPE_PLAYING,
                largeImage = at(5),
                largeText = at(6),
                largeUrl = at(7),
                smallImage = at(8),
                smallText = at(9),
                smallUrl = at(10),
                button1Label = at(11),
                button1Url = at(12),
                button2Label = at(13),
                button2Url = at(14),
                showElapsed = at(15) != "0",
                endAfterMinutes = at(16).toIntOrNull() ?: 0,
            )
        }
    }
}

/** A named saved [CustomPresence] (preset). Label is stored first. */
data class Preset(val label: String, val presence: CustomPresence) {
    fun encode(): String = URLEncoder.encode(label, "UTF-8") + "\n" + presence.encode()

    companion object {
        fun decode(raw: String): Preset? {
            val parts = raw.split("\n", limit = 2)
            if (parts.size != 2) return null
            return Preset(
                label = URLDecoder.decode(parts[0], "UTF-8"),
                presence = CustomPresence.decode(parts[1]),
            )
        }
    }
}

/** One row of the published-presence history. */
data class HistoryEntry(
    val label: String,
    val kind: String,
    val epochSec: Long,
) {
    fun encode(): String = listOf(
        URLEncoder.encode(label, "UTF-8"),
        URLEncoder.encode(kind, "UTF-8"),
        epochSec.toString(),
    ).joinToString("|")

    companion object {
        fun decode(raw: String): HistoryEntry? {
            val f = raw.split("|")
            if (f.size != 3) return null
            return HistoryEntry(
                label = URLDecoder.decode(f[0], "UTF-8"),
                kind = URLDecoder.decode(f[1], "UTF-8"),
                epochSec = f[2].toLongOrNull() ?: 0,
            )
        }
    }
}
