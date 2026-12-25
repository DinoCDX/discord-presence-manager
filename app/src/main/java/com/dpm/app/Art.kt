package com.dpm.app

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object Art {
    class Resolved(val big: String, val small: String?)

    private class Entry(val r: Resolved?, val at: Long)

    const val DEFAULT_IMAGE_URL = "https://raw.githubusercontent.com/DinoCDX/discord-presence-manager/main/docs/assets/icon-512.png"
    private const val RETRY_MS = 120_000L
    private const val SIZE = 512

    private val cache = ConcurrentHashMap<String, Entry>()
    private val lookups = ConcurrentHashMap<String, String>()
    private val externalPaths = ConcurrentHashMap<String, String>()
    private val extLock = Any()
    private const val EXT_KEY = "external_paths"
    private const val EXT_MAX = 400
    private const val EXT_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val EXT_BACKOFF_BASE_MS = 30_000L
    private const val EXT_BACKOFF_MAX_MS = 30L * 60 * 1000
    private class ExtFailure(val attempts: Int, val nextRetryAt: Long)
    private val extFailures = ConcurrentHashMap<String, ExtFailure>()
    @Volatile
    private var extLoaded = false
    @Volatile
    private var extBlockedUntil = 0L
    @Volatile
    private var extRejectedTokenDigest: String? = null
    private val idPattern = Regex("\\d{17,20}")

    fun validId(s: String): Boolean = idPattern.matches(s)

    fun appId(c: Context): String {
        val stored = Store.activeApp(c)?.id.orEmpty()
        if (validId(stored)) return stored
        val built = DiscordOAuth.clientId(c)
        return if (validId(built)) built else ""
    }

    fun coverLookup(title: String, artist: String): String? {
        val t = title.trim()
        val a = artist.trim()
        if (t.isEmpty() || a.isEmpty()) return null
        val key = "$t|$a"
        lookups[key]?.let { return it.ifEmpty { null } }
        val found = try {
            fetchCover(t, a) ?: fetchDeezerCover(t, a)
        } catch (e: Exception) {
            return null
        }
        lookups[key] = found.orEmpty()
        return found
    }

    private fun fetchCover(title: String, artist: String): String? {
        val term = URLEncoder.encode("$artist $title", "UTF-8")
        val (code, body) = Http.get("https://itunes.apple.com/search?term=$term&entity=song&limit=10")
            ?: throw IOException("itunes offline")
        if (code !in 200..299) throw IOException("itunes $code")
        val results = JSONObject(body).optJSONArray("results") ?: return null
        for (k in 0 until results.length()) {
            val r = results.getJSONObject(k)
            if (!sameArtist(r.optString("artistName"), artist)) continue
            val art = r.optString("artworkUrl100").takeIf { it.startsWith("https://") } ?: continue
            return art.replace("100x100bb", "600x600bb")
        }
        return null
    }

    private fun fetchDeezerCover(title: String, artist: String): String? {
        val q = URLEncoder.encode("artist:\"$artist\" track:\"$title\"", "UTF-8")
        val (code, body) = Http.get("https://api.deezer.com/search?q=$q&limit=10")
            ?: throw IOException("deezer offline")
        if (code !in 200..299) throw IOException("deezer $code")
        val data = JSONObject(body).optJSONArray("data") ?: return null
        for (k in 0 until data.length()) {
            val r = data.getJSONObject(k)
            if (!sameArtist(r.optJSONObject("artist")?.optString("name").orEmpty(), artist)) continue
            if (!sameTitle(r.optString("title"), title)) continue
            val cover = r.optJSONObject("album")?.optString("cover_xl").orEmpty()
            if (cover.startsWith("https://")) return cover
        }
        return null
    }

    private fun norm(s: String): String = s.lowercase().replace(Regex("[^\\p{L}\\p{Nd}]"), "")

    private fun sameArtist(found: String, wanted: String): Boolean {
        val f = norm(found)
        val w = norm(wanted)
        return f.isNotEmpty() && w.isNotEmpty() && (f.contains(w) || w.contains(f))
    }

    private fun sameTitle(found: String, wanted: String): Boolean {
        val f = norm(found.replace(Regex("\\(.*?\\)|\\[.*?\\]"), ""))
        val w = norm(wanted.replace(Regex("\\(.*?\\)|\\[.*?\\]"), ""))
        return f.isNotEmpty() && w.isNotEmpty() && (f.contains(w) || w.contains(f))
    }

    fun reset() {
        cache.clear()
        extFailures.clear()
        extRejectedTokenDigest = null
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun recordExtFailure(key: String, now: Long) {
        val attempts = ((extFailures[key]?.attempts ?: 0) + 1).coerceAtMost(10)
        val delay = (EXT_BACKOFF_BASE_MS * (1L shl (attempts - 1))).coerceAtMost(EXT_BACKOFF_MAX_MS)
        extFailures[key] = ExtFailure(attempts, now + delay)
    }

    private fun sig(b: Bitmap?): String {
        if (b == null) return "-"
        var h = b.width * 31 + b.height
        try {
            if (b.config != Bitmap.Config.HARDWARE) {
                for (x in 0 until 4) for (y in 0 until 4) {
                    h = h * 31 + b.getPixel(b.width * (2 * x + 1) / 8, b.height * (2 * y + 1) / 8)
                }
            }
        } catch (e: Exception) {
        }
        return h.toString()
    }

    private fun loadExternal(c: Context) {
        val raw = Shared.get(c, EXT_KEY, "")
        if (raw.isEmpty()) return
        val now = System.currentTimeMillis()
        try {
            val o = JSONObject(raw)
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optString(k)
                val at = v.substringBefore('|').toLongOrNull() ?: 0L
                if (now - at < EXT_TTL_MS) externalPaths[k] = v
            }
        } catch (e: Exception) {
        }
    }

    private fun saveExternal(c: Context) {
        val kept = externalPaths.entries.sortedByDescending { it.value.substringBefore('|').toLongOrNull() ?: 0L }
            .take(EXT_MAX)
        externalPaths.keys.retainAll(kept.map { it.key }.toSet())
        val o = JSONObject()
        kept.forEach { o.put(it.key, it.value) }
        Shared.put(c, EXT_KEY, o.toString())
    }

    fun externalBatch(c: Context, app: String, inputs: List<String>): Map<String, String> {
        val urls = inputs.map { normalizeImageUrl(it) }.filter { it.isNotBlank() }.distinct()
        if (urls.isEmpty()) return emptyMap()
        val now = System.currentTimeMillis()
        val result = LinkedHashMap<String, String>()
        val toFetch = ArrayList<String>()
        synchronized(extLock) {
            if (!extLoaded) {
                loadExternal(c)
                extLoaded = true
            }
            for (url in urls) {
                val key = "$app|$url"
                val cached = externalPaths[key]
                if (cached != null) {
                    result[url] = cached.substringAfter('|')
                } else if (now >= extBlockedUntil) {
                    val fail = extFailures[key]
                    if (fail == null || now >= fail.nextRetryAt) {
                        toFetch.add(url)
                    }
                }
            }
        }
        if (toFetch.isEmpty()) return result
        val token = Store.token(c) ?: return result
        val digest = sha256(token)
        if (digest == extRejectedTokenDigest) return result
        val r = Api.call(
            "POST",
            "/applications/$app/external-assets",
            token,
            JSONObject().put("urls", JSONArray(toFetch))
        )
        if (r.code == 429) {
            val waitMs = DiscordPayload.parseRetryAfterMs(r.retryAfter, r.body)
            extBlockedUntil = System.currentTimeMillis() + waitMs
            Logs.add("external-assets rate limited, pausing for ${waitMs / 1000}s")
            return result
        }
        if (r.code == 401 || r.code == 403) {
            extRejectedTokenDigest = digest
            Logs.add("external-assets ${r.code}: pausing until token changes")
            return result
        }
        if (r.code !in 200..299) {
            Logs.add("external-assets ${r.code} ${r.body.take(300)}")
            val failAt = System.currentTimeMillis()
            toFetch.forEach { recordExtFailure("$app|$it", failAt) }
            return result
        }
        val fetchedAt = System.currentTimeMillis()
        val resolvedUrls = HashSet<String>()
        try {
            val arr = JSONArray(r.body)
            synchronized(extLock) {
                for (idx in 0 until minOf(arr.length(), toFetch.size)) {
                    val item = arr.optJSONObject(idx) ?: continue
                    val path = if (item.isNull("external_asset_path")) "" else item.optString("external_asset_path")
                    val url = if (item.has("url") && !item.isNull("url")) normalizeImageUrl(item.optString("url")) else toFetch[idx]
                    if (path.isNotBlank()) {
                        val mp = "mp:$path"
                        val key = "$app|$url"
                        externalPaths[key] = "$fetchedAt|$mp"
                        extFailures.remove(key)
                        result[url] = mp
                        resolvedUrls.add(url)
                    }
                }
                if (resolvedUrls.isNotEmpty()) saveExternal(c)
            }
        } catch (e: Exception) {
            Logs.add("external-assets parse failed: ${e.message}")
        }
        toFetch.filterNot { it in resolvedUrls }.forEach { recordExtFailure("$app|$it", fetchedAt) }
        return result
    }

    fun external(c: Context, app: String, input: String): String? {
        val url = normalizeImageUrl(input)
        return externalBatch(c, app, listOf(url))[url]
    }

    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val worker = Executors.newFixedThreadPool(2)

    private val bitmaps = object : LruCache<String, Bitmap>(3 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun resolve(c: Context, i: Info): Resolved? {
        val app = appId(c)
        val pkg = i.pkg ?: return null
        if (!validId(app)) return null
        val k = "$app|$pkg|${i.key}|${i.artUri}|${sig(i.bitmap)}"
        val now = System.currentTimeMillis()
        val hit = cache[k]
        if (hit != null && (hit.r != null || now - hit.at < RETRY_MS)) return hit.r
        if (pending.add(k)) {
            val ctx = c.applicationContext
            worker.execute {
                try {
                    val r = mediaImages(ctx, app, pkg, i)
                    cache[k] = Entry(r, System.currentTimeMillis())
                    PresenceService.kick()
                } catch (e: Exception) {
                    cache[k] = Entry(null, System.currentTimeMillis())
                } finally {
                    pending.remove(k)
                }
            }
        }
        return hit?.r
    }

    fun coverUrl(i: Info): String? =
        i.artUri?.takeIf { it.startsWith("https://") }
            ?: coverLookup(i.rawTitle ?: i.details.orEmpty(), i.artist.orEmpty())

    private val bitmapFailedAt = ConcurrentHashMap<String, Long>()

    fun coverUrlCached(i: Info): String? {
        i.artUri?.takeIf { it.startsWith("https://") }?.let { return it }
        val t = (i.rawTitle ?: i.details.orEmpty()).trim()
        val a = i.artist.orEmpty().trim()
        if (t.isEmpty() || a.isEmpty()) return null
        val key = "$t|$a"
        lookups[key]?.let { return it.ifEmpty { null } }
        if (pending.add("lookup|$key")) {
            worker.execute {
                try {
                    coverLookup(t, a)
                    if (lookups.containsKey(key)) PresenceService.kick()
                } finally {
                    pending.remove("lookup|$key")
                }
            }
        }
        return null
    }

    fun coverBitmapCached(i: Info): Bitmap? {
        val url = coverUrlCached(i) ?: return null
        bitmaps.get(url)?.let { return it }
        val failed = bitmapFailedAt[url]
        if ((failed == null || System.currentTimeMillis() - failed > RETRY_MS) && pending.add("bmp|$url")) {
            worker.execute {
                try {
                    val bmp = Http.bitmap(url)
                    if (bmp != null) {
                        bitmaps.put(url, bmp)
                        bitmapFailedAt.remove(url)
                        PresenceService.kick()
                    } else {
                        bitmapFailedAt[url] = System.currentTimeMillis()
                    }
                } finally {
                    pending.remove("bmp|$url")
                }
            }
        }
        return null
    }

    fun coverReady(i: Info?): Boolean = i != null && coverBitmapCached(i) != null

    fun externalCached(c: Context, app: String, input: String): String? {
        val url = normalizeImageUrl(input)
        val key = "$app|$url"
        synchronized(extLock) {
            if (!extLoaded) {
                loadExternal(c)
                extLoaded = true
            }
            externalPaths[key]?.let { return it.substringAfter('|') }
        }
        val now = System.currentTimeMillis()
        val fail = extFailures[key]
        if ((fail == null || now >= fail.nextRetryAt) && now >= extBlockedUntil && pending.add("ext|$key")) {
            val ctx = c.applicationContext
            worker.execute {
                try {
                    if (external(ctx, app, input) != null) PresenceService.kick()
                } finally {
                    pending.remove("ext|$key")
                }
            }
        }
        return null
    }

    fun coverBitmap(i: Info): Bitmap? {
        val url = coverUrl(i) ?: return null
        bitmaps.get(url)?.let { return it }
        val bmp = Http.bitmap(url) ?: return null
        bitmaps.put(url, bmp)
        return bmp
    }

    private fun mediaImages(c: Context, app: String, pkg: String, i: Info): Resolved? {
        val iconUrl = IconLookup.url(c, pkg)?.let(::normalizeImageUrl)
        val artUrl = i.artUri?.takeIf { it.startsWith("https://") }?.let(::normalizeImageUrl)
        val fallbackCoverUrl = if (artUrl == null) {
            coverLookup(i.rawTitle ?: i.details.orEmpty(), i.artist.orEmpty())?.let(::normalizeImageUrl)
        } else null
        val coverUrl = artUrl ?: fallbackCoverUrl
        val defaultUrl = normalizeImageUrl(DEFAULT_IMAGE_URL)

        val resolved = externalBatch(c, app, listOfNotNull(coverUrl, iconUrl, defaultUrl))
        val icon = iconUrl?.let { resolved[it] }
        val cover = coverUrl?.let { resolved[it] }
        if (cover != null) return Resolved(cover, icon)
        val big = icon ?: resolved[defaultUrl] ?: return null
        return Resolved(big, null)
    }

    fun resolveStatic(c: Context, i: Info): Resolved? {
        val app = appId(c)
        if (!validId(app)) return null
        val largeName = i.largeFile.orEmpty()
        val smallName = i.smallFile.orEmpty()
        val k = "$app|static|$largeName|$smallName"
        val now = System.currentTimeMillis()
        val hit = cache[k]
        if (hit != null && (hit.r != null || now - hit.at < RETRY_MS)) return hit.r
        if (pending.add(k)) {
            val ctx = c.applicationContext
            worker.execute {
                try {
                    val largeUrl = largeName.takeIf { it.startsWith("https://") }?.let(::normalizeImageUrl)
                    val smallUrl = smallName.takeIf { it.startsWith("https://") }?.let(::normalizeImageUrl)
                    val defaultUrl = normalizeImageUrl(DEFAULT_IMAGE_URL)
                    val resolved = externalBatch(ctx, app, listOfNotNull(largeUrl, smallUrl, defaultUrl))
                    val big = largeUrl?.let { resolved[it] } ?: resolved[defaultUrl]
                    val small = smallUrl?.let { resolved[it] }
                    val r = big?.let { Resolved(it, small) }
                    cache[k] = Entry(r, System.currentTimeMillis())
                    PresenceService.kick()
                } catch (e: Exception) {
                    cache[k] = Entry(null, System.currentTimeMillis())
                } finally {
                    pending.remove(k)
                }
            }
        }
        return hit?.r
    }
}

private val blobPage = Regex("^https://github\\.com/([^/]+)/([^/]+)/blob/(.+)$")
private val imageExtensions = listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".avif")

fun normalizeImageUrl(input: String): String {
    val t = input.trim()
    val m = blobPage.find(t) ?: return t
    return "https://raw.githubusercontent.com/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
}

fun imageUrlProblem(input: String): String? {
    val u = normalizeImageUrl(input)
    if (!u.startsWith("https://")) return "Start the link with https://"
    val path = u.substringBefore('?').substringBefore('#').lowercase()
    if (imageExtensions.none { path.endsWith(it) }) {
        return "Use a direct link to a .png, .jpg, .gif, .webp or .avif file"
    }
    return null
}
