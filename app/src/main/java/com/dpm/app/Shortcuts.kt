package com.dpm.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.LruCache
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

object Toggle {
    const val ACTION = "com.dpm.app.TOGGLE"
    const val MODE_ACTION = "com.dpm.app.WIDGET_MODE"
    const val PAUSE_ACTION = "com.dpm.app.WIDGET_PAUSE"
    const val PRESET_NEXT_ACTION = "com.dpm.app.WIDGET_PRESET_NEXT"
    const val PRESET_PREV_ACTION = "com.dpm.app.WIDGET_PRESET_PREV"
    const val PRESET_APPLY_ACTION = "com.dpm.app.WIDGET_PRESET_APPLY"
    const val EXTRA_PRESET_ID = "preset_id"

    fun flip(c: Context) {
        if (Store.token(c) == null) {
            c.startActivity(Intent(c, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (Presence.running(c)) {
            Presence.setRunning(c, false)
            PresenceService.halt(c)
        } else {
            Presence.setRunning(c, true)
            Presence.setPaused(c, false)
            try {
                PresenceService.ensure(c)
            } catch (e: Exception) {
                c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        Bus.bump()
        refresh(c)
    }

    fun flipMode(c: Context) {
        Presence.setMode(c, if (Presence.mode(c) == "static") "dynamic" else "static")
        PresenceService.kick()
        Bus.bump()
        refresh(c)
    }

    fun pause(c: Context) {
        if (!Presence.running(c)) return
        Presence.setPaused(c, !Presence.paused(c))
        PresenceService.kick()
        Bus.bump()
        refresh(c)
    }

    fun cyclePreset(c: Context, delta: Int) {
        Presets.cycle(c, delta)
        refresh(c)
    }

    fun refresh(c: Context) {
        try {
            TileService.requestListeningState(c, ComponentName(c, PresenceTile::class.java))
        } catch (e: Exception) {
        }
        try {
            TileService.requestListeningState(c, ComponentName(c, PresencePresetTile::class.java))
        } catch (e: Exception) {
        }
        try {
            val mgr = AppWidgetManager.getInstance(c)
            val ids = mgr.getAppWidgetIds(ComponentName(c, PresenceWidget::class.java))
            if (ids.isNotEmpty()) PresenceWidget.update(c, mgr, ids)
        } catch (e: Exception) {
        }
    }

    fun summary(c: Context): String = when {
        Store.token(c) == null -> "Log in first"
        !Presence.running(c) -> "Off"
        Presence.paused(c) -> "Paused"
        Presence.mode(c) == "static" -> {
            val preset = Presets.active(c)?.label?.takeIf { it.isNotBlank() }
            if (preset != null) {
                preset
            } else {
                val i = Dynamic.staticInfo(c)
                i?.let { "${Presence.verb(it.type)} ${it.name}" } ?: "Static"
            }
        }
        else -> {
            val i = Dynamic.found.values.firstNotNullOfOrNull { it }
            i?.let { "${Presence.verb(it.type)} ${it.name}" } ?: "On"
        }
    }
}

class PresenceTile : TileService() {
    override fun onStartListening() = paint()

    override fun onClick() {
        Toggle.flip(applicationContext)
        paint()
    }

    private fun paint() {
        val t = qsTile ?: return
        val on = Presence.running(this)
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Discord presence"
        t.subtitle = Toggle.summary(this)
        t.updateTile()
    }
}

class PresencePresetTile : TileService() {
    override fun onStartListening() = paint()

    override fun onClick() {
        val app = applicationContext
        Toggle.cyclePreset(app, +1)
        if (Presence.running(app) && Store.token(app) != null) {
            try {
                PresenceService.ensure(app)
            } catch (e: Exception) {
            }
        }
        paint()
    }

    private fun paint() {
        val t = qsTile ?: return
        val list = Presets.all(this)
        val activeId = Presets.activeId(this)
        val active = list.firstOrNull { it.id == activeId }
        val isStatic = Presence.mode(this) == "static"
        t.label = "Next preset"
        t.state = when {
            list.isEmpty() -> Tile.STATE_UNAVAILABLE
            isStatic -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        t.subtitle = when {
            list.isEmpty() -> "No presets"
            active != null -> active.label.ifBlank { active.name.ifBlank { "Preset" } }
            else -> "Tap to switch"
        }
        t.updateTile()
    }
}

class ToggleReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val app = c.applicationContext
        when (intent.action) {
            Toggle.ACTION -> Toggle.flip(app)
            Toggle.MODE_ACTION -> Toggle.flipMode(app)
            Toggle.PAUSE_ACTION -> Toggle.pause(app)
            Toggle.PRESET_NEXT_ACTION -> Toggle.cyclePreset(app, +1)
            Toggle.PRESET_PREV_ACTION -> Toggle.cyclePreset(app, -1)
            Toggle.PRESET_APPLY_ACTION -> {
                val id = intent.getStringExtra(Toggle.EXTRA_PRESET_ID) ?: return
                val p = Presets.all(app).firstOrNull { it.id == id } ?: return
                Presets.apply(app, p, switchToStatic = true)
            }
        }
    }
}

class PresenceWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = update(c, m, ids)

    override fun onAppWidgetOptionsChanged(c: Context, m: AppWidgetManager, id: Int, newOptions: Bundle) =
        update(c, m, intArrayOf(id))

    companion object {
        private const val LARGE_MIN_HEIGHT_DP = 140
        private const val URL_RETRY_MS = 60_000L
        private val lastSig = HashMap<Int, String>()
        private val urlBitmaps = LruCache<String, Bitmap>(8)
        private val urlPending = ConcurrentHashMap.newKeySet<String>()
        private val urlFailedAt = ConcurrentHashMap<String, Long>()

        fun update(c: Context, m: AppWidgetManager, ids: IntArray) {
            ids.forEach { id ->
                val height = m.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
                val large = height >= LARGE_MIN_HEIGHT_DP
                val sig = signature(c, large)
                if (lastSig[id] == sig) return@forEach
                lastSig[id] = sig
                val v = RemoteViews(c.packageName, if (large) R.layout.widget_presence_large else R.layout.widget_presence)
                bind(c, v, large)
                m.updateAppWidget(id, v)
            }
        }

        private fun signature(c: Context, large: Boolean): String {
            val static = Presence.mode(c) == "static"
            val live = Dynamic.found.values.firstNotNullOfOrNull { it }
            val fallback = if (Store.get(c, "static_fallback", "0") == "1") Dynamic.staticInfo(c) else null
            val info = if (static) Dynamic.staticInfo(c) else (live ?: fallback)
            val presets = Presets.all(c)
            val activeId = Presets.activeId(c)
            val activeLabel = presets.firstOrNull { it.id == activeId }?.label
            val urlReady = info?.largeFile?.takeIf { it.startsWith("https://") }?.let { urlBitmaps.get(it) != null }
            val night = c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return listOf(
                large,
                Presence.running(c),
                Presence.paused(c),
                static,
                Store.token(c) == null,
                Logic.gate(c),
                presets.size,
                activeId,
                activeLabel,
                info?.type,
                info?.name,
                info?.details,
                info?.state,
                info?.pkg,
                info?.artUri,
                info?.largeFile,
                urlReady,
                Art.coverReady(info),
                night
            ).joinToString("|")
        }

        private fun bind(c: Context, v: RemoteViews, large: Boolean) {
            val on = Presence.running(c)
            val paused = Presence.paused(c)
            val static = Presence.mode(c) == "static"
            val loggedOut = Store.token(c) == null
            val live = Dynamic.found.values.firstNotNullOfOrNull { it }
            val fallback = if (Store.get(c, "static_fallback", "0") == "1") Dynamic.staticInfo(c) else null
            val info = if (static) Dynamic.staticInfo(c) else (live ?: fallback)
            val gate = Logic.gate(c)
            val presets = Presets.all(c)
            val activeId = Presets.activeId(c)
            val activePreset = presets.firstOrNull { it.id == activeId }

            v.setTextViewText(
                R.id.w_title,
                when {
                    loggedOut -> "Log in to start"
                    !on -> "Presence off"
                    paused -> "Presence paused"
                    else -> "Presence on"
                }
            )
            val dotColor = when {
                loggedOut || !on -> R.color.w_idle
                paused -> R.color.w_paused
                else -> R.color.w_live
            }
            v.setTextColor(R.id.w_dot, ContextCompat.getColor(c, dotColor))
            v.setTextViewText(R.id.w_sub, subtitle(loggedOut, on, info, static, gate))
            v.setTextViewText(R.id.w_mode, if (static) "Static" else "Dynamic")
            v.setTextViewText(R.id.w_button, if (on) "Turn off" else "Turn on")
            v.setTextViewText(R.id.w_pause, if (paused) "Resume" else "Pause")
            v.setViewVisibility(R.id.w_pause, if (on) View.VISIBLE else View.GONE)

            if (presets.isEmpty()) {
                v.setViewVisibility(R.id.w_preset_bar, View.GONE)
            } else {
                v.setViewVisibility(R.id.w_preset_bar, View.VISIBLE)
                v.setTextViewText(R.id.w_preset_prev, "‹")
                v.setTextViewText(R.id.w_preset_next, "›")
                v.setTextViewText(
                    R.id.w_preset_name,
                    activePreset?.let { it.label.ifBlank { it.name.ifBlank { "Presets" } } } ?: "Presets"
                )
            }

            if (large) bindPreview(c, v, info, static)

            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            v.setOnClickPendingIntent(
                R.id.w_pause,
                PendingIntent.getBroadcast(c, 13, Intent(c, ToggleReceiver::class.java).setAction(Toggle.PAUSE_ACTION), flags)
            )
            v.setOnClickPendingIntent(
                R.id.w_button,
                PendingIntent.getBroadcast(c, 10, Intent(c, ToggleReceiver::class.java).setAction(Toggle.ACTION), flags)
            )
            v.setOnClickPendingIntent(
                R.id.w_mode,
                PendingIntent.getBroadcast(c, 12, Intent(c, ToggleReceiver::class.java).setAction(Toggle.MODE_ACTION), flags)
            )
            val nextPi = PendingIntent.getBroadcast(
                c, 14, Intent(c, ToggleReceiver::class.java).setAction(Toggle.PRESET_NEXT_ACTION), flags
            )
            val prevPi = PendingIntent.getBroadcast(
                c, 15, Intent(c, ToggleReceiver::class.java).setAction(Toggle.PRESET_PREV_ACTION), flags
            )
            v.setOnClickPendingIntent(R.id.w_preset_prev, prevPi)
            v.setOnClickPendingIntent(R.id.w_preset_name, nextPi)
            v.setOnClickPendingIntent(R.id.w_preset_next, nextPi)
            v.setOnClickPendingIntent(
                R.id.w_root,
                PendingIntent.getActivity(c, 11, Intent(c, MainActivity::class.java), flags)
            )
        }

        private fun subtitle(loggedOut: Boolean, on: Boolean, info: Info?, static: Boolean, gate: String?): String = when {
            loggedOut -> "Open DPM to log in"
            !on -> "Off"
            gate != null -> gate
            info == null -> if (static) "No static name set" else "Nothing playing right now"
            else -> "${Presence.verb(info.type)} ${info.name}"
        }

        private fun bindPreview(c: Context, v: RemoteViews, info: Info?, static: Boolean) {
            v.setTextViewText(
                R.id.w_pv_verb,
                info?.let { Presence.verb(it.type).uppercase() } ?: if (static) "STATIC" else "DYNAMIC"
            )
            v.setTextViewText(R.id.w_pv_name, info?.name ?: "Nothing to show yet")
            v.setTextViewText(R.id.w_pv_detail, listOfNotNull(info?.details, info?.state).joinToString("\n"))
            val art = art(c, info)
            if (art != null) {
                v.setImageViewBitmap(R.id.w_art, art)
                v.setViewVisibility(R.id.w_art, View.VISIBLE)
            } else {
                v.setViewVisibility(R.id.w_art, View.GONE)
            }
        }

        private fun urlBitmapCached(c: Context, url: String): Bitmap? {
            urlBitmaps.get(url)?.let { return it }
            val failed = urlFailedAt[url]
            if ((failed == null || System.currentTimeMillis() - failed > URL_RETRY_MS) && urlPending.add(url)) {
                val app = c.applicationContext
                Bg.exec.execute {
                    try {
                        val bmp = Http.bitmap(url, 256)
                        if (bmp != null) {
                            urlBitmaps.put(url, bmp)
                            urlFailedAt.remove(url)
                            Toggle.refresh(app)
                        } else {
                            urlFailedAt[url] = System.currentTimeMillis()
                        }
                    } finally {
                        urlPending.remove(url)
                    }
                }
            }
            return null
        }

        private fun art(c: Context, info: Info?): Bitmap? {
            if (info == null) return null
            val cover = Art.coverBitmapCached(info)
            val raw = cover
                ?: info.pkg?.let { AppIcons.get(c, it, 192) }
                ?: info.largeFile?.let { f ->
                    if (f.startsWith("https://")) {
                        urlBitmapCached(c, f)
                    } else {
                        StaticFiles.file(c, f)?.let { decodeSampled(it.absolutePath, 256) }
                    }
                }
                ?: return null
            val side = 192
            val scaled = Bitmap.createScaledBitmap(raw, side, side, true)
            val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), 40f, 40f, paint)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(scaled, 0f, 0f, paint)
            return out
        }
    }
}

private fun decodeSampled(path: String, maxSide: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxSide && bounds.outHeight / (sample * 2) >= maxSide) sample *= 2
    return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
}
