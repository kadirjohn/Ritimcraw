package com.ritim.ritimcraw.ui.timeline.playback

/** What the platform tells the preview about the audio world (WP 4.4, docs/PREVIEW_AUDIO.md §6). */
enum class AudioSystemEvent {
    /** AUDIOFOCUS_GAIN (after a loss). */
    FOCUS_GAINED,

    /** AUDIOFOCUS_LOSS: another app took the audio for good. */
    FOCUS_LOST,

    /** AUDIOFOCUS_LOSS_TRANSIENT: a call, an alarm, a navigation prompt. */
    FOCUS_LOST_TRANSIENT,

    /** AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: the system lowers our volume itself. */
    FOCUS_LOST_TRANSIENT_CAN_DUCK,

    /** ACTION_AUDIO_BECOMING_NOISY: headphones unplugged / BT output gone. */
    BECOMING_NOISY,

    /** AudioDeviceCallback: an OUTPUT device appeared or disappeared. */
    OUTPUT_ROUTE_CHANGED,
}

/** What the transport does about an [AudioSystemEvent]. */
enum class TransportAction {
    NONE,

    /** Pause playback (the screen's isPlaying = false). */
    PAUSE,

    /** Stop playback for good (pause + give the focus back). */
    STOP,

    /** Resume playback (only after a transient loss paused it). */
    RESUME,

    /** Recreate the sink on the new route, keeping the position (and the play state). */
    REBUILD_SINK,
}

/** The platform's focus request seam (the device implementation is [AndroidAudioSystem]). */
interface AudioFocusPort {
    /** Requests AUDIOFOCUS_GAIN; true when granted. */
    fun request(): Boolean

    /** Gives the focus back (idempotent). */
    fun abandon()
}

/**
 * The audio focus + route rules (host-tested). One instance per screen; main thread.
 *
 * | event | playing | action | focus | resume-on-gain |
 * | --- | --- | --- | --- | --- |
 * | FOCUS_LOST | yes | STOP | abandon | cleared |
 * | FOCUS_LOST | no | NONE | abandon | cleared |
 * | FOCUS_LOST_TRANSIENT | yes | PAUSE | kept | SET |
 * | FOCUS_LOST_TRANSIENT | no | NONE | kept | unchanged |
 * | FOCUS_LOST_TRANSIENT_CAN_DUCK | any | NONE (the system ducks: willPauseWhenDucked = false) | kept | unchanged |
 * | FOCUS_GAINED | no, resume set | RESUME | held | cleared |
 * | FOCUS_GAINED | otherwise | NONE | held | cleared |
 * | BECOMING_NOISY | yes | PAUSE | abandon | cleared |
 * | BECOMING_NOISY | no | NONE | unchanged | unchanged |
 * | OUTPUT_ROUTE_CHANGED | any | REBUILD_SINK | unchanged | unchanged |
 *
 * The user's own transport: [onPlayRequested] (re)requests the focus and clears
 * resume-on-gain (a user decision beats an automatic resume); [onPlaybackStopped]
 * abandons the focus UNLESS a transient loss paused playback (the focus stays requested
 * so FOCUS_GAINED can arrive and resume).
 */
class AudioFocusCoordinator(private val port: AudioFocusPort) {

    /** A transient loss paused playback: FOCUS_GAINED resumes it. */
    var resumeOnGain = false
        private set

    private var held = false

    /** The user pressed play: true = audible, false = focus denied (the preview plays SILENT on the wall clock). */
    fun onPlayRequested(): Boolean {
        resumeOnGain = false
        if (held) return true
        held = try {
            port.request()
        } catch (_: Throwable) {
            false
        }
        return held
    }

    /** Playback ended for any reason (user pause, movie end, a scrub, a STOP/PAUSE decided here). */
    fun onPlaybackStopped() {
        if (!resumeOnGain) abandon()
    }

    /** The screen goes away. */
    fun release() {
        resumeOnGain = false
        abandon()
    }

    fun onEvent(event: AudioSystemEvent, playing: Boolean): TransportAction = when (event) {
        AudioSystemEvent.FOCUS_LOST -> {
            resumeOnGain = false
            abandon()
            if (playing) TransportAction.STOP else TransportAction.NONE
        }
        AudioSystemEvent.FOCUS_LOST_TRANSIENT -> {
            if (playing) {
                resumeOnGain = true
                TransportAction.PAUSE
            } else {
                TransportAction.NONE
            }
        }
        AudioSystemEvent.FOCUS_LOST_TRANSIENT_CAN_DUCK -> TransportAction.NONE
        AudioSystemEvent.FOCUS_GAINED -> {
            val resume = resumeOnGain && !playing
            resumeOnGain = false
            if (resume) TransportAction.RESUME else TransportAction.NONE
        }
        AudioSystemEvent.BECOMING_NOISY -> {
            if (playing) {
                resumeOnGain = false
                abandon()
                TransportAction.PAUSE
            } else {
                TransportAction.NONE
            }
        }
        AudioSystemEvent.OUTPUT_ROUTE_CHANGED -> TransportAction.REBUILD_SINK
    }

    private fun abandon() {
        if (!held) return
        held = false
        try {
            port.abandon()
        } catch (_: Throwable) {
        }
    }
}
