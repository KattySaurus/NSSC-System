package com.ssc.transmitter

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.InputStream
import kotlin.math.log10
import kotlin.math.min

/** ReplayGain metadata reader for FLAC Vorbis comments and MP3 ID3v2 TXXX frames. */
internal object ReplayGainReader {
    data class Result(val gainDb: Float, val peak: Float?)

    private const val MAX_METADATA_BYTES = 4 * 1024 * 1024

    fun read(context: Context, uri: Uri, fileName: String): Result? {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension != "flac" && extension != "mp3") return null
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                when (extension) {
                    "flac" -> readFlac(input)
                    "mp3" -> readMp3(input)
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun fromComments(comments: Iterable<String>): Result? {
        val tags = mutableMapOf<String, String>()
        comments.forEach { comment ->
            val split = comment.indexOf('=')
            if (split > 0) tags[comment.substring(0, split).trim().uppercase()] =
                comment.substring(split + 1).trim()
        }
        val gain = parseGain(tags["REPLAYGAIN_TRACK_GAIN"])
            ?: parseGain(tags["REPLAYGAIN_ALBUM_GAIN"]) ?: return null
        val peak = (tags["REPLAYGAIN_TRACK_PEAK"] ?: tags["REPLAYGAIN_ALBUM_PEAK"])
            ?.toFloatOrNull()?.takeIf { it > 0f }
        return Result(limitForPeak(gain, peak), peak)
    }

    internal fun parseTxxx(description: String, value: String): Pair<String, String>? {
        val key = description.trim().uppercase()
        if (key != "REPLAYGAIN_TRACK_GAIN" && key != "REPLAYGAIN_ALBUM_GAIN" &&
            key != "REPLAYGAIN_TRACK_PEAK" && key != "REPLAYGAIN_ALBUM_PEAK") return null
        return key to value.trim()
    }

    internal fun parseGain(value: String?): Float? {
        if (value.isNullOrBlank()) return null
        val number = Regex("^[\\s]*([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+))\\s*(?:dB)?[\\s]*$",
            RegexOption.IGNORE_CASE).matchEntire(value)?.groupValues?.get(1) ?: return null
        return number.toFloatOrNull()?.takeIf { it.isFinite() && it in -60f..30f }
    }

    private fun limitForPeak(gain: Float, peak: Float?): Float {
        if (peak == null || peak <= 0f) return gain
        val ceiling = (-20.0 * log10(peak.toDouble())).toFloat()
        return min(gain, ceiling)
    }

    private fun readFlac(input: InputStream): Result? {
        val stream = BufferedInputStream(input)
        val magic = ByteArray(4)
        if (!readFullyOrFalse(stream, magic) || String(magic, Charsets.US_ASCII) != "fLaC") return null
        var last = false
        while (!last) {
            val typeAndLast = stream.read()
            if (typeAndLast < 0) return null
            last = typeAndLast and 0x80 != 0
            val b1 = stream.read(); val b2 = stream.read(); val b3 = stream.read()
            if (b1 < 0 || b2 < 0 || b3 < 0) return null
            val length = (b1 shl 16) or (b2 shl 8) or b3
            if (length < 0 || length > MAX_METADATA_BYTES) return null
            if (typeAndLast and 0x7F == 4) {
                val block = ByteArray(length)
                if (!readFullyOrFalse(stream, block)) return null
                return parseVorbisBlock(block)
            }
            if (!skipFully(stream, length)) return null
        }
        return null
    }

    private fun parseVorbisBlock(block: ByteArray): Result? {
        var offset = 0
        fun littleInt(): Int? {
            if (offset + 4 > block.size) return null
            val value = (block[offset].toInt() and 0xFF) or
                ((block[offset + 1].toInt() and 0xFF) shl 8) or
                ((block[offset + 2].toInt() and 0xFF) shl 16) or
                ((block[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4
            return value
        }
        val vendorLength = littleInt()?.takeIf { it >= 0 && it <= block.size - offset } ?: return null
        offset += vendorLength
        val count = littleInt()?.takeIf { it in 0..100_000 } ?: return null
        val comments = ArrayList<String>(min(count, 256))
        repeat(count) {
            val length = littleInt()?.takeIf { it >= 0 && it <= block.size - offset } ?: return null
            comments += String(block, offset, length, Charsets.UTF_8)
            offset += length
        }
        return fromComments(comments)
    }

    private fun readMp3(input: InputStream): Result? {
        val stream = BufferedInputStream(input)
        val header = ByteArray(10)
        if (!readFullyOrFalse(stream, header)) return null
        if (String(header, 0, 3, Charsets.US_ASCII) != "ID3") return null
        val version = header[3].toInt() and 0xFF
        if (version !in 3..4) return null
        val tagSize = synchsafe(header, 6)
        if (tagSize !in 1..MAX_METADATA_BYTES) return null
        val tag = ByteArray(tagSize)
        if (!readFullyOrFalse(stream, tag)) return null
        val comments = mutableListOf<String>()
        var offset = 0
        while (offset + 10 <= tag.size) {
            val id = String(tag, offset, 4, Charsets.US_ASCII)
            if (id.all { it == '\u0000' }) break
            val size = if (version == 4) synchsafe(tag, offset + 4) else
                ((tag[offset + 4].toInt() and 0xFF) shl 24) or
                ((tag[offset + 5].toInt() and 0xFF) shl 16) or
                ((tag[offset + 6].toInt() and 0xFF) shl 8) or
                (tag[offset + 7].toInt() and 0xFF)
            offset += 10
            if (size <= 0 || size > tag.size - offset) break
            if (id == "TXXX") {
                val data = tag.copyOfRange(offset, offset + size)
                if (data.isNotEmpty()) {
                    val encoding = data[0].toInt() and 0xFF
                    val charset = when (encoding) {
                        1 -> Charsets.UTF_16
                        2 -> Charsets.UTF_16BE
                        3 -> Charsets.UTF_8
                        else -> Charsets.ISO_8859_1
                    }
                    val decoded = String(data, 1, data.size - 1, charset).trim('\u0000')
                    val parts = decoded.split('\u0000', limit = 2)
                    if (parts.size == 2) {
                        parseTxxx(parts[0], parts[1])?.let { (key, value) ->
                            comments += "$key=$value"
                        }
                    }
                }
            }
            offset += size
        }
        return fromComments(comments)
    }

    private fun synchsafe(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return -1
        return ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)
    }

    private fun readFullyOrFalse(input: InputStream, bytes: ByteArray): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count <= 0) return false
            offset += count
        }
        return true
    }

    private fun skipFully(input: InputStream, count: Int): Boolean {
        var remaining = count.toLong()
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) remaining -= skipped
            else {
                if (input.read() < 0) return false
                remaining--
            }
        }
        return true
    }
}
