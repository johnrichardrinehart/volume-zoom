package dev.johnrinehart.volumezoom

/**
 * Translates Android `VolumeProvider.onAdjustVolume(direction)` callbacks into [ZoomController] key
 * edges while the screen is off.
 *
 * With the screen off, Android routes hardware volume presses to the top active remote
 * `MediaSession` as `+1` (up down-edge), `-1` (down down-edge), and `0` (key up-edge). Because the
 * system has already consumed the press, an unconsumed zoom-out edge must be replayed to the audio
 * stream via [replayUnconsumed].
 */
class RemoteVolumeBridge(
    private val controller: ZoomController,
    private val isActive: () -> Boolean,
    private val replayUnconsumed: (ZoomController.Key) -> Unit,
) {
    private var held: ZoomController.Key? = null

    /**
     * Handle a `VolumeProvider.onAdjustVolume(direction)` callback:
     * - `direction > 0`: volume up pressed (or repeated while held);
     * - `direction < 0`: volume down pressed (or repeated while held);
     * - `direction == 0`: volume key released.
     */
    fun onAdjustVolume(direction: Int) {
        when {
            direction > 0 -> onKeyDown(ZoomController.Key.UP)
            direction < 0 -> onKeyDown(ZoomController.Key.DOWN)
            else -> releaseHeld()
        }
    }

    /** Release any key tracked as held (for example, when the screen turns on or session ends). */
    fun releaseHeld() {
        val key = held ?: return
        held = null
        controller.onKeyUp(key)
    }

    private fun onKeyDown(key: ZoomController.Key) {
        if (held == key) return
        releaseHeld()
        val eaten = controller.onKeyDown(key)
        if (!eaten) {
            replayUnconsumed(key)
            return
        }
        if (isActive()) {
            held = key
        } else {
            // The press left the zone (for example, mute on the last fine step) and tore down the
            // session, so no release callback will arrive; clear controller held state now.
            controller.onKeyUp(key)
        }
    }
}
