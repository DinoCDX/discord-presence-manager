package com.dpm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplatesTest {

    @Test
    fun render_substitutesPlaceholdersAndMetrolistAliases() {
        assertEquals(
            "One More Time — Daft Punk (Discovery) on Spotify",
            Templates.render(
                "  {title} — {artist} ({album}) on {app}  ",
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery",
                app = "Spotify"
            )
        )
        assertEquals(
            "One More Time | Daft Punk | Discovery | Metrolist",
            Templates.render(
                "{song.name} | {artist.name} | {album.name} | {app.name}",
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery",
                app = "Metrolist"
            )
        )
        assertEquals(
            "One More Time | One More Time | Daft Punk | Discovery",
            Templates.render(
                "{song_name} | {song} | {artist_name} | {album_name}",
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery"
            )
        )
        assertEquals(
            "by  {unknown}",
            Templates.render("  by {artist} {unknown}  ", title = null, artist = null, album = null, app = null)
        )
    }

    @Test
    fun render_noSequentialPlaceholderInjection() {
        val result = Templates.render(
            "{title}",
            title = "{artist} remix",
            artist = "Daft Punk",
            album = "{app}",
            app = "Spotify"
        )
        assertEquals("{artist} remix", result)
    }

    @Test
    fun mediaButtonFor_knownServiceLabelsAndSearchUrls() {
        val spotify = Templates.mediaButtonFor(
            pkg = "com.spotify.music",
            appLabel = "Spotify",
            isVideo = false,
            directLink = null,
            title = "Around the World",
            artist = "Daft Punk",
            allowFallbackSearch = true
        )
        assertNotNull(spotify)
        assertEquals("Listen on Spotify", spotify!!.first)
        assertEquals("https://open.spotify.com/search/Daft%20Punk%20Around%20the%20World", spotify.second)
        assertFalse(spotify.second.contains("+"))

        val ytm = Templates.mediaButtonFor(
            pkg = "com.google.android.apps.youtube.music",
            appLabel = "YouTube Music",
            isVideo = false,
            directLink = null,
            title = "Track",
            artist = "Artist",
            allowFallbackSearch = true
        )
        assertEquals("Listen on YT Music", ytm!!.first)
        assertEquals("https://music.youtube.com/search?q=Artist%20Track", ytm.second)

        val yt = Templates.mediaButtonFor(
            pkg = "com.google.android.youtube",
            appLabel = "YouTube",
            isVideo = true,
            directLink = null,
            title = "Video",
            artist = "Channel",
            allowFallbackSearch = true
        )
        assertEquals("Watch on YouTube", yt!!.first)
        assertEquals("https://www.youtube.com/results?search_query=Channel%20Video", yt.second)

        val metrolist = Templates.mediaButtonFor(
            pkg = "com.metrolist.music",
            appLabel = "Metrolist",
            isVideo = false,
            directLink = null,
            title = "Track",
            artist = "Artist",
            allowFallbackSearch = true
        )
        assertEquals("Listen on Metrolist", metrolist!!.first)
        assertEquals("https://music.youtube.com/search?q=Artist%20Track", metrolist.second)

        val soundcloud = Templates.mediaButtonFor(
            pkg = "com.soundcloud.android",
            appLabel = "SoundCloud",
            isVideo = false,
            directLink = null,
            title = "Track",
            artist = "Artist",
            allowFallbackSearch = true
        )
        assertEquals("Listen on SoundCloud", soundcloud!!.first)
        assertEquals("https://soundcloud.com/search?q=Artist%20Track", soundcloud.second)
    }

    @Test
    fun mediaButtonFor_directLinkOverridesFallbackAndNonWebLinksIgnored() {
        val direct = Templates.mediaButtonFor(
            pkg = "com.netflix.mediaclient",
            appLabel = "Netflix",
            isVideo = true,
            directLink = "https://www.netflix.com/title/12345",
            title = "Show",
            artist = null,
            allowFallbackSearch = false
        )
        assertEquals("Watch on Netflix" to "https://www.netflix.com/title/12345", direct)

        val ignoredContent = Templates.mediaButtonFor(
            pkg = "com.spotify.music",
            appLabel = "Spotify",
            isVideo = false,
            directLink = "content://media/external/audio/42",
            title = "Song",
            artist = "Artist",
            allowFallbackSearch = false
        )
        assertNull(ignoredContent)

        val ignoredScheme = Templates.mediaButtonFor(
            pkg = "com.spotify.music",
            appLabel = "Spotify",
            isVideo = false,
            directLink = "spotify:track:12345",
            title = "Song",
            artist = "Artist",
            allowFallbackSearch = false
        )
        assertNull(ignoredScheme)

        // With fallback enabled, non-web direct link falls back to search URL
        val fallbackUsed = Templates.mediaButtonFor(
            pkg = "com.spotify.music",
            appLabel = "Spotify",
            isVideo = false,
            directLink = "spotify:track:12345",
            title = "Song",
            artist = "Artist",
            allowFallbackSearch = true
        )
        assertEquals("https://open.spotify.com/search/Artist%20Song", fallbackUsed?.second)
    }

    @Test
    fun mediaButtonFor_nullSearchPrefixEmptyQueryLongUrlAndLabelTruncation() {
        for (pkg in listOf("com.netflix.mediaclient", "com.disney.disneyplus", "org.videolan.vlc")) {
            assertNull(
                "Expected null for $pkg when directLink is null",
                Templates.mediaButtonFor(pkg, "App", true, null, "Title", "Artist", allowFallbackSearch = true)
            )
        }

        assertNull(
            Templates.mediaButtonFor("com.spotify.music", "Spotify", false, null, "  ", "", allowFallbackSearch = true)
        )

        assertNull(
            Templates.mediaButtonFor(
                "com.spotify.music",
                "Spotify",
                false,
                null,
                "a".repeat(600),
                "Artist",
                allowFallbackSearch = true
            )
        )

        val longLabel = Templates.mediaButtonFor(
            pkg = null,
            appLabel = "🎧".repeat(12),
            isVideo = false,
            directLink = "https://example.com/listen",
            title = "Song",
            artist = "Artist",
            allowFallbackSearch = false
        )
        assertNotNull(longLabel)
        assertTrue(longLabel!!.first.toByteArray(Charsets.UTF_8).size <= DiscordPayload.MAX_BUTTON_LABEL_BYTES)
        assertFalse(longLabel.first.contains('\uFFFD'))
    }
}
