// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import eu.schicht8.meavox.core.model.FailureKind
import eu.schicht8.meavox.core.model.FailureReason
import eu.schicht8.meavox.core.model.SourceId
import eu.schicht8.meavox.core.port.MediaUnavailable
import eu.schicht8.meavox.core.port.ResolvedMedia
import eu.schicht8.meavox.core.port.Source
import eu.schicht8.meavox.core.port.SourceCandidate
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.search.SearchExtractor
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.ContentAvailability
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

/**
 * One service behind NewPipeExtractor as a [Source] (ADR 1): its own [id] namespaces the Tracks
 * (`youtube:<video id>`). [contentFilter] restricts searches to songs or videos where the service
 * has such a filter. [asksForStream] tells the requests for the link of a single stream, if the service needs
 * them: the extractor leaves out a stream whose request fails.
 */
class NewPipeSource internal constructor(
    internal val service: StreamingService,
    override val id: SourceId,
    override val name: String,
    private val contentFilter: String?,
    private val asksForStream: (url: String) -> Boolean = { false },
) : Source {
    override suspend fun search(query: String): List<SourceCandidate> {
        val items = extracting {
            val handler = service.searchQHFactory.fromQuery(query, listOfNotNull(contentFilter), "")
            try {
                SearchInfo.getInfo(service, handler).relatedItems
            } catch (_: SearchExtractor.NothingFoundException) {
                emptyList()
            }
        }
        return candidates(items.filterIsInstance<StreamInfoItem>().filter { it.streamType !in live && it.contentAvailability !in unavailable })
    }

    /**
     * SoundCloud's results come without their IDs, and the extractor asks for each in a request of its own:
     * all at once, and one that fails only costs that result.
     */
    private suspend fun candidates(items: List<StreamInfoItem>): List<SourceCandidate> = coroutineScope {
        val outcomes = items.map { item ->
            async {
                try {
                    Result.success(extracting { Candidates.from(item, service, id) })
                } catch (e: MediaUnavailable) {
                    Result.failure(e)
                }
            }
        }.awaitAll()
        if (outcomes.isNotEmpty() && outcomes.all { it.isFailure }) outcomes.first().getOrThrow()
        outcomes.mapNotNull { it.getOrNull() }
    }

    override suspend fun lookUp(url: String): SourceCandidate? = extracting {
        if (service.getLinkTypeByUrl(url) != StreamingService.LinkType.STREAM) return@extracting null
        Candidates.from(StreamInfo.getInfo(service, url), service, id)
    }

    override suspend fun resolve(sourceTrackId: String): ResolvedMedia = extracting { noticed ->
        val info = StreamInfo.getInfo(service, service.streamLHFactory.getUrl(sourceTrackId))
        // The best stream may be among those left out, and another one would start an interrupted download over.
        if (noticed.broken.any(asksForStream)) throw unreachable(null)
        val choice = AudioStreamChoice.best(info.audioStreams)
            ?: throw MediaUnavailable(FailureReason(FailureKind.NoDownloadableAudio, service = name), retryable = false)
        ResolvedMedia(audioUri = choice.stream.content, audioKey = choice.key, videoUri = null, audioDelivery = choice.delivery)
    }

    override suspend fun coverUrl(sourceTrackId: String): String? = extracting {
        Candidates.coverUrl(StreamInfo.getInfo(service, service.streamLHFactory.getUrl(sourceTrackId)).thumbnails)
    }

    /** Runs extractor code off the main thread and turns its failures into [MediaUnavailable]. */
    private suspend fun <T> extracting(block: (NoticingDownloader.Noticed) -> T): T = runInterruptible(Dispatchers.IO) {
        NoticingDownloader.noticing { noticed ->
            try {
                block(noticed)
            } catch (e: ContentNotAvailableException) {
                throw MediaUnavailable(FailureReason(FailureKind.TrackUnavailable, e.message, name), retryable = false, e)
            } catch (e: ReCaptchaException) {
                throw MediaUnavailable(FailureReason(FailureKind.CaptchaRequired, service = name), retryable = true, e)
            } catch (e: IOException) {
                throw unreachable(e)
            } catch (e: ExtractionException) {
                val busy = noticed.lastBusy
                throw when {
                    noticed.lastBroke -> unreachable(e)
                    busy != null -> MediaUnavailable(FailureReason(FailureKind.ServerBusy, "$busy", name), retryable = true, e)
                    else -> MediaUnavailable(FailureReason(FailureKind.ServiceChanged, e.message, name), retryable = false, e)
                }
            }
        }
    }

    private fun unreachable(cause: Exception?) = MediaUnavailable(FailureReason(FailureKind.ServiceUnreachable, cause?.message, name), retryable = true, cause)

    private companion object {
        val live = setOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM)

        /** Paid (e.g. SoundCloud Go+), members-only or not yet published: can't be downloaded. */
        val unavailable = setOf(ContentAvailability.PAID, ContentAvailability.MEMBERSHIP, ContentAvailability.UPCOMING)
    }
}
