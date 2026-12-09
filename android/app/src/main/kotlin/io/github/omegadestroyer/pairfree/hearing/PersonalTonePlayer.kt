package io.github.omegadestroyer.pairfree.hearing

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.omegadestroyer.pairfree.protocol.hearing.PersonalHearingTest

internal enum class PersonalRouteCheck { WAIT, READY, REJECT }

/** Record one response without shortening the fixed-length tone or accepting a response during the lead-in. */
internal class PersonalToneResponse {
    var listening = false
        private set
    var heard = false
        private set

    val readyToFinish: Boolean get() = listening || heard

    fun open(): Boolean {
        if (readyToFinish) return false
        listening = true
        return true
    }

    fun accept(): Boolean {
        if (!listening) return false
        listening = false
        heard = true
        return true
    }

    fun reset() {
        listening = false
        heard = false
    }
}

/** Unknown routing is tolerated only during the muted lead-in; a wrong or additional route is never accepted. */
internal fun personalRouteCheck(expectedId: Int, routedIds: List<Int>, verified: Boolean, withinLead: Boolean): PersonalRouteCheck = when {
    routedIds.size == 1 && routedIds.single() == expectedId && (verified || withinLead) -> PersonalRouteCheck.READY
    routedIds.isEmpty() && !verified && withinLead -> PersonalRouteCheck.WAIT
    else -> PersonalRouteCheck.REJECT
}

/**
 * The Personal Sound audio path. Unlike the vendor tests, it never sets media volume.
 * Construct only for a device and peak-dBFS window whose acoustic limits and EQ/DSP baseline have been checked.
 * All methods and callbacks run on the main thread; close when leaving the test or losing the foreground.
 *
 * Each static buffer begins muted and contains leading silence. The actual playing AudioTrack must be routed
 * to the exact selected A2DP device before unmuting, not just have that device connected or preferred.
 * Android versions before API 36 report only one routed device. Routing/focus callbacks and polling reduce
 * the race window on a route change; they cannot establish an absolute acoustic safety guarantee.
 */
internal class PersonalTonePlayer(
    context: Context,
    private val address: String,
    private val test: PersonalHearingTest,
    private val conditions: PersonalHearingConditions,
    private val baselineStillCurrent: () -> Boolean,
    private val onChanged: () -> Unit,
    private val onFailure: (Failure) -> Unit,
) {
    enum class Failure { ROUTE, VOLUME, BUSY, FOCUS, BASELINE, PLAYBACK }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(attributes)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener({ change -> if (change < 0 && active) abort(Failure.FOCUS) }, main)
        .build()
    private var output: AudioDeviceInfo? = null
    private var active = false
    private var holdsFocus = false
    private var track: AudioTrack? = null
    private var playing: PersonalHearingTest.Trial? = null
    private var verified = false
    private var startedAt = 0L
    private var lastStopAt = 0L

    private val response = PersonalToneResponse()
    val listening: Boolean get() = response.listening

    private var pending: PersonalHearingTest.Trial? = null
    private val beginTone = Runnable {
        val trial = pending ?: return@Runnable
        pending = null
        playNow(trial)
    }

    private val routing = AudioRouting.OnRoutingChangedListener { source ->
        if (source === track && active) inspectTone()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!active) return
            if (checkSession()) inspectTone()
            if (active) main.postDelayed(this, POLL_MS)
        }
    }

    /** Takes focus only when no other playback is active and the supplied test conditions still match. */
    fun start(): Boolean {
        if (active || test.state != PersonalHearingTest.State.RUNNING) return false
        return try {
            if (!baselineStillCurrent()) return abort(Failure.BASELINE)
            if (!volumeMatches()) return abort(Failure.VOLUME)
            if (otherPlayback()) return abort(Failure.BUSY)
            output = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.address.equals(address, ignoreCase = true)
            } ?: return abort(Failure.ROUTE)
            holdsFocus = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!holdsFocus) return abort(Failure.FOCUS)
            active = true
            main.post(poll)
            true
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    /** Queue one current trial with its randomized quiet pause; close cancels even a queued tone. */
    fun play(trial: PersonalHearingTest.Trial): Boolean {
        if (!active || track != null || pending != null || trial !== test.current) return false
        if (!checkSession()) return false
        pending = trial
        if (!main.postDelayed(beginTone, trial.pauseMillis.toLong())) return abort(Failure.PLAYBACK)
        return true
    }

    private fun playNow(trial: PersonalHearingTest.Trial): Boolean {
        if (!active) return false
        if (track != null || trial !== test.current) return abort(Failure.PLAYBACK)
        if (!checkSession()) return false
        return try {
            if (otherPlayback()) return abort(Failure.BUSY)
            val db = trial.levelDbfs
            if (trial.hz !in PersonalHearingTest.FREQUENCIES || db != null && (db !in test.minDbfs..test.maxDbfs || db % 5 != 0)) {
                return abort(Failure.PLAYBACK)
            }
            val frames = LEAD_FRAMES + TonePlayer.RATE * PersonalHearingTest.SECONDS + TAIL_FRAMES
            val samples = if (db == null) FloatArray(frames * 2) else TonePlayer.sineSamples(
                trial.hz.toFloat(), db.toFloat(), PersonalHearingTest.SECONDS,
                if (trial.left) TonePlayer.LEFT else TonePlayer.RIGHT, LEAD_FRAMES, TAIL_FRAMES,
            )
            val next = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(TonePlayer.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * Float.SIZE_BYTES)
                .build()
            track = next
            playing = trial
            if (next.setVolume(0f) != AudioTrack.SUCCESS || !next.setPreferredDevice(output) ||
                next.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) != samples.size ||
                next.setNotificationMarkerPosition(frames - 1) != AudioTrack.SUCCESS) return abort(Failure.PLAYBACK)
            next.addOnRoutingChangedListener(routing, main)
            next.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(source: AudioTrack) {
                        if (source === track) answer(trial, response.heard)
                    }
                    override fun onPeriodicNotification(source: AudioTrack) = Unit
                },
                main,
            )
            if (!checkSession()) return false
            if (otherPlayback()) return abort(Failure.BUSY)
            startedAt = SystemClock.elapsedRealtime()
            next.play()
            true
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    /** Latch the response once, leaving the tone duration and quiet tail unchanged. */
    fun heard(trial: PersonalHearingTest.Trial): Boolean {
        if (!listening || trial !== playing || trial !== test.current) return false
        if (!checkSession()) return false
        return try {
            val t = track ?: return false
            if (!verified || route(t, withinLead = false) != PersonalRouteCheck.READY) return abort(Failure.ROUTE)
            if (!response.accept()) return false
            onChanged()
            true
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    private fun answer(trial: PersonalHearingTest.Trial, heard: Boolean): Boolean {
        if (trial !== playing || trial !== test.current) return false
        if (!checkSession()) return false
        return try {
            val t = track ?: return false
            if (!verified || !response.readyToFinish || route(t, withinLead = false) != PersonalRouteCheck.READY) return abort(Failure.ROUTE)
            releaseTone()
            test.answer(trial, heard)
            if (test.state != PersonalHearingTest.State.RUNNING) close()
            onChanged()
            true
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    private fun volumeMatches(): Boolean =
        audio.getStreamVolume(AudioManager.STREAM_MUSIC) == conditions.volume &&
            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) == conditions.maxVolume &&
            !audio.isStreamMute(AudioManager.STREAM_MUSIC)

    private fun otherPlayback(): Boolean = audio.isMusicActive || audio.activePlaybackConfigurations.isNotEmpty()

    private fun checkSession(): Boolean {
        if (!active) return false
        return try {
            val expected = output ?: return abort(Failure.ROUTE)
            when {
                test.state != PersonalHearingTest.State.RUNNING -> { close(); false }
                !baselineStillCurrent() -> abort(Failure.BASELINE)
                !volumeMatches() -> abort(Failure.VOLUME)
                !audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.id == expected.id && it.type == expected.type && it.address.equals(address, ignoreCase = true)
                } -> abort(Failure.ROUTE)
                track != null && audio.activePlaybackConfigurations.size > 1 -> abort(Failure.BUSY)
                track == null && SystemClock.elapsedRealtime() - lastStopAt >= QUIET_SETTLE_MS && otherPlayback() -> abort(Failure.BUSY)
                else -> true
            }
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    private fun route(t: AudioTrack, withinLead: Boolean): PersonalRouteCheck {
        val expected = output ?: return PersonalRouteCheck.REJECT
        val devices = if (Build.VERSION.SDK_INT >= 36) t.routedDevices else listOfNotNull(t.routedDevice)
        if (devices.any { it.type != expected.type || !it.address.equals(address, ignoreCase = true) }) return PersonalRouteCheck.REJECT
        return personalRouteCheck(expected.id, devices.map { it.id }, verified, withinLead)
    }

    private fun inspectTone() {
        val t = track ?: return
        if (!checkSession()) return
        try {
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (elapsed > MAX_PLAY_MS) { abort(Failure.PLAYBACK); return }
            val position = t.playbackHeadPosition
            val withinLead = position < LEAD_FRAMES / 2 && elapsed <= MAX_ROUTE_MS
            when (route(t, withinLead)) {
                PersonalRouteCheck.WAIT -> return
                PersonalRouteCheck.REJECT -> { abort(Failure.ROUTE); return }
                PersonalRouteCheck.READY -> if (!verified) {
                    // Unknown playback ownership or late route resolution must not result in a partial test tone.
                    if (audio.activePlaybackConfigurations.size != 1) {
                        if (!withinLead) abort(Failure.BUSY)
                        return
                    }
                    if (t.setVolume(1f) != AudioTrack.SUCCESS) { abort(Failure.PLAYBACK); return }
                    verified = true
                }
            }
            if (position >= LEAD_FRAMES && response.open()) onChanged()
        } catch (_: RuntimeException) {
            abort(Failure.PLAYBACK)
        }
    }

    private fun releaseTone() {
        val t = track
        track = null
        playing = null
        response.reset()
        verified = false
        if (t != null) {
            runCatching { t.setVolume(0f) }
            runCatching { t.removeOnRoutingChangedListener(routing) }
            runCatching { t.release() }
            lastStopAt = SystemClock.elapsedRealtime()
        }
    }

    /** Idempotent; never restores a volume the app did not set. A partial test cannot be exported as complete. */
    fun close() {
        active = false
        main.removeCallbacks(poll)
        main.removeCallbacks(beginTone)
        pending = null
        releaseTone()
        if (holdsFocus) runCatching { audio.abandonAudioFocusRequest(focus) }
        holdsFocus = false
        output = null
        test.cancel()
    }

    private fun abort(reason: Failure): Boolean {
        close()
        onFailure(reason)
        return false
    }

    private companion object {
        const val LEAD_FRAMES = TonePlayer.RATE / 2
        const val TAIL_FRAMES = TonePlayer.RATE / 4
        const val POLL_MS = 20L
        const val QUIET_SETTLE_MS = 250L
        const val MAX_ROUTE_MS = 2_000L
        const val MAX_PLAY_MS = 4_000L
    }
}
