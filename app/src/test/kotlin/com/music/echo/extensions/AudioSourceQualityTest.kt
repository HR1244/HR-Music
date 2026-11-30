package com.music.echo.extensions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSourceQualityTest {
  @Test
  fun `native FLAC header distinguishes 44 point 1 and 48 kHz`() {
    val cd = flacHeader(0x0a, 0xc4, 0x42)
    val at48kHz = flacHeader(0x0b, 0xb8, 0x02)
    val declared = AddonStreamResponse(quality = "LOSSLESS")

    assertEquals(44_100, AudioSourceQuality.nativeFlacSampleRate(cd))
    assertEquals(48_000, AudioSourceQuality.nativeFlacSampleRate(at48kHz))
    assertFalse(declared.audioFormat.is44100HzFlac)
    assertTrue(declared.copy(format = "flac", verifiedFlacSampleRate = 44_100).audioFormat.is44100HzFlac)
    assertFalse(declared.copy(format = "flac", verifiedFlacSampleRate = 48_000).audioFormat.is44100HzFlac)
  }

  @Test
  fun `lossy truncated and malformed headers cannot verify native FLAC`() {
    val opus = ByteArray(42).also { "OggS".encodeToByteArray().copyInto(it) }
    val truncated = flacHeader(0x0a, 0xc4, 0x42).copyOf(41)
    val wrongBlockLength = flacHeader(0x0a, 0xc4, 0x42).also { it[7] = 10 }

    assertNull(AudioSourceQuality.nativeFlacSampleRate(opus))
    assertNull(AudioSourceQuality.nativeFlacSampleRate(truncated))
    assertNull(AudioSourceQuality.nativeFlacSampleRate(wrongBlockLength))
  }

  @Test
  fun `native FLAC can follow a bounded ID3 header and footer`() {
    val tag = id3Header(36, footer = true)
    val bytes = tag + ByteArray(36 + 10) + flacHeader(0x0a, 0xc4, 0x42)
    assertEquals(56, AudioSourceQuality.nativeFlacHeaderOffset(tag))
    assertEquals(44_100, AudioSourceQuality.nativeFlacSampleRate(bytes))
    assertNull(AudioSourceQuality.nativeFlacSampleRate(bytes.copyOf(bytes.size - 1)))
    assertNull(AudioSourceQuality.nativeFlacHeaderOffset(id3Header(AudioSourceQuality.MAX_FLAC_PROBE_BYTES)))
    assertNull(AudioSourceQuality.nativeFlacHeaderOffset(tag.copyOf(9)))
    assertNull(AudioSourceQuality.nativeFlacHeaderOffset(tag.copyOf().also { it[6] = 0x80.toByte() }))
  }

  @Test
  fun `extractor sample MIME takes precedence over generic or misleading codec metadata`() {
    val flac = AudioSourceQuality.fromExtractedTrack("audio/x-flac", "unknown", sampleRate = 44_100)
    val alac = AudioSourceQuality.fromExtractedTrack("audio/alac", "mp4a.40.2")
    val raw = AudioSourceQuality.fromExtractedTrack("audio/L24", "linear pcm")
    val opus = AudioSourceQuality.fromExtractedTrack("audio/opus", "flac")

    assertTrue(flac.is44100HzFlac)
    assertEquals("alac", alac.codec)
    assertTrue(alac.isLossless)
    assertEquals("pcm", raw.codec)
    assertTrue(raw.isLossless)
    assertEquals("opus", opus.codec)
    assertFalse(opus.isLossless)
  }

  @Test
  fun `contradictory codec or MIME claims cannot satisfy lossless at extension resolution`() {
    assertFalse(AddonStreamResponse(format = "audio/flac", codec = "opus").audioFormat.isLossless)
    assertFalse(AddonStreamResponse(format = "audio/flac", codec = "audio/opus").audioFormat.isLossless)
    assertFalse(AddonStreamResponse(format = "audio/opus", codec = "flac").audioFormat.isLossless)
    assertFalse(AddonStreamResponse(format = "audio/flac; codecs='aac'", codec = "unknown").audioFormat.isLossless)
    assertFalse(AddonStreamResponse(format = "wav", quality = "LOSSLESS").audioFormat.isLossless)
    assertTrue(AddonStreamResponse(format = "audio/x-alac", codec = "m4a").audioFormat.isLossless)
    assertTrue(AddonStreamResponse(format = "wav", codec = "pcm_s24le").audioFormat.isLossless)
  }

  @Test
  fun `bitrate unit hints retain units and do not turn quality labels into facts`() {
    assertEquals(320_000, AudioSourceQuality.parseBitrate("320 kbit/s"))
    assertEquals(320_000, AudioSourceQuality.parseBitrate("320000 bps"))
    assertEquals(1_200_000, AudioSourceQuality.parseBitrate("1.2 Mbps"))
    assertEquals(320_000, AddonStreamResponse(bitrate = 0, quality = "320 kbps").audioFormat.bitrate)
    assertNull(AudioSourceQuality.parseBitrate("LOSSLESS"))
    assertNull(AudioSourceQuality.parseBitrate("320"))
  }

  private fun id3Header(size: Int, footer: Boolean = false): ByteArray = ByteArray(10).apply {
    "ID3".encodeToByteArray().copyInto(this)
    this[3] = (if (footer) 4 else 3).toByte()
    if (footer) this[5] = 0x10
    for (index in 6..9) this[index] = ((size shr ((9 - index) * 7)) and 0x7f).toByte()
  }

  private fun flacHeader(first: Int, second: Int, third: Int): ByteArray =
    ByteArray(42).apply {
      "fLaC".encodeToByteArray().copyInto(this)
      this[4] = 0x80.toByte()
      this[7] = 34
      this[18] = first.toByte()
      this[19] = second.toByte()
      this[20] = third.toByte()
    }
}
