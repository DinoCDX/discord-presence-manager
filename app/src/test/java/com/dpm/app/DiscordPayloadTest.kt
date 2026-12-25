package com.dpm.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscordPayloadTest {

    private fun assertValidUnicodeAndByteLimit(value: String, maxBytes: Int) {
        assertTrue("Expected <= $maxBytes bytes, got ${value.toByteArray(Charsets.UTF_8).size}", value.toByteArray(Charsets.UTF_8).size <= maxBytes)
        assertFalse("Unexpected replacement char U+FFFD in '$value'", value.contains('\uFFFD'))
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("Unpaired high surrogate at index $i", i + 1 < value.length && Character.isLowSurrogate(value[i + 1]))
                i += 2
            } else {
                assertFalse("Unpaired low surrogate at index $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }

    private fun assertJsonEquals(expected: Any?, actual: Any?) {
        when {
            expected == null || expected === JSONObject.NULL ->
                assertTrue("Expected null/JSONObject.NULL but got $actual", actual == null || actual === JSONObject.NULL)
            expected is JSONObject -> {
                assertTrue("Expected JSONObject but got $actual", actual is JSONObject)
                val a = actual as JSONObject
                val expectedKeys = expected.keys().asSequence().toSet()
                val actualKeys = a.keys().asSequence().toSet()
                assertEquals("Key sets differ", expectedKeys, actualKeys)
                for (k in expectedKeys) {
                    assertJsonEquals(expected.get(k), a.get(k))
                }
            }
            expected is JSONArray -> {
                assertTrue("Expected JSONArray but got $actual", actual is JSONArray)
                val a = actual as JSONArray
                assertEquals("Array lengths differ", expected.length(), a.length())
                for (i in 0 until expected.length()) {
                    assertJsonEquals(expected.get(i), a.get(i))
                }
            }
            else -> assertEquals(expected, actual)
        }
    }

    @Test
    fun truncateUtf8_asciiBoundariesAndNonPositive() {
        assertEquals("", DiscordPayload.truncateUtf8("abc", 0))
        assertEquals("", DiscordPayload.truncateUtf8("abc", -5))
        assertEquals("", DiscordPayload.truncateUtf8("", 128))

        val s128 = "a".repeat(128)
        assertEquals(s128, DiscordPayload.truncateUtf8(s128, 128))

        val s129 = "a".repeat(129)
        val truncated = DiscordPayload.truncateUtf8(s129, 128)
        assertEquals(128, truncated.length)
        assertEquals(s128, truncated)
    }

    @Test
    fun truncateUtf8_multiByteCharactersNeverSplit() {
        // 2-byte UTF-8 ('é' = C3 A9) straddling 32 and 128 boundaries with 1-byte prefix
        val twoByte32 = "a" + "é".repeat(16) // 1 + 32 = 33 bytes
        val res2b32 = DiscordPayload.truncateUtf8(twoByte32, 32)
        assertValidUnicodeAndByteLimit(res2b32, 32)
        assertEquals("a" + "é".repeat(15), res2b32) // 31 bytes

        val twoByte128 = "a" + "é".repeat(64) // 129 bytes
        val res2b128 = DiscordPayload.truncateUtf8(twoByte128, 128)
        assertValidUnicodeAndByteLimit(res2b128, 128)
        assertEquals("a" + "é".repeat(63), res2b128) // 127 bytes

        // 3-byte UTF-8 (CJK '音' = E9 9F B3) straddling 32 and 128 boundaries
        val cjk32 = "音".repeat(11) // 33 bytes
        val resCjk32 = DiscordPayload.truncateUtf8(cjk32, 32)
        assertValidUnicodeAndByteLimit(resCjk32, 32)
        assertEquals("音".repeat(10), resCjk32) // 30 bytes

        val cjk128 = "音".repeat(43) // 129 bytes
        val resCjk128 = DiscordPayload.truncateUtf8(cjk128, 128)
        assertValidUnicodeAndByteLimit(resCjk128, 128)
        assertEquals("音".repeat(42), resCjk128) // 126 bytes

        // 4-byte emoji ('🎧' = F0 9F 8E A7) straddling 32 and 128 boundaries
        val emoji32 = "a" + "🎧".repeat(8) // 33 bytes
        val resEmoji32 = DiscordPayload.truncateUtf8(emoji32, 32)
        assertValidUnicodeAndByteLimit(resEmoji32, 32)
        assertEquals("a" + "🎧".repeat(7), resEmoji32) // 29 bytes

        val emojiExact32 = "🎧".repeat(8) // 32 bytes exact
        assertEquals(emojiExact32, DiscordPayload.truncateUtf8(emojiExact32, 32))

        val emoji128 = "ab" + "🎧".repeat(32) // 130 bytes
        val resEmoji128 = DiscordPayload.truncateUtf8(emoji128, 128)
        assertValidUnicodeAndByteLimit(resEmoji128, 128)
        assertEquals("ab" + "🎧".repeat(31), resEmoji128) // 126 bytes
    }

    @Test
    fun validWebUrl_acceptsValidAndRejectsUnsafe() {
        assertEquals("https://example.com", DiscordPayload.validWebUrl("  https://example.com  "))
        assertEquals("http://example.com/path?a=1&b=2#frag", DiscordPayload.validWebUrl("http://example.com/path?a=1&b=2#frag"))
        assertEquals("https://youtube.com/@handle/videos?si=abc", DiscordPayload.validWebUrl("https://youtube.com/@handle/videos?si=abc"))

        assertNull(DiscordPayload.validWebUrl(null))
        assertNull(DiscordPayload.validWebUrl("   "))
        assertNull(DiscordPayload.validWebUrl("javascript:alert(1)"))
        assertNull(DiscordPayload.validWebUrl("spotify:track:123"))
        assertNull(DiscordPayload.validWebUrl("content://media/external/audio/1"))
        assertNull(DiscordPayload.validWebUrl("ftp://example.com/file"))
        assertNull(DiscordPayload.validWebUrl("https://user:pass@example.com"))
        assertNull(DiscordPayload.validWebUrl("https://user@example.com"))
        assertNull(DiscordPayload.validWebUrl("https://example.com\\evil"))
        assertNull(DiscordPayload.validWebUrl("https://example.com/has space"))
        assertNull(DiscordPayload.validWebUrl("https://example.com/\nnewline"))
        assertNull(DiscordPayload.validWebUrl("https://example.com/\u0007bell"))
        assertNull(DiscordPayload.validWebUrl("https:///no-host"))
        assertNull(DiscordPayload.validWebUrl("https://"))

        val maxUrl = "https://example.com/" + "a".repeat(DiscordPayload.MAX_ACTIVITY_URL_LEN - 20)
        assertEquals(DiscordPayload.MAX_ACTIVITY_URL_LEN, maxUrl.length)
        assertEquals(maxUrl, DiscordPayload.validWebUrl(maxUrl))
        assertNull(DiscordPayload.validWebUrl(maxUrl + "x"))
    }

    @Test
    fun validateButtons_trimsTruncatesSkipsInvalidAndCapsAtTwo() {
        val result = DiscordPayload.validateButtons(
            listOf(
                "   " to "https://example.com/blank-label",
                "Bad URL" to "spotify:track:123",
                "  " + "🎧".repeat(9) + "  " to "https://example.com/one",
                "Second" to "https://example.com/two",
                "Third" to "https://example.com/three"
            )
        )
        assertEquals(2, result.size)
        assertEquals("🎧".repeat(8), result[0].first)
        assertEquals("https://example.com/one", result[0].second)
        assertEquals("Second", result[1].first)
        assertEquals("https://example.com/two", result[1].second)
    }

    @Test
    fun buildActivityJson_emitsStringButtonsAndMetadataAndValidatesFields() {
        val appId = "123456789012345678"
        val act = DiscordPayload.buildActivityJson(
            name = "🎧".repeat(40),
            type = 2,
            applicationId = appId,
            details = "Track title",
            state = "Artist",
            startMs = 1000L,
            endMs = 5000L,
            largeImage = "mp:external/cover",
            largeText = "Album",
            smallImage = null,
            smallText = "Should be omitted without small image",
            buttons = listOf(
                "Skip" to "not-a-url",
                "Listen" to "https://open.spotify.com/track/1",
                "Watch" to "https://youtube.com/watch?v=1",
                "Extra" to "https://example.com/extra"
            ),
            createdAtMs = 42L
        )
        assertValidUnicodeAndByteLimit(act.getString("name"), DiscordPayload.MAX_ACTIVITY_TEXT_BYTES)
        assertEquals(2, act.getInt("type"))
        assertEquals(appId, act.getString("application_id"))
        assertEquals(42L, act.getLong("created_at"))
        assertEquals("Track title", act.getString("details"))
        assertEquals("Artist", act.getString("state"))
        assertEquals(1000L, act.getJSONObject("timestamps").getLong("start"))
        assertEquals(5000L, act.getJSONObject("timestamps").getLong("end"))

        val assets = act.getJSONObject("assets")
        assertEquals("mp:external/cover", assets.getString("large_image"))
        assertEquals("Album", assets.getString("large_text"))
        assertFalse(assets.has("small_image"))
        assertFalse(assets.has("small_text"))

        val buttons = act.getJSONArray("buttons")
        val urls = act.getJSONObject("metadata").getJSONArray("button_urls")
        assertEquals(2, buttons.length())
        assertEquals(2, urls.length())
        assertEquals("Listen", buttons.getString(0))
        assertEquals("https://open.spotify.com/track/1", urls.getString(0))
        assertEquals("Watch", buttons.getString(1))
        assertEquals("https://youtube.com/watch?v=1", urls.getString(1))

        // Invalid appId, text without image, and asset key > 313 chars must be omitted
        val stripped = DiscordPayload.buildActivityJson(
            name = " ",
            type = 0,
            applicationId = "not-a-snowflake",
            largeImage = "x".repeat(DiscordPayload.MAX_ASSET_KEY_LEN + 1),
            largeText = "Orphan large text",
            smallImage = "y".repeat(DiscordPayload.MAX_ASSET_KEY_LEN + 1),
            smallText = "Orphan small text",
            createdAtMs = 99L
        )
        assertEquals("Activity", stripped.getString("name"))
        assertFalse(stripped.has("application_id"))
        assertFalse(stripped.has("assets"))
    }

    @Test
    fun normalizeActivity_convertsLegacyButtonsAndHandlesJsonNull() {
        val legacy = JSONObject()
            .put("name", "Legacy")
            .put("type", 0)
            .put("application_id", JSONObject.NULL)
            .put("details", JSONObject.NULL)
            .put("state", "null") // literal string kept if not JSONObject.NULL? Wait: only JSONObject.NULL is null
            .put("timestamps", JSONObject().put("start", JSONObject.NULL).put("end", 2000L))
            .put("assets", JSONObject().put("large_image", JSONObject.NULL).put("large_text", "ignored"))
            .put(
                "buttons",
                JSONArray()
                    .put(JSONObject().put("label", "Open").put("url", "https://example.com/a"))
                    .put(JSONObject().put("label", "Bad").put("url", "ftp://bad"))
                    .put(JSONObject().put("label", "Docs").put("url", "https://example.com/docs"))
            )

        val norm = DiscordPayload.normalizeActivity(legacy, defaultAppId = "123456789012345678", nowMs = 500L)
        assertEquals("123456789012345678", norm.getString("application_id"))
        assertFalse(norm.has("details"))
        assertFalse(norm.has("assets"))
        assertFalse(norm.getJSONObject("timestamps").has("start"))
        assertEquals(2000L, norm.getJSONObject("timestamps").getLong("end"))
        assertEquals(500L, norm.getLong("created_at"))
        val buttons = norm.getJSONArray("buttons")
        val urls = norm.getJSONObject("metadata").getJSONArray("button_urls")
        assertEquals(2, buttons.length())
        assertEquals("Open", buttons.getString(0))
        assertEquals("https://example.com/a", urls.getString(0))
        assertEquals("Docs", buttons.getString(1))
        assertEquals("https://example.com/docs", urls.getString(1))

        // Verify string-array buttons + metadata.button_urls preserve alignment when skipping invalid entry
        val modern = JSONObject()
            .put("name", JSONObject.NULL)
            .put("details", JSONObject.NULL)
            .put("buttons", JSONArray().put("Bad").put("Good"))
            .put(
                "metadata",
                JSONObject().put(
                    "button_urls",
                    JSONArray().put("javascript:void(0)").put("https://example.com/ok")
                )
            )
        val normModern = DiscordPayload.normalizeActivity(modern, defaultAppId = "", nowMs = 777L)
        assertEquals("Activity", normModern.getString("name"))
        assertFalse(normModern.has("details"))
        assertFalse(normModern.has("application_id"))
        assertEquals(1, normModern.getJSONArray("buttons").length())
        assertEquals("Good", normModern.getJSONArray("buttons").getString(0))
        assertEquals("https://example.com/ok", normModern.getJSONObject("metadata").getJSONArray("button_urls").getString(0))
    }

    @Test
    fun gatewayFrames_singleBearerPrefixIntentsZeroAndHeartbeatNull() {
        val id1 = JSONObject(DiscordPayload.buildIdentifyFrame("  abc123  "))
        assertEquals(2, id1.getInt("op"))
        assertEquals("Bearer abc123", id1.getJSONObject("d").getString("token"))
        assertEquals(0, id1.getJSONObject("d").getInt("intents"))
        assertFalse(id1.getJSONObject("d").getBoolean("compress"))

        val id2 = JSONObject(DiscordPayload.buildIdentifyFrame("  Bearer abc123  "))
        assertEquals("Bearer abc123", id2.getJSONObject("d").getString("token"))

        val id3 = JSONObject(DiscordPayload.buildIdentifyFrame("bearer xyz"))
        assertEquals("bearer xyz", id3.getJSONObject("d").getString("token"))

        val resume = JSONObject(DiscordPayload.buildResumeFrame("  Bearer tok  ", "sess-1", 42))
        assertEquals(6, resume.getInt("op"))
        assertEquals("Bearer tok", resume.getJSONObject("d").getString("token"))
        assertEquals("sess-1", resume.getJSONObject("d").getString("session_id"))
        assertEquals(42, resume.getJSONObject("d").getInt("seq"))

        val resumeRaw = JSONObject(DiscordPayload.buildResumeFrame("tok2", "sess-2", 7))
        assertEquals("Bearer tok2", resumeRaw.getJSONObject("d").getString("token"))

        val hbZero = JSONObject(DiscordPayload.buildHeartbeatFrame(0))
        assertEquals(1, hbZero.getInt("op"))
        assertTrue(hbZero.isNull("d"))

        val hbPositive = JSONObject(DiscordPayload.buildHeartbeatFrame(15))
        assertEquals(1, hbPositive.getInt("op"))
        assertEquals(15, hbPositive.getInt("d"))
    }

    @Test
    fun decideReconnect_handlesAllCloseCodes() {
        assertEquals(
            ReconnectAction.Resume("sid-1", 9),
            DiscordPayload.decideReconnect(4000, hadSession = true, seq = 9, sessionId = "sid-1")
        )
        assertEquals(
            ReconnectAction.ReIdentify,
            DiscordPayload.decideReconnect(4000, hadSession = false, seq = 9, sessionId = "sid-1")
        )
        assertEquals(
            ReconnectAction.ReIdentify,
            DiscordPayload.decideReconnect(4000, hadSession = true, seq = 0, sessionId = "sid-1")
        )
        assertEquals(
            ReconnectAction.ReIdentify,
            DiscordPayload.decideReconnect(4000, hadSession = true, seq = 5, sessionId = null)
        )
        assertEquals(
            ReconnectAction.ReIdentify,
            DiscordPayload.decideReconnect(4000, hadSession = true, seq = 5, sessionId = "")
        )

        assertEquals(
            ReconnectAction.RefreshAndReIdentify,
            DiscordPayload.decideReconnect(4004, hadSession = true, seq = 5, sessionId = "sid-1")
        )

        for (code in listOf(4001, 4002, 4010, 4011, 4012, 4013, 4014)) {
            assertEquals(
                "Expected SurfaceFatal for $code",
                ReconnectAction.SurfaceFatal(code),
                DiscordPayload.decideReconnect(code, hadSession = true, seq = 5, sessionId = "sid-1")
            )
        }

        for (code in listOf(4003, 4005, 4007, 4008, 4009, 1000, 1001, 1006)) {
            assertEquals(
                "Expected ReIdentify for $code",
                ReconnectAction.ReIdentify,
                DiscordPayload.decideReconnect(code, hadSession = true, seq = 5, sessionId = "sid-1")
            )
        }
    }

    @Test
    fun reconnectBackoff_exponentialCapRateLimitedAndReset() {
        val backoff = ReconnectBackoff()
        assertEquals(1_000L, backoff.nextDelayMs())
        assertEquals(2_000L, backoff.nextDelayMs())
        assertEquals(4_000L, backoff.nextDelayMs())
        assertEquals(8_000L, backoff.nextDelayMs())
        assertEquals(16_000L, backoff.nextDelayMs())
        assertEquals(32_000L, backoff.nextDelayMs())
        assertEquals(64_000L, backoff.nextDelayMs())
        assertEquals(128_000L, backoff.nextDelayMs())
        assertEquals(128_000L, backoff.nextDelayMs())

        backoff.reset()
        assertEquals(60_000L, backoff.nextDelayMs(rateLimited = true))
        assertEquals(60_000L, backoff.nextDelayMs(rateLimited = true))
        backoff.reset()
        assertEquals(1_000L, backoff.nextDelayMs())
    }

    @Test
    fun validateResumeGatewayUrl_allowsDiscordHostsAndRejectsSpoofed() {
        assertEquals(
            "wss://gateway.discord.gg/?v=10&encoding=json",
            DiscordPayload.validateResumeGatewayUrl("wss://gateway.discord.gg")
        )
        assertEquals(
            "wss://gateway-us-east1-b.discord.gg/?v=10&encoding=json",
            DiscordPayload.validateResumeGatewayUrl("wss://gateway-us-east1-b.discord.gg:443/?v=9&encoding=etf")
        )
        assertEquals(
            DiscordPayload.DEFAULT_GATEWAY_URL,
            DiscordPayload.validateResumeGatewayUrl("ws://gateway.discord.gg/?v=10&encoding=json")
        )
        assertEquals(
            DiscordPayload.DEFAULT_GATEWAY_URL,
            DiscordPayload.validateResumeGatewayUrl("wss://gateway.discord.gg.evil.com/")
        )
        assertEquals(
            DiscordPayload.DEFAULT_GATEWAY_URL,
            DiscordPayload.validateResumeGatewayUrl("wss://evil.com/gateway.discord.gg")
        )
        assertEquals(
            DiscordPayload.DEFAULT_GATEWAY_URL,
            DiscordPayload.validateResumeGatewayUrl("https://gateway.discord.gg/")
        )
        assertEquals(
            DiscordPayload.DEFAULT_GATEWAY_URL,
            DiscordPayload.validateResumeGatewayUrl(null)
        )
    }

    @Test
    fun parseRetryAfterMs_priorityCeilingInvalidClampAndDefault() {
        assertEquals(2_100L, DiscordPayload.parseRetryAfterMs("2.1", """{"retry_after": 99}"""))
        assertEquals(2_101L, DiscordPayload.parseRetryAfterMs("2.1001", ""))
        assertEquals(4_200L, DiscordPayload.parseRetryAfterMs(null, """{"retry_after": 4.2}"""))
        assertEquals(4_200L, DiscordPayload.parseRetryAfterMs("NaN", """{"retry_after": 4.2}"""))
        assertEquals(4_200L, DiscordPayload.parseRetryAfterMs("Infinity", """{"retry_after": 4.2}"""))
        assertEquals(4_200L, DiscordPayload.parseRetryAfterMs("-2", """{"retry_after": 4.2}"""))
        assertEquals(4_200L, DiscordPayload.parseRetryAfterMs("0", """{"retry_after": 4.2}"""))
        assertEquals(1_000L, DiscordPayload.parseRetryAfterMs("0.1", ""))
        assertEquals(600_000L, DiscordPayload.parseRetryAfterMs("9999", ""))
        assertEquals(60_000L, DiscordPayload.parseRetryAfterMs(null, ""))
        assertEquals(60_000L, DiscordPayload.parseRetryAfterMs("bad", "{not-json"))
        assertEquals(60_000L, DiscordPayload.parseRetryAfterMs(null, """{"retry_after": -1}"""))
        assertEquals(60_000L, DiscordPayload.parseRetryAfterMs(null, """{"retry_after": 0}"""))
    }

    @Test
    fun activityFingerprint_ignoresCreatedAtDetectsChangesAndHandlesEmpty() {
        val emptyFp = DiscordPayload.activityFingerprint(JSONArray())
        assertEquals(0, JSONArray(emptyFp).length())

        val a1 = JSONArray().put(
            DiscordPayload.buildActivityJson("Music", 2, "123456789012345678", details = "Song", state = "Artist", createdAtMs = 100L)
        )
        val a2 = JSONArray().put(
            DiscordPayload.buildActivityJson("Music", 2, "123456789012345678", details = "Song", state = "Artist", createdAtMs = 999_999L)
        )
        val a3 = JSONArray().put(
            DiscordPayload.buildActivityJson("Music", 2, "123456789012345678", details = "Song 2", state = "Artist", createdAtMs = 100L)
        )

        val parsed1 = JSONArray(DiscordPayload.activityFingerprint(a1))
        val parsed2 = JSONArray(DiscordPayload.activityFingerprint(a2))
        val parsed3 = JSONArray(DiscordPayload.activityFingerprint(a3))

        assertNotNull(parsed1.getJSONObject(0))
        assertFalse(parsed1.getJSONObject(0).has("created_at"))
        assertJsonEquals(parsed1, parsed2)
        assertNotEquals(parsed1.getJSONObject(0).getString("details"), parsed3.getJSONObject(0).getString("details"))
    }
}
