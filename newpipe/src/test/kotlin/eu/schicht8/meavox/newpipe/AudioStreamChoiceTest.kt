// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import eu.schicht8.meavox.core.port.MediaDelivery
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class AudioStreamChoiceTest {
    private fun stream(
        id: String,
        format: MediaFormat,
        bitrate: Int,
        delivery: DeliveryMethod = DeliveryMethod.PROGRESSIVE_HTTP,
        track: AudioTrackType? = null,
    ): AudioStream = AudioStream.Builder()
        .setId(id)
        .setContent("https://media.example/$id", true)
        .setMediaFormat(format)
        .setDeliveryMethod(delivery)
        .setAverageBitrate(bitrate)
        .apply { if (track != null) setAudioTrackType(track) }
        .build()

    @Test
    fun `the best downloadable original audio is chosen`() {
        // What YouTube typically offers, plus a dubbed track and a stream only reachable over DASH.
        val streams = listOf(
            stream("139", MediaFormat.M4A, 48),
            stream("140", MediaFormat.M4A, 128),
            stream("251", MediaFormat.WEBMA_OPUS, 160),
            stream("251-dub", MediaFormat.WEBMA_OPUS, 160, track = AudioTrackType.DUBBED),
            stream("dash", MediaFormat.M4A, 256, delivery = DeliveryMethod.DASH),
        )

        assertEquals("251", AudioStreamChoice.best(streams)?.stream?.id)
    }

    @Test
    fun `the choice names the stream so a resumed download can tell it is the same file`() {
        val opus = listOf(stream("251", MediaFormat.WEBMA_OPUS, 160))
        val m4a = listOf(stream("140", MediaFormat.M4A, 128))

        assertEquals(AudioStreamChoice.best(opus)?.key, AudioStreamChoice.best(opus)?.key)
        assertNotEquals(AudioStreamChoice.best(opus)?.key, AudioStreamChoice.best(m4a)?.key)
    }

    @Test
    fun `a Source that offers HLS only is downloaded over HLS, in the best quality`() {
        // What SoundCloud typically offers.
        val streams = listOf(
            stream("aac_96k", MediaFormat.M4A, 96, delivery = DeliveryMethod.HLS),
            stream("aac_160k", MediaFormat.M4A, 160, delivery = DeliveryMethod.HLS),
            stream("mp3_1_0", MediaFormat.MP3, 128, delivery = DeliveryMethod.HLS),
        )

        val choice = AudioStreamChoice.best(streams)

        assertEquals("aac_160k", choice?.stream?.id)
        assertEquals(MediaDelivery.Hls, choice?.delivery)
    }

    @Test
    fun `a plain file is preferred over HLS, and told from the same audio over HLS`() {
        val hls = stream("mp3_1_0", MediaFormat.MP3, 128, delivery = DeliveryMethod.HLS)
        val better = stream("aac_160k", MediaFormat.M4A, 160, delivery = DeliveryMethod.HLS)
        val file = stream("mp3_1_0", MediaFormat.MP3, 128)

        val choice = AudioStreamChoice.best(listOf(hls, better, file))

        assertEquals(file, choice?.stream)
        assertEquals(MediaDelivery.File, choice?.delivery)
        assertNotEquals(AudioStreamChoice.best(listOf(hls))?.key, choice?.key)
    }

    @Test
    fun `no downloadable audio gives no choice`() {
        // Segments of an Ogg file each start a stream of their own, so appending them gives no plain file.
        assertNull(AudioStreamChoice.best(listOf(stream("opus_0_0", MediaFormat.OPUS, 64, delivery = DeliveryMethod.HLS))))
        assertNull(AudioStreamChoice.best(listOf(stream("dash", MediaFormat.M4A, 256, delivery = DeliveryMethod.DASH))))
    }
}
