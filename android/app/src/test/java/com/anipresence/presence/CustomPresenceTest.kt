package com.anipresence.presence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomPresenceTest {

    private val sample = CustomPresence(
        name = "My Game | Deluxe",
        details = "Exploring the map",
        state = "Level 12",
        emoji = "🎮",
        type = PresenceRequest.TYPE_LISTENING,
        largeImage = "cover_art",
        largeText = "Cover",
        largeUrl = "https://example.com/a?x=1&y=2",
        smallImage = "icon",
        smallText = "Small",
        smallUrl = "https://example.com/b",
        button1Label = "Watch",
        button1Url = "https://example.com/watch",
        button2Label = "Site",
        button2Url = "https://example.com",
        showElapsed = false,
        endAfterMinutes = 45,
    )

    @Test
    fun encodeDecodeRoundTrips() {
        assertEquals(sample, CustomPresence.decode(sample.encode()))
    }

    @Test
    fun decodeBlankIsDefault() {
        assertEquals(CustomPresence(), CustomPresence.decode(null))
        assertEquals(CustomPresence(), CustomPresence.decode(""))
    }

    @Test
    fun toRequestAppliesEmojiAndElapsedGate() {
        val req = sample.copy(showElapsed = true)
            .toRequest(startSeconds = 100, endSeconds = 200)
        assertEquals("🎮 My Game | Deluxe", req.name)
        assertEquals(PresenceRequest.TYPE_LISTENING, req.type)
        assertEquals(100L, req.startSeconds)
        assertEquals(200L, req.endSeconds)
        assertEquals(2, req.buttons.size)

        // Elapsed off drops both timestamps regardless of caller's values.
        val noElapsed = sample.toRequest(startSeconds = 100, endSeconds = 200)
        assertEquals(0L, noElapsed.startSeconds)
        assertEquals(0L, noElapsed.endSeconds)
    }

    @Test
    fun toRequestDropsIncompleteButtons() {
        val req = sample.copy(button2Url = "").toRequest()
        assertEquals(1, req.buttons.size)
        assertEquals("Watch" to "https://example.com/watch", req.buttons[0])
    }

    @Test
    fun presetRoundTrips() {
        val preset = Preset("Friday night", sample)
        assertEquals(preset, Preset.decode(preset.encode()))
    }

    @Test
    fun historyRoundTrips() {
        val entry = HistoryEntry("Frieren | Episode 4", "Anime", 123456)
        assertEquals(entry, HistoryEntry.decode(entry.encode()))
        assertTrue(HistoryEntry.decode("garbage") == null)
    }
}
