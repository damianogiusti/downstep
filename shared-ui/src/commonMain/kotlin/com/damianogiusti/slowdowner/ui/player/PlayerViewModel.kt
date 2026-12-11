package com.damianogiusti.slowdowner.ui.player

import com.damianogiusti.slowdowner.domain.playback.ReadWaveformUseCase
import com.damianogiusti.slowdowner.ui.player.components.timeline.loudnessGain
import com.damianogiusti.slowdowner.ui.player.components.timeline.scaledBy
import com.damianogiusti.slowdowner.ui.player.components.timeline.zoomWindow
import com.damianogiusti.slowdowner.ui.resources.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.damianogiusti.slowdowner.domain.export.CreateTrackFromLoopUseCase
import com.damianogiusti.slowdowner.domain.export.CreateTrackResult
import com.damianogiusti.slowdowner.domain.export.ExportPart
import com.damianogiusti.slowdowner.domain.export.ExportResult
import com.damianogiusti.slowdowner.domain.export.ExportTrackUseCase
import com.damianogiusti.slowdowner.domain.export.SaveExportUseCase
import com.damianogiusti.slowdowner.domain.export.SuggestLoopTrackTitleUseCase
import com.damianogiusti.slowdowner.domain.library.LibraryTrack
import com.damianogiusti.slowdowner.domain.playback.ObserveNowPlayingUseCase
import com.damianogiusti.slowdowner.domain.playback.PlaybackEngine
import com.damianogiusti.slowdowner.domain.playback.SliderCurves
import com.damianogiusti.slowdowner.domain.player.ObservePlayerPreferencesUseCase
import com.damianogiusti.slowdowner.domain.player.PlayerPreferences
import com.damianogiusti.slowdowner.domain.player.SetLoopFineUseCase
import com.damianogiusti.slowdowner.domain.player.SetPitchFineUseCase
import com.damianogiusti.slowdowner.domain.practice.ApplyPresetUseCase
import com.damianogiusti.slowdowner.domain.practice.DeletePresetUseCase
import com.damianogiusti.slowdowner.domain.practice.ObservePresetsUseCase
import com.damianogiusti.slowdowner.domain.practice.PitchStep
import com.damianogiusti.slowdowner.domain.practice.OpenTrackForPracticeUseCase
import com.damianogiusti.slowdowner.domain.practice.PracticePreset
import com.damianogiusti.slowdowner.domain.practice.SavePresetResult
import com.damianogiusti.slowdowner.domain.practice.SavePresetUseCase
import com.damianogiusti.slowdowner.domain.practice.SetLoopRegionUseCase
import com.damianogiusti.slowdowner.domain.practice.StepPitchUseCase
import com.damianogiusti.slowdowner.domain.practice.StepSpeedUseCase
import com.damianogiusti.slowdowner.domain.source.OpenResult
import com.damianogiusti.slowdowner.domain.stems.ObserveModeSwitchUseCase
import com.damianogiusti.slowdowner.ui.common.UiMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The open track and its practice controls. Scoped to the activity: the mini player and the
 * player screen show the same state.
 */
class PlayerViewModel(
    private val engine: PlaybackEngine,
    private val openTrack: OpenTrackForPracticeUseCase,
    observeNowPlaying: ObserveNowPlayingUseCase,
    observeModeSwitch: ObserveModeSwitchUseCase,
    private val practice: PracticeUseCases,
    private val export: ExportUseCases,
    private val readWaveform: ReadWaveformUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages: Flow<UiMessage> = _messages.receiveAsFlow()

    private val modeSwitch = observeModeSwitch()

    private val _loopTracks = MutableSharedFlow<LibraryTrack>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** Each track made from a loop, to offer opening it. */
    val loopTracks: SharedFlow<LibraryTrack> = _loopTracks.asSharedFlow()

    private val openMutex = Mutex()
    // Opens queue on openMutex: the indicator stays on until the last one is done.
    private var pendingOpens = 0
    private var positionJob: Job? = null
    private var exportJob: Job? = null
    private var preferences = PlayerPreferences()
    // Read once per file, and once per zoom window: the position updates never touch them.
    private var overview: OverviewWaveform? = null
    private var zoom: CachedZoom? = null

    init {
        // A mode switch reopens the same track: now playing is null for the decode, which is not a close.
        // The flag is read with .value, not combined, so it is true before the null is seen, whichever
        // collector runs first. The combine only makes the end of the switch emit again.
        val nowPlaying = combine(observeNowPlaying(), modeSwitch) { track, _ -> track }
            .filter { track -> track != null || !modeSwitch.value }
        viewModelScope.launch {
            modeSwitch.collect { isSwitching ->
                _state.update { it.copy(isSwitchingMode = isSwitching) }
                refreshPlayer()
            }
        }
        viewModelScope.launch {
            nowPlaying.collect { track ->
                _state.update { it.copy(track = track) }
                refreshPlayer()
            }
        }
        viewModelScope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            nowPlaying
                .flatMapLatest { track -> track?.let { practice.observePresets(it.id) } ?: flowOf(emptyList()) }
                .collect { presets -> _state.update { it.copy(presets = presets) } }
        }
        viewModelScope.launch {
            practice.observePlayerPreferences().collect { preferences ->
                this@PlayerViewModel.preferences = preferences
                refreshPlayer()
            }
        }
        viewModelScope.launch {
            // End of track is handled by the playback service, which outlives the UI.
            engine.events.collect { refreshPlayer() }
        }
        refreshPlayer()
    }

    fun onTrackSelected(track: LibraryTrack) {
        if (_state.value.isExporting) return
        viewModelScope.launch {
            // The decode of a long recording takes seconds: say so instead of showing an empty player.
            pendingOpens++
            _state.update { it.copy(isOpening = true) }
            try {
                // The reopen of a mode switch owns the engine until it ends: opening now would race with it.
                modeSwitch.first { !it }
                // One open at a time: each one saves the outgoing track first, so order matters.
                val message = when (openMutex.withLock { openTrack(track) }) {
                    OpenResult.Opened -> null
                    OpenResult.TooLong -> Res.string.error_track_too_long
                    OpenResult.Failed -> Res.string.error_cannot_open
                }
                if (message != null) _messages.trySend(UiMessage(message, listOf(track.title)))
                refreshPlayer()
            } finally {
                pendingOpens--
                _state.update { it.copy(isOpening = pendingOpens > 0) }
            }
        }
    }

    fun onPlayStopClicked() = control(requiresOpen = true) { engine.togglePlayStop() }

    fun onSeek(position: Float) = control(requiresOpen = true) { engine.seekTo(position) }

    fun onNudge(seconds: Float) = control(requiresOpen = true) {
        val duration = engine.durationSeconds
        if (duration > 0f) engine.seekTo((engine.position + seconds / duration).coerceIn(0f, 1f))
    }

    /** Back to A when looping, else to the start. */
    fun onRewindClicked() = control(requiresOpen = true) {
        engine.seekTo(if (engine.isLoopOn) engine.loopStart else 0f)
    }

    fun onSpeedChanged(sliderPosition: Int) = control { engine.setSpeedFromSlider(sliderPosition) }

    fun onPitchChanged(sliderPosition: Int) = control {
        if (_state.value.controls.isPitchFine) {
            engine.setPitchSemitones(SliderCurves.fineSemitones(sliderPosition))
        } else {
            engine.setPitchFromSlider(sliderPosition)
        }
    }

    fun onPitchFineToggled(isOn: Boolean) {
        viewModelScope.launch { practice.setPitchFine(isOn) }
    }

    fun onLoopFineToggled(isOn: Boolean) {
        viewModelScope.launch { practice.setLoopFine(isOn) }
    }

    fun onSpeedStep(steps: Int) = control { practice.stepSpeed(steps) }

    fun onPitchStep(steps: Int) = control {
        practice.stepPitch(steps, if (_state.value.controls.isPitchFine) PitchStep.Fine else PitchStep.Semitone)
    }

    fun onSpeedReset() = control { engine.setSpeedPercent(DEFAULT_SPEED_PERCENT) }

    fun onPitchReset() = control { engine.setPitchSemitones(0f) }

    fun onLoopToggled(enabled: Boolean) = control(requiresOpen = true) { engine.setLoopOn(enabled) }

    fun onMarkLoopStartClicked() = control(requiresOpen = true) { engine.markLoopStart() }

    fun onMarkLoopEndClicked() = control(requiresOpen = true) { engine.markLoopEnd() }

    fun onHalveLoopClicked() = loopAction(engine::halveLoop)

    fun onDoubleLoopClicked() = loopAction(engine::doubleLoop)

    fun onShiftLoopBackwardClicked() = loopAction(engine::shiftLoopBackward)

    fun onShiftLoopForwardClicked() = loopAction(engine::shiftLoopForward)

    /** Handles dragged on the timeline. */
    fun onLoopRegionChanged(start: Float, end: Float) = control(requiresOpen = true) { practice.setLoopRegion(start, end) }

    fun onSavePreset(name: String) {
        if (_state.value.isExporting) return
        viewModelScope.launch {
            val message = when (val result = practice.savePreset(name)) {
                is SavePresetResult.Saved -> UiMessage(Res.string.preset_saved, listOf(result.preset.name))
                SavePresetResult.InvalidName -> UiMessage(Res.string.error_preset_name)
                SavePresetResult.NameTaken -> UiMessage(Res.string.error_preset_name_taken, listOf(name.trim()))
                SavePresetResult.NothingOpen -> UiMessage(Res.string.error_preset_nothing_open)
            }
            _messages.send(message)
        }
    }

    fun onPresetSelected(preset: PracticePreset) = control(requiresOpen = true) { practice.applyPreset(preset) }

    fun onPresetDeleteConfirmed(preset: PracticePreset) {
        viewModelScope.launch { practice.deletePreset(preset) }
    }

    fun onExportClicked() = exportFile(ExportPart.WHOLE_TRACK)

    fun onExportLoopClicked() = exportFile(ExportPart.LOOP)

    fun onNewTrackFromLoopClicked() {
        if (!_state.value.canExportLoop) return
        val title = export.suggestLoopTrackTitle() ?: return
        _state.update { it.copy(export = ExportUiState.NamingLoopTrack(title)) }
    }

    fun onLoopTrackTitleConfirmed(title: String) {
        if (_state.value.export !is ExportUiState.NamingLoopTrack || title.isBlank()) return
        render(ExportTarget.LIBRARY) {
            when (val result = export.createTrackFromLoop(title, ::onExportProgress)) {
                is CreateTrackResult.Created -> {
                    _state.update { it.copy(export = ExportUiState.Idle) }
                    _loopTracks.emit(result.track)
                }
                CreateTrackResult.NothingOpen -> exportFailed(UiMessage(Res.string.error_export_nothing_open))
                CreateTrackResult.NoLoop -> exportFailed(UiMessage(Res.string.error_export_no_loop))
                // The dialog accepts no blank title: nothing to tell.
                CreateTrackResult.InvalidTitle -> _state.update { it.copy(export = ExportUiState.Idle) }
                is CreateTrackResult.Failure -> exportFailed(
                    UiMessage(Res.string.error_loop_track, listOf(result.cause.message.orEmpty())),
                )
            }
        }
    }

    fun onLoopTrackNamingDismissed() {
        if (_state.value.export is ExportUiState.NamingLoopTrack) _state.update { it.copy(export = ExportUiState.Idle) }
    }

    private fun exportFile(part: ExportPart) {
        if (!_state.value.canExport) return
        render(ExportTarget.FILE) {
            when (val result = export.exportTrack(part, ::onExportProgress)) {
                is ExportResult.Success -> _state.update { it.copy(export = ExportUiState.Ready(result.file)) }
                ExportResult.NothingOpen -> exportFailed(UiMessage(Res.string.error_export_nothing_open))
                ExportResult.NoLoop -> exportFailed(UiMessage(Res.string.error_export_no_loop))
                is ExportResult.Failure -> exportFailed(
                    UiMessage(Res.string.error_export, listOf(result.cause.message.orEmpty())),
                )
            }
        }
    }

    /** Runs [block] as the one render in progress; every control stays frozen meanwhile. */
    private fun render(target: ExportTarget, block: suspend () -> Unit) {
        val cancelled = exportJob
        _state.update { it.copy(export = ExportUiState.Running(0f, target)) }
        exportJob = viewModelScope.launch {
            // A cancelled render stops only between native chunks: let it close its file first.
            cancelled?.cancelAndJoin()
            block()
            refreshPlayer()
        }
    }

    fun onExportCancelClicked() {
        exportJob?.cancel()
        _state.update { it.copy(export = ExportUiState.Idle) }
    }

    /** The share sheet took over, or the user closed the dialog. */
    fun onExportDismissed() {
        _state.update { it.copy(export = ExportUiState.Idle) }
    }

    /** The dialog stays up while the picker is open, so a cancelled pick returns to it. */
    fun onExportSaveTargetPicked(contentUri: String) {
        val file = (_state.value.export as? ExportUiState.Ready)?.file ?: return
        _state.update { it.copy(export = ExportUiState.Idle) }
        viewModelScope.launch {
            val message = if (export.saveExport(file, contentUri)) Res.string.export_saved else Res.string.error_export_save
            _messages.send(UiMessage(message, listOf(file.name)))
        }
    }

    /** The engine was driven from outside this ViewModel (Spotify). */
    fun onExternalSourceOpened() = refreshPlayer()

    // The render uses the live settings: every control is frozen while it runs.
    private inline fun control(requiresOpen: Boolean = false, action: () -> Unit) {
        if (_state.value.isExporting || _state.value.isSwitchingMode || (requiresOpen && !engine.isOpen)) return
        action()
        refreshPlayer()
    }

    private fun loopAction(action: () -> Unit) = control(requiresOpen = true, action)

    // Called once per rendered chunk on the IO thread: only publish whole-percent steps.
    private fun onExportProgress(fraction: Float) {
        val running = _state.value.export as? ExportUiState.Running ?: return
        if ((fraction * 100).toInt() == (running.fraction * 100).toInt()) return
        _state.update { it.copy(export = running.copy(fraction = fraction)) }
    }

    private suspend fun exportFailed(message: UiMessage) {
        _state.update { it.copy(export = ExportUiState.Idle) }
        _messages.send(message)
    }

    private fun refreshPlayer() {
        // The engine is closed for the decode of a mode switch: keep what the player shows until it ends.
        if (modeSwitch.value) return
        val controls = readControls()
        val whole = overviewFor(controls, _state.value.track?.id)
        val loopZoom = loopZoomFor(controls, whole)
        _state.update { it.copy(controls = controls, waveform = whole?.state, loopZoom = loopZoom) }
        if (engine.isPlaying) startPositionUpdates()
    }

    /** The whole file's levels while the waveform is on: read once per file. */
    private fun overviewFor(controls: PlayerControlsState, trackId: String?): OverviewWaveform? {
        if (!preferences.isWaveformShown || !controls.isOpen) {
            overview = null
            return null
        }
        val key = OverviewKey(trackId, controls.durationSeconds)
        overview?.takeIf { it.key == key }?.let { return it }
        val read = readWaveform(0f, 1f, OVERVIEW_BARS) ?: return null
        val gain = loudnessGain(read.levels)
        return OverviewWaveform(key, WaveformUiState(read.levels.scaledBy(gain)), gain).also { overview = it }
    }

    /**
     * The zoom on the loop while loop Fine is on: with the waveform's levels when it is shown, a plain
     * track otherwise. The same instance while nothing changed, so it is not redrawn for an unrelated control.
     */
    private fun loopZoomFor(controls: PlayerControlsState, whole: OverviewWaveform?): LoopZoomUiState? {
        if (!controls.isLoopFine || !controls.isOpen || !controls.hasLoopPoints) {
            zoom = null
            return null
        }
        val window = zoomWindow(controls.loopStart, controls.loopEnd, controls.durationSeconds)
        zoom?.takeIf { it.overview === whole && it.state.from == window.from && it.state.to == window.to }?.let { return it.state }
        val levels = whole?.let { readWaveform(window.from, window.to, ZOOM_BARS)?.levels?.scaledBy(it.gain) }
        return LoopZoomUiState(window.from, window.to, levels).also { zoom = CachedZoom(whole, it) }
    }

    // The engine has no position callback during normal playback: poll it. Only the position:
    // every native getter takes the engine lock, and frequent reads starve the audio feeder.
    private fun startPositionUpdates() {
        if (positionJob?.isActive == true) return
        positionJob = viewModelScope.launch {
            while (isActive && engine.isPlaying) {
                val position = engine.position
                _state.update { it.copy(controls = it.controls.copy(position = position)) }
                delay(POSITION_UPDATE_MS)
            }
            if (!modeSwitch.value) _state.update { it.copy(controls = readControls()) }
        }
    }

    private fun readControls() = PlayerControlsState(
        isOpen = engine.isOpen,
        isPlaying = engine.isPlaying,
        position = engine.position,
        durationSeconds = engine.durationSeconds,
        speedSlider = engine.speedSliderPosition,
        speedPercent = engine.speedPercent,
        pitchSlider = engine.pitchSliderPosition,
        pitchSemitones = engine.pitchSemitones,
        isPitchFine = preferences.isPitchFine,
        isLoopFine = preferences.isLoopFine,
        isLoopOn = engine.isLoopOn,
        loopStart = engine.loopStart,
        loopEnd = engine.loopEnd,
    )

    private companion object {
        const val POSITION_UPDATE_MS = 100L
        const val DEFAULT_SPEED_PERCENT = 100f
        // Enough bars for the widest player pane, few enough to stay bars and not a smear.
        const val OVERVIEW_BARS = 220
        const val ZOOM_BARS = 220
    }
}

/** Which file an overview belongs to: a track opened again has the same one. */
private data class OverviewKey(val trackId: String?, val durationSeconds: Float)

private class OverviewWaveform(val key: OverviewKey, val state: WaveformUiState, val gain: Float)

/** A zoom and the overview its levels were scaled with: a new overview means new levels. */
private class CachedZoom(val overview: OverviewWaveform?, val state: LoopZoomUiState)

/** Practice use-cases of the player, grouped to keep the constructor readable. */
class PracticeUseCases(
    val stepSpeed: StepSpeedUseCase,
    val stepPitch: StepPitchUseCase,
    val observePlayerPreferences: ObservePlayerPreferencesUseCase,
    val setPitchFine: SetPitchFineUseCase,
    val setLoopFine: SetLoopFineUseCase,
    val setLoopRegion: SetLoopRegionUseCase,
    val observePresets: ObservePresetsUseCase,
    val savePreset: SavePresetUseCase,
    val applyPreset: ApplyPresetUseCase,
    val deletePreset: DeletePresetUseCase,
)

class ExportUseCases(
    val exportTrack: ExportTrackUseCase,
    val saveExport: SaveExportUseCase,
    val suggestLoopTrackTitle: SuggestLoopTrackTitleUseCase,
    val createTrackFromLoop: CreateTrackFromLoopUseCase,
)
