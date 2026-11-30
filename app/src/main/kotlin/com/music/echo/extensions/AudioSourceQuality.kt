package com.music.echo.extensions

import java.util.Locale

internal data class AudioSourceQuality(
  val mimeType: String,
  val codec: String?,
  val bitrate: Int?,
  val sampleRate: Int? = null,
) {
  val is44100HzFlac: Boolean
    get() = codec == "flac" && sampleRate == 44_100

  val isLossless: Boolean
    get() =
      when {
        codec in LOSSLESS_CODECS -> true
        codec != null -> false
        mimeType in LOSSLESS_MIME_TYPES -> true
        else -> false
      }

  companion object {
    const val FLAC_STREAM_INFO_BYTES = 42
    const val ID3_HEADER_BYTES = 10
    const val MAX_FLAC_PROBE_BYTES = 64 * 1024
    private val LOSSLESS_CODECS = setOf("flac", "alac", "pcm")
    private val LOSSLESS_MIME_TYPES = setOf("audio/flac", "audio/alac", "audio/raw")
    private val LOSSY_CODECS = setOf("aac", "opus", "mp3", "mp2", "vorbis", "ac3", "eac3")
    private val CODECS = Regex("""(?:^|;)\s*codecs\s*=\s*["']?([^"';,]+)""", RegexOption.IGNORE_CASE)
    private val BITRATE = Regex("""^(\d+(?:\.\d+)?)\s*([km]?)(?:bps|b/s|bit/s|bitps)$""", RegexOption.IGNORE_CASE)

    fun from(
      format: String?,
      codec: String? = null,
      bitrate: Int? = null,
      sampleRate: Int? = null,
    ): AudioSourceQuality = parse(format, codec, bitrate, sampleRate, trustSampleMime = false)

    fun fromExtractedTrack(
      format: String?,
      codec: String? = null,
      bitrate: Int? = null,
      sampleRate: Int? = null,
    ): AudioSourceQuality = parse(format, codec, bitrate, sampleRate, trustSampleMime = true)

    private fun parse(
      format: String?,
      codec: String?,
      bitrate: Int?,
      sampleRate: Int?,
      trustSampleMime: Boolean,
    ): AudioSourceQuality {
      val value = format.orEmpty().trim().lowercase(Locale.ROOT)
      val source = value.substringBefore(';').trim()
      val mimeType =
        when (source) {
          "flac", "audio/x-flac", "application/x-flac" -> "audio/flac"
          "alac", "audio/x-alac", "audio/apple-lossless" -> "audio/alac"
          "pcm", "audio/pcm", "audio/l16", "audio/l24", "audio/l32" -> "audio/raw"
          "wav", "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "audio/wav"
          "aac" -> "audio/aac"
          "m4a", "mp4" -> "audio/mp4"
          "mp3", "audio/mp3", "audio/x-mp3" -> "audio/mpeg"
          "webm" -> "audio/webm"
          "opus" -> "audio/opus"
          "ogg" -> "audio/ogg"
          else -> source.ifBlank { "application/octet-stream" }
        }
      val mimeCodec = codecForMime(mimeType)
      val advertised = normalizeCodec(codec)
      val parameter = normalizeCodec(CODECS.find(value)?.groupValues?.get(1))
      // A selected extractor sample MIME describes what will actually be decoded. Extension
      // declarations can conflict. Treat a clear lossy signal as lossy until bytes prove otherwise.
      val normalizedCodec = if (trustSampleMime && mimeCodec != null) mimeCodec else
        listOf(advertised, parameter, mimeCodec).firstOrNull { it in LOSSY_CODECS }
          ?: listOf(advertised, parameter, mimeCodec).firstOrNull { it in LOSSLESS_CODECS }
          ?: advertised ?: parameter
      val resolvedMimeType =
        when {
          normalizedCodec == "flac" -> "audio/flac"
          normalizedCodec == "alac" -> "audio/alac"
          normalizedCodec == "pcm" -> "audio/raw"
          normalizedCodec != null && (mimeType == "application/octet-stream" || mimeType in LOSSLESS_MIME_TYPES) ->
            when (normalizedCodec) {
              "opus", "aac", "vorbis", "ac3", "eac3" -> "audio/$normalizedCodec"
              "mp3", "mp2" -> "audio/mpeg"
              else -> mimeType
            }
          else -> mimeType
        }
      return AudioSourceQuality(
        resolvedMimeType, normalizedCodec, bitrate?.takeIf { it > 0 }, sampleRate?.takeIf { it > 0 },
      )
    }

    private fun codecForMime(mimeType: String): String? = when (mimeType) {
      "audio/flac" -> "flac"
      "audio/alac" -> "alac"
      "audio/raw" -> "pcm"
      "audio/aac", "audio/aac-adts", "audio/mp4a-latm" -> "aac"
      "audio/opus", "audio/x-opus" -> "opus"
      "audio/mpeg" -> "mp3"
      "audio/mpeg-l2" -> "mp2"
      "audio/vorbis" -> "vorbis"
      "audio/ac3" -> "ac3"
      "audio/eac3", "audio/eac3-joc" -> "eac3"
      else -> null
    }

    private fun normalizeCodec(codec: String?): String? = when (
      val name = codec?.trim()?.trim('"', '\'')?.lowercase(Locale.ROOT)
    ) {
      "", "unknown", "none", "n/a", "null", "audio", "m4a", "mp4", "ogg", "wav", null -> null
      "fla", "flac" -> "flac"
      "alac", "apple lossless", "apple_lossless" -> "alac"
      "linear pcm", "pcm", "lpcm", "sowt", "twos", "ipcm", "fpcm" -> "pcm"
      "aac", "aac-lc", "he-aac", "mp4a" -> "aac"
      "mp3", "mpeg layer 3", ".mp3" -> "mp3"
      "mp2", "mpeg layer 2" -> "mp2"
      "ac-3", "dolby digital" -> "ac3"
      "ec-3", "eac3-joc", "dolby digital plus" -> "eac3"
      else -> when {
        name.startsWith("mp4a.") -> "aac"
        name.startsWith("pcm_") -> "pcm"
        else -> codecForMime(name) ?: name
      }
    }

    fun nativeFlacHeaderOffset(prefix: ByteArray): Int? {
      if (prefix.size < 3) return null
      if (prefix[0] != 'I'.code.toByte() || prefix[1] != 'D'.code.toByte() ||
        prefix[2] != '3'.code.toByte()
      ) return 0
      if (prefix.size < ID3_HEADER_BYTES || prefix[3].toInt() !in 2..4 || prefix[4] == 0xff.toByte()) {
        return null
      }
      var size = 0
      for (index in 6..9) {
        val value = prefix[index].toInt()
        if (value < 0) return null
        size = (size shl 7) or value
      }
      val footerBytes = if (prefix[3] == 4.toByte() && (prefix[5].toInt() and 0x10) != 0) ID3_HEADER_BYTES else 0
      val offset = ID3_HEADER_BYTES + size + footerBytes
      return offset.takeIf { it <= MAX_FLAC_PROBE_BYTES - FLAC_STREAM_INFO_BYTES }
    }

    fun nativeFlacSampleRate(bytes: ByteArray): Int? {
      val offset = nativeFlacHeaderOffset(bytes) ?: return null
      if (bytes.size < offset + FLAC_STREAM_INFO_BYTES ||
        bytes[offset] != 'f'.code.toByte() || bytes[offset + 1] != 'L'.code.toByte() ||
        bytes[offset + 2] != 'a'.code.toByte() || bytes[offset + 3] != 'C'.code.toByte() ||
        (bytes[offset + 4].toInt() and 0x7f) != 0 || bytes[offset + 5] != 0.toByte() ||
        bytes[offset + 6] != 0.toByte() || bytes[offset + 7] != 34.toByte()
      ) return null

      // The first FLAC metadata block is STREAMINFO. Its sample rate occupies 20 bits.
      val rate = ((bytes[offset + 18].toInt() and 0xff) shl 12) or
        ((bytes[offset + 19].toInt() and 0xff) shl 4) or ((bytes[offset + 20].toInt() and 0xff) ushr 4)
      return rate.takeIf { it > 0 }
    }

    fun parseBitrate(quality: String): Int? {
      val match = BITRATE.matchEntire(quality.trim()) ?: return null
      val scale = when (match.groupValues[2].lowercase(Locale.ROOT)) {
        "k" -> 1_000
        "m" -> 1_000_000
        else -> 1
      }
      return match.groupValues[1].toDoubleOrNull()?.times(scale)
        ?.takeIf { it in 1_000.0..10_000_000.0 }?.toInt()
    }
  }
}

internal val AddonStreamResponse.audioFormat: AudioSourceQuality
  get() = AudioSourceQuality.from(
    format,
    codec,
    bitrate?.takeIf { it > 0 } ?: AudioSourceQuality.parseBitrate(streamQuality) ?: AudioSourceQuality.parseBitrate(quality),
    verifiedFlacSampleRate,
  )
