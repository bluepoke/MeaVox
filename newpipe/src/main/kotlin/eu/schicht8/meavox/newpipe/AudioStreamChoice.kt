// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import eu.schicht8.meavox.core.port.MediaDelivery
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod

/**
 * Which of a song's audio streams becomes its Original Audio (ADR 8: kept as downloaded): the
 * original-language track with the highest bitrate in a format Android decodes. A plain HTTP file is
 * preferred; HLS is for a Source that offers nothing else, like SoundCloud (#30). [key] names the stream,
 * so a resumed download can check it is still the same file.
 */
class AudioStreamChoice private constructor(val stream: AudioStream) {
    val delivery: MediaDelivery
        get() = if (stream.deliveryMethod == DeliveryMethod.HLS) MediaDelivery.Hls else MediaDelivery.File

    val key: String
        get() = "${stream.format?.name}-${stream.averageBitrate}-${stream.id}" + if (delivery == MediaDelivery.Hls) "-hls" else ""

    companion object {
        /** Formats Android's decoders read, best first when bitrates are equal. */
        private val decodable = listOf(MediaFormat.WEBMA_OPUS, MediaFormat.OPUS, MediaFormat.M4A, MediaFormat.MP3, MediaFormat.WEBMA, MediaFormat.OGG)

        /** Those whose HLS segments make up one file when appended. */
        private val appendable = setOf(MediaFormat.M4A, MediaFormat.MP3)

        fun best(streams: List<AudioStream>): AudioStreamChoice? {
            // Dubbed or described versions are not the song.
            val original = streams.filter { it.isUrl && (it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL) }
            val files = original.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.format in decodable }
            val hls = original.filter { it.deliveryMethod == DeliveryMethod.HLS && it.format in appendable }
            return files.ifEmpty { hls }
                .maxWithOrNull(compareBy<AudioStream> { it.averageBitrate }.thenByDescending { decodable.indexOf(it.format) })
                ?.let(::AudioStreamChoice)
        }
    }
}
