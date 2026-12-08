// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.newpipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.schabi.newpipe.extractor.exceptions.ParsingException

/**
 * SoundCloud's own answer to a search, read for what NewPipeExtractor doesn't pass on (#30): a song's ID, and
 * whether it can be downloaded. Go+ songs can't, nor can songs blocked in the user's country or served only
 * with DRM; the extractor finds that out when such a song is resolved, too late for a list of results.
 */
internal object SoundCloudResults {
    /** The IDs of the songs in [answer] that can be downloaded, by their link. */
    fun downloadable(answer: String): Map<String, String> = try {
        Json.parseToJsonElement(answer).jsonObject.getValue("collection").jsonArray
            .map { it.jsonObject }
            .filter { it.text("policy") in FREE && it.hasPlainAudio() }
            // The extractor makes every link https too.
            .associate { checkNotNull(it.text("permalink_url")).replaceFirst("http://", "https://") to checkNotNull(it.text("id")) }
    } catch (e: RuntimeException) { // no JSON, or not the fields expected
        throw ParsingException("Could not read SoundCloud's search results", e)
    }

    /** Whether one of the formats that [AudioStreamChoice] accepts is served without encryption. */
    private fun JsonObject.hasPlainAudio(): Boolean = this["media"]?.jsonObject?.get("transcodings")?.jsonArray.orEmpty().any {
        val transcoding = it.jsonObject
        val preset = transcoding.text("preset").orEmpty()
        transcoding["format"]?.jsonObject?.text("protocol") in PLAIN && FORMATS.any(preset::contains)
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    /** The policies of songs everyone can play, some with ads; the extractor refuses all others. */
    private val FREE = setOf("ALLOW", "MONETIZE")
    private val PLAIN = setOf("hls", "progressive")
    private val FORMATS = listOf("aac_160k", "aac_96k", "mp3")
}
