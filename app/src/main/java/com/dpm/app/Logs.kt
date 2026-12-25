package com.dpm.app

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Logs {
    private const val MAX_BYTES = 80_000L
    private const val KEEP_LINES = 200
    private val ver = MutableStateFlow(0)
    val version: StateFlow<Int> = ver.asStateFlow()
    private val time = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.US) }

    private val authHeaderRegex = Regex("""(?i)\b(authorization\s*[:=]\s*)([^\r\n,;"']+)""")
    private val authSchemeRegex = Regex("""(?i)\b(Bearer|Bot|Token)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val jsonSecretRegex = Regex("""(?i)("(?:access_token|refresh_token|token)"\s*:\s*")([^"]*)(")""")
    private val querySecretRegex = Regex("""(?i)([?&](?:access_token|refresh_token|code|code_verifier|state)=)([^&#\s"']+)""")
    private val discordTokenRegex = Regex("""\b[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{20,}\b""")

    private fun file(): File? = Procs.appContext?.let { File(it.filesDir, "logs.txt") }

    fun add(msg: String) {
        Log.i("DPM", msg)
        val f = file() ?: return
        val line = time.get()!!.format(Date()) + "  " + msg + "\n"
        try {
            f.appendText(line)
            if (f.length() > MAX_BYTES) trim(f)
        } catch (e: Exception) {
        }
    }

    private fun trim(f: File) {
        val keep = f.readLines().takeLast(KEEP_LINES)
        f.writeText(keep.joinToString("\n") + "\n")
    }

    fun text(): String {
        val f = file() ?: return "No events yet."
        return try {
            if (!f.exists()) "No events yet." else f.readLines().takeLast(KEEP_LINES).joinToString("\n")
        } catch (e: Exception) {
            "No events yet."
        }
    }

    fun scrub(input: String): String = input
        .let { authHeaderRegex.replace(it) { m -> "${m.groupValues[1]}[REDACTED]" } }
        .let { authSchemeRegex.replace(it) { m -> "${m.groupValues[1]} [REDACTED]" } }
        .let { jsonSecretRegex.replace(it) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" } }
        .let { querySecretRegex.replace(it) { m -> "${m.groupValues[1]}[REDACTED]" } }
        .let { discordTokenRegex.replace(it, "[REDACTED]") }

    fun header(c: Context): String {
        val pi = try {
            c.packageManager.getPackageInfo(c.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val verName = pi?.versionName ?: "?"
        val verCode = pi?.longVersionCode ?: 0L
        val liveConn = Shared.get(c, "live_conn", "Disconnected")
        val liveClose = Shared.get(c, "live_close", "").ifEmpty { "none" }
        val customApp = Store.activeApp(c) != null
        return buildString {
            appendLine("DPM $verName ($verCode)")
            appendLine("Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("conn=$liveConn | last_close=$liveClose")
            appendLine("running=${Presence.running(c)} paused=${Presence.paused(c)} mode=${Presence.mode(c)} net_rule=${Net.rule(c)}")
            appendLine("perms: notif=${Perms.notifications(c)} usage=${Perms.usage(c)} listener=${Perms.listener(c)} battery=${Perms.battery(c)}")
            append("flags: show_art=${Store.get(c, "show_art", "0")} btn_video=${Store.get(c, "btn_video", "1")} btn_fallback=${Store.get(c, "btn_fallback", "1")} btn_repo=${Store.get(c, "btn_repo", "1")} custom_app=$customApp")
        }
    }

    fun exportText(c: Context): String = header(c) + "\n\n" + scrub(text())

    fun share(c: Context) {
        val payload = exportText(c)
        val sendIntent = try {
            val dir = File(c.cacheDir, "logs").apply { mkdirs() }
            val out = File(dir, "dpm-logs.txt")
            out.writeText(payload)
            val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", out)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "DPM diagnostic logs")
                clipData = ClipData.newUri(c.contentResolver, "dpm-logs.txt", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "DPM diagnostic logs")
                putExtra(Intent.EXTRA_TEXT, payload)
            }
        }
        val chooser = Intent.createChooser(sendIntent, "Share DPM logs")
        if (c !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            c.startActivity(chooser)
        } catch (e: Exception) {
            c.toast("Couldn't share logs: ${e.message ?: "no app available"}")
        }
    }

    fun clear() {
        file()?.delete()
        touch()
    }

    fun touch() {
        ver.value = ver.value + 1
    }
}
