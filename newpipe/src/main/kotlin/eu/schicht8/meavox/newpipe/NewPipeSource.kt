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
import kotlinx.coroutines.runInterruptible
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.Page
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
 * them: the extractor leaves out a stream whose request fails. [downloadableIn] reads the service's answer to
 * a search for the IDs of the results that can be downloaded, by their link, if the extractor doesn't tell.
 */
class NewPipeSource internal constructor(
    internal val service: StreamingService,
    override val id: SourceId,
    override val name: String,
    private val contentFilter: String?,
    private val asksForStream: (url: String) -> Boolean = { false },
    private val downloadableIn: ((answer: String) -> Map<String, String>)? = null,
) : Source {
    override suspend fun search(query: String): List<SourceCandidate> = extracting { noticed ->
        val handler = service.searchQHFactory.fromQuery(query, listOfNotNull(contentFilter), "")
        val first = try {
            SearchInfo.getInfo(service, handler)
        } catch (_: SearchExtractor.NothingFoundException) {
            return@extracting emptyList()
        }
        val found = candidates(first.relatedItems, noticed).toMutableList()
        if (downloadableIn == null) return@extracting found
        // What was left out makes room for more.
        var next = first.nextPage
        var pages = 1
        while (found.size < ENOUGH_RESULTS && pages < MAX_PAGES && Page.isValid(next)) {
            try {
                val page = SearchInfo.getMoreItems(service, handler, next)
                found += candidates(page.items, noticed)
                next = page.nextPage
                pages++
            } catch (e: Exception) {
                if (e !is IOException && e !is ExtractionException) throw e
                break // what was found so far is better than nothing
            }
        }
        found.distinctBy { it.id }
    }

    /** The songs among [items], just read from the answer [noticed] last, that can be downloaded as far as the service says. */
    private fun candidates(items: List<InfoItem>, noticed: NoticingDownloader.Noticed): List<SourceCandidate> {
        val songs = items.filterIsInstance<StreamInfoItem>().filter { it.streamType !in live && it.contentAvailability !in unavailable }
        if (downloadableIn == null) return songs.map { Candidates.from(it, service.streamLHFactory.getId(it.url), id) }
        val ids = downloadableIn.invoke(noticed.lastAnswer.orEmpty())
        return songs.mapNotNull { song -> ids[song.url]?.let { Candidates.from(song, it, id) } }
    }

    override suspend fun lookUp(url: String): SourceCandidate? = extracting {
        if (service.getLinkTypeByUrl(url) != StreamingService.LinkType.STREAM) return@extracting null
        StreamInfo.getInfo(service, url).let { Candidates.from(it, service.streamLHFactory.getId(it.url), id) }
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
        /** A search that leaves out results asks for more until it has this many, or asked for [MAX_PAGES] pages. */
        const val ENOUGH_RESULTS = 10
        const val MAX_PAGES = 5

        val live = setOf(StreamType.LIVE_STREAM, StreamType.AUDIO_LIVE_STREAM)

        /** Paid, members-only or not yet published: can't be downloaded. SoundCloud's Go+ songs aren't marked so, see [SoundCloudResults]. */
        val unavailable = setOf(ContentAvailability.PAID, ContentAvailability.MEMBERSHIP, ContentAvailability.UPCOMING)
    }
}
