package dev.johnrinehart.volumezoom

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Filters the hardware volume keys (screen on) and delegates screen-off zone adjustments via
 * [ScreenOffKeys] to drive [ZoomController].
 */
class ZoomService : AccessibilityService(), ZoomController.Host {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var audio: AudioManager
    private lateinit var power: PowerManager
    private lateinit var prefs: SharedPreferences
    private lateinit var hud: Hud
    private lateinit var controller: ZoomController
    private lateinit var screenOffKeys: ScreenOffKeys
    private lateinit var remoteBridge: RemoteVolumeBridge
    private val gain =
        Gain(
            onControlLost = {
                handler.post {
                    Log.w(TAG, "lost control of session-0 effect")
                    if (power.isInteractive) {
                        controller.zone?.let { hud.show(it, controller.step, settings(), "lost") }
                    }
                }
            }
        )

    /** Key codes whose ACTION_DOWN we consumed; their ACTION_UP must be consumed too. */
    private val consumed = mutableSetOf<Int>()
    private var receiverRegistered = false
    private var screenReceiverRegistered = false
    private var dreaming = false
    private var inForeground = false
    private val leaveForeground = Runnable { stopTransientForeground() }

    private val volumeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val stream = intent.getIntExtra(EXTRA_STREAM_TYPE, AudioManager.STREAM_MUSIC)
                if (stream == AudioManager.STREAM_MUSIC)
                    controller.onStreamIndexChanged(streamIndex())
            }
        }

    private val screenReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        dreaming = false
                        releaseConsumedKeys()
                        hud.detach()
                        syncScreenOffKeys()
                    }
                    Intent.ACTION_SCREEN_ON -> syncScreenOffKeys()
                    Intent.ACTION_DREAMING_STARTED -> {
                        dreaming = true
                        Log.i(TAG, "dreaming=true")
                    }
                    Intent.ACTION_DREAMING_STOPPED -> {
                        dreaming = false
                        Log.i(TAG, "dreaming=false")
                    }
                }
            }
        }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        controller.onSettingsChanged()
    }

    override fun onServiceConnected() {
        audio = getSystemService(AudioManager::class.java)
        power = getSystemService(PowerManager::class.java)
        prefs = Prefs.get(this)
        hud = Hud(this)
        controller = ZoomController(this)
        remoteBridge =
            RemoteVolumeBridge(
                controller = controller,
                isActive = { screenOffKeys.isActive },
                replayUnconsumed = ::replayUnconsumedScreenOffKey,
            )
        screenOffKeys =
            ScreenOffKeys(
                context = this,
                audio = audio,
                handler = handler,
                onAdjustVolume = remoteBridge::onAdjustVolume,
                onDeactivated = remoteBridge::releaseHeld,
            )

        val filter =
            IntentFilter().apply {
                addAction(ACTION_VOLUME_CHANGED)
                addAction(ACTION_STREAM_DEVICES_CHANGED)
            }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(volumeReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(volumeReceiver, filter)
        }
        receiverRegistered = true

        val screenFilter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_DREAMING_STARTED)
                addAction(Intent.ACTION_DREAMING_STOPPED)
            }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, screenFilter)
        }
        screenReceiverRegistered = true

        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        ensureNotificationChannel()
        Log.i(TAG, "connected; floor=${floorIndex()} index=${streamIndex()}")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val key =
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> ZoomController.Key.UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> ZoomController.Key.DOWN
                else -> return false
            }
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // Filters normally see no auto-repeat; if one shows up, follow the down edge.
                if (event.repeatCount > 0) return event.keyCode in consumed
                val eaten = controller.onKeyDown(key)
                // While dreaming (for example, the low-light charging clock), passing a volume key
                // through wakes the dream and brightens the screen. Adjust STREAM_MUSIC via
                // AudioManager with FLAG_SHOW_UI so Android draws its native volume bar without
                // ending the dream.
                val eatenForDream = !eaten && dreaming && mediaKeysActive(false)
                if (eatenForDream) adjustStream(key)
                val consume = eaten || eatenForDream
                if (consume) consumed += event.keyCode else consumed -= event.keyCode
                Log.d(
                    TAG,
                    "down key=$key eaten=$eaten dream=$eatenForDream index=${streamIndex()} " +
                        "mode=${audio.mode} music=${audio.isMusicActive} zone=${controller.zone} " +
                        "step=${controller.step}",
                )
                consume
            }
            KeyEvent.ACTION_UP -> {
                val eaten = consumed.remove(event.keyCode)
                if (eaten) controller.onKeyUp(key)
                eaten
            }
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (!::controller.isInitialized) return
        stopTransientForeground()
        screenOffKeys.deactivate()
        releaseConsumedKeys()
        controller.reset()
        hud.detach()
        if (receiverRegistered) {
            unregisterReceiver(volumeReceiver)
            receiverRegistered = false
        }
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
    }

    private fun syncScreenOffKeys() {
        if (
            controller.zone != null &&
                !power.isInteractive &&
                audio.mode == AudioManager.MODE_NORMAL
        ) {
            screenOffKeys.activate()
        } else {
            screenOffKeys.deactivate()
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel =
            NotificationChannel(
                    FGS_CHANNEL_ID,
                    getString(R.string.app_name),
                    NotificationManager.IMPORTANCE_MIN,
                )
                .apply {
                    setShowBadge(false)
                    setSound(null, null)
                }
        nm.createNotificationChannel(channel)
    }

    /**
     * Android 17's Background Audio Hardening silently drops AudioManager volume adjustments from
     * background processes without a foreground service. Promote ZoomService briefly around
     * adjustStreamVolume calls so mute, zoom-out, and dream stepping succeed without running a
     * persistent service or requesting POST_NOTIFICATIONS.
     */
    private fun enterTransientForeground() {
        handler.removeCallbacks(leaveForeground)
        if (!inForeground) {
            val notification =
                Notification.Builder(this, FGS_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(getString(R.string.app_name))
                    .setOngoing(true)
                    .build()
            runCatching {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startForeground(
                            FGS_NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                        )
                    } else {
                        startForeground(FGS_NOTIFICATION_ID, notification)
                    }
                    inForeground = true
                }
                .onFailure { Log.w(TAG, "startForeground failed", it) }
        }
        handler.postDelayed(leaveForeground, FGS_HOLD_MS)
    }

    private fun stopTransientForeground() {
        handler.removeCallbacks(leaveForeground)
        if (!inForeground) return
        inForeground = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun replayUnconsumedScreenOffKey(key: ZoomController.Key) {
        if (audio.mode == AudioManager.MODE_NORMAL) {
            adjustStream(key)
        } else {
            screenOffKeys.deactivate()
            enterTransientForeground()
            val direction =
                when (key) {
                    ZoomController.Key.UP -> AudioManager.ADJUST_RAISE
                    ZoomController.Key.DOWN -> AudioManager.ADJUST_LOWER
                }
            audio.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, 0)
        }
    }

    private fun releaseConsumedKeys() {
        val pending = consumed.toList()
        consumed.clear()
        for (code in pending) {
            when (code) {
                KeyEvent.KEYCODE_VOLUME_UP -> controller.onKeyUp(ZoomController.Key.UP)
                KeyEvent.KEYCODE_VOLUME_DOWN -> controller.onKeyUp(ZoomController.Key.DOWN)
            }
        }
    }

    // --- ZoomController.Host ---

    override fun streamIndex() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    override fun floorIndex() = maxOf(audio.getStreamMinVolume(AudioManager.STREAM_MUSIC), 1)

    override fun ceilingIndex() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    override fun mediaKeysActive(engaged: Boolean) =
        audio.mode == AudioManager.MODE_NORMAL &&
            (engaged || audio.isMusicActive || Prefs.idleKeysMedia(prefs))

    override fun settings() = Prefs.settings(prefs)

    override fun adjustStream(key: ZoomController.Key) {
        val direction =
            when (key) {
                ZoomController.Key.UP -> AudioManager.ADJUST_RAISE
                ZoomController.Key.DOWN -> AudioManager.ADJUST_LOWER
            }
        enterTransientForeground()
        val flags = if (power.isInteractive) AudioManager.FLAG_SHOW_UI else 0
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, flags)
    }

    override fun setGain(db: Float?) {
        Log.i(TAG, "gain=${db ?: "off"}")
        if (db == null) {
            gain.release()
        } else if (!gain.set(db)) {
            if (power.isInteractive) {
                controller.zone?.let { hud.show(it, controller.step, settings(), "n/a") }
            }
        }
    }

    override fun showZone(
        zone: ZoomController.Zone,
        step: Int,
        settings: ZoomController.Settings,
    ) {
        Log.i(TAG, "zone=$zone step=$step/${settings.steps}")
        syncScreenOffKeys()
        if (Prefs.hud(prefs) && power.isInteractive) hud.show(zone, step, settings)
    }

    override fun hideZone() {
        Log.i(TAG, "zone off")
        hud.detach()
        syncScreenOffKeys()
    }

    override fun schedule(delayMs: Long, action: () -> Unit): ZoomController.Cancellable {
        val r = Runnable(action)
        handler.postDelayed(r, delayMs)
        return object : ZoomController.Cancellable {
            override fun cancel() = handler.removeCallbacks(r)
        }
    }

    override fun nowMs() = SystemClock.uptimeMillis()

    private companion object {
        const val TAG = "VolumeZoom"
        const val FGS_CHANNEL_ID = "volume_adjust"
        const val FGS_NOTIFICATION_ID = 1
        const val FGS_HOLD_MS = 1000L
        const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val ACTION_STREAM_DEVICES_CHANGED = "android.media.STREAM_DEVICES_CHANGED_ACTION"
        const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }
}
