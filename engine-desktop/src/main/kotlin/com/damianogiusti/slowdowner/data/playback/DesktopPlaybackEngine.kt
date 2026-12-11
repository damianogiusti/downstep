package com.damianogiusti.slowdowner.data.playback

import com.damianogiusti.slowdowner.data.stems.demucs.StemHeadroom
import com.damianogiusti.slowdowner.domain.effects.EffectsEngine
import com.damianogiusti.slowdowner.domain.effects.ProcessingQuality
import com.damianogiusti.slowdowner.domain.playback.LoopEditing
import com.damianogiusti.slowdowner.domain.playback.LoopRegion
import com.damianogiusti.slowdowner.domain.playback.LoopState
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine.Companion.MAX_PITCH_SEMITONES
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine.Companion.MAX_SPEED_PERCENT
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine.Companion.MIN_PITCH_SEMITONES
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine.Companion.MIN_SPEED_PERCENT
import com.damianogiusti.slowdowner.domain.playback.PlaybackEvent
import com.damianogiusti.slowdowner.domain.playback.SliderCurves
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The C++ engine (Bungee) as domain engines, for desktop and later iOS. Speed, pitch and mix use the
 * shared slider curves ([SliderCurves]) and the loop buttons the shared rules ([LoopEditing]), so a preset
 * or a backup means the same thing on every platform.
 *
 * Settings are mirrored here because the C side only receives them. Position and end of file are
 * polled in [scope]: the C engine never calls back into the JVM. The poll reads the position alone
 * and publishes it in [positionFlow], not as an event: an event per tick made every listener re-read
 * all the controls 20 times a second.
 */
class DesktopPlaybackEngine(
    private val engine: NativeEngine,
    scope: CoroutineScope,
    pollInterval: Duration = 50.milliseconds,
) : PlaybackEngine, EffectsEngine, AutoCloseable {

    private val _events = MutableSharedFlow<PlaybackEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: Flow<PlaybackEvent> = _events

    private val _position = MutableStateFlow(0f)
    override val positionFlow: StateFlow<Float> = _position.asStateFlow()

    override val isOpen get() = engine.isOpen
    override val isPlaying get() = engine.isPlaying
    override val position get() = engine.position.toFloat()
    override val durationSeconds get() = engine.durationSeconds.toFloat()

    // Written by the control thread, read by the UI and the poller.
    @Volatile
    override var speedPercent = 100f
        private set
    override val speedSliderPosition get() = SliderCurves.speedPosition(speedPercent)
    @Volatile
    override var pitchSemitones = 0f
        private set
    override val pitchSliderPosition get() = SliderCurves.pitchPosition(pitchSemitones)

    @Volatile
    override var isLoopOn = false
        private set
    @Volatile
    override var loopStart = 0f
        private set
    @Volatile
    override var loopEnd = 1f
        private set

    @Volatile
    override var mixRight = 0.5f
        private set
    override val mixSliderPosition get() = SliderCurves.mixPosition(mixRight)
    @Volatile
    override var quality = ProcessingQuality.HIGH
        private set
    override val canNormalizeVolume = true

    // Stem mode: the gain of each stem as the caller sees it, 0..1 with 1 = the original level. The engine
    // resets its gains on every open, and so does this list, so the caller applies its own after an open.
    // Empty for a single file. Replaced, never changed, so another thread reads a whole list.
    @Volatile
    var stemGains: List<Float> = emptyList()
        private set

    // Calls from other threads can be halfway through native code when close() runs: a poll, the
    // waveform's peaks, a decode on the IO dispatcher. Freeing the engine then would crash the process
    // (it did, when the app quit). They share the read side, so a long decode blocks neither the poll
    // nor the waveform; close() takes the write side, so it waits for them all (for a while: see closeWithin).
    private val lifecycle = ReentrantReadWriteLock()
    @Volatile
    private var isClosed = false
    @Volatile
    private var closeResult: EngineCloseResult? = null

    private val polling: Job = scope.launch {
        while (isActive) {
            delay(pollInterval)
            lifecycle.read { if (!isClosed) poll() }
        }
    }

    /** As [closeWithin]. */
    override fun close() {
        closeWithin()
    }

    /**
     * Stops polling, waits at most [callsTimeout] for the calls in progress (a decode included), then
     * frees the native engine on a thread of its own, waiting at most [freeTimeout] for it. The app
     * quits through here on the Swing thread, and a quit that hangs keeps the instance lock, so both
     * waits are bounded: a decode that does not end keeps the engine allocated, a free that does not
     * end goes on while the process exits. Either is harmless at exit, where freeing the engine under
     * a call is not. A second close changes nothing and returns the first result.
     */
    fun closeWithin(callsTimeout: Duration = CALLS_TIMEOUT, freeTimeout: Duration = FREE_TIMEOUT): EngineCloseResult {
        polling.cancel()
        val write = lifecycle.writeLock()
        if (!write.tryLock(callsTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
            isClosed = true
            return closeResult ?: EngineCloseResult.CALLS_STILL_RUNNING.also { closeResult = it }
        }
        try {
            closeResult?.let { return it }
            isClosed = true
            val isFreed = engine.closeWithin(freeTimeout)
            return (if (isFreed) EngineCloseResult.FREED else EngineCloseResult.FREE_STILL_RUNNING).also { closeResult = it }
        } finally {
            write.unlock()
        }
    }

    /**
     * Decodes the whole file: blocking, call it off the UI thread. The C engine clears the loop of the
     * previous file; speed, pitch and effects carry over until the caller applies the track's own.
     * [FileOpenResult.Failed] once the engine is closed.
     */
    fun openFile(path: String): FileOpenResult = openSource(stemCount = 0) { engine.open(path) }

    /**
     * Same for the stems of a track: [paths] are the stem files in the order of [setStemGain]'s index, played
     * together. The memory budget covers all of them. Every stem starts at gain 1, which gives the original
     * level back (see [setStemGain]): the caller applies the gains it wants after this returns. A failed
     * open leaves what was open.
     */
    fun openStems(paths: List<String>): FileOpenResult =
        openSource(stemCount = paths.size) { engine.openStems(paths) }

    private inline fun openSource(stemCount: Int, open: () -> Boolean): FileOpenResult = lifecycle.read {
        if (isClosed) return@read FileOpenResult.Failed("the engine is closed")
        if (open()) {
            // The engine resets its gains to 1, which is -3 dB here: give every stem its headroom back.
            stemGains = List(stemCount) { index ->
                engine.setStemGain(index, engineGain(1f))
                1f
            }
            applyLoop(LoopRegion.WHOLE_FILE)
            publishPosition()
            _events.tryEmit(PlaybackEvent.ControlsChanged)
            return@read FileOpenResult.Opened
        }
        when (engine.openError) {
            NativeEngine.OPEN_TOO_LONG -> FileOpenResult.TooLong
            else -> FileOpenResult.Failed(engine.openErrorText())
        }
    }

    /**
     * Gain of stem [index] from 0 (muted) to 1 (the original level of the track, as the stems were cut), kept
     * and sent to the engine, which ramps to it. The stem files carry [StemHeadroom] (-3 dB) so that loud masters
     * do not clip; the engine does not know that, so it gets `gain / headroom` and six stems at 1 sound like the
     * original. Ignored when no stems are open or [index] is not one of them.
     */
    fun setStemGain(index: Int, gain: Float) {
        val gains = stemGains
        if (index !in gains.indices) return
        val clamped = gain.coerceIn(0f, 1f)
        stemGains = gains.toMutableList().also { it[index] = clamped }
        engine.setStemGain(index, engineGain(clamped))
    }

    private fun engineGain(gain: Float): Double = (gain / StemHeadroom.GAIN).toDouble()

    fun closeFile() = lifecycle.read {
        if (isClosed) return@read
        engine.closeFile()
        stemGains = emptyList()
        publishPosition()
        _events.tryEmit(PlaybackEvent.PlayStateChanged)
    }

    override fun togglePlayStop() {
        engine.setPlaying(!engine.isPlaying)
        _events.tryEmit(PlaybackEvent.PlayStateChanged)
    }

    override fun stop() {
        engine.setPlaying(false)
        _events.tryEmit(PlaybackEvent.PlayStateChanged)
    }

    override fun seekTo(position: Float) {
        engine.seek(position.coerceIn(0f, 1f).toDouble())
        // Reported at once, not at the next poll: a click on the waveform moves the playhead now.
        publishPosition()
        _events.tryEmit(PlaybackEvent.PositionChanged)
    }

    override fun setSpeedFromSlider(position: Int) = setSpeedPercent(SliderCurves.speedPercent(position))

    override fun setPitchFromSlider(position: Int) =
        setPitchSemitones(SliderCurves.pitchSemitones(position, snapToSemitones = true, currentSemitones = pitchSemitones))

    // A slider drag repeats the same value often (pitch snaps to semitones): only a real change
    // reaches the audio thread and the listeners.
    override fun setSpeedPercent(percent: Float) {
        val speed = percent.coerceIn(MIN_SPEED_PERCENT, MAX_SPEED_PERCENT)
        if (speed == speedPercent) return
        speedPercent = speed
        engine.setSpeed(speed / 100.0)
        onPracticeSettingsChanged()
    }

    override fun setPitchSemitones(semitones: Float) {
        val pitch = semitones.coerceIn(MIN_PITCH_SEMITONES, MAX_PITCH_SEMITONES)
        if (pitch == pitchSemitones) return
        pitchSemitones = pitch
        engine.setPitch(pitch.toDouble())
        onPracticeSettingsChanged()
    }

    override fun setLoop(region: LoopRegion) {
        if (!engine.isOpen) return
        val start = region.start.coerceIn(0f, 1f)
        val loop = LoopRegion(start, region.end.coerceIn(start, 1f), region.isOn)
        applyLoop(loop, seekTo = loop.start.takeIf { loop.excludes(position) })
        _events.tryEmit(PlaybackEvent.LoopChanged)
        onPracticeSettingsChanged()
    }

    override fun setLoopOn(enabled: Boolean) {
        if (enabled == isLoopOn) return
        // The points are kept while the loop is off: turning it back on restores them. With the playhead
        // outside them, go to A, as setLoop does: the engine plays on past B after a seek, so a loop
        // turned on there would otherwise engage while playing but not after a stop and play.
        val loop = LoopRegion(loopStart, loopEnd, enabled)
        applyLoop(loop, seekTo = loop.start.takeIf { loop.excludes(position) })
        _events.tryEmit(PlaybackEvent.LoopChanged)
        onPracticeSettingsChanged()
    }

    override fun markLoopStart() = editLoop { LoopEditing.markStart(it, durationSeconds) }
    override fun markLoopEnd() = editLoop { LoopEditing.markEnd(it, durationSeconds) }
    override fun halveLoop() = editLoop { LoopEditing.halve(it, durationSeconds) }
    override fun doubleLoop() = editLoop { LoopEditing.double(it) }
    override fun shiftLoopForward() = editLoop { LoopEditing.shiftForward(it) }
    override fun shiftLoopBackward() = editLoop { LoopEditing.shiftBackward(it) }

    override fun peaks(from: Float, to: Float, buckets: Int): FloatArray = lifecycle.read {
        if (isClosed) FloatArray(0) else engine.peaks(from.toDouble(), to.toDouble(), buckets)
    }

    override fun setMixFromSlider(position: Int) {
        mixRight = SliderCurves.mixRight(position)
        engine.setMix(mixRight.toDouble())
    }

    override fun setEqEnabled(enabled: Boolean) = engine.setEqEnabled(enabled)

    override fun setPreampDb(gainDb: Float) = engine.setPreamp(gainDb.toDouble())

    override fun setBandGainDb(band: Int, gainDb: Float) = engine.setEqBand(band, gainDb.toDouble())

    /** The engine measures each file when it opens; this only switches the gain and the limiter. */
    override fun setVolumeNormalized(enabled: Boolean) = engine.setNormalization(enabled)

    /** Bungee has no quality levels (other hop sizes degrade it): the choice is kept, the sound is the same. */
    override fun setQuality(quality: ProcessingQuality) {
        this.quality = quality
        _events.tryEmit(PlaybackEvent.ControlsChanged)
    }

    private fun applyLoop(region: LoopRegion, seekTo: Float? = null) {
        loopStart = region.start
        loopEnd = region.end
        isLoopOn = region.isOn
        if (seekTo == null) {
            engine.setLoop(loopStart.toDouble(), loopEnd.toDouble(), isLoopOn)
        } else {
            engine.setLoopAndSeek(loopStart.toDouble(), loopEnd.toDouble(), isLoopOn, seekTo.toDouble())
            publishPosition()
        }
    }

    private fun LoopRegion.excludes(playhead: Float) = isOn && (playhead < start || playhead > end)

    private fun publishPosition() {
        _position.value = engine.position.toFloat()
    }

    private inline fun editLoop(edit: (LoopState) -> LoopState?) {
        if (!engine.isOpen) return
        val before = LoopState(loopStart, loopEnd, isLoopOn, position)
        val after = edit(before) ?: return
        val loop = LoopRegion(after.start, after.end, after.isOn)
        // The edit's own seek wins; else an active loop that left the playhead outside goes to A.
        val seekTo = after.position.takeIf { it != before.position }
            ?: loop.start.takeIf { loop.excludes(after.position) }
        applyLoop(loop, seekTo = seekTo)
        _events.tryEmit(PlaybackEvent.LoopChanged)
        onPracticeSettingsChanged()
    }

    private fun onPracticeSettingsChanged() {
        _events.tryEmit(PlaybackEvent.PracticeSettingsChanged)
    }

    // Two native calls per tick, both lock-free reads. The StateFlow drops repeats: while paused
    // nobody is woken up.
    private fun poll() {
        val reachedEnd = engine.takeEvents() and NativeEngine.EVENT_REACHED_END != 0
        publishPosition()
        if (reachedEnd) {
            _events.tryEmit(PlaybackEvent.PlayStateChanged)
            _events.tryEmit(PlaybackEvent.ReachedEnd)
        }
    }

    private companion object {
        // With the 2 s of the last save before them, they keep a stuck quit well within the app's 10 s
        // watchdog. A free takes milliseconds when the device is well.
        val CALLS_TIMEOUT = 2.seconds
        val FREE_TIMEOUT = 1.seconds
    }
}

/** How [DesktopPlaybackEngine.closeWithin] ended. Only [FREED] means the native engine is gone. */
enum class EngineCloseResult {
    FREED,
    /** A call (a decode) outlasted the wait: the engine stays allocated. */
    CALLS_STILL_RUNNING,
    /** The native free outlasted the wait and goes on alone. */
    FREE_STILL_RUNNING,
}

/** What [DesktopPlaybackEngine.openFile] and [DesktopPlaybackEngine.openStems] report. */
sealed interface FileOpenResult {
    data object Opened : FileOpenResult
    data object TooLong : FileOpenResult
    /** [detail] is the decoder's text for the logs: a step and a system code, never the path. */
    data class Failed(val detail: String) : FileOpenResult
}
