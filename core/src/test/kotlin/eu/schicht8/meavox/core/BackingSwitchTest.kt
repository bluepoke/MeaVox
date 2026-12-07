// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.core

import eu.schicht8.meavox.core.mix.Mixes
import eu.schicht8.meavox.core.model.BackingChoice
import eu.schicht8.meavox.core.model.SeparationModelId
import eu.schicht8.meavox.core.model.SourceId
import eu.schicht8.meavox.core.model.Track
import eu.schicht8.meavox.core.model.TrackId
import eu.schicht8.meavox.core.model.TrackPipelineState
import eu.schicht8.meavox.core.port.Playback
import eu.schicht8.meavox.core.session.BackingAudio
import eu.schicht8.meavox.core.session.MicrophoneUnavailable
import eu.schicht8.meavox.core.session.Session
import eu.schicht8.meavox.core.session.SessionState
import eu.schicht8.meavox.core.session.Sessions
import eu.schicht8.meavox.core.testing.FakeAudioEngine
import eu.schicht8.meavox.core.testing.FakeLoudnessMeter
import eu.schicht8.meavox.core.testing.InMemoryMixRepository
import eu.schicht8.meavox.core.testing.InMemorySettingsRepository
import eu.schicht8.meavox.core.testing.InMemoryTakeRepository
import eu.schicht8.meavox.core.testing.InMemoryTrackFiles
import eu.schicht8.meavox.core.testing.InMemoryTrackRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Switching the Backing Audio during free playback without a pause (#60, ADR 20). */
class BackingSwitchTest {
    private val trackId = TrackId(SourceId("fake"), "v1")
    private val tracks = InMemoryTrackRepository()
    private val takes = InMemoryTakeRepository()
    private val files = InMemoryTrackFiles()
    private val original = files.originalAudio(trackId)
    private val instrumental = files.stems(trackId, MODEL).instrumental
    private val vocalStem = files.stems(trackId, MODEL).vocalStem
    private val engine = FakeAudioEngine(mapOf(original to SONG_MS, instrumental to SONG_MS))
    private val mixes = Mixes(tracks, takes, InMemoryMixRepository(), files, FakeLoudnessMeter())
    private val sessions = Sessions(tracks, takes, files, engine, InMemorySettingsRepository(), mixes, clock = { 0 })

    /** A Session on a Ready Track, playing its Instrumental from 0:42. */
    private suspend fun TestScope.playing(pipeline: TrackPipelineState = TrackPipelineState.Ready(MODEL)): Session {
        tracks.addIfAbsent(Track(trackId, "Fly Me to the Moon", "Frank Sinatra", SONG_MS, pipeline))
        return sessions.open(trackId, backgroundScope).also {
            it.seekTo(42_000)
            it.play()
            runCurrent()
        }
    }

    /** Chooses the Original Audio, which the engine prepares until the result completes. */
    private suspend fun TestScope.chooseOriginalSlowly(session: Session): CompletableDeferred<Unit> {
        val prepared = CompletableDeferred<Unit>()
        engine.switchPreparation = prepared
        session.chooseBacking(BackingChoice.OriginalAudio)
        runCurrent()
        return prepared
    }

    @Test
    fun `switching during free playback doesn't interrupt it`() = runTest {
        val session = playing()

        session.chooseBacking(BackingChoice.OriginalAudio)
        runCurrent()

        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
        assertEquals(original, engine.playback.value.loaded)
        assertEquals(42_000, engine.playback.value.positionMs)
        assertEquals(0, engine.interruptions)
    }

    @Test
    fun `when Separation finishes during playback, the Instrumental takes over without interrupting it`() = runTest {
        val session = playing(TrackPipelineState.Separating(MODEL))
        assertEquals(BackingAudio.OriginalAudio, session.backing.value)

        tracks.updatePipeline(trackId, TrackPipelineState.Ready(MODEL))
        runCurrent()

        assertEquals(BackingAudio.Instrumental(MODEL), session.backing.value)
        assertTrue(engine.playback.value.playing)
        assertEquals(0, engine.interruptions)
    }

    @Test
    fun `the Backing Audio plays on until the other is prepared, and the Session can be used meanwhile`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)
        engine.advance(3_000)

        assertEquals(BackingAudio.Instrumental(MODEL), session.backing.value)
        assertEquals(instrumental, engine.playback.value.loaded)
        session.markLoopStart()
        session.seekTo(60_000)
        session.pause()
        session.play()

        prepared.complete(Unit)
        runCurrent()

        assertEquals(45_000, session.practiceLoop.value?.startMs)
        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
        assertEquals(60_000, engine.playback.value.positionMs)
        assertEquals(0, engine.interruptions)
    }

    @Test
    fun `switching back before the first switch is done stays on what plays`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)

        session.chooseBacking(BackingChoice.Instrumental)
        runCurrent()
        prepared.complete(Unit)
        runCurrent()

        assertEquals(BackingAudio.Instrumental(MODEL), session.backing.value)
        assertEquals(instrumental, engine.playback.value.loaded)
        assertEquals(0, engine.interruptions)
    }

    @Test
    fun `switching back while playback already changes over ends on the last choice`() = runTest {
        val session = playing()
        chooseOriginalSlowly(session)
        engine.changingOver = true
        engine.switchPreparation = null

        session.chooseBacking(BackingChoice.Instrumental)
        runCurrent()

        assertEquals(BackingAudio.Instrumental(MODEL), session.backing.value)
        assertEquals(instrumental, engine.playback.value.loaded)
        assertEquals(0, engine.interruptions)
    }

    @Test
    fun `a Take recorded before the switch is done is sung over what played, and the switch waits for it`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)

        session.record()
        prepared.complete(Unit)
        runCurrent()
        engine.advance(5_000)
        assertIs<SessionState.Recording>(session.state.value)
        assertEquals(instrumental, engine.playback.value.loaded)
        session.stop()
        val take = session.keep()
        runCurrent()

        assertEquals(BackingAudio.Instrumental(MODEL), mixes.observe(trackId).first().single { it.take == take.id }.backing)
        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
        assertEquals(original, engine.playback.value.loaded)
    }

    @Test
    fun `a Take recorded while playback already changes over is sung over the new Backing Audio`() = runTest {
        val session = playing()
        chooseOriginalSlowly(session)
        engine.changingOver = true

        session.record()

        assertIs<SessionState.Recording>(session.state.value)
        assertEquals(original, engine.playback.value.loaded)
        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
    }

    @Test
    fun `without a microphone, the switch still goes through`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)
        engine.microphoneAvailable = false

        assertFailsWith<MicrophoneUnavailable> { session.record() }
        prepared.complete(Unit)
        runCurrent()

        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
    }

    @Test
    fun `audio that can't take over is loaded instead, at the same position`() = runTest {
        val session = playing()
        engine.canSwitch = false

        session.chooseBacking(BackingChoice.OriginalAudio)
        runCurrent()

        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
        assertEquals(original, engine.playback.value.loaded)
        assertEquals(42_000, engine.playback.value.positionMs)
        assertTrue(engine.playback.value.playing)
    }

    @Test
    fun `the Guide Vocal takes over with the Instrumental`() = runTest {
        val session = playing()
        session.setGuideVocalLevel(0.4f)
        session.chooseBacking(BackingChoice.OriginalAudio)
        runCurrent()
        assertEquals(null, engine.guideVocal)
        assertEquals(0f, engine.guideVocalLevel)
        val prepared = CompletableDeferred<Unit>()
        engine.switchPreparation = prepared

        session.chooseBacking(BackingChoice.Instrumental)
        runCurrent()
        // Set before it takes over, so it doesn't come in later than the Instrumental.
        assertEquals(0.4f, engine.guideVocalLevel)
        prepared.complete(Unit)
        runCurrent()

        assertEquals(vocalStem, engine.guideVocal)
        assertEquals(0.4f, engine.guideVocalLevel)
    }

    @Test
    fun `a Guide Vocal raised during a switch never ends up under the Original Audio`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)

        session.setGuideVocalLevel(0.4f)
        assertEquals(null, engine.guideVocal)
        prepared.complete(Unit)
        runCurrent()
        assertEquals(null, engine.guideVocal)
        assertEquals(0f, engine.guideVocalLevel)

        session.chooseBacking(BackingChoice.Instrumental)
        runCurrent()
        assertEquals(vocalStem, engine.guideVocal)
        assertEquals(0.4f, engine.guideVocalLevel)
    }

    @Test
    fun `a Guide Vocal raised during a switch is heard when the switch is taken back`() = runTest {
        val session = playing()
        chooseOriginalSlowly(session)
        session.setGuideVocalLevel(0.4f)

        session.chooseBacking(BackingChoice.Instrumental)
        runCurrent()

        assertEquals(vocalStem, engine.guideVocal)
        assertEquals(0.4f, engine.guideVocalLevel)
    }

    @Test
    fun `marking the Track Vocal-Free keeps the Guide Vocal until the Original Audio takes over`() = runTest {
        val session = playing()
        session.setGuideVocalLevel(0.4f)
        val prepared = CompletableDeferred<Unit>()
        engine.switchPreparation = prepared

        tracks.update(trackId) { it.copy(vocalFree = true, pipeline = TrackPipelineState.Ready(model = null)) }
        runCurrent()
        assertEquals(vocalStem, engine.guideVocal)
        assertEquals(0.4f, engine.guideVocalLevel)
        prepared.complete(Unit)
        runCurrent()

        assertEquals(BackingAudio.OriginalAudio, session.backing.value)
        assertEquals(null, engine.guideVocal)
        assertEquals(0f, engine.guideVocalLevel)
    }

    @Test
    fun `closing the Session during a switch releases everything`() = runTest {
        val session = playing()
        val prepared = chooseOriginalSlowly(session)

        session.close()
        prepared.complete(Unit)
        runCurrent()

        assertEquals(Playback.Idle, engine.playback.value)
    }

    private companion object {
        const val SONG_MS = 180_000L
        val MODEL = SeparationModelId("spleeter")
    }
}
