// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.core.testing

import eu.schicht8.meavox.core.mix.VocalEffects
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.model.InputDevice
import eu.schicht8.meavox.core.model.OutputPath
import eu.schicht8.meavox.core.model.OutputRoute
import eu.schicht8.meavox.core.model.Transpose
import eu.schicht8.meavox.core.port.AudioEngine
import eu.schicht8.meavox.core.port.CapturedTake
import eu.schicht8.meavox.core.port.InputLevel
import eu.schicht8.meavox.core.port.LoadId
import eu.schicht8.meavox.core.port.OutputStatus
import eu.schicht8.meavox.core.port.Playback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * State-only [AudioEngine]: tracks the loaded file, transport, position and the held Take audio.
 * Durations are given per file. Time passes only through [advance]. The timeline runs at
 * [SAMPLE_RATE], so 1 ms is 48 frames.
 */
class FakeAudioEngine(private val durationsMs: Map<AudioFile, Long> = emptyMap()) : AudioEngine {
    private val state = MutableStateFlow(Playback.Idle)
    override val playback: StateFlow<Playback> = state

    private val inputState = MutableStateFlow(InputLevel.Off)
    override val input: StateFlow<InputLevel> = inputState

    private var current = LoadId(0)

    /** Whether [beginSession] is in effect. */
    var inSession = false
        private set

    /** What [enableMicrophone] reports: false simulates a missing permission or device. */
    var microphoneAvailable = true

    /** The microphone that [enableMicrophone] opens. */
    var inputDevice = InputDevice.BuiltIn

    /** Where the output goes; a recording captures it as its route. See [changeRoute] for a route change. */
    var outputRoute = OutputRoute.Wired
        set(value) {
            field = value
            publishOutput()
        }

    override suspend fun currentOutputRoute(): OutputRoute = outputRoute

    /** The round trip the platform reports: on the normal path, and on the low-latency path while Monitoring is on. */
    var reportedLatencyFrames = 4_800L
        set(value) {
            field = value
            publishOutput()
        }
    var lowLatencyReportedLatencyFrames = 1_920L
        set(value) {
            field = value
            publishOutput()
        }

    private val outputState = MutableStateFlow(OutputStatus.Off)
    override val output: StateFlow<OutputStatus> = outputState

    /** Whether Monitoring is on, and its level. */
    var monitoring = false
        private set
    var monitoringLevel = 0f
        private set

    /** Times the Session output was reopened to switch the output path (ADR 16). */
    var outputReopens = 0
        private set

    override suspend fun setMonitoring(enabled: Boolean): Boolean {
        if (!inSession) return false
        if (enabled != monitoring) {
            monitoring = enabled
            outputReopens++
            // Reopening the output pauses playback.
            state.update { it.copy(playing = false) }
            publishOutput()
        }
        return monitoring
    }

    override fun setMonitoringLevel(level: Float) {
        monitoringLevel = level
    }

    /**
     * Headphones plugged in or out: the output reopens on [route], on the normal path. A recording ends with what it
     * captured, playback stops, and Monitoring is off.
     */
    fun changeRoute(route: OutputRoute) {
        if (state.value.recording) finishRecording()
        state.update { it.copy(playing = false, playingTake = false) }
        monitoring = false
        outputRoute = route
    }

    private val path get() = if (monitoring) OutputPath.LowLatency else OutputPath.Normal

    private fun currentReportedLatencyFrames() = if (monitoring) lowLatencyReportedLatencyFrames else reportedLatencyFrames

    private fun publishOutput() {
        outputState.value = if (!inSession) {
            OutputStatus.Off
        } else {
            OutputStatus(
                route = outputRoute,
                path = path,
                monitoring = monitoring,
                reportedLatencyMs = if (inputState.value.enabled) (currentReportedLatencyFrames() / FRAMES_PER_MS).toInt() else null,
            )
        }
    }

    /** The last value passed to [setInputGain]. */
    var inputGainDb: Float? = null
        private set

    /** The last value passed to [setReviewBackingGain]. */
    var reviewBackingGainDb: Float? = null
        private set

    override fun setReviewBackingGain(gainDb: Float) {
        reviewBackingGainDb = gainDb
    }

    /** The last value passed to [setTakeGain]. */
    var takeGainDb: Float = 0f
        private set

    override fun setTakeGain(gainDb: Float) {
        takeGainDb = gainDb
    }

    override fun setTakeAlignment(alignmentFrames: Long) {
        if (state.value.playingTake) lastAlignmentFrames = alignmentFrames
    }

    /** Take audio written by [writeTake], by file. */
    val writtenTakes = mutableMapOf<AudioFile, CapturedTake>()

    /** The held Take audio and the [playTake] alignment last used. */
    var heldTake: CapturedTake? = null
        private set
    var lastAlignmentFrames: Long? = null
        private set

    private var recordingFromMs: Long? = null
    private var recordingPath = OutputPath.Normal
    private var recordingLatencyFrames = 0L

    /** Times a [load] stopped free playback. */
    var interruptions = 0
        private set

    /** While set, [switchTo] prepares the other Backing Audio until it completes; the loaded one plays on. */
    var switchPreparation: CompletableDeferred<Unit>? = null

    /** Playback is already changing over: cancelling [switchTo] comes too late. */
    var changingOver = false

    /** What [switchTo] reports: false simulates audio that can't take over, e.g. at another rate. */
    var canSwitch = true

    override suspend fun switchTo(audio: AudioFile, guideVocal: AudioFile?): Boolean {
        val load = current
        fun changeOver() {
            state.update { it.copy(loaded = audio, durationMs = durationsMs[audio] ?: 0) }
            this.guideVocal = guideVocal
        }
        try {
            switchPreparation?.await()
        } catch (e: CancellationException) {
            if (changingOver && load == current) changeOver()
            throw e
        }
        if (!canSwitch || load != current || state.value.loaded == null) return false
        changeOver()
        return true
    }

    override suspend fun load(audio: AudioFile, onProgress: (Float) -> Unit): LoadId {
        if (state.value.playing) interruptions++
        listOf(0f, 0.5f, 1f).forEach(onProgress)
        heldTake = null
        // A Guide Vocal belongs to the Backing Audio it was loaded for.
        guideVocal = null
        recordingFromMs = null
        state.value = Playback(audio, playing = false, positionMs = 0, durationMs = durationsMs[audio] ?: 0)
        current = LoadId(current.value + 1)
        return current
    }

    override fun unload(load: LoadId) {
        if (load == current) {
            state.value = Playback.Idle
            heldTake = null
        }
    }

    override fun play() {
        state.update { check(it.loaded != null) { "nothing loaded" }; it.copy(playing = true) }
    }

    override fun pause() {
        if (state.value.recording) finishRecording()
        state.update { it.copy(playing = false, playingTake = false) }
    }

    /** The last value passed to [setTranspose]. */
    var playbackTranspose = Transpose.None
        private set

    private var recordingTranspose = Transpose.None
    private var takeTranspose = Transpose.None

    /** The Transpose the Backing Audio plays at right now. */
    val audibleTranspose: Transpose
        get() = when {
            state.value.recording -> recordingTranspose
            state.value.playingTake -> takeTranspose
            else -> playbackTranspose
        }

    override fun setTranspose(transpose: Transpose) {
        playbackTranspose = transpose
    }

    override fun seekTo(positionMs: Long) {
        state.update { it.copy(positionMs = positionMs.coerceIn(0, it.durationMs)) }
    }

    /** The Practice Loop free playback repeats, as start to end in ms. */
    var practiceLoop: LongRange? = null
        private set

    override fun setPracticeLoop(startMs: Long, endMs: Long) {
        practiceLoop = startMs..endMs
    }

    override fun clearPracticeLoop() {
        practiceLoop = null
    }

    override fun beginSession() {
        inSession = true
        publishOutput()
    }

    override fun endSession() {
        inSession = false
        heldTake = null
        practiceLoop = null
        playbackTranspose = Transpose.None
        inputState.value = InputLevel.Off
        monitoring = false
        state.update { it.copy(playing = false, recording = false, playingTake = false) }
        publishOutput()
    }

    override suspend fun enableMicrophone(): Boolean {
        check(inSession) { "no Session" }
        if (!microphoneAvailable) return false
        inputState.value = InputLevel(enabled = true, device = inputDevice, peak = 0f, clipping = false)
        publishOutput()
        return true
    }

    override fun setInputGain(gainDb: Float) {
        inputGainDb = gainDb
    }

    override suspend fun startRecording(fromMs: Long, transpose: Transpose): Boolean {
        if (!inputState.value.enabled || state.value.loaded == null) return false
        heldTake = null
        recordingTranspose = transpose
        val from = fromMs.coerceIn(0, state.value.durationMs)
        recordingFromMs = from
        recordingPath = path
        recordingLatencyFrames = currentReportedLatencyFrames()
        state.update { it.copy(playing = true, recording = true, playingTake = false, positionMs = from) }
        return true
    }

    override suspend fun stopRecording(): CapturedTake? {
        if (state.value.recording) finishRecording()
        return heldTake
    }

    private fun finishRecording() {
        val from = recordingFromMs ?: return
        recordingFromMs = null
        val frames = (state.value.positionMs - from) * FRAMES_PER_MS
        heldTake = if (frames > 0) {
            CapturedTake(from * FRAMES_PER_MS, frames, SAMPLE_RATE, outputRoute, recordingLatencyFrames, recordingPath)
        } else {
            null
        }
        state.update { it.copy(playing = false, recording = false) }
    }

    override suspend fun writeTake(file: AudioFile) {
        writtenTakes[file] = checkNotNull(heldTake) { "no Take audio held" }
    }

    override suspend fun loadTake(file: AudioFile, startFrame: Long): Boolean {
        val stored = writtenTakes[file] ?: return false
        heldTake = stored.copy(startFrame = startFrame)
        return true
    }

    override suspend fun playTake(alignmentFrames: Long, transpose: Transpose): Boolean {
        val take = heldTake ?: return false
        lastAlignmentFrames = alignmentFrames
        takeTranspose = transpose
        state.update {
            it.copy(playing = true, playingTake = true, recording = false, positionMs = take.startFrame / FRAMES_PER_MS)
        }
        return true
    }

    override fun clearTake() {
        heldTake = null
        state.update { if (it.playingTake) it.copy(playing = false, playingTake = false) else it }
    }

    /** The Vocal Effects held Take audio plays with. */
    var vocalEffects = VocalEffects.None
        private set

    override fun setVocalEffects(effects: VocalEffects) {
        vocalEffects = effects
    }

    /** The Vocal Stem blended in as the Guide Vocal, if one is loaded. */
    var guideVocal: AudioFile? = null
        private set
    var guideVocalLevel = 0f
        private set

    override suspend fun loadGuideVocal(file: AudioFile, fromMs: Long): Boolean {
        guideVocal = file
        return true
    }

    override fun setGuideVocalLevel(level: Float) {
        guideVocalLevel = level
    }

    override fun clearGuideVocal() {
        guideVocal = null
    }

    /** Simulates playback time passing; recording and Take playback stop at their ends, free playback loops. */
    fun advance(ms: Long) {
        val now = state.value
        if (!now.playing) return
        val loop = practiceLoop?.takeIf { !now.recording && !now.playingTake && now.positionMs < it.last }
        val position = if (loop != null && now.positionMs + ms >= loop.last) {
            loop.first + (now.positionMs + ms - loop.first) % (loop.last - loop.first)
        } else {
            (now.positionMs + ms).coerceAtMost(now.durationMs)
        }
        state.update { it.copy(positionMs = position) }
        // Take playback runs on for the reverb's tail.
        val takeEndMs = heldTake?.let { (it.startFrame + it.frames) / FRAMES_PER_MS + vocalEffects.reverb.tailMs }
        when {
            position >= now.durationMs -> {
                if (now.recording) finishRecording()
                state.update { it.copy(playing = false, playingTake = false) }
            }
            now.playingTake && takeEndMs != null && position >= takeEndMs ->
                state.update { it.copy(playing = false, playingTake = false) }
        }
    }

    /** Simulates the microphone level the meter reports. */
    fun setInputLevel(peak: Float, clipping: Boolean = false) {
        inputState.update { it.copy(peak = peak, clipping = clipping) }
    }

    /** Simulates plugging in another microphone. */
    fun switchInputDevice(device: InputDevice) {
        inputDevice = device
        inputState.update { if (it.enabled) it.copy(device = device) else it }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAMES_PER_MS = SAMPLE_RATE / 1000L
    }
}
