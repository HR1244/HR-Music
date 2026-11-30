package com.music.echo.extensions

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ExtensionStreamResolutionTest {
  @Test
  fun directAndExpiredMediaFailuresContinueToOtherIdsAndQueries() = runTest {
    val calls = mutableListOf<String>()
    withExtension { request ->
      val path = request.url.encodedPath
      calls.add(path)
      when (path) {
        "/stream/direct" -> request.reply(503)
        "/search" -> when (request.url.queryParameter("q")) {
          "Timeless The Weeknd" -> request.reply(200, tracks("expired", "missing"))
          "Timeless The Weeknd Playboi Carti" -> request.reply(200, tracks("album"))
          else -> request.reply(200, tracks())
        }
        "/stream/expired" -> request.reply(200, stream("/expired.flac"))
        "/expired.flac" -> request.reply(403)
        "/stream/missing" -> request.reply(404)
        "/stream/album" -> request.reply(200, stream("/album.flac"))
        "/album.flac" -> request.reply(206, flacHeader().toResponseBody())
        else -> request.reply(404)
      }
    }.use { extension ->
      val result = extension.manager.resolveStream(
        "Timeless (feat. Playboi Carti)", "The Weeknd, Playboi Carti", 256_000, "addon_test_direct",
        accepts = { it.audioFormat.isLossless },
        preferCdQualityFlac = true,
      )
      assertEquals(44_100, result?.verifiedFlacSampleRate)
      assertEquals("https://lossless.example/stream/album?quality=LOSSLESS", result?.renditionKey)
      assertEquals(
        listOf(
          "/stream/direct", "/search", "/stream/expired", "/expired.flac",
          "/stream/missing", "/search", "/stream/album", "/album.flac",
        ),
        calls,
      )
    }
  }

  @Test
  fun triesKnownProviderAlternativeAfterRootWinnerFails() = runTest {
    withExtension { request ->
      when (request.url.encodedPath) {
        "/search" -> request.reply(200, tracks("root"))
        "/stream/root" -> request.reply(502)
        "/manifest.json" -> request.reply(200, """{"id":"com.echomusic.lossless"}""")
        "/c/search" -> request.reply(200, tracks("provider"))
        "/c/stream/provider" -> request.reply(200, stream("/provider.flac"))
        "/provider.flac" -> request.reply(206, flacHeader().toResponseBody())
        else -> request.reply(404)
      }
    }.use { extension ->
      val result = extension.manager.resolveStream(
        "Timeless", "The Weeknd, Playboi Carti", 256_000, "youtube-id",
        accepts = { it.audioFormat.isLossless },
        preferCdQualityFlac = true,
      )
      assertEquals(44_100, result?.verifiedFlacSampleRate)
      assertEquals("https://lossless.example/c/stream/provider?quality=LOSSLESS", result?.renditionKey)
    }
  }

  @Test
  fun aFailedSearchMovesToAnotherProviderWithoutRepeatingQueryVariants() = runTest {
    var rootSearches = 0
    withExtension { request ->
      when (request.url.encodedPath) {
        "/search" -> {
          rootSearches++
          request.reply(503)
        }
        "/manifest.json" -> request.reply(200, """{"id":"com.echomusic.lossless"}""")
        "/c/search" -> request.reply(200, tracks("good"))
        "/c/stream/good" -> request.reply(200, stream("/good.flac"))
        "/good.flac" -> request.reply(206, flacHeader().toResponseBody())
        else -> request.reply(404)
      }
    }.use { extension ->
      val result = extension.manager.resolveStream(
        "Timeless", "The Weeknd, Playboi Carti", 256_000, "youtube-id",
        accepts = { it.audioFormat.isLossless },
        preferCdQualityFlac = true,
      )

      assertEquals(1, rootSearches)
      assertEquals(44_100, result?.verifiedFlacSampleRate)
    }
  }

  @Test
  fun aRangeUnsupportedResponseKeepsTheRenditionForPlaybackValidation() = runTest {
    withExtension { request ->
      when (request.url.encodedPath) {
        "/stream/direct" -> request.reply(200, stream("/native.flac"))
        "/native.flac" -> request.reply(416)
        else -> request.reply(404)
      }
    }.use { extension ->
      val result = extension.manager.resolveStream(null, null, null, "addon_test_direct", accepts = { it.audioFormat.isLossless })
      assertEquals("https://lossless.example/native.flac", result?.url)
      assertNull(result?.verifiedFlacSampleRate)
    }
  }

  @Test
  fun distinguishesMalformedSuccessFromAConfirmedMissingTrack() = runTest {
    withExtension { request ->
      if (request.url.encodedPath == "/search") request.reply(200, "<html>bad response</html>")
      else request.reply(404)
    }.use { extension ->
      val result = runCatching {
        extension.manager.resolveStream("Timeless", "The Weeknd", 256_000, "youtube-id")
      }
      assertTrue(result.exceptionOrNull() is AddonSourceUnavailable)
    }
    withExtension { request ->
      if (request.url.encodedPath == "/search") request.reply(200, tracks()) else request.reply(404)
    }.use { extension ->
      assertNull(extension.manager.resolveStream("Timeless", "The Weeknd", 256_000, "youtube-id"))
    }
  }

  private suspend fun withExtension(response: (Request) -> Response): TestExtension {
    val client = OkHttpClient.Builder().addInterceptor { response(it.request()) }.build()
    val manager = ExtensionManager(RuntimeEnvironment.getApplication(), client)
    manager.addAddon(AddonEndpoint("test", "Lossless", "https://lossless.example"))
    return TestExtension(manager)
  }

  private class TestExtension(val manager: ExtensionManager)

  private suspend fun TestExtension.use(block: suspend (TestExtension) -> Unit) {
    try {
      block(this)
    } finally {
      manager.removeAddon("test")
    }
  }

  private fun tracks(vararg ids: String): String = ids.joinToString(
    prefix = """{"tracks":[""",
    postfix = "]}",
  ) { """{"id":"$it","title":"Timeless","artist":"The Weeknd & Playboi Carti","duration":256}""" }

  private fun stream(path: String): String = """{"url":"https://lossless.example$path","format":"flac"}"""

  private fun Request.reply(status: Int, text: String = ""): Response = reply(status, text.toResponseBody())

  private fun Request.reply(status: Int, body: ResponseBody): Response =
    Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(status).message("Test").body(body).build()

  private fun flacHeader(): ByteArray = ByteArray(42).apply {
    "fLaC".encodeToByteArray().copyInto(this)
    this[7] = 34
    this[18] = (44_100 shr 12).toByte()
    this[19] = (44_100 shr 4).toByte()
    this[20] = ((44_100 and 0xF) shl 4).toByte()
  }
}
