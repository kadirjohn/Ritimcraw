package com.ritim.ritimcraw.ui.timeline.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper

/**
 * The platform half of the preview's audio focus / route handling (WP 4.4): a THIN
 * adapter turning `AudioManager` callbacks into [AudioSystemEvent]s on the MAIN thread;
 * the rules live in the host-tested [AudioFocusCoordinator] (docs/PREVIEW_AUDIO.md §6).
 * Compiled, not unit-tested (framework classes).
 *
 *  - Focus: `AudioFocusRequest(AUDIOFOCUS_GAIN)`, USAGE_MEDIA / CONTENT_TYPE_MOVIE,
 *    `setWillPauseWhenDucked(false)` (a CAN_DUCK loss is ducked by the system).
 *  - Noisy: `ACTION_AUDIO_BECOMING_NOISY` receiver for the screen's life.
 *  - Route: `AudioDeviceCallback`, OUTPUT (sink) devices only; the callback's initial
 *    "added" report of the devices already present at registration is ignored.
 */
class AndroidAudioSystem(
    context: Context,
    private val onEvent: (AudioSystemEvent) -> Unit,
) : AudioFocusPort {

    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var released = false

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build(),
        )
        .setWillPauseWhenDucked(false)
        .setOnAudioFocusChangeListener({ change ->
            val e = when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> AudioSystemEvent.FOCUS_GAINED
                AudioManager.AUDIOFOCUS_LOSS -> AudioSystemEvent.FOCUS_LOST
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> AudioSystemEvent.FOCUS_LOST_TRANSIENT
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioSystemEvent.FOCUS_LOST_TRANSIENT_CAN_DUCK
                else -> null
            }
            if (e != null) deliver(e)
        }, main)
        .build()

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) deliver(AudioSystemEvent.BECOMING_NOISY)
        }
    }

    private var initialDevicesReported = false
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (!initialDevicesReported) {
                // The registration's own report of what is already connected — not a change.
                initialDevicesReported = true
                return
            }
            if (added.any { it.isSink }) deliver(AudioSystemEvent.OUTPUT_ROUTE_CHANGED)
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.isSink }) deliver(AudioSystemEvent.OUTPUT_ROUTE_CHANGED)
        }
    }

    init {
        runCatching {
            app.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
        }
        runCatching { audioManager?.registerAudioDeviceCallback(devices, main) }
    }

    private fun deliver(e: AudioSystemEvent) {
        if (!released) onEvent(e)
    }

    override fun request(): Boolean {
        val am = audioManager ?: return true // no audio service: nothing to arbitrate with
        return am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    override fun abandon() {
        runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
    }

    fun release() {
        if (released) return
        released = true
        runCatching { app.unregisterReceiver(noisy) }
        runCatching { audioManager?.unregisterAudioDeviceCallback(devices) }
    }
}
