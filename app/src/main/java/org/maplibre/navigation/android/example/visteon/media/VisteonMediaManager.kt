package org.maplibre.navigation.android.example.visteon.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.maplibre.navigation.android.example.visteon.ble.BleStatusCode
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Centralized Android MediaSession integration for Visteon Dashboard.
 * Observes active media sessions via [MediaSessionManager], tracks STREAM_MUSIC volume,
 * extracts/caches bounded album artwork off the main thread, and dispatches validated
 * media transport & volume commands.
 */
object VisteonMediaManager {

    private val _mediaState = MutableStateFlow(VisteonMediaState())
    val mediaState: StateFlow<VisteonMediaState> = _mediaState.asStateFlow()

    private val _activeArtworkPreview = MutableStateFlow<Bitmap?>(null)
    val activeArtworkPreview: StateFlow<Bitmap?> = _activeArtworkPreview.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initialized = AtomicBoolean(false)
    private val artworkGeneration = AtomicLong(0L)

    @Volatile
    private var appContext: Context? = null

    private var mediaSessionManager: MediaSessionManager? = null
    private var audioManager: AudioManager? = null
    private var activeController: MediaController? = null
    private var activeTokenId: String? = null
    private var pendingSeek: PendingSeekState? = null
    private var pendingSeekTimeoutRunnable: Runnable? = null
    private var artworkJob: Job? = null
    private var lastArtworkSourceKey: String? = null

    private var sessionListenerRegistered = false

    private val activeSessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mainHandler.post {
            reconcileActiveControllers(controllers ?: emptyList())
        }
    }

    private val activeControllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val mapped = mapPlaybackState(state?.state)
            if (mapped == MediaPlaybackState.STOPPED ||
                mapped == MediaPlaybackState.ERROR ||
                mapped == MediaPlaybackState.UNAVAILABLE
            ) {
                refreshActiveSessions()
            } else {
                publishStateFromActiveController()
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishStateFromActiveController()
        }

        override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) {
            publishStateFromActiveController()
        }

        override fun onSessionDestroyed() {
            Timber.d("Active MediaSession destroyed; clearing and refreshing active sessions")
            detachActiveControllerLocked()
            refreshActiveSessions()
        }
    }

    private val volumeObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            refreshVolumeState()
        }
    }

    private val volumeBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (streamType == -1 || streamType == AudioManager.STREAM_MUSIC) {
                    refreshVolumeState()
                }
            }
        }
    }

    fun init(context: Context) {
        val app = context.applicationContext
        this.appContext = app
        if (mediaSessionManager == null) {
            mediaSessionManager = app.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        }
        if (audioManager == null) {
            audioManager = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }

        if (initialized.compareAndSet(false, true)) {
            registerVolumeObservers(app)
            Timber.d("VisteonMediaManager initialized")
        }
        onNotificationAccessChanged()
    }

    fun onNotificationAccessChanged() {
        val ctx = appContext ?: return
        val hasAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)
        if (!hasAccess) {
            unregisterSessionListenerLocked()
            detachActiveControllerLocked()
            clearArtworkState()
            _mediaState.value = VisteonMediaState.unavailable(
                hasPermission = false,
                volume = readCurrentVolume(),
                maxVol = readMaxVolume()
            )
            return
        }

        ensureSessionListenerRegistered()
        refreshActiveSessions()
    }

    fun refreshActiveSessions() {
        val ctx = appContext ?: return
        val hasAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)
        if (!hasAccess) {
            onNotificationAccessChanged()
            return
        }

        ensureSessionListenerRegistered()
        val mgr = mediaSessionManager ?: return
        val controllers = try {
            mgr.getActiveSessions(VisteonNotificationListenerService.componentName(ctx))
        } catch (se: SecurityException) {
            Timber.w(se, "MediaSession access denied (notification listener permission revoked)")
            onNotificationAccessChanged()
            return
        }
        mainHandler.post {
            reconcileActiveControllers(controllers)
        }
    }

    fun getPreparedArtwork(artworkId: String): PreparedArtwork? {
        return VisteonArtworkProcessor.getCached(artworkId)
    }

    // ---- Media Transport & Volume Command Execution ----

    fun play(): MediaCommandExecutionResult = executeTransportAction("MEDIA_PLAY") { controller, state ->
        if (!state.supportedActions.canPlay) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.UNSUPPORTED_COMMAND,
                message = "Active media session does not support PLAY",
                playbackState = state.playbackState
            )
        }
        controller.transportControls.play()
        MediaCommandExecutionResult(
            dispatched = true,
            confirmedStateChanged = false,
            code = BleStatusCode.OK,
            message = "PLAY dispatched to ${state.appName ?: state.sourcePackage ?: "player"}",
            playbackState = state.playbackState
        )
    }

    fun pause(): MediaCommandExecutionResult = executeTransportAction("MEDIA_PAUSE") { controller, state ->
        if (!state.supportedActions.canPause) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.UNSUPPORTED_COMMAND,
                message = "Active media session does not support PAUSE",
                playbackState = state.playbackState
            )
        }
        controller.transportControls.pause()
        MediaCommandExecutionResult(
            dispatched = true,
            confirmedStateChanged = false,
            code = BleStatusCode.OK,
            message = "PAUSE dispatched to ${state.appName ?: state.sourcePackage ?: "player"}",
            playbackState = state.playbackState
        )
    }

    fun next(): MediaCommandExecutionResult = executeTransportAction("MEDIA_NEXT") { controller, state ->
        if (!state.supportedActions.canNext) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.UNSUPPORTED_COMMAND,
                message = "Active media session does not support NEXT",
                playbackState = state.playbackState
            )
        }
        controller.transportControls.skipToNext()
        MediaCommandExecutionResult(
            dispatched = true,
            confirmedStateChanged = false,
            code = BleStatusCode.OK,
            message = "NEXT dispatched to ${state.appName ?: state.sourcePackage ?: "player"}",
            playbackState = state.playbackState
        )
    }

    fun previous(): MediaCommandExecutionResult = executeTransportAction("MEDIA_PREV") { controller, state ->
        if (!state.supportedActions.canPrevious) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.UNSUPPORTED_COMMAND,
                message = "Active media session does not support PREV",
                playbackState = state.playbackState
            )
        }
        controller.transportControls.skipToPrevious()
        MediaCommandExecutionResult(
            dispatched = true,
            confirmedStateChanged = false,
            code = BleStatusCode.OK,
            message = "PREV dispatched to ${state.appName ?: state.sourcePackage ?: "player"}",
            playbackState = state.playbackState
        )
    }

    fun seekTo(positionMs: Long): MediaCommandExecutionResult = executeTransportAction("MEDIA_SEEK") { controller, state ->
        if (positionMs < 0L) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.MALFORMED_REQUEST,
                message = "Seek position must be >= 0 ms",
                playbackState = state.playbackState
            )
        }
        if (!state.supportedActions.canSeek) {
            return@executeTransportAction MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.UNSUPPORTED_COMMAND,
                message = "Active media session does not support SEEK",
                playbackState = state.playbackState
            )
        }
        val clampedPos = state.durationMs?.takeIf { it > 0L }?.let { minOf(positionMs, it) } ?: positionMs
        val nowElapsed = SystemClock.elapsedRealtime()
        val trackKey = buildTrackKey(state.sourcePackage, state.title, state.album)
        armPendingSeek(clampedPos, nowElapsed, activeTokenId, trackKey)

        // Optimistically update anchor immediately so SeekBar/timer never snaps back while player seeks
        _mediaState.value = state.copy(
            positionMs = clampedPos,
            positionTimestampMs = nowElapsed,
            timestampMs = System.currentTimeMillis()
        )
        controller.transportControls.seekTo(clampedPos)
        MediaCommandExecutionResult(
            dispatched = true,
            confirmedStateChanged = false,
            code = BleStatusCode.OK,
            message = "SEEK to ${clampedPos}ms dispatched",
            playbackState = state.playbackState
        )
    }

    fun volumeUp(): MediaCommandExecutionResult {
        val am = audioManager ?: return volumeUnavailableResult()
        val before = readCurrentVolume()
        val maxVol = readMaxVolume()
        return try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            refreshVolumeState()
            val after = readCurrentVolume()
            MediaCommandExecutionResult(
                dispatched = true,
                confirmedStateChanged = after != before,
                code = BleStatusCode.OK,
                message = "Media volume=$after/$maxVol",
                playbackState = _mediaState.value.playbackState,
                currentVolume = after,
                maxVolume = maxVol
            )
        } catch (se: SecurityException) {
            MediaCommandExecutionResult(false, false, BleStatusCode.INVALID_STATE, "Volume change blocked: ${se.message}")
        }
    }

    fun volumeDown(): MediaCommandExecutionResult {
        val am = audioManager ?: return volumeUnavailableResult()
        val before = readCurrentVolume()
        val maxVol = readMaxVolume()
        return try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            refreshVolumeState()
            val after = readCurrentVolume()
            MediaCommandExecutionResult(
                dispatched = true,
                confirmedStateChanged = after != before,
                code = BleStatusCode.OK,
                message = "Media volume=$after/$maxVol",
                playbackState = _mediaState.value.playbackState,
                currentVolume = after,
                maxVolume = maxVol
            )
        } catch (se: SecurityException) {
            MediaCommandExecutionResult(false, false, BleStatusCode.INVALID_STATE, "Volume change blocked: ${se.message}")
        }
    }

    fun setVolume(targetVolume: Int): MediaCommandExecutionResult {
        val am = audioManager ?: return volumeUnavailableResult()
        val maxVol = readMaxVolume()
        if (targetVolume !in 0..maxVol) {
            return MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.MALFORMED_REQUEST,
                message = "Volume $targetVolume out of range (0..$maxVol)",
                playbackState = _mediaState.value.playbackState,
                currentVolume = readCurrentVolume(),
                maxVolume = maxVol
            )
        }
        val before = readCurrentVolume()
        return try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
            refreshVolumeState()
            val after = readCurrentVolume()
            MediaCommandExecutionResult(
                dispatched = true,
                confirmedStateChanged = after != before || after == targetVolume,
                code = BleStatusCode.OK,
                message = "Media volume set to $after/$maxVol",
                playbackState = _mediaState.value.playbackState,
                currentVolume = after,
                maxVolume = maxVol
            )
        } catch (se: SecurityException) {
            MediaCommandExecutionResult(false, false, BleStatusCode.INVALID_STATE, "Set volume blocked: ${se.message}")
        }
    }

    private fun executeTransportAction(
        commandName: String,
        action: (MediaController, VisteonMediaState) -> MediaCommandExecutionResult
    ): MediaCommandExecutionResult {
        val ctx = appContext
        if (ctx == null || !VisteonNotificationListenerService.hasNotificationAccess(ctx)) {
            return MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.INVALID_STATE,
                message = "$commandName rejected: Notification Access permission required"
            )
        }
        val controller = activeController
        val state = _mediaState.value
        if (controller == null || !state.isSessionActive) {
            return MediaCommandExecutionResult(
                dispatched = false,
                confirmedStateChanged = false,
                code = BleStatusCode.INVALID_STATE,
                message = "$commandName rejected: no active media session"
            )
        }
        return action(controller, state)
    }

    private fun reconcileActiveControllers(controllers: List<MediaController>) {
        val candidates = controllers.mapNotNull { controller ->
            try {
                val pb = controller.playbackState
                val meta = controller.metadata
                val pbEnum = mapPlaybackState(pb?.state)
                val hasMeta = meta != null && (
                    !meta.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
                        !meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).isNullOrBlank() ||
                        !meta.getString(MediaMetadata.METADATA_KEY_ARTIST).isNullOrBlank()
                    )
                MediaSessionSelector.SessionCandidate(
                    tokenId = controller.sessionToken.toString(),
                    packageName = controller.packageName ?: "",
                    playbackState = pbEnum,
                    hasMetadata = hasMeta,
                    lastUpdateMs = pb?.lastPositionUpdateTime ?: 0L
                )
            } catch (e: RuntimeException) {
                Timber.w(e, "Skipping inaccessible or dead MediaController during reconciliation")
                null
            }
        }

        val best = MediaSessionSelector.selectBestSession(candidates, activeTokenId)
        val bestController = best?.let { sel ->
            controllers.firstOrNull {
                runCatching { it.sessionToken.toString() == sel.tokenId }.getOrDefault(false)
            }
        }

        if (bestController == null) {
            detachActiveControllerLocked()
            clearArtworkState()
            val ctx = appContext
            val hasAccess = ctx != null && VisteonNotificationListenerService.hasNotificationAccess(ctx)
            _mediaState.value = VisteonMediaState.unavailable(
                hasPermission = hasAccess,
                volume = readCurrentVolume(),
                maxVol = readMaxVolume()
            )
            return
        }

        val newTokenId = bestController.sessionToken.toString()
        if (newTokenId != activeTokenId || activeController !== bestController) {
            detachActiveControllerLocked()
            activeController = bestController
            activeTokenId = newTokenId
            bestController.registerCallback(activeControllerCallback, mainHandler)
        }
        publishStateFromActiveController()
    }

    private fun publishStateFromActiveController() {
        val ctx = appContext ?: return
        val controller = activeController ?: return
        val hasAccess = VisteonNotificationListenerService.hasNotificationAccess(ctx)
        if (!hasAccess) {
            onNotificationAccessChanged()
            return
        }
        val meta: MediaMetadata?
        val pb: PlaybackState?
        val pkg: String?
        try {
            meta = controller.metadata
            pb = controller.playbackState
            pkg = controller.packageName
        } catch (e: RuntimeException) {
            Timber.w(e, "Active MediaController invalidated during read; refreshing sessions")
            detachActiveControllerLocked()
            refreshActiveSessions()
            return
        }

        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0L }

        val mappedState = mapPlaybackState(pb?.state)
        val actionsMask = pb?.actions ?: 0L
        val supportedActions = MediaSupportedActions(
            canPlay = (actionsMask and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) != 0L,
            canPause = (actionsMask and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) != 0L,
            canNext = (actionsMask and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L,
            canPrevious = (actionsMask and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L,
            canSeek = (actionsMask and PlaybackState.ACTION_SEEK_TO) != 0L
        )

        val rawPosMs = pb?.position?.takeIf { it >= 0L }
        // PlaybackState.lastPositionUpdateTime is in SystemClock.elapsedRealtime() monotonic ms
        val rawPosTs = pb?.lastPositionUpdateTime?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        val speed = pb?.playbackSpeed
        val nowElapsed = SystemClock.elapsedRealtime()
        val trackKey = buildTrackKey(pkg, title, album)
        val resolved = VisteonMediaState.reconcilePlaybackAnchor(
            pending = pendingSeek,
            reportedPosMs = rawPosMs,
            reportedAnchorElapsedMs = rawPosTs,
            mappedState = mappedState,
            currentTokenId = activeTokenId,
            currentTrackKey = trackKey,
            nowElapsedRealtimeMs = nowElapsed
        )
        if (!resolved.keepPendingSeek) {
            clearPendingSeek()
        }
        val posMs = resolved.positionMs
        val posTs = resolved.positionTimestampMs

        val prev = _mediaState.value
        val sourceBitmap = VisteonArtworkProcessor.extractBitmap(meta)
        val artSourceKey = "${pkg.orEmpty()}|${title.orEmpty()}|${album.orEmpty()}|${sourceBitmap?.width}x${sourceBitmap?.height}|${sourceBitmap?.generationId}"

        val keepPrevArt = (sourceBitmap != null && artSourceKey == lastArtworkSourceKey)
        val newState = VisteonMediaState(
            hasNotificationAccess = hasAccess,
            isSessionActive = true,
            sourcePackage = pkg,
            appName = resolveAppLabel(ctx, pkg),
            title = title,
            artist = artist,
            album = album,
            playbackState = mappedState,
            positionMs = posMs,
            durationMs = durationMs,
            playbackSpeed = speed,
            positionTimestampMs = posTs,
            supportedActions = supportedActions,
            currentVolume = readCurrentVolume(),
            maxVolume = readMaxVolume(),
            artworkAvailable = if (sourceBitmap == null) false else if (keepPrevArt) prev.artworkAvailable else prev.artworkAvailable,
            artworkId = if (sourceBitmap == null) null else if (keepPrevArt) prev.artworkId else null,
            artworkWidth = if (sourceBitmap == null) null else if (keepPrevArt) prev.artworkWidth else null,
            artworkHeight = if (sourceBitmap == null) null else if (keepPrevArt) prev.artworkHeight else null,
            artworkSizeBytes = if (sourceBitmap == null) null else if (keepPrevArt) prev.artworkSizeBytes else null,
            timestampMs = System.currentTimeMillis()
        )
        _mediaState.value = newState

        if (sourceBitmap == null) {
            clearArtworkState()
        } else if (!keepPrevArt) {
            lastArtworkSourceKey = artSourceKey
            processArtworkAsync(sourceBitmap)
        }
    }

    private fun processArtworkAsync(bitmap: Bitmap) {
        val gen = artworkGeneration.incrementAndGet()
        artworkJob?.cancel()
        artworkJob = scope.launch {
            val prepared = try {
                VisteonArtworkProcessor.prepareArtwork(bitmap)
            } catch (t: Throwable) {
                Timber.w(t, "Artwork compression failed")
                null
            }
            if (gen != artworkGeneration.get()) return@launch

            if (prepared == null) {
                _activeArtworkPreview.value = null
                _mediaState.value = _mediaState.value.copy(
                    artworkAvailable = false,
                    artworkId = null,
                    artworkWidth = null,
                    artworkHeight = null,
                    artworkSizeBytes = null,
                    timestampMs = System.currentTimeMillis()
                )
            } else {
                _activeArtworkPreview.value = android.graphics.BitmapFactory.decodeByteArray(
                    prepared.bytes, 0, prepared.bytes.size
                )
                _mediaState.value = _mediaState.value.copy(
                    artworkAvailable = true,
                    artworkId = prepared.artworkId,
                    artworkWidth = prepared.width,
                    artworkHeight = prepared.height,
                    artworkSizeBytes = prepared.bytes.size,
                    timestampMs = System.currentTimeMillis()
                )
            }
        }
    }

    private fun clearArtworkState() {
        artworkGeneration.incrementAndGet()
        artworkJob?.cancel()
        artworkJob = null
        lastArtworkSourceKey = null
        _activeArtworkPreview.value = null
    }

    private fun detachActiveControllerLocked() {
        clearPendingSeek()
        val current = activeController
        activeController = null
        activeTokenId = null
        if (current != null) {
            try {
                current.unregisterCallback(activeControllerCallback)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildTrackKey(pkg: String?, title: String?, album: String?): String {
        return "${pkg.orEmpty()}|${title.orEmpty()}|${album.orEmpty()}"
    }

    private fun armPendingSeek(targetPosMs: Long, issuedElapsedMs: Long, tokenId: String?, trackKey: String) {
        pendingSeekTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSeek = PendingSeekState(targetPosMs, issuedElapsedMs, tokenId, trackKey)
        val timeoutTask = Runnable {
            if (pendingSeek?.issuedAtElapsedMs == issuedElapsedMs) {
                pendingSeek = null
                publishStateFromActiveController()
            }
        }
        pendingSeekTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, VisteonMediaState.SEEK_RECONCILE_TIMEOUT_MS)
    }

    private fun clearPendingSeek() {
        pendingSeekTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSeekTimeoutRunnable = null
        pendingSeek = null
    }

    private fun ensureSessionListenerRegistered() {
        if (sessionListenerRegistered) return
        val ctx = appContext ?: return
        val mgr = mediaSessionManager ?: return
        try {
            mgr.addOnActiveSessionsChangedListener(
                activeSessionsChangedListener,
                VisteonNotificationListenerService.componentName(ctx),
                mainHandler
            )
            sessionListenerRegistered = true
        } catch (se: SecurityException) {
            Timber.w(se, "Cannot register OnActiveSessionsChangedListener without notification access")
            sessionListenerRegistered = false
        }
    }

    private fun unregisterSessionListenerLocked() {
        if (!sessionListenerRegistered) return
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(activeSessionsChangedListener)
        } catch (_: Exception) {
        } finally {
            sessionListenerRegistered = false
        }
    }

    private fun registerVolumeObservers(ctx: Context) {
        try {
            ctx.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                volumeObserver
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed registering volume ContentObserver")
        }
        try {
            ContextCompat.registerReceiver(
                ctx,
                volumeBroadcastReceiver,
                IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed registering VOLUME_CHANGED_ACTION receiver")
        }
    }

    private fun refreshVolumeState() {
        val currentVol = readCurrentVolume()
        val maxVol = readMaxVolume()
        val prev = _mediaState.value
        if (prev.currentVolume != currentVol || prev.maxVolume != maxVol) {
            _mediaState.value = prev.copy(
                currentVolume = currentVol,
                maxVolume = maxVol,
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    private fun readCurrentVolume(): Int {
        return try {
            audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun readMaxVolume(): Int {
        return try {
            audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun resolveAppLabel(ctx: Context, packageName: String?): String? {
        if (packageName.isNullOrBlank()) return null
        val pmLabel = try {
            val pm = ctx.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo)?.toString()
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
        return MediaAppLabelResolver.resolveDisplayName(packageName, pmLabel)
    }

    private fun mapPlaybackState(state: Int?): MediaPlaybackState {
        return when (state) {
            PlaybackState.STATE_PLAYING -> MediaPlaybackState.PLAYING
            PlaybackState.STATE_PAUSED -> MediaPlaybackState.PAUSED
            PlaybackState.STATE_STOPPED -> MediaPlaybackState.STOPPED
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING -> MediaPlaybackState.BUFFERING
            PlaybackState.STATE_ERROR -> MediaPlaybackState.ERROR
            PlaybackState.STATE_NONE,
            null -> MediaPlaybackState.UNAVAILABLE
            else -> MediaPlaybackState.UNAVAILABLE
        }
    }

    private fun volumeUnavailableResult() = MediaCommandExecutionResult(
        dispatched = false,
        confirmedStateChanged = false,
        code = BleStatusCode.INVALID_STATE,
        message = "AudioManager unavailable"
    )
}
