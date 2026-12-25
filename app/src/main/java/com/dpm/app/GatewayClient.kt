package com.dpm.app

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Discord Gateway v10 WebSocket client modeled after Metrolist's Discord RPC implementation.
 *
 * Uses OAuth Bearer token authentication (`Bearer <access_token>`) over
 * `wss://gateway.discord.gg/?v=10&encoding=json` with proper `OP_IDENTIFY`, `OP_RESUME`,
 * `OP_HEARTBEAT` / ACK timeout monitoring, close-code handling, rate-limited presence updates
 * (minimum 5s spacing), and latest-wins conflation so rapid track changes are never dropped.
 */
object GatewayClient {
    private const val TAG = "DPM"
    private const val DEFAULT_HEARTBEAT_MS = 41_250L
    private const val PRESENCE_MIN_INTERVAL_MS = 5_000L
    private const val STABLE_WINDOW_MS = 2 * 60_000L

    private const val OP_DISPATCH = 0
    private const val OP_HEARTBEAT = 1
    private const val OP_IDENTIFY = 2
    private const val OP_RESUME = 6
    private const val OP_RECONNECT = 7
    private const val OP_INVALID_SESSION = 9
    private const val OP_HELLO = 10
    private const val OP_HEARTBEAT_ACK = 11

    private val wsHttp: OkHttpClient = Api.http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gen = AtomicLong(0L)
    private val backoff = ReconnectBackoff()
    private val lock = Any()
    private val sendSignal = Channel<Unit>(Channel.CONFLATED)

    private var storage: Context? = null
    private var token: String? = null
    @Volatile private var accountName: String = "?"
    private var ws: WebSocket? = null
    private var hbJob: Job? = null
    private var retryJob: Job? = null
    private var senderJob: Job? = null
    private var profileJob: Job? = null

    @Volatile private var sessionId: String? = null
    @Volatile private var seq: Int = 0
    @Volatile private var gatewayUrl: String = DiscordPayload.DEFAULT_GATEWAY_URL
    @Volatile private var lastAckAtMs: Long = 0L
    @Volatile private var stableAtMs: Long = 0L
    @Volatile private var pendingResume: ReconnectAction.Resume? = null

    private var activities = JSONArray()
    private var lastSentFingerprint: String? = null
    private var needsResend = false
    @Volatile private var lastSendElapsedMs = 0L
    private var hasQueuedUpdate = false

    @Volatile private var wanted = false
    @Volatile private var ready = false
    @Volatile private var connecting = false
    @Volatile private var fatalRejected = false
    private var renewals = 0

    @Volatile var defaultAppId: String = ""

    @Volatile
    var state: String = "Disconnected"
        private set

    @Volatile
    var lastCloseInfo: String = ""
        private set

    val tokenRejected: Boolean get() = state.startsWith("Token rejected")

    fun attach(c: Context) {
        storage = c.applicationContext
    }

    fun connect(t: String) {
        val shouldOpen: Boolean
        synchronized(lock) {
            if (wanted && token == t && (ready || ws != null) && !fatalRejected) return
            if (t != token) {
                forgetSessionLocked()
                accountName = "?"
                lastSentFingerprint = null
                renewals = 0
                backoff.reset()
            }
            token = t
            wanted = true
            fatalRejected = false
            needsResend = true
            shouldOpen = true
        }
        if (shouldOpen) {
            ensureSender()
            open(resumeAction = null)
        }
    }

    fun reconnectNow(newToken: String) {
        synchronized(lock) {
            if (newToken != token) {
                forgetSessionLocked()
                accountName = "?"
                renewals = 0
            }
            token = newToken
            wanted = true
            fatalRejected = false
            ready = false
            needsResend = true
            lastSentFingerprint = null
            backoff.reset()
            retryJob?.cancel()
            retryJob = null
            closeSocketLocked(clearPresence = true, code = 1000, reason = "account switch")
        }
        ensureSender()
        open(resumeAction = null)
    }

    fun refreshDefaultAppId(appId: String) {
        defaultAppId = appId
        synchronized(lock) {
            needsResend = true
            hasQueuedUpdate = true
        }
        sendSignal.trySend(Unit)
    }

    fun disconnect() {
        synchronized(lock) {
            wanted = false
            ready = false
            connecting = false
            fatalRejected = false
            retryJob?.cancel()
            retryJob = null
            senderJob?.cancel()
            senderJob = null
            profileJob?.cancel()
            profileJob = null
            lastSentFingerprint = null
            hasQueuedUpdate = false
            needsResend = false
            closeSocketLocked(clearPresence = true, code = 1000, reason = "stopped")
            forgetSessionLocked()
        }
        setState("Disconnected")
    }

    /**
     * Called immediately by [PresenceService]'s ConnectivityManager callback when a network returns.
     * Cancels any long backoff timer and reconnects right away.
     */
    fun onNetworkAvailable() {
        val resume: ReconnectAction.Resume?
        synchronized(lock) {
            if (!wanted || fatalRejected || token.isNullOrEmpty()) return
            if (ready && ws != null) return
            if (retryJob?.isActive != true && (ws != null || connecting)) return
            Logs.add("network available: reconnecting immediately")
            retryJob?.cancel()
            retryJob = null
            backoff.reset()
            resume = if (!sessionId.isNullOrEmpty() && seq > 0) {
                ReconnectAction.Resume(sessionId!!, seq)
            } else {
                null
            }
        }
        open(resumeAction = resume)
    }

    fun setPresence(a: JSONArray) {
        val wake: Boolean
        synchronized(lock) {
            activities = a
            val fp = DiscordPayload.activityFingerprint(a)
            if (ready && !needsResend && fp == lastSentFingerprint) return
            hasQueuedUpdate = true
            wake = true
        }
        if (wake) {
            ensureSender()
            sendSignal.trySend(Unit)
        }
    }

    private fun ensureSender() {
        synchronized(lock) {
            if (senderJob?.isActive == true) return
            senderJob = scope.launch { senderLoop() }
        }
    }

    private suspend fun senderLoop() {
        while (scope.isActive) {
            val shouldWait = synchronized(lock) {
                !wanted || !ready || (!hasQueuedUpdate && !needsResend)
            }
            if (shouldWait) {
                sendSignal.receive()
                continue
            }
            val elapsed = SystemClock.elapsedRealtime() - lastSendElapsedMs
            val wait = (PRESENCE_MIN_INTERVAL_MS - elapsed).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)

            val snapshot: JSONArray
            val forceResend: Boolean
            val activeGen: Long
            synchronized(lock) {
                if (!wanted || !ready) continue
                if (!hasQueuedUpdate && !needsResend) continue
                snapshot = activities
                forceResend = needsResend
                activeGen = gen.get()
                // Clear flags atomically with snapshot read so any new update arriving mid-send triggers another iteration.
                hasQueuedUpdate = false
                needsResend = false
            }

            val normalized = normalizeActivities(snapshot)
            if (normalized == null) {
                setState("Add a Discord app in Settings")
                delay(5_000L)
                continue
            }
            val fp = DiscordPayload.activityFingerprint(normalized)
            val skip = synchronized(lock) { !forceResend && fp == lastSentFingerprint }
            if (skip) continue

            val frame = DiscordPayload.buildPresenceFrame(normalized)
            val sent = sendRaw(frame, activeGen)
            if (sent) {
                lastSendElapsedMs = SystemClock.elapsedRealtime()
                synchronized(lock) { lastSentFingerprint = fp }
                Live.markSent(System.currentTimeMillis())
                Bench.push()
                Logs.add("gateway OP 3 sent count=${normalized.length()}")
            } else {
                synchronized(lock) {
                    if (wanted && gen.get() == activeGen) {
                        needsResend = true
                    }
                }
                delay(1_000L)
                sendSignal.trySend(Unit)
            }
        }
    }

    private fun normalizeActivities(src: JSONArray): JSONArray? {
        if (src.length() == 0) return JSONArray()
        val appId = storage?.let { Art.appId(it) }.orEmpty().ifBlank {
            defaultAppId.ifBlank { storage?.let { DiscordOAuth.clientId(it) }.orEmpty() }
        }
        val out = JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until src.length()) {
            val raw = src.optJSONObject(i) ?: continue
            val act = DiscordPayload.normalizeActivity(raw, appId, now)
            if (!DiscordPayload.validAppId(act.optString("application_id"))) return null
            out.put(act)
        }
        return out
    }

    private fun open(resumeAction: ReconnectAction.Resume?) {
        val currentGen: Long
        val url: String
        val bearer: String
        synchronized(lock) {
            bearer = token ?: return
            if (!wanted || fatalRejected) return
            retryJob?.cancel()
            retryJob = null
            hbJob?.cancel()
            hbJob = null
            ready = false
            connecting = true
            stableAtMs = 0L
            currentGen = gen.incrementAndGet()
            val old = ws
            ws = null
            old?.close(1000, "reconnecting")
            pendingResume = resumeAction
            url = if (resumeAction != null) gatewayUrl else {
                forgetSessionLocked()
                DiscordPayload.DEFAULT_GATEWAY_URL
            }
        }

        setState("Connecting")
        Logs.add("gateway connecting (${if (resumeAction != null) "resume" else "identify"}) $url")

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Api.UA)
            .build()

        val socket = wsHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen.get() != currentGen) {
                    webSocket.close(4000, "superseded")
                    return
                }
                synchronized(lock) {
                    lastAckAtMs = SystemClock.elapsedRealtime()
                }
                Logs.add("gateway socket opened")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen.get() != currentGen) return
                handleFrame(webSocket, text, currentGen)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen.get() != currentGen) return
                handleClose(code, reason, currentGen, failedConnect = false)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen.get() != currentGen) return
                val code = response?.code ?: 0
                val msg = t.message ?: t.javaClass.simpleName
                Logs.add("gateway failure (HTTP $code): $msg")
                handleClose(4000, msg, currentGen, failedConnect = true)
            }
        })

        synchronized(lock) {
            if (gen.get() == currentGen && wanted) {
                ws = socket
                connecting = false
            } else {
                connecting = false
                socket.close(1000, "cancelled")
            }
        }
    }

    private fun handleFrame(socket: WebSocket, text: String, currentGen: Long) {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            Logs.add("gateway invalid JSON: ${e.message}")
            return
        }
        val op = json.optInt("op", -1)
        if (!json.isNull("s")) {
            val s = json.optInt("s", 0)
            if (s > 0) seq = s
        }

        when (op) {
            OP_HELLO -> {
                val interval = json.optJSONObject("d")?.optLong("heartbeat_interval", DEFAULT_HEARTBEAT_MS)
                    ?: DEFAULT_HEARTBEAT_MS
                Logs.add("gateway HELLO interval=${interval}ms")
                startHeartbeat(interval, currentGen)
                val bearer = synchronized(lock) { token } ?: return
                val res = synchronized(lock) { pendingResume.also { pendingResume = null } }
                if (res != null) {
                    Logs.add("gateway sending OP 6 RESUME seq=${res.seq}")
                    sendOn(socket, DiscordPayload.buildResumeFrame(bearer, res.sessionId, res.seq), currentGen)
                } else {
                    Logs.add("gateway sending OP 2 IDENTIFY")
                    sendOn(socket, DiscordPayload.buildIdentifyFrame(bearer), currentGen)
                }
            }

            OP_HEARTBEAT_ACK -> {
                lastAckAtMs = SystemClock.elapsedRealtime()
            }

            OP_HEARTBEAT -> {
                sendOn(socket, DiscordPayload.buildHeartbeatFrame(seq), currentGen)
            }

            OP_DISPATCH -> {
                when (json.optString("t")) {
                    "READY" -> {
                        val d = json.optJSONObject("d")
                        val sid = d?.optString("session_id").orEmpty().ifEmpty { null }
                        val rUrl = d?.optString("resume_gateway_url")
                        val userObj = d?.optJSONObject("user")
                        if (userObj != null) {
                            accountName = userObj.optString("global_name").takeIf { it.isNotBlank() && it != "null" }
                                ?: userObj.optString("username", accountName)
                        }
                        synchronized(lock) {
                            sessionId = sid
                            gatewayUrl = DiscordPayload.validateResumeGatewayUrl(rUrl)
                            ready = true
                            renewals = 0
                            stableAtMs = SystemClock.elapsedRealtime() + STABLE_WINDOW_MS
                            lastSentFingerprint = null
                            needsResend = true
                            hasQueuedUpdate = true
                        }
                        Logs.add("gateway READY as $accountName")
                        setState("Connected as $accountName")
                        fetchProfileIfNeeded()
                        ensureSender()
                        sendSignal.trySend(Unit)
                    }

                    "RESUMED" -> {
                        synchronized(lock) {
                            ready = true
                            renewals = 0
                            stableAtMs = SystemClock.elapsedRealtime() + STABLE_WINDOW_MS
                            needsResend = true
                            hasQueuedUpdate = true
                        }
                        Logs.add("gateway RESUMED as $accountName")
                        setState("Connected as $accountName")
                        ensureSender()
                        sendSignal.trySend(Unit)
                    }
                }
            }

            OP_INVALID_SESSION -> {
                val resumable = json.optBoolean("d", false)
                Logs.add("gateway INVALID_SESSION resumable=$resumable")
                synchronized(lock) {
                    if (!resumable) forgetSessionLocked()
                    socket.close(4000, "invalid session")
                }
            }

            OP_RECONNECT -> {
                Logs.add("gateway RECONNECT requested")
                synchronized(lock) {
                    socket.close(4000, "reconnect requested")
                }
            }
        }
    }

    private fun startHeartbeat(intervalMs: Long, currentGen: Long) {
        synchronized(lock) {
            hbJob?.cancel()
            lastAckAtMs = SystemClock.elapsedRealtime()
            val sleepMs = (intervalMs * 0.9).toLong().coerceAtLeast(1_000L)
            hbJob = scope.launch {
                while (isActive && gen.get() == currentGen) {
                    delay(sleepMs)
                    if (!isActive || gen.get() != currentGen) break
                    if (SystemClock.elapsedRealtime() - lastAckAtMs > intervalMs + 15_000L) {
                        Logs.add("gateway heartbeat ACK timeout, reconnecting")
                        val timedOut = synchronized(lock) {
                            if (gen.get() != currentGen) return@synchronized false
                            ws?.cancel()
                            true
                        }
                        if (timedOut) handleClose(4000, "heartbeat timeout", currentGen, failedConnect = false)
                        break
                    }
                    sendRaw(DiscordPayload.buildHeartbeatFrame(seq), currentGen)
                }
            }
        }
    }

    private fun handleClose(code: Int, reason: String, currentGen: Long, failedConnect: Boolean) {
        val info = if (reason.isBlank()) "code $code" else "code $code: $reason"
        val decision: ReconnectAction
        val shouldLog: Boolean
        synchronized(lock) {
            if (gen.get() != currentGen) return
            gen.incrementAndGet()
            lastCloseInfo = info
            hbJob?.cancel()
            hbJob = null
            ws = null
            ready = false
            connecting = false
            if (!wanted) return
            if (stableAtMs > 0L && SystemClock.elapsedRealtime() >= stableAtMs) {
                backoff.reset()
            }
            stableAtMs = 0L
            // A failed handshake on a resume host must fall back to the default gateway.
            if (failedConnect) forgetSessionLocked()
            decision = DiscordPayload.decideReconnect(code, sessionId != null, seq, sessionId)
            if (decision is ReconnectAction.ReIdentify || decision is ReconnectAction.SurfaceFatal) {
                forgetSessionLocked()
            }
            shouldLog = true
        }
        storage?.let { Shared.put(it, "live_close", info) }
        if (shouldLog) Logs.add("gateway closed ($info) -> $decision")

        when (decision) {
            is ReconnectAction.SurfaceFatal -> {
                synchronized(lock) {
                    fatalRejected = true
                    wanted = false
                }
                val msg = DiscordPayload.fatalMessage(decision.code)
                Log.w(TAG, "$msg ($lastCloseInfo)")
                setState(msg)
            }

            is ReconnectAction.RefreshAndReIdentify -> {
                scope.launch { renewAndReconnect() }
            }

            is ReconnectAction.Resume -> {
                scheduleReconnect(rateLimited = code == 4008, resume = decision)
            }

            is ReconnectAction.ReIdentify -> {
                scheduleReconnect(rateLimited = code == 4008, resume = null)
            }
        }
    }

    private fun scheduleReconnect(rateLimited: Boolean, resume: ReconnectAction.Resume?) {
        val wait = backoff.nextDelayMs(rateLimited)
        setState(
            if (rateLimited) "Rate limited, waiting ${wait / 1000}s"
            else "Offline, retrying in ${wait / 1000}s"
        )
        synchronized(lock) {
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(wait)
                if (!wanted || fatalRejected) return@launch
                open(resumeAction = resume)
            }
        }
    }

    private suspend fun renewAndReconnect() {
        val expired: String
        val exhausted: Boolean
        synchronized(lock) {
            val t = token ?: return
            expired = t
            if (renewals >= 1) {
                fatalRejected = true
                wanted = false
                exhausted = true
            } else {
                exhausted = false
            }
        }
        if (exhausted) {
            setState("Token rejected by Discord")
            return
        }
        setState("Connecting")
        Logs.add("gateway 4004: refreshing OAuth token")
        val fresh = try {
            DiscordOAuth.renew(DPMApp.ctx, expired)
        } catch (e: Exception) {
            Logs.add("token refresh failed transiently: ${e.message}")
            val retry = synchronized(lock) { wanted && token == expired }
            if (retry) scheduleReconnect(rateLimited = false, resume = null)
            return
        }
        synchronized(lock) {
            if (!wanted || token != expired) return
            if (fresh == null) {
                fatalRejected = true
                wanted = false
                setState("Token rejected by Discord")
                return
            }
            renewals++
            token = fresh
            forgetSessionLocked()
            backoff.reset()
        }
        open(resumeAction = null)
    }

    private fun fetchProfileIfNeeded() {
        if (accountName != "?") return
        val bearer = synchronized(lock) { token } ?: return
        profileJob?.cancel()
        profileJob = scope.launch {
            try {
                val req = Request.Builder()
                    .url(DiscordOAuth.ME)
                    .header("Authorization", "Bearer $bearer")
                    .header("User-Agent", Api.UA)
                    .build()
                Api.http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val me = JSONObject(resp.body?.string().orEmpty())
                    val name = me.optString("global_name").takeIf { it.isNotBlank() && it != "null" }
                        ?: me.optString("username", "?")
                    accountName = name
                    if (ready && wanted) setState("Connected as $name")
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun sendOn(socket: WebSocket, frame: String, currentGen: Long): Boolean {
        if (gen.get() != currentGen) return false
        return try {
            socket.send(frame)
        } catch (e: Exception) {
            Logs.add("gateway send failed: ${e.message}")
            false
        }
    }

    private fun sendRaw(frame: String, currentGen: Long): Boolean {
        val socket = synchronized(lock) {
            if (gen.get() != currentGen) return false
            ws
        } ?: return false
        return sendOn(socket, frame, currentGen)
    }

    private fun closeSocketLocked(clearPresence: Boolean, code: Int, reason: String) {
        gen.incrementAndGet()
        hbJob?.cancel()
        hbJob = null
        val old = ws
        ws = null
        if (old != null) {
            if (clearPresence && ready) {
                try {
                    old.send(DiscordPayload.buildPresenceFrame(JSONArray()))
                } catch (_: Exception) {
                }
            }
            old.close(code, reason)
        }
    }

    private fun forgetSessionLocked() {
        sessionId = null
        seq = 0
        pendingResume = null
        gatewayUrl = DiscordPayload.DEFAULT_GATEWAY_URL
    }

    private fun setState(s: String) {
        state = s
        Live.setConnection(s)
    }
}
