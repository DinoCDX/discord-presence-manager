package com.dpm.app

import java.net.URLEncoder

object Templates {
    val PLACEHOLDERS = listOf("{title}", "{artist}", "{album}", "{app}")

    private val tokenRegex = Regex("""\{([a-z._]+)\}""")

    fun render(
        template: String,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        app: String? = null
    ): String {
        val t = title.orEmpty()
        val a = artist.orEmpty()
        val al = album.orEmpty()
        val ap = app.orEmpty()
        val values = mapOf(
            "title" to t,
            "song.name" to t,
            "song_name" to t,
            "song" to t,
            "artist" to a,
            "artist.name" to a,
            "artist_name" to a,
            "album" to al,
            "album.name" to al,
            "album_name" to al,
            "app" to ap,
            "app.name" to ap
        )
        return tokenRegex.replace(template) { m ->
            values[m.groupValues[1]] ?: m.value
        }.trim()
    }

    private class ServiceInfo(val verb: String, val label: String, val searchPrefix: String?)

    private val knownServices = mapOf(
        "com.spotify.music" to ServiceInfo("Listen on", "Spotify", "https://open.spotify.com/search/"),
        "com.google.android.apps.youtube.music" to ServiceInfo("Listen on", "YT Music", "https://music.youtube.com/search?q="),
        "com.metrolist.music" to ServiceInfo("Listen on", "Metrolist", "https://music.youtube.com/search?q="),
        "com.metrolist.music.kmp" to ServiceInfo("Listen on", "Metrolist", "https://music.youtube.com/search?q="),
        "com.apple.android.music" to ServiceInfo("Listen on", "Apple Music", "https://music.apple.com/search?term="),
        "com.soundcloud.android" to ServiceInfo("Listen on", "SoundCloud", "https://soundcloud.com/search?q="),
        "deezer.android.app" to ServiceInfo("Listen on", "Deezer", "https://www.deezer.com/search/"),
        "com.aspiro.tidal" to ServiceInfo("Listen on", "Tidal", "https://listen.tidal.com/search?q="),
        "com.pandora.android" to ServiceInfo("Listen on", "Pandora", null),
        "com.amazon.mp3" to ServiceInfo("Listen on", "Amazon Music", null),
        "com.audiomack" to ServiceInfo("Listen on", "Audiomack", "https://audiomack.com/search?q="),
        "com.google.android.youtube" to ServiceInfo("Watch on", "YouTube", "https://www.youtube.com/results?search_query="),
        "com.google.android.apps.youtube.kids" to ServiceInfo("Watch on", "YouTube Kids", "https://www.youtube.com/results?search_query="),
        "tv.twitch.android.app" to ServiceInfo("Watch on", "Twitch", "https://www.twitch.tv/search?term="),
        "com.netflix.mediaclient" to ServiceInfo("Watch on", "Netflix", null),
        "com.disney.disneyplus" to ServiceInfo("Watch on", "Disney+", null),
        "com.amazon.avod.thirdpartyclient" to ServiceInfo("Watch on", "Prime Video", null),
        "com.hulu.plus" to ServiceInfo("Watch on", "Hulu", null),
        "com.crunchyroll.crunchyroid" to ServiceInfo("Watch on", "Crunchyroll", null),
        "com.plexapp.android" to ServiceInfo("Watch on", "Plex", null),
        "org.videolan.vlc" to ServiceInfo("Watch on", "VLC", null)
    )

    fun mediaButtonFor(
        pkg: String?,
        appLabel: String,
        isVideo: Boolean,
        directLink: String?,
        title: String?,
        artist: String?,
        allowFallbackSearch: Boolean
    ): Pair<String, String>? {
        val svc = pkg?.let { knownServices[it] }
        val rawLabel = if (svc != null) {
            "${svc.verb} ${svc.label}"
        } else {
            val cleanApp = appLabel.trim().ifEmpty { if (isVideo) "video" else "music" }
            (if (isVideo) "Watch on " else "Listen on ") + cleanApp
        }
        val label = DiscordPayload.truncateUtf8(rawLabel, DiscordPayload.MAX_BUTTON_LABEL_BYTES)

        val validDirect = DiscordPayload.validWebUrl(directLink)
        if (validDirect != null) return label to validDirect

        if (!allowFallbackSearch) return null
        val q = listOfNotNull(artist?.trim(), title?.trim()).filter { it.isNotEmpty() }.joinToString(" ").trim()
        if (q.isEmpty()) return null
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val prefix = svc?.searchPrefix ?: if (svc != null) return null else {
            if (isVideo) "https://www.youtube.com/results?search_query=" else "https://music.youtube.com/search?q="
        }
        val searchUrl = DiscordPayload.validWebUrl(prefix + encoded) ?: return null
        return label to searchUrl
    }
}
