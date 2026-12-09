package dev.johnrinehart.volumezoom

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.util.Log

/**
 * Captures hardware volume keys while the screen is off and a zoom zone is active.
 *
 * When the display is off, Android bypasses accessibility key filters and dispatches volume keys to
 * the top active [MediaSession]. Hosting a silent remote-volume session inside the already-bound
 * accessibility service intercepts those presses without a foreground service, notification, or
 * overlay. The session exists only while a zone is active and the screen is off.
 */
class ScreenOffKeys(
    private val context: Context,
    private val audio: AudioManager,
    private val handler: Handler,
    private val onAdjustVolume: (Int) -> Unit,
    private val onDeactivated: () -> Unit,
) {
    private var session: MediaSession? = null

    val isActive: Boolean
        get() = session != null

    private val reclaim = Runnable { reclaimPriority() }

    private val playbackCallback =
        object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                if (session == null || !audio.isMusicActive) return
                handler.removeCallbacks(reclaim)
                handler.postDelayed(reclaim, RECLAIM_DELAY_MS)
            }
        }

    fun activate() {
        if (session != null) return
        val provider =
            object : VolumeProvider(VOLUME_CONTROL_RELATIVE, MAX_VOLUME, MID_VOLUME) {
                override fun onAdjustVolume(direction: Int) {
                    onAdjustVolume.invoke(direction)
                }
            }
        val mediaSession =
            MediaSession(context, TAG).apply {
                // MediaSession drops VolumeProvider callbacks unless a Callback + Handler is set.
                setCallback(object : MediaSession.Callback() {}, handler)
                setPlaybackToRemote(provider)
                setPlaybackState(state(PlaybackState.STATE_PLAYING))
                isActive = true
            }
        session = mediaSession
        audio.registerAudioPlaybackCallback(playbackCallback, handler)
        Log.i(TAG, "screen-off volume session active")
    }

    fun deactivate() {
        val mediaSession = session ?: return
        session = null
        handler.removeCallbacks(reclaim)
        audio.unregisterAudioPlaybackCallback(playbackCallback)
        runCatching {
            mediaSession.isActive = false
            mediaSession.release()
        }
        onDeactivated()
        Log.i(TAG, "screen-off volume session released")
    }

    /**
     * Another player transitioning into STATE_PLAYING (for example, next track or headset resume)
     * moves above us in MediaSessionStack. Cycling PAUSED -> PLAYING puts this session back on top.
     */
    private fun reclaimPriority() {
        val mediaSession = session ?: return
        mediaSession.setPlaybackState(state(PlaybackState.STATE_PAUSED))
        mediaSession.setPlaybackState(state(PlaybackState.STATE_PLAYING))
    }

    private fun state(playbackState: Int): PlaybackState =
        PlaybackState.Builder()
            .setState(playbackState, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
            .build()

    private companion object {
        const val TAG = "VolumeZoom"
        const val MAX_VOLUME = 100
        const val MID_VOLUME = 50
        const val RECLAIM_DELAY_MS = 150L
    }
}
