// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.ui.search

import android.media.AudioAttributes
import android.media.MediaPlayer
import eu.schicht8.meavox.core.model.AudioFile
import eu.schicht8.meavox.core.port.MediaDelivery
import eu.schicht8.meavox.core.port.MediaDownloader
import eu.schicht8.meavox.core.port.ResolvedMedia
import eu.schicht8.meavox.engine.GrowingFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/** Downloads HLS songs through [downloader] while their preview plays, each into a directory of its own in [folder]. */
class PreviewDownloads(private val folder: File, private val downloader: MediaDownloader) {
    /** One song being downloaded; [close] ends that and deletes it. */
    class Running(val file: GrowingFile, private val job: Job) : AutoCloseable {
        override fun close() {
            file.close()
            job.cancel()
        }
    }

    fun start(media: ResolvedMedia, scope: CoroutineScope): Running {
        val directory = File(folder, UUID.randomUUID().toString())
        val audio = File(directory, "audio")
        val growing = GrowingFile(audio)
        val job = scope.launch {
            try {
                downloader.download(media, AudioFile(audio.path)) { _, _ -> growing.awaitDemand() }
                growing.complete()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                growing.failed()
            }
            awaitCancellation() // the song is played from there
        }
        job.invokeOnCompletion { directory.deleteRecursively() }
        return Running(growing, job)
    }
}

/**
 * Streams a search result's audio for a quick listen before it is added. Plain `MediaPlayer`, apart
 * from the Audio Engine, which only plays stored files. An HLS song (#30) is downloaded meanwhile, in [scope],
 * see [GrowingFile].
 */
class PreviewPlayer(private val downloads: PreviewDownloads, private val scope: CoroutineScope) {
    enum class State { Idle, Loading, Playing, Paused, Failed }

    private val _state = MutableStateFlow(State.Idle)
    val state: StateFlow<State> = _state
    private var player: MediaPlayer? = null
    private var download: PreviewDownloads.Running? = null

    fun play(media: ResolvedMedia) {
        stop()
        _state.value = State.Loading
        player = MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setOnPreparedListener {
                it.start()
                _state.value = State.Playing
            }
            setOnCompletionListener { _state.value = State.Paused }
            setOnErrorListener { _, _, _ ->
                _state.value = State.Failed
                true
            }
            try {
                when (media.audioDelivery) {
                    MediaDelivery.File -> setDataSource(media.audioUri)
                    MediaDelivery.Hls -> setDataSource(downloads.start(media, scope).also { download = it }.file)
                }
                prepareAsync()
            } catch (e: Exception) {
                _state.value = State.Failed
            }
        }
    }

    fun toggle() {
        val p = player ?: return
        when (_state.value) {
            State.Playing -> {
                p.pause()
                _state.value = State.Paused
            }
            State.Paused -> {
                p.start()
                _state.value = State.Playing
            }
            else -> Unit
        }
    }

    fun pause() {
        if (_state.value == State.Playing) toggle()
    }

    fun stop() {
        // First, as the player can't be released while it waits for more of the song.
        download?.close()
        download = null
        player?.release()
        player = null
        _state.value = State.Idle
    }
}
