package com.dpm.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlin.math.ceil

sealed class ReconnectAction {
    data class Resume(val sessionId: String, val seq: Int) : ReconnectAction()
    data object ReIdentify : ReconnectAction()
    data object RefreshAndReIdentify : ReconnectAction()
    data class SurfaceFatal(val code: Int) : ReconnectAction()
}

class ReconnectBackoff(private val maxAttempt: Int = 8) {
    private var attempt = 0

    @Synchronized
    fun nextDelayMs(rateLimited: Boolean = false): Long {
        attempt = (attempt + 1).coerceAtMost(maxAttempt)
        val backoffMs = 1_000L * (1L shl (attempt - 1))
        return if (rateLimited) maxOf(60_000L, backoffMs) else minOf(backoffMs, 128_000L)
    }

    @Synchronized
    fun reset() {
        attempt = 0
    }
}

object DiscordPayload {
    const val GATEWAY_QUERY = "v=10&encoding=json"
    const val DEFAULT_GATEWAY_URL = "wss://gateway.discord.gg/?$GATEWAY_QUERY"

    const val MAX_ACTIVITY_TEXT_BYTES = 128
    const val MAX_BUTTON_LABEL_BYTES = 32
    const val MAX_ACTIVITY_URL_LEN = 512
    const val MAX_ASSET_KEY_LEN = 313
    const val MAX_BUTTONS = 2

    private val resumeHostRegex = Regex("""wss://(gateway(?:-[a-z0-9-]+)?\.discord\.gg)(?::443)?/?(?:\?.*)?""")
    private val snowflakeRegex = Regex("""\d{17,20}""")

    fun validAppId(s: String): Boolean = snowflakeRegex.matches(s)

    fun truncateUtf8(input: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = input.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return input
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    fun validWebUrl(url: String?, maxLen: Int = MAX_ACTIVITY_URL_LEN): String? {
        if (url.isNullOrBlank()) return null
        val t = url.trim()
        if (t.length > maxLen) return null
        if (!t.startsWith("https://", ignoreCase = true) && !t.startsWith("http://", ignoreCase = true)) return null
        if (t.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val authority = t.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null
        val uri = try { URI(t) } catch (_: Exception) { return null }
        val host = uri.host ?: return null
        return if (host.isNotBlank() && uri.userInfo == null) t else null
    }

    fun validateButtons(buttons: List<Pair<String, String>>): List<Pair<String, String>> =
        buttons.mapNotNull { (label, url) ->
            val cleanUrl = validWebUrl(url) ?: return@mapNotNull null
            val cleanLabel = truncateUtf8(label.trim(), MAX_BUTTON_LABEL_BYTES)
            if (cleanLabel.isBlank()) null else cleanLabel to cleanUrl
        }.take(MAX_BUTTONS)

    /**
     * Builds a Discord Gateway v10 activity payload matching Metrolist's format:
     * `buttons` holds label strings and `metadata.button_urls` holds the corresponding URLs.
     */
    fun buildActivityJson(
        name: String,
        type: Int,
        applicationId: String?,
        details: String? = null,
        state: String? = null,
        startMs: Long? = null,
        endMs: Long? = null,
        largeImage: String? = null,
        largeText: String? = null,
        smallImage: String? = null,
        smallText: String? = null,
        buttons: List<Pair<String, String>> = emptyList(),
        createdAtMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val o = JSONObject()
        o.put("name", truncateUtf8(name.ifBlank { "Activity" }, MAX_ACTIVITY_TEXT_BYTES))
        o.put("type", type)
        if (!applicationId.isNullOrBlank() && validAppId(applicationId)) {
            o.put("application_id", applicationId)
        }
        o.put("created_at", createdAtMs)
        details?.trim()?.takeIf { it.isNotEmpty() }?.let {
            o.put("details", truncateUtf8(it, MAX_ACTIVITY_TEXT_BYTES))
        }
        state?.trim()?.takeIf { it.isNotEmpty() }?.let {
            o.put("state", truncateUtf8(it, MAX_ACTIVITY_TEXT_BYTES))
        }
        if (startMs != null || endMs != null) {
            val ts = JSONObject()
            startMs?.let { ts.put("start", it) }
            endMs?.let { ts.put("end", it) }
            o.put("timestamps", ts)
        }
        val li = largeImage?.takeIf { it.isNotBlank() && it.length <= MAX_ASSET_KEY_LEN }
        val si = smallImage?.takeIf { it.isNotBlank() && it.length <= MAX_ASSET_KEY_LEN }
        if (li != null || si != null) {
            val assets = JSONObject()
            li?.let { assets.put("large_image", it) }
            if (li != null) {
                largeText?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    assets.put("large_text", truncateUtf8(it, MAX_ACTIVITY_TEXT_BYTES))
                }
            }
            si?.let { assets.put("small_image", it) }
            if (si != null) {
                smallText?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    assets.put("small_text", truncateUtf8(it, MAX_ACTIVITY_TEXT_BYTES))
                }
            }
            o.put("assets", assets)
        }
        val validBtns = validateButtons(buttons)
        if (validBtns.isNotEmpty()) {
            o.put("buttons", JSONArray(validBtns.map { it.first }))
            o.put("metadata", JSONObject().put("button_urls", JSONArray(validBtns.map { it.second })))
        }
        return o
    }

    private fun optNonNullString(obj: JSONObject, key: String): String? =
        if (!obj.has(key) || obj.isNull(key)) null else obj.optString(key).takeIf { it.isNotBlank() }

    /**
     * Normalizes an activity JSON produced either locally or in older formats into the Gateway v10 format
     * (converts object buttons `{label, url}` to `buttons` + `metadata.button_urls`, applies byte limits).
     */
    fun normalizeActivity(raw: JSONObject, defaultAppId: String, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val name = optNonNullString(raw, "name") ?: "Activity"
        val type = raw.optInt("type", 0)
        val appId = optNonNullString(raw, "application_id") ?: defaultAppId.ifBlank { null }
        val details = optNonNullString(raw, "details")
        val state = optNonNullString(raw, "state")
        val ts = raw.optJSONObject("timestamps")
        val startMs = if (ts != null && ts.has("start") && !ts.isNull("start")) ts.optLong("start") else null
        val endMs = if (ts != null && ts.has("end") && !ts.isNull("end")) ts.optLong("end") else null
        val assets = raw.optJSONObject("assets")
        val largeImage = assets?.let { optNonNullString(it, "large_image") }
        val largeText = assets?.let { optNonNullString(it, "large_text") }
        val smallImage = assets?.let { optNonNullString(it, "small_image") }
        val smallText = assets?.let { optNonNullString(it, "small_text") }

        val btns = ArrayList<Pair<String, String>>()
        val btnArr = raw.optJSONArray("buttons")
        val metaUrls = raw.optJSONObject("metadata")?.optJSONArray("button_urls")
        if (btnArr != null) {
            for (i in 0 until btnArr.length()) {
                val item = btnArr.opt(i)
                when (item) {
                    is JSONObject -> {
                        val l = optNonNullString(item, "label").orEmpty()
                        val u = optNonNullString(item, "url").orEmpty()
                        if (l.isNotEmpty() && u.isNotEmpty()) btns.add(l to u)
                    }
                    is String -> {
                        val u = metaUrls?.let { if (i < it.length() && !it.isNull(i)) it.optString(i) else "" }.orEmpty()
                        if (item.isNotEmpty() && u.isNotEmpty()) btns.add(item to u)
                    }
                }
            }
        }
        val createdAt = if (raw.has("created_at") && !raw.isNull("created_at")) raw.optLong("created_at", nowMs) else nowMs
        return buildActivityJson(
            name = name,
            type = type,
            applicationId = appId,
            details = details,
            state = state,
            startMs = startMs,
            endMs = endMs,
            largeImage = largeImage,
            largeText = largeText,
            smallImage = smallImage,
            smallText = smallText,
            buttons = btns,
            createdAtMs = createdAt
        )
    }

    fun buildPresenceFrame(
        activities: JSONArray,
        status: String = "online",
        afk: Boolean = false,
        since: Long = 0L
    ): String = JSONObject()
        .put("op", 3)
        .put(
            "d",
            JSONObject()
                .put("since", since)
                .put("activities", activities)
                .put("status", status)
                .put("afk", afk)
        )
        .toString()

    fun buildIdentifyFrame(token: String): String {
        val trimmed = token.trim()
        val authToken = if (trimmed.startsWith("Bearer ", ignoreCase = true)) trimmed else "Bearer $trimmed"
        return JSONObject()
            .put("op", 2)
            .put(
                "d",
                JSONObject()
                    .put("token", authToken)
                    .put("intents", 0)
                    .put(
                        "properties",
                        JSONObject()
                            .put("os", "Android")
                            .put("browser", "DPM")
                            .put("device", "DPM")
                    )
                    .put("compress", false)
            )
            .toString()
    }

    fun buildResumeFrame(token: String, sessionId: String, seq: Int): String {
        val trimmed = token.trim()
        val authToken = if (trimmed.startsWith("Bearer ", ignoreCase = true)) trimmed else "Bearer $trimmed"
        return JSONObject()
            .put("op", 6)
            .put(
                "d",
                JSONObject()
                    .put("token", authToken)
                    .put("session_id", sessionId)
                    .put("seq", seq)
            )
            .toString()
    }

    fun buildHeartbeatFrame(seq: Int): String = JSONObject()
        .put("op", 1)
        .put("d", if (seq > 0) seq else JSONObject.NULL)
        .toString()

    fun decideReconnect(closeCode: Int, hadSession: Boolean, seq: Int, sessionId: String?): ReconnectAction =
        when (closeCode) {
            4000 -> if (hadSession && !sessionId.isNullOrEmpty() && seq > 0) {
                ReconnectAction.Resume(sessionId, seq)
            } else {
                ReconnectAction.ReIdentify
            }
            4004 -> ReconnectAction.RefreshAndReIdentify
            4001, 4002, 4010, 4011, 4012, 4013, 4014 -> ReconnectAction.SurfaceFatal(closeCode)
            else -> ReconnectAction.ReIdentify
        }

    fun validateResumeGatewayUrl(resumeUrl: String?): String {
        val host = resumeHostRegex.matchEntire(resumeUrl.orEmpty())?.groupValues?.get(1) ?: return DEFAULT_GATEWAY_URL
        return "wss://$host/?$GATEWAY_QUERY"
    }

    fun parseRetryAfterMs(headerVal: String?, body: String): Long {
        fun seconds(v: Double?) = v?.takeIf { it.isFinite() && it > 0.0 }
        val delaySec = seconds(headerVal?.toDoubleOrNull()) ?: seconds(
            try {
                if (body.isNotEmpty()) JSONObject(body).optDouble("retry_after", Double.NaN) else Double.NaN
            } catch (_: Exception) {
                Double.NaN
            }
        ) ?: return 60_000L
        return ceil(delaySec * 1_000.0).toLong().coerceIn(1_000L, 600_000L)
    }

    /**
     * Strips `created_at` so two presence updates representing the same activity aren't re-pushed unnecessarily.
     */
    fun activityFingerprint(activities: JSONArray): String {
        val copy = JSONArray()
        for (i in 0 until activities.length()) {
            val raw = activities.optJSONObject(i) ?: continue
            val obj = JSONObject(raw.toString())
            obj.remove("created_at")
            copy.put(obj)
        }
        return copy.toString()
    }

    fun fatalMessage(code: Int): String = when (code) {
        4001 -> "Discord rejected an opcode (4001)"
        4002 -> "Discord rejected the presence payload (4002)"
        4004 -> "Token rejected by Discord"
        4010, 4011, 4012, 4013, 4014 -> "Discord rejected the gateway setup ($code)"
        else -> "Disconnected by Discord ($code)"
    }
}
