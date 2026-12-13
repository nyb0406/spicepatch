package com.nyb0406.spicepatch

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

class SpotifyAdGuardService : NotificationListenerService() {
    companion object {
        private const val SPOTIFY_PACKAGE = ExtensionManager.SPOTIFY_PACKAGE
        private const val METADATA_KEY_ADVERTISEMENT = "android.media.metadata.ADVERTISEMENT"
        private const val SKIP_COOLDOWN_MS = 12_000L
        private const val SKIP_SETTLE_DELAY_MS = 350L
        private const val VOLUME_WATCHDOG_TIMEOUT_MS = 45_000L

        private val ADVERTISEMENT_WORD_REGEX = Regex("\\badvertisement\\b", RegexOption.IGNORE_CASE)
        private val SPONSORED_WORD_REGEX = Regex("\\bsponsored\\b", RegexOption.IGNORE_CASE)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val guardLock = Any()

    private var mediaSessionManager: MediaSessionManager? = null
    private val registeredControllers = LinkedHashMap<MediaController, MediaController.Callback>()
    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachSpotifyControllers(controllers.orEmpty())
        }

    private var savedMusicVolume: Int? = null
    private var isAdActive = false
    private var isMutedByGuard = false
    private var lastSkipTimestampMs = 0L
    private var skipInFlight = false
    private var watchdogJob: Job? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        AdGuardState.update {
            it.copy(
                serviceConnected = true,
                lastEvent = "Ad Guard listener connected"
            )
        }
        setupMediaSessionMonitoring()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        cleanupMonitoring(restoreVolumeReason = "Listener disconnected — volume restored")
    }

    override fun onDestroy() {
        cleanupMonitoring(restoreVolumeReason = "Ad Guard stopped — volume restored")
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn?.packageName != SPOTIFY_PACKAGE) return
        val extras = sbn.notification?.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        val activeMetadata = getActiveSpotifyMetadata()
        val metadataSaysAd = activeMetadata != null && detectAdFromMetadata(activeMetadata)
        val notificationSaysAd = detectAdFromNotification(title, text, subText)

        if (metadataSaysAd || notificationSaysAd) {
            val label = buildTrackLabel(title, text).ifBlank { "Spotify Advertisement" }
            handleAdDetected(label)
        } else if (activeMetadata == null && title.isNotBlank() && text.isNotBlank()) {
            handleNormalTrack(buildTrackLabel(title, text))
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName != SPOTIFY_PACKAGE) return
        val activeSpotify = synchronized(guardLock) {
            registeredControllers.keys.any {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            }
        }
        if (!activeSpotify) {
            restoreVolumeAndClearAd("Spotify closed — volume restored")
        }
    }

    private fun setupMediaSessionMonitoring() {
        val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        mediaSessionManager = manager
        val component = ComponentName(this, SpotifyAdGuardService::class.java)
        runCatching {
            manager.removeOnActiveSessionsChangedListener(sessionsChangedListener)
            manager.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            val current = manager.getActiveSessions(component)
            attachSpotifyControllers(current)
        }
    }

    private fun attachSpotifyControllers(controllers: List<MediaController>) {
        val spotifyControllers = controllers.filter { it.packageName == SPOTIFY_PACKAGE }
        synchronized(guardLock) {
            val iterator = registeredControllers.entries.iterator()
            while (iterator.hasNext()) {
                val (controller, callback) = iterator.next()
                if (spotifyControllers.none { it === controller }) {
                    runCatching { controller.unregisterCallback(callback) }
                    iterator.remove()
                }
            }

            for (controller in spotifyControllers) {
                if (registeredControllers.containsKey(controller)) continue
                val callback = object : MediaController.Callback() {
                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        evaluateMetadata(metadata)
                    }

                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        if (state?.state == PlaybackState.STATE_STOPPED ||
                            state?.state == PlaybackState.STATE_NONE
                        ) {
                            restoreVolumeAndClearAd("Playback stopped — volume restored")
                        }
                    }

                    override fun onSessionDestroyed() {
                        restoreVolumeAndClearAd("Spotify session ended — volume restored")
                    }
                }
                controller.registerCallback(callback)
                registeredControllers[controller] = callback
            }
        }

        spotifyControllers.firstOrNull()?.metadata?.let(::evaluateMetadata)
    }

    private fun getActiveSpotifyMetadata(): MediaMetadata? {
        return synchronized(guardLock) {
            registeredControllers.keys.firstOrNull()?.metadata
        }
    }

    private fun evaluateMetadata(metadata: MediaMetadata?) {
        if (metadata == null) return
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        val label = buildTrackLabel(title, artist)

        if (detectAdFromMetadata(metadata)) {
            handleAdDetected(label.ifBlank { "Spotify Advertisement" })
        } else if (title.isNotBlank() && artist.isNotBlank()) {
            handleNormalTrack(label)
        }
    }

    private fun detectAdFromMetadata(metadata: MediaMetadata): Boolean {
        // Signal 1: Android system advertisement flag
        if (metadata.getLong(METADATA_KEY_ADVERTISEMENT) == 1L) {
            return true
        }

        // Signal 2: Spotify ad media URI
        val mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim().orEmpty()
        if (mediaId.lowercase(Locale.ROOT).startsWith("spotify:ad:")) {
            return true
        }

        // Signal 3: Metadata text heuristics
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
        val album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim().orEmpty()
        return matchesAdTextHeuristics(title = title, artistOrText = artist, extraText = album)
    }

    private fun detectAdFromNotification(title: String, text: String, subText: String): Boolean {
        return matchesAdTextHeuristics(title = title, artistOrText = text, extraText = subText)
    }

    private fun matchesAdTextHeuristics(
        title: String,
        artistOrText: String,
        extraText: String
    ): Boolean {
        val fields = listOf(title, artistOrText, extraText)
        for (field in fields) {
            if (field.isBlank()) continue
            val lower = field.lowercase(Locale.ROOT)
            if (ADVERTISEMENT_WORD_REGEX.containsMatchIn(field) ||
                SPONSORED_WORD_REGEX.containsMatchIn(field) ||
                lower.contains("your music will continue after the break")
            ) {
                return true
            }
        }
        val titleLower = title.trim().lowercase(Locale.ROOT)
        val artistLower = artistOrText.trim().lowercase(Locale.ROOT)
        if (titleLower == "spotify" && (artistLower.isEmpty() || artistLower == "spotify")) {
            return true
        }
        return false
    }

    private fun handleAdDetected(label: String) {
        val autoMute = AdGuardPrefs.isAutoMuteEnabled(this)
        val autoSkip = AdGuardPrefs.isAutoSkipEnabled(this)

        var shouldStartWatchdog = false
        var shouldLaunchSkip = false

        synchronized(guardLock) {
            val isNewTransition = !isAdActive
            isAdActive = true

            if (autoMute || autoSkip) {
                muteStreamMusicLocked()
                shouldStartWatchdog = true
            }

            if (autoSkip && !skipInFlight) {
                val now = System.currentTimeMillis()
                if (now - lastSkipTimestampMs >= SKIP_COOLDOWN_MS) {
                    lastSkipTimestampMs = now
                    skipInFlight = true
                    shouldLaunchSkip = true
                }
            }

            AdGuardState.update { prev ->
                prev.copy(
                    serviceConnected = true,
                    isAdActive = true,
                    isMutedByGuard = isMutedByGuard,
                    lastTrackLabel = "Ad: $label",
                    adsHandledCount = if (isNewTransition) prev.adsHandledCount + 1 else prev.adsHandledCount,
                    lastEvent = when {
                        shouldLaunchSkip -> "Ad detected — muting & skipping via Shizuku..."
                        isMutedByGuard -> "Ad detected — STREAM_MUSIC muted"
                        else -> "Ad detected (mute & skip OFF)"
                    }
                )
            }
        }

        if (shouldStartWatchdog) {
            startSafetyWatchdog()
        }

        if (shouldLaunchSkip) {
            serviceScope.launch {
                delay(SKIP_SETTLE_DELAY_MS)
                val skipResult = ShizukuBridge.skipSpotifyAdBreak(applicationContext)
                synchronized(guardLock) {
                    skipInFlight = false
                }
                skipResult.onSuccess { msg ->
                    AdGuardState.update { it.copy(lastEvent = "Auto-skip: $msg") }
                }.onFailure { err ->
                    AdGuardState.update {
                        it.copy(lastEvent = "Auto-skip failed: ${err.message ?: "Unknown error"}")
                    }
                }
            }
        }
    }

    private fun handleNormalTrack(label: String) {
        val wasAdOrMuted: Boolean
        synchronized(guardLock) {
            wasAdOrMuted = isAdActive || isMutedByGuard
            if (wasAdOrMuted) {
                restoreStreamMusicLocked()
                isAdActive = false
            }
        }
        if (wasAdOrMuted) {
            cancelSafetyWatchdog()
            AdGuardState.update {
                it.copy(
                    serviceConnected = true,
                    isAdActive = false,
                    isMutedByGuard = false,
                    lastTrackLabel = label.ifBlank { "Playing music" },
                    lastEvent = "Song resumed — volume restored"
                )
            }
        } else {
            AdGuardState.update {
                it.copy(
                    serviceConnected = true,
                    isAdActive = false,
                    lastTrackLabel = label.ifBlank { it.lastTrackLabel }
                )
            }
        }
    }

    private fun muteStreamMusicLocked() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val currentVol = runCatching {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        }.getOrDefault(0)
        if (!isMutedByGuard && currentVol > 0) {
            savedMusicVolume = currentVol
        }
        if (currentVol > 0) {
            runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        }
        isMutedByGuard = true
    }

    private fun restoreStreamMusicLocked() {
        if (!isMutedByGuard) return
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val restoreTo = savedMusicVolume
        if (audioManager != null && restoreTo != null && restoreTo > 0) {
            val currentVol = runCatching {
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            }.getOrDefault(0)
            if (currentVol == 0) {
                runCatching {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, restoreTo, 0)
                }
            }
        }
        savedMusicVolume = null
        isMutedByGuard = false
    }

    private fun startSafetyWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            delay(VOLUME_WATCHDOG_TIMEOUT_MS)
            restoreVolumeAndClearAd("45s safety watchdog — volume restored")
        }
    }

    private fun cancelSafetyWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    private fun restoreVolumeAndClearAd(reason: String) {
        val changed: Boolean
        synchronized(guardLock) {
            changed = isAdActive || isMutedByGuard
            restoreStreamMusicLocked()
            isAdActive = false
        }
        cancelSafetyWatchdog()
        if (changed) {
            AdGuardState.update {
                it.copy(
                    isAdActive = false,
                    isMutedByGuard = false,
                    lastEvent = reason
                )
            }
        }
    }

    private fun cleanupMonitoring(restoreVolumeReason: String) {
        restoreVolumeAndClearAd(restoreVolumeReason)
        synchronized(guardLock) {
            registeredControllers.forEach { (controller, callback) ->
                runCatching { controller.unregisterCallback(callback) }
            }
            registeredControllers.clear()
        }
        runCatching {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        AdGuardState.update { it.copy(serviceConnected = false) }
    }

    private fun buildTrackLabel(title: String, artist: String): String {
        return when {
            title.isNotBlank() && artist.isNotBlank() -> "$title — $artist"
            title.isNotBlank() -> title
            artist.isNotBlank() -> artist
            else -> ""
        }
    }
}
