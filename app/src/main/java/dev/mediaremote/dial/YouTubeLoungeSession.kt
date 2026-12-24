package dev.mediaremote.dial

import android.content.Context
import android.media.AudioManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.mediaremote.media.MediaSessionBridge
import dev.mediaremote.media.MediaSnapshot
import dev.mediaremote.media.MediaQueueWindowShift
import dev.mediaremote.media.RemoteMediaCommand
import dev.mediaremote.media.YouTubeMediaIdentityStore
import dev.mediaremote.media.YouTubeMusicTrackResolver
import dev.mediaremote.media.expectedTrackMatches
import dev.mediaremote.media.expectedTrackConflicts
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** A duplicate setPlaylist is an acknowledgement of the pending selection, not a reset. */
internal fun shouldResetSenderSelection(
    isSetPlaylist: Boolean,
    duplicatePendingSelection: Boolean,
): Boolean = isSetPlaylist && !duplicatePendingSelection

/** Convert Lounge's seconds value to a safe MediaSession seek position. */
internal fun selectionPositionMs(currentTimeSeconds: Double?): Long? {
    if (currentTimeSeconds == null || !currentTimeSeconds.isFinite() || currentTimeSeconds < 0.0) {
        return null
    }
    return (currentTimeSeconds * 1_000.0).toLong().coerceAtLeast(0L)
}

// A confirmed track may already have played for the duration of the selection guard.
// A delayed seek to zero would replay its intro. Retain correction for stale positions.
internal fun needsSelectionSeek(targetMs: Long, liveMs: Long): Boolean =
    targetMs != 0L || liveMs !in 0L..SENDER_SELECTION_GUARD_MS

private const val SENDER_SELECTION_GUARD_MS = 4_000L

/** A same-track selection may restart playback without replacing any queue item IDs. */
internal fun selectionRestartObserved(
    baseline: MediaSnapshot,
    current: MediaSnapshot,
    requestedPositionMs: Long?,
): Boolean {
    if (requestedPositionMs == null || !current.available || current.title.isBlank()) return false
    if (baseline.positionUpdatedAtMs <= 0L ||
        current.positionUpdatedAtMs <= baseline.positionUpdatedAtMs
    ) return false
    if (current.playbackState != PlaybackState.STATE_PLAYING &&
        current.playbackState != PlaybackState.STATE_PAUSED
    ) return false
    // Elapsed clock progression alone cannot acknowledge a selection; require a fresh player
    // update at the requested position. Buffering snapshots can still describe the old item.
    return abs(current.positionMs - requestedPositionMs) <= 1_500L
}

/** Freeze the last confirmed item while the next item's Lounge identity is being resolved. */
internal fun unresolvedTransitionSnapshot(previous: MediaSnapshot): MediaSnapshot = previous.copy(
    playing = false,
    playbackState = PlaybackState.STATE_BUFFERING,
    playbackSpeed = 0f,
    positionMs = if (previous.durationMs > 0L) {
        previous.positionMs.coerceIn(0L, previous.durationMs)
    } else {
        previous.positionMs.coerceAtLeast(0L)
    },
)

/**
 * Minimal YouTube Lounge receiver used by the DIAL path.
 *
 * This intentionally implements the receiver behavior needed by YouTube Music instead of embedding
 * a JavaScript runtime. The protocol flow mirrors the MIT licensed yt-cast-receiver project:
 * screen id -> lounge token -> initial bind -> long-poll RPC -> DIAL pairing-code registration.
 */
internal class YouTubeLoungeSession(
    context: Context,
    private val screenName: String,
    private val onStatus: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val bootstrapExecutor = Executors.newSingleThreadExecutor()
    private val rpcExecutor = Executors.newSingleThreadExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val mediaSyncExecutor = Executors.newSingleThreadScheduledExecutor()
    private val identityResolverExecutor = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val stateSyncQueued = AtomicBoolean(false)
    private val stateSyncDirty = AtomicBoolean(false)
    private val bindParams = LoungeBindParams(
        deviceId = DialIdentityStore.loungeDeviceId(appContext),
        screenName = screenName,
        modelName = Build.MODEL,
    )

    @Volatile private var screen: LoungeScreen? = null
    @Volatile private var rpcConnection: HttpURLConnection? = null
    @Volatile private var rpcFuture: Future<*>? = null
    @Volatile private var mediaSyncFuture: ScheduledFuture<*>? = null
    @Volatile private var sessionReady = false
    @Volatile private var rpcEstablished = false
    @Volatile private var senderConnected = false
    @Volatile private var pendingStateAid: Int? = null
    @Volatile private var pendingIdentityKey: String? = null
    private val rqEndMonitor = RqEndMonitor()
    private var endPoll: ScheduledFuture<*>? = null
    private var rqTransitionInspectionKey: String? = null
    private val outgoingOffset = AtomicInteger(0)
    @Volatile private var currentVideoId: String? = null
    @Volatile private var currentListId: String? = null
    @Volatile private var currentVideoIds: List<String> = emptyList()
    @Volatile private var currentIndex: Int? = null
    @Volatile private var currentCtt: String? = null
    @Volatile private var currentParams: String? = null
    @Volatile private var pendingPlaylistNotification = false
    @Volatile private var senderExpectedVideoId: String? = null
    @Volatile private var senderSelectionDeadlineMs: Long = 0L
    @Volatile private var senderSelectionBaseline: MediaSnapshot? = null
    @Volatile private var senderSelectionCommandAccepted = false
    @Volatile private var senderSelectionRequiresTransition = false
    @Volatile private var senderSelectionWasSameVideo = false
    @Volatile private var senderSelectionSeekVideoId: String? = null
    @Volatile private var senderSelectionPositionMs: Long? = null
    @Volatile private var senderSelectionSeekApplied = false
    @Volatile private var currentVideoConfirmed = false
    @Volatile private var currentCpn: String = newCpn()
    @Volatile private var lastMediaSnapshot: MediaSnapshot? = null
    private var lastStateResyncAtMs = 0L
    private var stateResyncGeneration = 0L

    fun start(onReady: (() -> Unit)? = null) {
        if (!running.compareAndSet(false, true)) return
        bootstrapExecutor.execute {
            onStatus("YouTube Loungeを準備中")
            while (running.get() && !sessionReady) {
                runCatching { establish() }
                    .onFailure {
                        Log.w(TAG, "Lounge establish failed", it)
                        onStatus("YouTube Lounge準備を再試行中")
                        sleepInterruptibly(3_000)
                    }
            }
            if (running.get() && sessionReady) {
                onStatus("YouTube Lounge初期bind完了")
                startRpcLoop {
                    if (!running.get()) return@startRpcLoop
                    onStatus("YouTube Lounge準備完了")
                    runCatching { onReady?.invoke() }
                        .onFailure { Log.e(TAG, "Lounge ready callback failed", it) }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        sessionReady = false
        rpcEstablished = false
        senderConnected = false
        stateSyncDirty.set(false)
        synchronized(this) {
            pendingStateAid = null
            pendingIdentityKey = null
        }
        mediaSyncFuture?.cancel(true)
        mediaSyncFuture = null
        rpcConnection?.disconnect()
        rpcConnection = null
        rpcFuture?.cancel(true)
        rpcFuture = null
        bootstrapExecutor.shutdownNow()
        rpcExecutor.shutdownNow()
        sendExecutor.shutdownNow()
        mediaSyncExecutor.shutdownNow()
        identityResolverExecutor.shutdownNow()
    }

    /** Force the current HTTP bind to be recreated after a network handoff. */
    fun requestReconnect(reason: String) {
        if (!running.get()) return
        onStatus(reason)
        sessionReady = false
        rpcEstablished = false
        rpcConnection?.disconnect()
    }

    /**
     * Re-send the complete playback state after the sender wakes or refreshes its Cast view.
     *
     * A sleeping YouTube Music sender can keep the Lounge device registered while missing the
     * receiver's periodic updates. Lounge sender status or a DIAL poll after a quiet period can
     * signal a wake. Routine DIAL polls must not trigger this full playlist retry burst.
     */
    fun requestStateResync(reason: String) {
        if (!running.get()) return
        val now = SystemClock.elapsedRealtime()
        val generation = synchronized(this) {
            if (lastStateResyncAtMs > 0L &&
                now - lastStateResyncAtMs < STATE_RESYNC_COOLDOWN_MS
            ) return
            lastStateResyncAtMs = now
            stateResyncGeneration += 1L
            stateResyncGeneration
        }
        Log.i(TAG, "Scheduling sender state resync: $reason")
        STATE_RESYNC_RETRY_DELAYS_MS.forEach { delayMs ->
            runCatching {
                mediaSyncExecutor.schedule(
                    {
                        val stillCurrent = synchronized(this) {
                            stateResyncGeneration == generation
                        }
                        if (!stillCurrent || !running.get()) return@schedule
                        runCatching {
                            publishMediaState(
                                aid = null,
                                force = true,
                                refreshPlaylist = true,
                            )
                        }
                            .onFailure { error ->
                                if (running.get()) {
                                    Log.w(TAG, "Requested sender state resync failed", error)
                                }
                            }
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS,
                )
            }.onFailure { error ->
                if (running.get()) Log.w(TAG, "Unable to schedule sender state resync", error)
            }
        }
    }

    fun registerPairingCode(code: String): Boolean {
        val cleanCode = code.trim()
        if (cleanCode.isBlank()) return false
        onStatus("YouTube MusicのpairingCodeを受信")

        // Stock YouTube Music sends the DIAL pairing request before its playback app has
        // necessarily created a MediaSession. Launch it here so the sender can connect even from
        // a cold playback phone; playLoungeQueue repeats the check for a race with app startup.
        val musicReady = MediaSessionBridge.ensureYouTubeMusicStarted(appContext)
        if (!musicReady) {
            Log.w(TAG, "YouTube Music MediaSession is not ready after DIAL launch request")
        }

        val deadline = System.currentTimeMillis() + 1_500
        while (
            running.get() &&
            (!sessionReady || !rpcEstablished) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        val active = screen
        if (!sessionReady || !rpcEstablished || active == null) {
            Log.w(TAG, "Pairing requested before Lounge RPC was ready")
            onStatus("Lounge RPC未準備のためpairing失敗")
            return false
        }

        onStatus("YouTube Loungeへpairing登録中")
        val response = runCatching {
            LoungeHttp.postForm(
                URL_REGISTER_PAIRING_CODE,
                linkedMapOf(
                    "access_type" to "permanent",
                    "app" to SCREEN_APP,
                    "pairing_code" to cleanCode,
                    "screen_id" to active.id,
                    "screenId" to active.id,
                    "screenIdSecret" to active.secret,
                    "enforce_screen_id_secret_validation" to "true",
                    "screen_name" to screenName,
                    "device_id" to DialIdentityStore.loungeDeviceId(appContext),
                ),
            )
        }.getOrElse {
            Log.w(TAG, "Pairing registration failed", it)
            onStatus("YouTube Lounge pairing通信エラー")
            return false
        }

        if (response.code !in 200..299) {
            Log.w(TAG, "Pairing registration HTTP ${response.code}")
            onStatus("YouTube Lounge pairing失敗 HTTP ${response.code}")
            return false
        }
        onStatus("YouTube Musicのpairing登録成功")
        return true
    }

    private fun establish() {
        sessionReady = false
        rpcEstablished = false
        bindParams.resetForNewSession()

        val stored = DialIdentityStore.screen(appContext)
        if (stored != null) {
            try {
                establishForScreen(stored)
                return
            } catch (error: LoungeHttp.StatusException) {
                if (error.code !in setOf(400, 401, 403, 404, 410)) throw error
                Log.w(TAG, "Stored Lounge screen rejected (HTTP ${error.code})")
            }
        }
        val fresh = generateScreen()
        establishForScreen(fresh)
        DialIdentityStore.saveScreen(appContext, fresh)
    }

    private fun establishForScreen(active: LoungeScreen) {
        val previousScreenId = screen?.id
        val activeSid = active.id
        bindParams.resetForNewSession()
        val token = getLoungeToken(activeSid)
        bindParams.setCredentials(token, active.secret)

        val initUrl = "$URL_BIND?${bindParams.initSessionQuery()}"
        val init = LoungeHttp.postForm(initUrl, mapOf("count" to "0"))
        requireSuccessful(init, "Initial Lounge bind")

        val initialMessages = LoungeMessage.parseMany(init.body)
        initialMessages.forEach(bindParams::updateFrom)
        check(!bindParams.sid.isNullOrBlank()) { "Lounge bind did not provide SID" }
        check(!bindParams.gsessionId.isNullOrBlank()) { "Lounge bind did not provide gsessionid" }

        screen = active
        sessionReady = true
        if (previousScreenId != null && previousScreenId != activeSid) {
            Log.i(TAG, "Lounge screen id changed; waiting for a fresh sender pairing")
            resetSenderStateForReconnect(clearPlayback = true)
        }
        Log.i(TAG, "Lounge initial bind ready for theme=m")
    }

    private fun generateScreen(): LoungeScreen {
        val response = LoungeHttp.get(URL_GENERATE_SCREEN_ID)
        requireSuccessful(response, "generate_screen_id")
        return LoungeScreen.parse(response.body)
    }

    private fun getLoungeToken(sid: String): String {
        val response = LoungeHttp.postForm(
            URL_GET_LOUNGE_TOKEN,
            mapOf("screen_ids" to sid),
        )
        requireSuccessful(response, "get_lounge_token_batch")
        val screen = JSONObject(response.body)
            .optJSONArray("screens")
            ?.optJSONObject(0)
            ?: error("Missing lounge token screen")
        return screen.optString("loungeToken").takeIf { it.isNotBlank() }
            ?: error("Missing loungeToken")
    }

    private fun requireSuccessful(response: LoungeHttp.Response, operation: String) {
        if (response.code !in 200..299) {
            throw LoungeHttp.StatusException(response.code, "$operation: ${response.body}")
        }
    }

    private fun startRpcLoop(onFirstConnected: (() -> Unit)? = null) {
        rpcFuture = rpcExecutor.submit {
            var readyCallbackFired = false
            var idleTimeouts = 0
            var consecutiveFailures = 0
            while (running.get()) {
                if (!sessionReady) {
                    runCatching { establish() }
                        .onFailure {
                            Log.w(TAG, "Lounge re-establish failed", it)
                            onStatus("YouTube Lounge再接続を再試行中")
                            sleepInterruptibly(3_000)
                        }
                    continue
                }

                try {
                    val url = "$URL_BIND?${bindParams.rpcQuery()}"
                    val connection = LoungeHttp.openLongPoll(url)
                    rpcConnection = connection
                    BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use { reader ->
                        val reconnected = readyCallbackFired
                        rpcEstablished = true
                        consecutiveFailures = 0
                        if (!reconnected) {
                            readyCallbackFired = true
                            Log.i(TAG, "Lounge RPC connection established: receivedAid=${bindParams.aid} senderConnected=$senderConnected")
                            onStatus("YouTube Lounge RPC接続完了")
                            runCatching { onFirstConnected?.invoke() }
                                .onFailure { Log.e(TAG, "Lounge RPC ready callback failed", it) }
                        } else {
                            Log.i(TAG, "Lounge RPC connection re-established: receivedAid=${bindParams.aid} senderConnected=$senderConnected")
                            onStatus("YouTube Lounge RPC再接続完了")
                        }

                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            if (line.isNotBlank()) idleTimeouts = 0
                            val messages = LoungeMessage.parseMany(line)
                            messages.forEach { message ->
                                bindParams.updateFrom(message)
                                handleIncoming(message)
                            }
                        }
                    }
                    rpcEstablished = false
                    if (running.get()) {
                        Log.w(TAG, "Lounge RPC stream ended")
                        sleepInterruptibly(750)
                    }
                } catch (error: Exception) {
                    if (running.get()) {
                        rpcEstablished = false
                        val statusError = error as? LoungeHttp.StatusException
                        val sessionExpired = statusError != null &&
                            statusError.code in STALE_SESSION_HTTP_CODES
                        if (sessionExpired) {
                            Log.w(TAG, "Lounge RPC session expired; re-establishing", error)
                            reestablishAfterRpcFailure("Lounge RPCセッション期限切れ")
                            idleTimeouts = 0
                            consecutiveFailures = 0
                        } else if (error is SocketTimeoutException) {
                            idleTimeouts++
                            Log.w(TAG, "Lounge RPC long-poll timed out", error)
                            if (idleTimeouts >= RPC_IDLE_REBIND_TIMEOUTS && !senderConnected) {
                                Log.w(TAG, "Lounge RPC idle session is stale; re-establishing")
                                reestablishAfterRpcFailure("Lounge RPCアイドル接続を再確立中")
                                idleTimeouts = 0
                            }
                        } else {
                            consecutiveFailures++
                            Log.w(TAG, "Lounge RPC disconnected", error)
                            if (consecutiveFailures >= RPC_FAILURE_REBIND_THRESHOLD &&
                                !senderConnected
                            ) {
                                reestablishAfterRpcFailure("Lounge RPC接続を再確立中")
                                consecutiveFailures = 0
                            }
                        }
                        sleepInterruptibly(750)
                    }
                } finally {
                    rpcConnection?.disconnect()
                    rpcConnection = null
                }
            }
        }
    }

    private fun reestablishAfterRpcFailure(reason: String): Boolean {
        if (!running.get()) return false
        resetSenderStateForReconnect()
        onStatus(reason)
        return runCatching {
            establish()
            onStatus("YouTube Loungeセッション再確立完了")
            true
        }.onFailure {
            Log.w(TAG, "Lounge session re-establish failed", it)
        }.getOrDefault(false)
    }

    private fun resetSenderStateForReconnect(clearPlayback: Boolean = false) {
        senderConnected = false
        stateSyncDirty.set(false)
        synchronized(this) {
            pendingStateAid = null
            pendingIdentityKey = null
            if (clearPlayback) {
                lastMediaSnapshot = null
                clearPlaybackContext()
            }
        }
    }

    private fun handleIncoming(message: LoungeMessage) {
        val payload = message.payload as? JSONObject
        if (isSenderActivityMessage(message.name)) {
            Log.i(TAG, "Sender command received: name=${message.name} receivedAid=${message.aid}")
        }
        when (message.name) {
            "setPlaylist", "updatePlaylist" -> {
                cancelPendingStateResyncForSelection()
                handlePlaylistMessage(message, payload)
            }
            "play" -> {
                cancelPendingStateResyncForSelection()
                MediaSessionBridge.execute(appContext, RemoteMediaCommand.Play)
                requestMediaSync(message.aid, force = true, delayMs = 120)
            }
            "pause" -> {
                cancelPendingStateResyncForSelection()
                MediaSessionBridge.execute(appContext, RemoteMediaCommand.Pause)
                requestMediaSync(message.aid, force = true, delayMs = 120)
            }
            "stopVideo" -> {
                cancelPendingStateResyncForSelection()
                MediaSessionBridge.execute(appContext, RemoteMediaCommand.Stop)
                requestMediaSync(message.aid, force = true, delayMs = 120)
            }
            "next" -> {
                cancelPendingStateResyncForSelection()
                MediaSessionBridge.execute(appContext, RemoteMediaCommand.Next)
                requestMediaSync(message.aid, force = true, delayMs = 220)
            }
            "previous" -> {
                cancelPendingStateResyncForSelection()
                MediaSessionBridge.execute(appContext, RemoteMediaCommand.Previous)
                requestMediaSync(message.aid, force = true, delayMs = 220)
            }
            "seekTo" -> {
                cancelPendingStateResyncForSelection()
                val seconds = payload?.optString("newTime")?.toDoubleOrNull()
                    ?: payload?.optDouble("newTime", Double.NaN)?.takeUnless { it.isNaN() }
                if (seconds != null) {
                    MediaSessionBridge.execute(
                        appContext,
                        RemoteMediaCommand.SeekTo((seconds * 1000.0).toLong()),
                    )
                    requestMediaSync(message.aid, force = true, delayMs = 120)
                }
            }
            "getNowPlaying" -> {
                requestMediaSync(message.aid, force = true, delayMs = 0)
            }
            "getVolume" -> sendVolume(message.aid)
            "getPlaylist" -> sendPlaylist(message.aid)
            "getSubtitlesTrack" -> sendMessage(message.aid, "onSubtitlesTrackChanged", emptyMap())
            "loungeStatus" -> handleLoungeStatus(message.aid, payload)
        }
        // A sender can omit loungeStatus after a bind/reconnect. Its Lounge command still proves
        // that it is active; keep ordinary MediaSession updates running so automatic track changes
        // reach the sender without relying on repeated forced DIAL refreshes. Start after handling
        // setPlaylist so the first periodic snapshot cannot publish the old track ahead of it.
        if (isSenderActivityMessage(message.name) && !senderConnected) {
            senderConnected = true
            startMediaSync()
            Log.i(TAG, "Sender activity started periodic media sync: ${message.name}")
        }
    }

    @Synchronized
    private fun handlePlaylistMessage(message: LoungeMessage, payload: JSONObject?) {
        LoungePlaylistTrace.incoming(message.aid, message.name, payload)
        val previousListId = currentListId
        val previousVideoIds = currentVideoIds
        val isSetPlaylist = message.name == "setPlaylist"
        val hasListId = payload?.has("listId") == true
        val hasVideoIds = payload?.has("videoIds") == true
        val hasIndex = payload?.has("currentIndex") == true
        val hasCtt = payload?.has("ctt") == true
        val hasParams = payload?.has("params") == true
        val videoId = payload?.optString("videoId")?.takeIf(YOUTUBE_VIDEO_ID::matches)
        val listId = payload?.optString("listId")?.takeIf { it.isNotBlank() }
        val videoIds = parsePlaylistVideoIds(payload)
        val index = payload?.takeIf { hasIndex }
            ?.optInt("currentIndex")
            ?.takeIf { it >= 0 }
        val ctt = payload?.optString("ctt")?.takeIf { it.isNotBlank() }
        val params = payload?.optString("params")?.takeIf { it.isNotBlank() }
        val currentTimeSeconds = payload?.optString("currentTime")?.toDoubleOrNull()
            ?: payload?.optDouble("currentTime", Double.NaN)?.takeUnless { it.isNaN() }
        // The stock receiver treats a missing setPlaylist currentTime as zero. Keep that behavior so
        // a new selection cannot inherit the previous track's final position.
        val requestedPositionMs = if (isSetPlaylist && videoId != null) {
            selectionPositionMs(currentTimeSeconds ?: 0.0)
        } else {
            null
        }

        if (isSetPlaylist) {
            if (listId == null) {
                clearPlaylistContext()
            } else {
                currentListId = listId
                currentVideoIds = videoIds
                currentIndex = index ?: videoId?.let { id ->
                    videoIds.indexOf(id).takeIf { it >= 0 }
                }
                currentCtt = ctt
                currentParams = params
            }
        } else {
            // updatePlaylist is a partial update in the Lounge protocol. In particular, YouTube
            // Music frequently sends index=-1 and omits ctt/params while it rebuilds its queue.
            // Do not erase the last known context just because that transient snapshot is sparse.
            if (hasListId) {
                if (listId == null) {
                    clearPlaylistContext()
                } else if (currentListId != listId) {
                    currentListId = listId
                    currentVideoIds = emptyList()
                    currentIndex = null
                    currentCtt = null
                    currentParams = null
                }
            }
            if (hasVideoIds) {
                currentVideoIds = videoIds
            }
            if (index != null) {
                currentIndex = index
            }
            if (videoId != null) {
                setCurrentVideo(videoId)
                currentIndex = index ?: currentVideoIds.indexOf(videoId).takeIf { it >= 0 } ?: currentIndex
            } else if (hasVideoIds && index == null) {
                currentVideoId?.let { id ->
                    currentVideoIds.indexOf(id).takeIf { it >= 0 }?.let { currentIndex = it }
                }
            }
            if (hasCtt) currentCtt = ctt
            if (hasParams) currentParams = params
        }

        val duplicatePendingSelection =
            isSetPlaylist &&
                videoId != null &&
                videoId == senderExpectedVideoId &&
                SystemClock.elapsedRealtime() <= senderSelectionDeadlineMs

        if ((isSetPlaylist && !duplicatePendingSelection) ||
            previousListId != currentListId || previousVideoIds != currentVideoIds
        ) pendingPlaylistNotification = true

        if (videoId != null && isSetPlaylist && !duplicatePendingSelection) {
            val baseline = MediaSessionBridge.snapshot(appContext)
            senderSelectionWasSameVideo = currentVideoConfirmed && currentVideoId == videoId &&
                lastMediaSnapshot?.let { sameTrack(it, baseline) } == true
            senderSelectionBaseline = baseline
            senderSelectionCommandAccepted = false
            senderSelectionRequiresTransition = false
            clearSenderSelectionSeek()
            setCurrentVideo(videoId)
            currentVideoConfirmed = false
            senderExpectedVideoId = videoId
            senderSelectionDeadlineMs =
                SystemClock.elapsedRealtime() + SENDER_SELECTION_GUARD_MS
        } else if (shouldResetSenderSelection(isSetPlaylist, duplicatePendingSelection)) {
            clearCurrentVideoIdentity(clearIndex = false)
            senderExpectedVideoId = null
            senderSelectionDeadlineMs = 0L
            senderSelectionBaseline = null
            senderSelectionCommandAccepted = false
            senderSelectionRequiresTransition = false
            clearSenderSelectionSeek()
        }

        Log.i(
            TAG,
            "${message.name}: videoId=${videoId ?: "<none>"} listId=${listId ?: "<none>"} " +
                "index=${currentIndex ?: -1} videoIds=${videoIds.size} ctt=${ctt != null} params=${params != null}",
        )

        if (isSetPlaylist && videoId != null) {
            if (duplicatePendingSelection) {
                // YouTube Music commonly emits the same selection twice while it switches the
                // MediaSession queue. Re-dispatching would replace the old-track baseline with
                // the just-arriving track and make the pending-selection confirmation impossible.
                Log.i(TAG, "Duplicate pending setPlaylist ignored: videoId=$videoId")
                requestMediaSync(message.aid, force = true, delayMs = 450)
                return
            }
            val url = buildMusicUrl(videoId, listId, currentIndex, currentCtt, currentParams)
            senderSelectionCommandAccepted = MediaSessionBridge.execute(
                appContext,
                RemoteMediaCommand.PlayFromUrl(url),
            )
            if (!senderSelectionCommandAccepted) {
                // A rejected queue handoff must not seek the old song or report selection success.
                // Expire the pending selection so the next snapshot can recover the actual track.
                senderSelectionDeadlineMs = 0L
                clearSenderSelectionSeek()
                Log.w(TAG, "setPlaylist dispatch rejected: videoId=$videoId; seek skipped")
                onStatus("YouTube Musicへの選曲指示を送信できませんでした")
                requestMediaSync(message.aid, force = true, delayMs = 80)
                return
            }
            if (requestedPositionMs != null) {
                senderSelectionSeekVideoId = videoId
                senderSelectionPositionMs = requestedPositionMs
                senderSelectionSeekApplied = false
                Log.i(
                    TAG,
                    "setPlaylist seek scheduled: videoId=$videoId currentTime=$currentTimeSeconds " +
                        "positionMs=$requestedPositionMs",
                )
                schedulePendingSelectionSeek(videoId, requestedPositionMs)
            }
            onStatus("YouTube Musicから選曲を受信")
            requestMediaSync(message.aid, force = true, delayMs = 450)
        } else {
            requestMediaSync(message.aid, force = true, delayMs = 80)
        }
    }

    /**
     * Apply the sender's requested position only after the new MediaSession track is confirmed.
     * YouTube Music can keep the previous track's final position while it installs the RQ queue;
     * seeking before confirmation would then seek the old song. The short override window keeps a
     * stale final position out of the first Lounge response while the seek command takes effect.
     */
    private fun schedulePendingSelectionSeek(
        videoId: String,
        positionMs: Long,
        delayMs: Long = SET_PLAYLIST_SEEK_DELAY_MS,
    ) {
        if (!running.get()) return
        runCatching {
            mediaSyncExecutor.schedule(
                {
                    if (!running.get() ||
                        senderSelectionSeekVideoId != videoId ||
                        senderSelectionPositionMs != positionMs ||
                        senderSelectionSeekApplied
                    ) return@schedule

                    val now = SystemClock.elapsedRealtime()
                    if (!currentVideoConfirmed || currentVideoId != videoId) {
                        if (now < senderSelectionDeadlineMs) {
                            schedulePendingSelectionSeek(
                                videoId = videoId,
                                positionMs = positionMs,
                                delayMs = SET_PLAYLIST_SEEK_RETRY_DELAY_MS,
                            )
                        } else {
                            clearSenderSelectionSeek()
                        }
                        return@schedule
                    }

                    val live = MediaSessionBridge.snapshot(appContext)
                    if (!live.available || live.title.isBlank()) {
                        if (now < senderSelectionDeadlineMs) {
                            schedulePendingSelectionSeek(
                                videoId = videoId,
                                positionMs = positionMs,
                                delayMs = SET_PLAYLIST_SEEK_RETRY_DELAY_MS,
                            )
                        } else {
                            clearSenderSelectionSeek()
                        }
                        return@schedule
                    }

                    val targetMs = if (live.durationMs > 0L) {
                        positionMs.coerceIn(0L, live.durationMs)
                    } else {
                        positionMs.coerceAtLeast(0L)
                    }
                    if (!needsSelectionSeek(targetMs, live.positionMs)) {
                        Log.i(TAG, "setPlaylist already at start: positionMs=${live.positionMs}; skipping seek")
                        clearSenderSelectionSeek()
                        requestMediaSync(aid = null, force = true, delayMs = 120)
                        return@schedule
                    }
                    if (MediaSessionBridge.execute(
                            appContext,
                            RemoteMediaCommand.SeekTo(targetMs),
                        )
                    ) {
                        senderSelectionSeekApplied = true
                        Log.i(
                            TAG,
                            "setPlaylist seek applied: videoId=$videoId positionMs=$targetMs",
                        )
                        requestMediaSync(aid = null, force = true, delayMs = 120)
                        mediaSyncExecutor.schedule(
                            {
                                if (senderSelectionSeekVideoId == videoId &&
                                    senderSelectionPositionMs == positionMs
                                ) {
                                    clearSenderSelectionSeek()
                                }
                            },
                            SELECTION_POSITION_OVERRIDE_MS,
                            TimeUnit.MILLISECONDS,
                        )
                    } else if (now < senderSelectionDeadlineMs) {
                        schedulePendingSelectionSeek(
                            videoId = videoId,
                            positionMs = positionMs,
                            delayMs = SET_PLAYLIST_SEEK_RETRY_DELAY_MS,
                        )
                    } else {
                        clearSenderSelectionSeek()
                    }
                },
                delayMs,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure {
            if (running.get()) Log.w(TAG, "Unable to schedule pending selection seek", it)
        }
    }

    private fun parsePlaylistVideoIds(payload: JSONObject?): List<String> {
        val value = payload?.opt("videoIds") ?: return emptyList()
        val raw = when (value) {
            is JSONArray -> (0 until value.length()).mapNotNull { index ->
                value.optString(index).takeIf(YOUTUBE_VIDEO_ID::matches)
            }
            else -> value.toString()
                .split(',')
                .map(String::trim)
                .filter(YOUTUBE_VIDEO_ID::matches)
        }
        return raw
    }

    private fun handleLoungeStatus(aid: Int, payload: JSONObject?) {
        val senderPresent = remoteSenderPresent(payload)
        Log.i(TAG, "Lounge sender presence: present=$senderPresent wasConnected=$senderConnected receivedAid=$aid")
        if (senderPresent == false) {
            if (senderConnected) {
                senderConnected = false
                // A background sender can temporarily disappear from Lounge while retaining its
                // Cast UI. Keep observing playback and updating the receiver's server-side state;
                // otherwise it resumes with an old title and the native queue has already moved.
                onStatus("操作側のLounge接続を待機中・再生同期は継続")
            }
            return
        }

        val wasConnected = senderConnected
        senderConnected = true
        if (!wasConnected) {
            onStatus("YouTube Music送信端末とLounge接続成立")
        }

        publishSenderConnectedState(aid, refreshPlaylist = !wasConnected)
        sendVolume(aid)
        startMediaSync()
        if (wasConnected) requestStateResync("Lounge sender status refresh")
    }

    private fun remoteSenderPresent(payload: JSONObject?): Boolean? {
        val rawDevices = payload?.optString("devices")?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val devices = JSONArray(rawDevices)
            (0 until devices.length()).any { index ->
                devices.optJSONObject(index)
                    ?.optString("type")
                    ?.equals("REMOTE_CONTROL", ignoreCase = true) == true
            }
        }.getOrElse { error ->
            Log.w(TAG, "Unable to parse Lounge devices list", error)
            null
        }
    }

    private fun startMediaSync() {
        if (mediaSyncFuture != null) return
        mediaSyncFuture = mediaSyncExecutor.scheduleAtFixedRate(
            {
                if (running.get()) {
                    runCatching { publishMediaState(aid = null, force = false) }
                        .onFailure { Log.w(TAG, "Periodic media state sync failed", it) }
                }
            },
            0,
            MEDIA_SYNC_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun requestMediaSync(aid: Int?, force: Boolean, delayMs: Long) {
        if (!running.get()) return
        mediaSyncExecutor.schedule(
            {
                if (running.get()) {
                    runCatching { publishMediaState(aid, force) }
                        .onFailure { Log.w(TAG, "Requested media state sync failed", it) }
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS,
        )
    }

    @Synchronized
    private fun publishSenderConnectedState(aid: Int?, refreshPlaylist: Boolean = false) {
        if (!sessionReady || !senderConnected) return
        publishMediaState(aid, force = true, refreshPlaylist = refreshPlaylist)
    }

    @Synchronized
    private fun publishMediaState(
        aid: Int?,
        force: Boolean,
        refreshPlaylist: Boolean = false,
    ) {
        if (!sessionReady || !running.get()) return
        // A sleeping sender can omit loungeStatus when it wakes. A DIAL app-status request or an
        // explicit command is still proof that the sender is checking this receiver, so allow the
        // forced snapshot through even before its status event reaches the Lounge RPC stream.
        if (!observingPlayback() && !force) return

        val snapshot = MediaSessionBridge.snapshot(appContext)
        val previous = lastMediaSnapshot
        val trackChanged = previous != null && trackIdentityChanged(previous, snapshot)
        // Build this while the previous video/list identity is still current. If the new item
        // cannot be identified immediately, a buffering update stops the sender extrapolating the
        // old playing clock beyond its duration.
        val unresolvedTransitionState = if (
            trackChanged &&
            currentVideoConfirmed &&
            currentVideoId == previous.mediaId
        ) {
            stateChangePayload(unresolvedTransitionSnapshot(previous))
        } else {
            null
        }

        // RQ is a sender-owned list. YTM may build a different local autoplay queue from the
        // same RQ id, so an active MediaSession index move does not prove the next video id.
        // Ask YTM to play the sender's actual next item before acknowledging that item upstream.
        if (trackChanged && redirectDivergentRqTransition(snapshot, previous)) {
            unresolvedTransitionState?.let { sendMessage(aid, "onStateChange", it) }
            return
        }

        syncCurrentVideo(
            snapshot,
            invalidateWhenMissing = trackChanged,
            previousSnapshot = previous,
        )
        if (!currentVideoConfirmed && snapshot.title.isNotBlank()) {
            scheduleIdentityResolution(snapshot)
            unresolvedTransitionState?.let { payload ->
                Log.i(
                    TAG,
                    "New track identity unresolved; freezing previous sender clock: " +
                        "videoId=${previous?.mediaId ?: "<none>"}",
                )
                sendMessage(aid, "onStateChange", payload)
            }
        }

        val confirmedSnapshot = snapshotWithConfirmedIdentity(snapshot)
        val mediaChanged = previous == null ||
            previous.mediaId != confirmedSnapshot.mediaId ||
            previous.title != snapshot.title ||
            previous.artist != snapshot.artist ||
            previous.album != snapshot.album ||
            previous.durationMs != snapshot.durationMs ||
            previous.queueIndex != snapshot.queueIndex ||
            previous.queueSize != snapshot.queueSize
        val stateChanged = previous == null || previous.playbackState != snapshot.playbackState
        val actionsChanged = previous == null || previous.actions != snapshot.actions
        val positionChanged = previous == null ||
            abs(previous.positionMs - snapshot.positionMs) >= POSITION_CHANGE_THRESHOLD_MS

        if (trackChanged) {
            Log.i(
                TAG,
                "Local track changed: title=${snapshot.title.take(80)} mediaId=${snapshot.mediaId.ifBlank { "<unresolved>" }} " +
                    "queue=${snapshot.queueIndex}/${snapshot.queueSize}",
            )
        }

        // A track transition must publish its identity before a position-only state update. If
        // MediaSession has not exposed a usable id yet, hold both messages until the resolver can
        // identify the new track; otherwise the sender advances the old song's seek bar.
        if (refreshPlaylist && currentVideoConfirmed &&
            currentVideoId?.let(::playlistContextMatches) == true
        ) {
            pendingPlaylistNotification = false
            sendPlaylist(aid)
        } else {
            sendPendingPlaylistChange(aid)
        }
        if (force || mediaChanged || stateChanged) sendNowPlaying(aid, snapshot)
        if (force || stateChanged || positionChanged) {
            if (currentVideoConfirmed) queueStateChange(aid)
        }
        if (force || mediaChanged || actionsChanged) sendHasPreviousNextChanged(aid, snapshot)

        lastMediaSnapshot = confirmedSnapshot
        prepareRqEnd(snapshot)
    }

    @Synchronized
    private fun prepareRqEnd(snapshot: MediaSnapshot) {
        val index = currentIndex
        val next = if (currentVideoConfirmed && senderExpectedVideoId == null &&
            currentListId?.startsWith("RQ", ignoreCase = true) == true &&
            index != null && index >= 0 && currentVideoIds.getOrNull(index) == currentVideoId
        ) currentVideoIds.getOrNull(index + 1)?.takeUnless { it == currentVideoId } else null
        if (endPoll?.isDone == false) return
        val plan = rqEndMonitor.update(next, snapshot.playing, snapshot.durationMs, snapshot.positionMs)
        plan.prefetch?.let { id ->
            identityResolverExecutor.execute {
                if (running.get()) YouTubeMusicTrackResolver.expectedTrack(id, cacheMiss = false)
            }
        }
        if (plan.poll) {
            endPoll = mediaSyncExecutor.schedule({
                synchronized(this) {
                    endPoll = null
                    runCatching { publishMediaState(null, force = false) }
                        .onFailure { Log.w(TAG, "End-of-track sync failed", it) }
                }
            }, 100L, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    private fun redirectDivergentRqTransition(
        snapshot: MediaSnapshot,
        previous: MediaSnapshot?,
    ): Boolean {
        if (senderExpectedVideoId != null || currentListId?.startsWith("RQ", ignoreCase = true) != true) return false
        val targetId = playlistVideoIdFromSnapshot(snapshot, previous) ?: return false
        if (targetId == currentVideoId || targetId == snapshot.mediaId) return false
        val targetIndex = currentVideoIds.indexOf(targetId).takeIf { it >= 0 } ?: return false
        val key = "${currentListId}:$targetIndex:$targetId:${identityKey(snapshot)}"
        if (rqTransitionInspectionKey == key) return true
        rqTransitionInspectionKey = key
        val listId = currentListId
        // Missing native IDs are not evidence of a different song. Inspect the exact target off
        // the sync thread before issuing another playback command.
        identityResolverExecutor.execute {
            val metadata = YouTubeMusicTrackResolver.expectedTrack(targetId)
            runCatching {
                mediaSyncExecutor.execute inspection@{
                    synchronized(this) {
                        try {
                            if (!running.get() || rqTransitionInspectionKey != key ||
                                senderExpectedVideoId != null || currentListId != listId ||
                                currentVideoIds.getOrNull(targetIndex) != targetId ||
                                lastMediaSnapshot != previous
                            ) return@inspection
                            val fresh = MediaSessionBridge.snapshot(appContext)
                            if (!sameTrack(snapshot, fresh) || fresh.queueIndex != snapshot.queueIndex ||
                                fresh.queueWindow != snapshot.queueWindow || metadata == null
                            ) return@inspection
                            if (expectedTrackMatches(metadata, fresh)) {
                                YouTubeMediaIdentityStore.rememberResolved(appContext, targetId,
                                    fresh.title, fresh.artist, fresh.durationMs)
                                setCurrentVideo(targetId)
                                currentVideoConfirmed = true
                                currentIndex = targetIndex
                                lastMediaSnapshot = fresh.copy(mediaId = targetId)
                                Log.i(TAG, "Exact next item verified; no playback redispatch: videoId=$targetId")
                                requestMediaSync(aid = null, force = true, delayMs = 0)
                            } else if (expectedTrackConflicts(metadata, fresh)) {
                                dispatchRqCorrection(fresh, targetId, targetIndex)
                            }
                        } finally {
                            if (rqTransitionInspectionKey == key) rqTransitionInspectionKey = null
                        }
                    }
                }
            }.onFailure { synchronized(this) { if (rqTransitionInspectionKey == key) rqTransitionInspectionKey = null } }
        }
        return true
    }

    @Synchronized
    private fun dispatchRqCorrection(snapshot: MediaSnapshot, targetId: String, targetIndex: Int): Boolean {
        val baseline = snapshot
        val url = buildMusicUrl(targetId, currentListId, targetIndex, currentCtt, currentParams)
        Log.i(TAG, "RQ local queue advanced; requesting sender item: videoId=$targetId index=$targetIndex " +
            "localTitle=${snapshot.title.take(80)}")
        if (!MediaSessionBridge.execute(appContext, RemoteMediaCommand.PlayFromUrl(url))) {
            Log.w(TAG, "RQ next-item correction rejected: videoId=$targetId")
            return false
        }
        senderSelectionBaseline = baseline
        senderSelectionWasSameVideo = false
        senderSelectionCommandAccepted = true
        senderSelectionRequiresTransition = true
        senderExpectedVideoId = targetId
        senderSelectionDeadlineMs = SystemClock.elapsedRealtime() + SENDER_SELECTION_GUARD_MS
        clearSenderSelectionSeek()
        setCurrentVideo(targetId)
        currentVideoConfirmed = false
        currentIndex = targetIndex
        requestMediaSync(aid = null, force = true, delayMs = 450)
        return true
    }

    private fun normalizeTrackText(value: String): String = value.trim().lowercase()

    private fun snapshotForOutgoing(snapshot: MediaSnapshot): MediaSnapshot {
        val targetVideoId = senderSelectionSeekVideoId
        val targetPositionMs = senderSelectionPositionMs
        if (!currentVideoConfirmed || targetVideoId == null || targetPositionMs == null ||
            currentVideoId != targetVideoId
        ) {
            return snapshot
        }

        val target = if (snapshot.durationMs > 0L) {
            targetPositionMs.coerceIn(0L, snapshot.durationMs)
        } else {
            targetPositionMs.coerceAtLeast(0L)
        }
        // Only replace a clearly stale end position. A live MediaSession position that has already
        // advanced from the requested start should continue to drive the sender's clock.
        return if (snapshot.positionMs > target + SELECTION_POSITION_STALE_THRESHOLD_MS) {
            snapshot.copy(positionMs = target)
        } else {
            snapshot
        }
    }

    // Callers reconcile identity once before publishing. Repeating syncCurrentVideo here with the
    // same pre-confirmation snapshot clears a just-confirmed sender selection: its raw mediaId is
    // still empty and lastMediaSnapshot still describes the previous song. Catalog fallback then
    // publishes another edition of the same title, causing the sender to insert a duplicate item.
    private fun sendNowPlaying(aid: Int?, snapshot: MediaSnapshot) {
        if (!currentVideoConfirmed && snapshot.title.isNotBlank()) {
            scheduleIdentityResolution(snapshot)
        }

        val videoId = currentVideoId?.takeIf { currentVideoConfirmed }
        if (videoId == null) {
            // Do not send a half-populated nowPlaying object while a non-empty MediaSession is
            // transitioning. The sender otherwise keeps the previous title/artwork but accepts
            // the new position. A genuinely empty/stopped session may still be cleared normally.
            if (!snapshot.available || snapshot.title.isBlank() ||
                snapshot.playbackState == PlaybackState.STATE_NONE ||
                snapshot.playbackState == PlaybackState.STATE_STOPPED
            ) {
                sendMessage(aid, "nowPlaying", emptyMap())
            } else {
                Log.i(
                    TAG,
                    "nowPlaying deferred: title=${snapshot.title.take(80)} " +
                        "mediaId=${snapshot.mediaId.ifBlank { "<unresolved>" }} " +
                        "queue=${snapshot.queueIndex}/${snapshot.queueSize}",
                )
            }
            return
        }

        val outgoingSnapshot = snapshotForOutgoing(snapshot)
        val state = loungePlayerState(outgoingSnapshot)
        val durationSeconds = outgoingSnapshot.durationMs / 1000.0
        val payload = linkedMapOf<String, Any>(
            "currentTime" to (outgoingSnapshot.positionMs / 1000.0),
            "duration" to durationSeconds,
            "loadedTime" to if (state == 1 || state == 2 || state == 3) durationSeconds else 0,
            "videoId" to videoId,
            "state" to state,
            "seekableStartTime" to 0,
            "seekableEndTime" to durationSeconds,
            "cpn" to currentCpn,
        )

        if (playlistContextMatches(videoId)) {
            currentListId?.let { payload["listId"] = it }
            currentIndex?.let { payload["currentIndex"] = it }
            currentCtt?.let { payload["ctt"] = it }
            currentParams?.let { payload["params"] = it }
        }
        val payloadListId = payload["listId"] ?: "<none>"
        val payloadIndex = payload["currentIndex"] ?: -1
        Log.i(
            TAG,
            "nowPlaying queued: videoId=$videoId listId=$payloadListId " +
                "index=$payloadIndex title=${outgoingSnapshot.title.take(80)} " +
                "positionMs=${outgoingSnapshot.positionMs}",
        )
        sendMessage(aid, "nowPlaying", payload)
    }

    @Synchronized
    private fun syncCurrentVideo(
        snapshot: MediaSnapshot,
        invalidateWhenMissing: Boolean = false,
        previousSnapshot: MediaSnapshot? = lastMediaSnapshot,
    ) {
        val expected = senderExpectedVideoId
            ?.takeIf { SystemClock.elapsedRealtime() <= senderSelectionDeadlineMs }
        if (senderExpectedVideoId != null && expected == null) {
            senderExpectedVideoId = null
            senderSelectionDeadlineMs = 0L
            senderSelectionBaseline = null
            senderSelectionCommandAccepted = false
            senderSelectionRequiresTransition = false
            clearSenderSelectionSeek()
            if (!currentVideoConfirmed) clearCurrentVideoIdentity(clearIndex = false)
        }

        val playlistResolved = playlistVideoIdFromSnapshot(snapshot, previousSnapshot)
        val directResolved = snapshot.mediaId
            .takeIf(YOUTUBE_VIDEO_ID::matches)
            ?.takeUnless { candidate ->
                invalidateWhenMissing &&
                    previousSnapshot != null &&
                    previousSnapshot.mediaId == candidate &&
                    trackIdentityChanged(previousSnapshot, snapshot)
            }

        if (expected != null) {
            // The old native queue can have the same size and index as the new sender queue.
            // Its positional mapping is not evidence that the requested song has started.
            if (pendingSelectionConfirmed(
                    expected, directResolved,
                )
            ) {
                senderExpectedVideoId = null
                senderSelectionDeadlineMs = 0L
                senderSelectionBaseline = null
                senderSelectionCommandAccepted = false
                senderSelectionRequiresTransition = false
                setCurrentVideo(expected)
                currentVideoConfirmed = true
                alignPlaylistContextForLocalVideo(expected, snapshot)
                YouTubeMediaIdentityStore.rememberResolved(
                    context = appContext,
                    videoId = expected,
                    title = snapshot.title,
                    artist = snapshot.artist,
                    durationMs = snapshot.durationMs,
                )
                if (directResolved == expected) {
                    Log.i(
                        TAG,
                        "Confirmed pending selection from verified video identity: " +
                            "videoId=$expected title=${snapshot.title.take(80)}",
                    )
                }
            }
            // While YouTube Music is still switching queues, the sender's setPlaylist videoId is
            // authoritative. Do not let lagging old MediaSession metadata overwrite it.
            return
        }

        if (playlistResolved != null) {
            setCurrentVideo(playlistResolved)
            currentVideoConfirmed = true
            // queueIndex is relative to YTM's exposed sliding window (normally zero after Next),
            // not the absolute Lounge playlist position.
            alignPlaylistContextForLocalVideo(playlistResolved, snapshot)
            return
        }

        if (directResolved != null) {
            // A catalog/cache result can describe a different edition of the *same* track. Once a
            // sliding-window transition has proved the Lounge item, do not let that result replace
            // the known item on a later sync of the unchanged local track.
            if (
                currentVideoConfirmed &&
                currentVideoId != directResolved &&
                currentVideoId != null &&
                playlistContextMatches(currentVideoId!!) &&
                previousSnapshot != null &&
                !trackIdentityChanged(previousSnapshot, snapshot)
            ) return
            setCurrentVideo(directResolved)
            currentVideoConfirmed = true
            alignPlaylistContextForLocalVideo(directResolved, snapshot)
        } else if (
            invalidateWhenMissing &&
            snapshot.title.isNotBlank() &&
            (!currentVideoConfirmed || previousSnapshot?.let { trackIdentityChanged(it, snapshot) } == true)
        ) {
            clearCurrentVideoIdentity(clearIndex = false)
        }
    }

    private fun pendingSelectionTrackTransitioned(
        snapshot: MediaSnapshot,
        previousSnapshot: MediaSnapshot?,
    ): Boolean {
        if (!snapshot.available || snapshot.title.isBlank()) return false
        val baseline = senderSelectionBaseline ?: previousSnapshot ?: return false
        if (trackIdentityChanged(baseline, snapshot)) return true
        // A new selection can reset the old player's clock before its metadata changes.
        // Only a previously confirmed selection of this same video may use a clock reset
        // as acknowledgement; otherwise wait for track/queue identity to change.
        if (senderSelectionWasSameVideo &&
            selectionRestartObserved(baseline, snapshot, senderSelectionPositionMs)
        ) return true
        return baseline.title.isBlank() && baseline.mediaId.isBlank() && snapshot.queueSize > 0
    }

    private fun playlistVideoIdFromSnapshot(
        snapshot: MediaSnapshot,
        previousSnapshot: MediaSnapshot?,
    ): String? {
        val ids = currentVideoIds
        if (currentListId == null || ids.isEmpty()) return null
        if (snapshot.queueSize > 1 && snapshot.queueSize == ids.size) {
            return ids.getOrNull(snapshot.queueIndex)
        }

        // A media queue window is not the full Lounge queue. When it advances, map the proven
        // window shift onto the current absolute Lounge index instead of searching a potentially
        // different YouTube catalog edition of the same title.
        val absoluteIndex = currentIndex ?: return null
        val currentId = currentVideoId ?: return null
        if (!currentVideoConfirmed || ids.getOrNull(absoluteIndex) != currentId) return null
        val previous = previousSnapshot ?: return null
        // previous.mediaId is the verified absolute context remembered after the preceding sync.
        // Without it, a repeated sync of the same new window could advance the index twice.
        if (previous.mediaId != currentId) return null

        // Recent YTM builds can retain all 25 queue rows and advance activeQueueItemId within that
        // fixed window. Map the proven relative move onto Lounge's absolute queue before falling
        // back to the older sliding-window overlap detector.
        val fixedWindowMove = MediaQueueWindowShift.fixedWindowMove(
            previous = previous.queueWindow,
            current = snapshot.queueWindow,
            previousIndex = previous.queueIndex,
            currentIndex = snapshot.queueIndex,
        )
        if (fixedWindowMove != null) {
            val resolvedIndex = absoluteIndex + fixedWindowMove
            val resolved = ids.getOrNull(resolvedIndex)
            if (resolved != null) {
                Log.i(
                    TAG,
                    "Resolved local track from fixed MediaSession queue: videoId=$resolved " +
                        "index=$resolvedIndex move=$fixedWindowMove",
                )
                return resolved
            }
        }

        val shift = MediaQueueWindowShift.forwardShift(previous.queueWindow, snapshot.queueWindow) ?: return null
        val resolved = ids.getOrNull(absoluteIndex + shift) ?: return null
        Log.i(
            TAG,
            "Resolved local track from MediaSession queue shift: videoId=$resolved " +
                "index=${absoluteIndex + shift} shift=$shift",
        )
        return resolved
    }

    @Synchronized
    private fun alignPlaylistContextForLocalVideo(videoId: String, snapshot: MediaSnapshot) {
        val ids = currentVideoIds
        if (currentListId == null) return

        if (ids.isNotEmpty()) {
            val matchedIndex = ids.indexOf(videoId)
            if (matchedIndex >= 0) {
                currentIndex = matchedIndex
                return
            }

            // The sender can rebuild its queue with a partial/different ordering while the local
            // MediaSession is settling. Keep the list id, but leave the index untouched so a later
            // update can re-align it; playlistContextMatches() will prevent an unrelated list
            // position from being echoed in the meantime.
            return
        }

        if (snapshot.queueIndex >= 0) currentIndex = snapshot.queueIndex
    }

    @Synchronized
    private fun playlistContextMatches(videoId: String): Boolean {
        val listId = currentListId ?: return false
        if (listId.isBlank()) return false
        val ids = currentVideoIds
        val index = currentIndex
        return when {
            ids.isEmpty() -> true
            index != null -> ids.getOrNull(index) == videoId
            else -> ids.contains(videoId)
        }
    }

    private fun snapshotWithConfirmedIdentity(snapshot: MediaSnapshot): MediaSnapshot =
        currentVideoId
            ?.takeIf { currentVideoConfirmed && YOUTUBE_VIDEO_ID.matches(it) }
            ?.let { snapshot.copy(mediaId = it) }
            ?: snapshot

    /**
     * Android sometimes gives us the new title/artist but no usable videoId. Resolve that identity
     * off the media-sync thread, then re-check the live track before publishing it. This prevents a
     * slow catalog response for track A from overwriting track B after a rapid skip.
     */
    private fun scheduleIdentityResolution(snapshot: MediaSnapshot) {
        if (!running.get() || !observingPlayback() || snapshot.title.isBlank()) return
        if (currentVideoConfirmed && YOUTUBE_VIDEO_ID.matches(snapshot.mediaId)) return

        val key = identityKey(snapshot)
        synchronized(this) {
            if (pendingIdentityKey == key) return
            pendingIdentityKey = key
        }

        identityResolverExecutor.execute {
            try {
                var candidateSnapshot = snapshot
                repeat(IDENTITY_RESOLUTION_ATTEMPTS) { attempt ->
                    if (!running.get() || !observingPlayback()) return@execute

                    val requestedId = senderExpectedVideoId
                    val requestedMetadata = requestedId?.let(YouTubeMusicTrackResolver::expectedTrack)
                    val videoId = if (requestedId != null) {
                        requestedMetadata?.takeIf { expectedTrackMatches(it, candidateSnapshot) }?.videoId
                    } else YouTubeMusicTrackResolver.resolve(candidateSnapshot, forceRefresh = attempt > 0)
                    if (videoId != null) {
                        synchronized(this) {
                            val fresh = MediaSessionBridge.snapshot(appContext)
                            if (!sameTrack(candidateSnapshot, fresh) ||
                                senderExpectedVideoId != requestedId ||
                                (requestedId != null && requestedMetadata?.let { expectedTrackMatches(it, fresh) } != true)
                            ) {
                                Log.i(
                                    TAG,
                                    "Discarded catalog identity for superseded track: ${candidateSnapshot.title.take(80)}",
                                )
                                return@execute
                            }

                            val expected = senderExpectedVideoId
                                ?.takeIf { SystemClock.elapsedRealtime() <= senderSelectionDeadlineMs }
                            if (expected != null && videoId != expected) {
                                Log.i(
                                    TAG,
                                    "Catalog identity does not match pending selection: " +
                                        "expected=$expected resolved=$videoId title=${fresh.title.take(80)}",
                                )
                            } else if (
                                currentVideoConfirmed &&
                                currentVideoId != null &&
                                currentVideoId != videoId
                            ) {
                                Log.i(
                                    TAG,
                                    "Discarded catalog identity for confirmed selection: " +
                                        "current=$currentVideoId resolved=$videoId title=${fresh.title.take(80)}",
                                )
                                return@execute
                            } else {
                                YouTubeMediaIdentityStore.rememberResolved(
                                    context = appContext,
                                    videoId = videoId,
                                    title = fresh.title,
                                    artist = fresh.artist,
                                    durationMs = fresh.durationMs,
                                )
                                val hydrated = MediaSessionBridge.snapshot(appContext)
                                if (hydrated.mediaId == videoId && sameTrack(candidateSnapshot, hydrated)) {
                                    syncCurrentVideo(
                                        hydrated,
                                        invalidateWhenMissing = true,
                                        previousSnapshot = lastMediaSnapshot,
                                    )
                                    setCurrentVideo(videoId)
                                    alignPlaylistContextForLocalVideo(videoId, hydrated)
                                    Log.i(
                                        TAG,
                                        "Resolved local track identity: ${hydrated.title.take(80)} -> $videoId",
                                    )
                                    sendPendingPlaylistChange(aid = null)
                                    sendNowPlaying(aid = null, snapshot = hydrated)
                                    sendHasPreviousNextChanged(aid = null, snapshot = hydrated)
                                    if (currentVideoConfirmed) queueStateChange(aid = null)
                                    synchronized(this) { lastMediaSnapshot = snapshotWithConfirmedIdentity(hydrated) }
                                    return@execute
                                }
                            }
                        }
                    }

                    if (attempt + 1 < IDENTITY_RESOLUTION_ATTEMPTS) {
                        sleepInterruptibly(IDENTITY_RETRY_DELAYS_MS[attempt])
                        val fresh = MediaSessionBridge.snapshot(appContext)
                        if (!sameTrack(candidateSnapshot, fresh)) {
                            Log.i(
                                TAG,
                                "Discarded catalog identity for superseded track: ${candidateSnapshot.title.take(80)}",
                            )
                            return@execute
                        }
                        candidateSnapshot = fresh
                    }
                }
                Log.i(TAG, "Unable to resolve local track identity: ${candidateSnapshot.title.take(80)}")
            } finally {
                synchronized(this) {
                    if (pendingIdentityKey == key) pendingIdentityKey = null
                }
            }
        }
    }

    private fun identityKey(snapshot: MediaSnapshot): String =
        "${normalizeTrackText(snapshot.title)}|${normalizeTrackText(snapshot.artist)}|${snapshot.durationMs / 1000L}"

    private fun sameTrack(expected: MediaSnapshot, current: MediaSnapshot): Boolean {
        if (normalizeTrackText(expected.title) != normalizeTrackText(current.title)) return false
        val expectedArtist = normalizeTrackText(expected.artist)
        val currentArtist = normalizeTrackText(current.artist)
        if (expectedArtist.isNotBlank() && currentArtist.isNotBlank() && expectedArtist != currentArtist) return false
        if (expected.durationMs > 0L && current.durationMs > 0L) {
            if (abs(expected.durationMs - current.durationMs) > TRACK_DURATION_TOLERANCE_MS) return false
        }
        return true
    }

    private fun queueStateChange(aid: Int?) {
        if (!sessionReady || !running.get() || !observingPlayback()) return
        if (aid != null) {
            synchronized(this) {
                pendingStateAid = pendingStateAid?.let { maxOf(it, aid) } ?: aid
            }
        }
        stateSyncDirty.set(true)
        startStateSyncDrain()
    }

    @Synchronized
    private fun cancelPendingStateResyncForSelection() {
        stateResyncGeneration += 1L
    }

    private fun startStateSyncDrain() {
        if (!stateSyncQueued.compareAndSet(false, true)) return
        sendExecutor.execute {
            try {
                while (
                    sessionReady &&
                    running.get() &&
                    observingPlayback() &&
                    stateSyncDirty.getAndSet(false)
                ) {
                    val responseAid = synchronized(this) {
                        pendingStateAid.also { pendingStateAid = null }
                    }
                    val freshSnapshot = MediaSessionBridge.snapshot(appContext)
                    // A position-only update must not infer a new video from the queue index.
                    // That would bypass publishMediaState's RQ transition correction and pair the
                    // sender's next video id with a different local autoplay track.
                    val payload = synchronized(this) {
                        val confirmed = lastMediaSnapshot
                        if (canPublishPositionState(currentVideoConfirmed, confirmed, freshSnapshot)) {
                            stateChangePayload(freshSnapshot)
                        } else null
                    }
                    if (payload == null) {
                        requestMediaSync(responseAid, force = false, delayMs = 0)
                        continue
                    }
                    sendMessageNow(
                        responseAid,
                        "onStateChange",
                        payload,
                    )
                }
            } finally {
                stateSyncQueued.set(false)
                if (stateSyncDirty.get() && sessionReady && running.get() && observingPlayback()) {
                    startStateSyncDrain()
                }
            }
        }
    }

    /** Once playback sync starts, sender presence is independent of receiver playback state. */
    private fun observingPlayback(): Boolean = senderConnected || mediaSyncFuture != null

    private fun stateChangePayload(snapshot: MediaSnapshot): Map<String, Any> {
        val outgoingSnapshot = snapshotForOutgoing(snapshot)
        val state = loungePlayerState(outgoingSnapshot)
        val durationSeconds = outgoingSnapshot.durationMs / 1000.0
        val payload = linkedMapOf<String, Any>(
            "state" to state,
            "currentTime" to (outgoingSnapshot.positionMs / 1000.0),
            "duration" to durationSeconds,
            "loadedTime" to if (state == 1 || state == 2 || state == 3) durationSeconds else 0,
            "seekableStartTime" to 0,
            "seekableEndTime" to durationSeconds,
            "cpn" to currentCpn,
        )
        val videoId = currentVideoId?.takeIf { currentVideoConfirmed }
        if (videoId != null) {
            payload["videoId"] = videoId
            if (playlistContextMatches(videoId)) {
                currentListId?.let { payload["listId"] = it }
                currentIndex?.let { payload["currentIndex"] = it }
            }
        }
        return payload
    }

    private fun sendHasPreviousNextChanged(aid: Int?, snapshot: MediaSnapshot) {
        sendMessage(
            aid,
            "onHasPreviousNextChanged",
            mapOf(
                "hasPrevious" to (snapshot.actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L),
                "hasNext" to (snapshot.actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L),
            ),
        )
    }

    private fun loungePlayerState(snapshot: MediaSnapshot): Int = when {
        !snapshot.available -> -1
        snapshot.playbackState == PlaybackState.STATE_PLAYING -> 1
        snapshot.playbackState == PlaybackState.STATE_PAUSED -> 2
        snapshot.playbackState == PlaybackState.STATE_BUFFERING ||
            snapshot.playbackState == PlaybackState.STATE_CONNECTING -> 3
        snapshot.playbackState == PlaybackState.STATE_STOPPED -> 4
        else -> -1
    }

    @Synchronized
    private fun sendPendingPlaylistChange(aid: Int?) {
        val videoId = currentVideoId ?: return
        if (!pendingPlaylistNotification || !currentVideoConfirmed ||
            !playlistContextMatches(videoId)
        ) return
        pendingPlaylistNotification = false
        sendPlaylist(aid)
    }

    @Synchronized
    private fun sendPlaylist(aid: Int?) {
        val payload = loungePlaylistPayload(
            currentListId, currentVideoIds, currentVideoId, currentIndex, currentCtt, currentParams,
        )
        Log.i(TAG, "playlistModified queued: listId=${currentListId ?: "<none>"} " +
            "firstVideoId=${payload["firstVideoId"] ?: "<none>"} " +
            "videoId=${currentVideoId ?: "<none>"} index=${currentIndex ?: -1} " +
            "videoIds=${currentVideoIds.size}")
        sendMessage(aid, "playlistModified", payload)
    }

    private fun sendVolume(aid: Int?) {
        val audio = appContext.getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        sendMessage(
            aid,
            "onVolumeChanged",
            mapOf(
                "volume" to (current * 100.0 / max),
                "muted" to (current == 0),
            ),
        )
    }

    private fun sendMessage(aid: Int?, name: String, values: Map<String, Any>) {
        if (!sessionReady || !running.get()) return
        sendExecutor.execute { sendMessageNow(aid, name, values) }
    }

    private fun sendMessageNow(aid: Int?, name: String, values: Map<String, Any>) {
        if (!sessionReady || !running.get()) return
        runCatching {
            val form = linkedMapOf<String, String>(
                "count" to "1",
                "ofs" to outgoingOffset.getAndIncrement().toString(),
                "req0__sc" to name,
            )
            values.forEach { (key, value) ->
                form["req0_$key"] = when (value) {
                    is JSONObject, is JSONArray -> value.toString()
                    else -> value.toString()
                }
            }
            val url = "$URL_BIND?${bindParams.sendMessageQuery(aid)}"
            val response = LoungeHttp.postForm(url, form)
            check(response.code in 200..299) { "send message HTTP ${response.code}" }
            if (name == "nowPlaying") {
                val sentVideoId = values["videoId"] ?: "<none>"
                val sentListId = values["listId"] ?: "<none>"
                val sentIndex = values["currentIndex"] ?: -1
                Log.i(
                    TAG,
                    "nowPlaying sent: HTTP ${response.code} videoId=$sentVideoId " +
                        "listId=$sentListId index=$sentIndex",
                )
            }
        }.onFailure { Log.w(TAG, "Failed to send Lounge response $name", it) }
    }

    @Synchronized
    private fun setCurrentVideo(videoId: String) {
        if (videoId == currentVideoId) {
            currentVideoConfirmed = true
            return
        }
        currentVideoId = videoId
        currentCpn = newCpn()
        currentVideoConfirmed = true
    }

    @Synchronized
    private fun clearCurrentVideoIdentity(clearIndex: Boolean = true) {
        if (currentVideoId != null) {
            currentVideoId = null
            currentCpn = newCpn()
        }
        currentVideoConfirmed = false
        if (clearIndex) currentIndex = null
    }

    @Synchronized
    private fun clearPlaylistContext() {
        pendingPlaylistNotification = false
        currentListId = null
        currentVideoIds = emptyList()
        currentIndex = null
        currentCtt = null
        currentParams = null
    }

    @Synchronized
    private fun clearSenderSelectionSeek() {
        senderSelectionSeekVideoId = null
        senderSelectionPositionMs = null
        senderSelectionSeekApplied = false
    }

    @Synchronized
    private fun clearPlaybackContext() {
        clearCurrentVideoIdentity()
        clearPlaylistContext()
        senderExpectedVideoId = null
        senderSelectionDeadlineMs = 0L
        senderSelectionBaseline = null
        senderSelectionCommandAccepted = false
        senderSelectionRequiresTransition = false
        clearSenderSelectionSeek()
    }

    private fun buildMusicUrl(
        videoId: String,
        listId: String?,
        index: Int?,
        ctt: String?,
        params: String?,
    ): String = Uri.Builder()
        .scheme("https")
        .authority("music.youtube.com")
        .path("/watch")
        .appendQueryParameter("v", videoId)
        .apply {
            listId?.let { appendQueryParameter("list", it) }
            if (listId != null && index != null && index >= 0) {
                appendQueryParameter("index", index.toString())
            }
            ctt?.takeIf { it.isNotBlank() }?.let { appendQueryParameter("ctt", it) }
            params?.takeIf { it.isNotBlank() }?.let { appendQueryParameter("params", it) }
        }
        .build()
        .toString()

    private fun sleepInterruptibly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "YouTubeLoungeSession"
        private const val SCREEN_APP = "ytcr"
        private const val BASE = "https://www.youtube.com"
        private const val URL_GENERATE_SCREEN_ID = "$BASE/api/lounge/pairing/generate_screen_id?enable_screen_id_secret_generation=true"
        private const val URL_GET_LOUNGE_TOKEN = "$BASE/api/lounge/pairing/get_lounge_token_batch"
        private const val URL_REGISTER_PAIRING_CODE = "$BASE/api/lounge/pairing/register_pairing_code"
        private const val URL_BIND = "$BASE/api/lounge/bc/bind"
        private const val MEDIA_SYNC_INTERVAL_MS = 1_000L
        private const val STATE_RESYNC_COOLDOWN_MS = 4_000L
        private val STATE_RESYNC_RETRY_DELAYS_MS = longArrayOf(750L, 1_500L, 3_000L)
        private const val POSITION_CHANGE_THRESHOLD_MS = 400L
        private const val TRACK_DURATION_TOLERANCE_MS = 2_500L
        private const val SET_PLAYLIST_SEEK_DELAY_MS = 150L
        private const val SET_PLAYLIST_SEEK_RETRY_DELAY_MS = 150L
        private const val SELECTION_POSITION_OVERRIDE_MS = 1_500L
        private const val SELECTION_POSITION_STALE_THRESHOLD_MS = 1_000L
        private const val IDENTITY_RESOLUTION_ATTEMPTS = 3
        private const val RPC_IDLE_REBIND_TIMEOUTS = 3
        private const val RPC_FAILURE_REBIND_THRESHOLD = 3
        private val STALE_SESSION_HTTP_CODES = setOf(400, 401, 403, 404)
        private val IDENTITY_RETRY_DELAYS_MS = longArrayOf(500L, 1_000L)
        private val YOUTUBE_VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")

        private fun newCpn(): String = UUID.randomUUID()
            .toString()
            .replace("-", "")
            .take(16)
    }
}
