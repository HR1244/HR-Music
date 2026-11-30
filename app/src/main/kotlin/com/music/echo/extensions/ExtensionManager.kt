package com.music.echo.extensions

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.music.innertube.YouTube
import com.music.innertube.models.Artist
import com.music.innertube.models.SongItem
import dagger.hilt.android.qualifiers.ApplicationContext
import echo.music.iad1tya.utils.dataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.TimeUnit

@Serializable
data class AddonEndpoint(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true
)

@Serializable
data class AddonTrack(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val duration: Int? = null,
    val artworkURL: String? = null,
    val albumArtworkURL: String? = null
)

@Serializable
data class AddonStreamResponse(
    val url: String = "",
    val format: String = "",
    val quality: String = "",
    val streamQuality: String = "",
    val audioQuality: String = "",
    val codec: String? = null,
    val bitrate: Int? = null,
    @Transient internal val verifiedFlacSampleRate: Int? = null,
    @Transient internal val renditionKey: String? = null,
)

@Serializable
data class AddonManifest(
    val id: String = "",
    val name: String = "",
    val version: String = ""
)

internal enum class AddonStreamQuality { LOSSLESS, HIGH, LOW }

internal class AddonSourceUnavailable(cause: IOException? = null) :
    IOException("An audio extension is temporarily unavailable", cause)

@Singleton
class ExtensionManager internal constructor(
    private val context: Context,
    private val httpClient: OkHttpClient,
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        context,
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .fastFallback(true)
            .build(),
    )

    private val flacProbeClient = httpClient.newBuilder()
        .callTimeout(3, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()
    private val ADDONS_KEY = stringPreferencesKey("extensions_addons_list")
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun sanitizeUrl(url: String): String {
        var u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "https://$u"
        }
        u = u.removeSuffix("/")
        if (u.endsWith("/manifest.json", ignoreCase = true)) {
            u = u.substringBeforeLast("/manifest.json")
        }
        return u.removeSuffix("/")
    }

    fun observeAddons(): Flow<List<AddonEndpoint>> = context.dataStore.data.map { preferences ->
        decodeAddons(preferences[ADDONS_KEY])
    }

    suspend fun getAddons(): List<AddonEndpoint> = observeAddons().first()

    private fun decodeAddons(jsonStr: String?): List<AddonEndpoint> {
        if (jsonStr == null) return emptyList()
        return try {
            json.decodeFromString<List<AddonEndpoint>>(jsonStr).map {
                it.copy(url = sanitizeUrl(it.url))
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    suspend fun hasEnabledAddons(): Boolean = getAddons().any { it.enabled }

    suspend fun fetchAddonName(baseUrl: String): String? = withContext(Dispatchers.IO) {
        try {
            val manifestUrl = "${baseUrl.removeSuffix("/")}/manifest.json"
            val request = Request.Builder().url(manifestUrl).build()
            val response = httpClient.newCall(request).execute()
            response.use { res ->
                val body = res.body?.string()
                if (res.isSuccessful && !body.isNullOrEmpty()) {
                    val manifest = json.decodeFromString<AddonManifest>(body)
                    if (manifest.name.isNotBlank()) return@withContext manifest.name
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("ExtensionManager", "Could not fetch manifest for $baseUrl: ${e.message}")
        }
        null
    }

    suspend fun addAddon(endpoint: AddonEndpoint) {
        val sanitizedUrl = sanitizeUrl(endpoint.url)
        val resolvedName = if (endpoint.name.isBlank()) {
            fetchAddonName(sanitizedUrl) ?: "Custom Addon"
        } else {
            endpoint.name
        }
        updateAddons { addons -> addons + endpoint.copy(name = resolvedName, url = sanitizedUrl) }
    }

    suspend fun connectHostedAddon(name: String, baseUrl: String) {
        val url = sanitizeUrl(baseUrl)
        val existingUrl = requireNotNull(url.toHttpUrlOrNull())
        val endpoint = AddonEndpoint(UUID.randomUUID().toString(), name, url)
        updateAddons { addons ->
            val existing = addons.firstOrNull { it.url.toHttpUrlOrNull() == existingUrl }
            if (existing == null) addons + endpoint
            else addons.map { if (it.id == existing.id) it.copy(enabled = true) else it }
        }
    }

    suspend fun toggleAddon(id: String, enabled: Boolean) {
        updateAddons { addons -> addons.map { if (it.id == id) it.copy(enabled = enabled) else it } }
    }

    suspend fun removeAddon(id: String) {
        updateAddons { addons -> addons.filter { it.id != id } }
    }

    private suspend fun updateAddons(transform: (List<AddonEndpoint>) -> List<AddonEndpoint>) {
        context.dataStore.edit { preferences ->
            preferences[ADDONS_KEY] = json.encodeToString(transform(decodeAddons(preferences[ADDONS_KEY])))
        }
    }

    private fun baseUrlFor(addon: AddonEndpoint): String = sanitizeUrl(addon.url)

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    /**
     * Robust addon-track parsing. The public track id itself is base64url and
     * contains `_`/`-`, so a naive split("_") breaks. Match by addon id prefix.
     */
    private fun findAddonForFullId(
        fullId: String,
        addons: List<AddonEndpoint>
    ): Pair<AddonEndpoint, String>? {
        if (!fullId.startsWith("addon_")) return null
        val rest = fullId.removePrefix("addon_")
        // Longest addon-id match first so similar prefixes don't collide.
        for (addon in addons.sortedByDescending { it.id.length }) {
            if (rest == addon.id) return addon to ""
            if (rest.startsWith(addon.id + "_")) {
                return addon to rest.removePrefix(addon.id + "_")
            }
        }
        return null
    }

    private fun normalizeForMatch(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .lowercase()
            .replace(LATIN_ACCENTS) { it.groupValues[1] }
            .replace(APOSTROPHES, "")
            .replace(WORD_SEPARATORS, " ")
            .trim()

    internal fun selectBestMatch(
        tracks: List<AddonTrack>,
        title: String,
        artist: String,
        durationMs: Long?,
        requireSameRecording: Boolean = false,
    ): AddonTrack? = rankedMatches(tracks, title, artist, durationMs, requireSameRecording).firstOrNull()

    private fun rankedMatches(
        tracks: List<AddonTrack>,
        title: String,
        artist: String,
        durationMs: Long?,
        requireSameRecording: Boolean,
    ): List<AddonTrack> {
        val wantedTitle = normalizeForMatch(cleanTitleForSearch(title, artist))
        val wantedArtists = recordingArtists(title, artist)
        val leadArtist = wantedArtists.firstOrNull() ?: return emptyList()
        if (wantedTitle.isEmpty()) return emptyList()

        return tracks.mapNotNull { track ->
            val availableTitle = normalizeForMatch(cleanTitleForSearch(track.title, track.artist))
            if (track.id.isBlank() || availableTitle != wantedTitle) return@mapNotNull null

            val availableArtists = recordingArtists(track.title, track.artist)
            val durationDifference = if (durationMs != null && durationMs > 0 && track.duration != null && track.duration > 0) {
                kotlin.math.abs(track.duration * 1000L - durationMs)
            } else null
            if (durationDifference != null && durationDifference > MAX_DURATION_DIFFERENCE_MS) return@mapNotNull null

            val sameArtists = wantedArtists.toSet() == availableArtists.toSet()
            val creditsOmitted = leadArtist in availableArtists &&
                (wantedArtists.containsAll(availableArtists) || availableArtists.containsAll(wantedArtists))
            if (!sameArtists && (!creditsOmitted || (requireSameRecording && durationDifference == null))) {
                return@mapNotNull null
            }
            // Complete artist credits rank ahead of a catalogue entry that omits a guest.
            val artistScore = if (sameArtists) 100 else 50
            val durationScore = durationDifference?.let { 10 - (it / 1000).toInt() } ?: 0
            track to (artistScore + durationScore)
        }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.id }
    }

    private fun decodeSearchTracks(body: String): List<AddonTrack> {
        val tracks = when (val result = json.parseToJsonElement(body)) {
            is JsonArray -> result
            is JsonObject -> result["tracks"] as? JsonArray
            else -> null
        } ?: throw IllegalArgumentException("Extension search response did not contain a track list")
        return tracks.mapNotNull {
            try {
                json.decodeFromJsonElement<AddonTrack>(it).takeIf { track -> track.id.isNotBlank() && track.title.isNotBlank() }
            } catch (_: IllegalArgumentException) {
                null
            }
        }.also {
            if (tracks.isNotEmpty() && it.isEmpty()) throw IllegalArgumentException("Unreadable extension search tracks")
        }
    }

    suspend fun search(query: String): List<SongItem> = withContext(Dispatchers.IO) {
        val addons = getAddons().filter { it.enabled }
        val results = mutableListOf<SongItem>()
        
        for (addon in addons) {
            try {
                val baseUrl = baseUrlFor(addon)
                val searchUrl = "${baseUrl.removeSuffix("/")}/search?q=${encodeQuery(query)}"
                val request = Request.Builder().url(searchUrl).build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val body = response.body?.string() ?: return@use
                    results.addAll(decodeSearchTracks(body).map {
                        SongItem(
                            id = "addon_${addon.id}_${it.id}",
                            title = it.title,
                            artists = listOf(Artist(name = it.artist, id = null)),
                            thumbnail = it.artworkURL ?: it.albumArtworkURL ?: "",
                            duration = it.duration
                        )
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("ExtensionManager", "Could not search an audio extension")
            }
        }
        results
    }

    suspend fun getStreamUrl(fullId: String): String? = resolveStream(null, null, null, fullId)?.url

    private fun cleanTitleForSearch(title: String, artist: String): String {
        val cleaned = title.replace(BRACKETED_CREDIT, "").replace(INLINE_CREDIT, "")
            .replace(DISPLAY_DECORATION, "").trim { it.isWhitespace() || it in "-–—" }
        val components = TITLE_SEPARATOR.split(cleaned, limit = 2)
        if (components.size != 2) return cleaned
        val requestedNames = normalizedArtistNames(artist)
        val prefixNames = normalizedArtistNames(components.first())
        return if (prefixNames.isNotEmpty() && requestedNames.containsAll(prefixNames)) {
            components.last().trim()
        } else cleaned
    }

    private fun rawArtistNames(artist: String): List<String> =
        ARTIST_SEPARATOR.split(artist.replace(TOPIC_SUFFIX, "")).filter { it.isNotBlank() }

    private fun normalizedArtistNames(artist: String): List<String> =
        rawArtistNames(artist).map(::normalizeForMatch).filter { it.isNotBlank() }

    private fun recordingArtists(title: String, artist: String): List<String> =
        (normalizedArtistNames(artist) + sequenceOf(BRACKETED_CREDIT, INLINE_CREDIT)
            .flatMap { it.findAll(title) }
            .flatMap { normalizedArtistNames(it.groupValues[1]) }).distinct()

    internal suspend fun findYouTubeRecording(title: String, artist: String, durationMs: Long?): String? {
        if (title.isBlank() || artist.isBlank()) return null
        val primaryArtist = rawArtistNames(artist).firstOrNull() ?: return null
        val query = "${cleanTitleForSearch(title, artist)} $primaryArtist"
        val result = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG).getOrElse {
            if (it is CancellationException) throw it
            return null
        }
        val tracks = result.items.filterIsInstance<SongItem>().map { song ->
            AddonTrack(song.id, song.title, song.artists.joinToString(", ") { it.name }, song.duration)
        }
        return selectBestMatch(tracks, title, artist, durationMs, requireSameRecording = true)?.id
    }

    private class ResolutionBudget {
        private var deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RESOLUTION_BUDGET_MS)
        var temporaryFailures = 0
            private set

        fun recordTemporaryFailure() {
            temporaryFailures++
        }

        fun remainingMs(): Long = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())

        fun capPreferenceTime() {
            deadlineNanos = minOf(deadlineNanos, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FLAC_PREFERENCE_BUDGET_MS))
        }
    }

    private suspend fun <T> resolutionRequest(
        request: Request,
        budget: ResolutionBudget,
        client: OkHttpClient = httpClient,
        isMediaRequest: Boolean = false,
        readUnsupportedRange: Boolean = false,
        read: (Response) -> T?,
    ): T? {
        kotlin.coroutines.coroutineContext.ensureActive()
        val remainingMs = budget.remainingMs()
        if (remainingMs <= 0) {
            budget.recordTemporaryFailure()
            return null
        }
        val call = client.newCall(request)
        val timeoutMs = client.callTimeoutMillis.takeIf { it > 0 }?.toLong() ?: remainingMs
        call.timeout().timeout(minOf(timeoutMs, remainingMs), TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { response ->
                if (response.isSuccessful || (readUnsupportedRange && response.code in RANGE_UNSUPPORTED)) read(response)
                else {
                    if (response.code in 500..599 || response.code == 408 || response.code == 429 ||
                        (isMediaRequest && response.code in TEMPORARY_MEDIA_ERRORS)
                    ) budget.recordTemporaryFailure()
                    null
                }
            }
        } catch (_: IOException) {
            kotlin.coroutines.coroutineContext.ensureActive()
            budget.recordTemporaryFailure()
            null
        } catch (_: IllegalArgumentException) {
            budget.recordTemporaryFailure()
            null
        }
    }

    private suspend fun fetchCompatibleStream(
        baseUrl: String,
        trackId: String,
        quality: AddonStreamQuality,
        budget: ResolutionBudget,
        preferCdQualityFlac: Boolean,
    ): AddonStreamResponse? {
        val requestUrl = "$baseUrl/stream/${Uri.encode(trackId)}?quality=${quality.name}"
        val request = Request.Builder().url(requestUrl).build()
        val stream = resolutionRequest(request, budget) { response ->
            val body = response.body?.string()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Empty extension stream response")
            json.decodeFromString<AddonStreamResponse>(body).also {
                if (it.url.isBlank()) throw IllegalArgumentException("Extension stream response is missing its media URL")
            }
        } ?: return null

        val mediaUrl = stream.url.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
            ?: return null
        val candidate = stream.copy(renditionKey = requestUrl)
        val probeLossless = preferCdQualityFlac || quality == AddonStreamQuality.LOSSLESS
        return if (probeLossless && mediaUrl.isHttps) verifyMedia(candidate, budget) else candidate
    }

    private suspend fun verifyMedia(stream: AddonStreamResponse, budget: ResolutionBudget): AddonStreamResponse? {
        val request = Request.Builder().url(stream.url)
            .header("Range", "bytes=0-${AudioSourceQuality.MAX_FLAC_PROBE_BYTES - 1}")
            .header("Accept-Encoding", "identity")
            .build()
        return resolutionRequest(
            request, budget, flacProbeClient, isMediaRequest = true, readUnsupportedRange = true,
        ) { response ->
            // An origin can serve playable audio while declining Range requests.
            if (response.code in RANGE_UNSUPPORTED) return@resolutionRequest stream
            val body = response.body ?: throw IOException("Empty media response")
            val source = body.source()
            val prefix = source.peek().use {
                val prefixLength = AudioSourceQuality.ID3_HEADER_BYTES.toLong()
                if (!it.request(prefixLength)) throw IOException("Truncated media response")
                it.readByteArray(prefixLength)
            }
            val signature = prefix.decodeToString()
            if (!signature.startsWith("fLaC") && !signature.startsWith("ID3")) {
                val text = signature.trimStart().lowercase()
                if (text.startsWith("<html") || text.startsWith("<!doctype") ||
                    text.startsWith("{") || text.startsWith("access den")
                ) throw IOException("Extension returned an error document in place of audio")
                return@resolutionRequest stream
            }
            val offset = AudioSourceQuality.nativeFlacHeaderOffset(prefix) ?: return@resolutionRequest stream
            val needed = (offset + AudioSourceQuality.FLAC_STREAM_INFO_BYTES).toLong()
            if (!source.request(needed)) throw IOException("Truncated FLAC stream header")
            val sampleRate = AudioSourceQuality.nativeFlacSampleRate(source.readByteArray(needed))
                ?: return@resolutionRequest stream
            stream.copy(format = "flac", codec = "flac", verifiedFlacSampleRate = sampleRate)
        }
    }

    /**
     * Try the selected ID first. Search other editions of the same recording and follow documented
     * provider routes if the extension's normal search winner cannot supply the requested audio.
     */
    internal suspend fun resolveStream(
        title: String?,
        artist: String?,
        duration: Long?,
        videoId: String,
        qualities: List<AddonStreamQuality> = listOf(AddonStreamQuality.LOSSLESS),
        accepts: (AddonStreamResponse) -> Boolean = { true },
        preferred: (AddonStreamResponse) -> Boolean = { true },
        preferCdQualityFlac: Boolean = false,
    ): AddonStreamResponse? = withContext(Dispatchers.IO) {
        val addons = getAddons().filter { it.enabled }
        if (addons.isEmpty() || qualities.isEmpty()) return@withContext null
        val budget = ResolutionBudget()
        val attempted = mutableSetOf<Pair<String, String>>()
        var fallback: AddonStreamResponse? = null
        var fallbackRank = -1

        suspend fun tryTrack(baseUrl: String, trackId: String): AddonStreamResponse? {
            if (!attempted.add(baseUrl to trackId)) return null
            for (quality in qualities) {
                val stream = fetchCompatibleStream(baseUrl, trackId, quality, budget, preferCdQualityFlac)
                    ?.takeIf(accepts) ?: continue
                val rank = when {
                    preferCdQualityFlac && stream.audioFormat.is44100HzFlac -> 3
                    preferCdQualityFlac && stream.verifiedFlacSampleRate != null -> 2
                    preferred(stream) -> 1
                    else -> 0
                }
                if (rank > fallbackRank) {
                    fallback = stream
                    fallbackRank = rank
                    if (preferCdQualityFlac && rank in 1..2) budget.capPreferenceTime()
                }
                val preferredRank = if (preferCdQualityFlac) 3 else 1
                if (rank == preferredRank) return stream
            }
            return null
        }

        val direct = findAddonForFullId(videoId, addons)
        if (direct != null && direct.second.isNotBlank()) {
            val baseUrl = baseUrlFor(direct.first)
            if (baseUrl.toHttpUrlOrNull() != null) tryTrack(baseUrl, direct.second)?.let { return@withContext it }
        }
        if (!title.isNullOrBlank() && !artist.isNullOrBlank()) {
            val cleanTitle = cleanTitleForSearch(title, artist)
            val artistNames = rawArtistNames(artist)
            val queries = listOf(
                "$cleanTitle ${artistNames.firstOrNull().orEmpty()}",
                "$cleanTitle ${artistNames.joinToString(" ")}",
                cleanTitle,
            ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val searchQuality = qualities.first().name
            val searchedBases = mutableSetOf<String>()
            val requireSameRecording = videoId.startsWith("addon_")

            suspend fun tryBase(baseUrl: String): AddonStreamResponse? {
                if (!searchedBases.add(baseUrl)) return null
                for (query in queries) {
                    val request = Request.Builder()
                        .url("$baseUrl/search?q=${encodeQuery(query)}&quality=$searchQuality")
                        .build()
                    val failuresBeforeSearch = budget.temporaryFailures
                    val tracks = resolutionRequest(request, budget) { response ->
                        val body = response.body?.string() ?: throw IOException("Empty extension search response")
                        decodeSearchTracks(body)
                    }
                    // Query variants help with catalogue matching. After a server failure, use
                    // the remaining time for another provider.
                    if (tracks == null && budget.temporaryFailures > failuresBeforeSearch) break
                    val candidates = rankedMatches(tracks.orEmpty(), title, artist, duration, requireSameRecording)
                        .filterNot { (baseUrl to it.id) in attempted }.take(MAX_MATCHES_PER_QUERY)
                    for (candidate in candidates) tryTrack(baseUrl, candidate.id)?.let { return it }
                    if (budget.remainingMs() <= 0) break
                }
                return null
            }

            for (addon in addons) {
                val baseUrl = baseUrlFor(addon)
                if (baseUrl.toHttpUrlOrNull() == null) continue
                tryBase(baseUrl)?.let { return@withContext it }
                val providerRoot = stripSourcePrefix(baseUrl) ?: baseUrl
                if (budget.remainingMs() > 0 && hasLosslessProviderRoutes(providerRoot, budget)) {
                    for (prefix in BASE_ALTERNATIVES) {
                        tryBase(providerRoot + prefix)?.let { return@withContext it }
                        if (budget.remainingMs() <= 0) break
                    }
                }
                if (budget.remainingMs() <= 0) break
            }
        }

        fallback ?: if (budget.temporaryFailures > 0 || budget.remainingMs() <= 0) throw AddonSourceUnavailable() else null
    }

    private suspend fun hasLosslessProviderRoutes(baseUrl: String, budget: ResolutionBudget): Boolean {
        val request = Request.Builder().url("$baseUrl/manifest.json").build()
        val id = resolutionRequest(request, budget) { response ->
            response.body?.string()?.let { json.decodeFromString<AddonManifest>(it).id.lowercase() }
        }
        return id == "com.echomusic.lossless"
    }

    /**
     * Removes a trailing BitChord source prefix ("/a", "/b", "/c") from a base URL.
     *
     * Only the last path segment is considered: a plain substring search would
     * also match inside the scheme ("https://host" contains "/a" in "//a…"), which
     * truncated the URL to "https:/" and produced unusable candidates.
     */
    private fun stripSourcePrefix(baseUrl: String): String? {
        val trimmed = baseUrl.removeSuffix("/")
        val lastSlash = trimmed.lastIndexOf('/')
        if (lastSlash < 0) return null
        val schemeEnd = trimmed.indexOf("://")
        // Do not treat the scheme separator as a path segment boundary.
        if (schemeEnd >= 0 && lastSlash <= schemeEnd + 2) return null
        val lastSegment = trimmed.substring(lastSlash + 1)
        return if (SOURCE_PREFIXES.contains(lastSegment)) {
            trimmed.substring(0, lastSlash)
        } else {
            null
        }
    }

    private companion object {
        val BASE_ALTERNATIVES = listOf("", "/c", "/b", "/a", "/e", "/f", "/d")
        val SOURCE_PREFIXES = setOf("a", "b", "c", "d", "e", "f")
        val TEMPORARY_MEDIA_ERRORS = setOf(401, 403, 404, 410)
        val RANGE_UNSUPPORTED = setOf(400, 416)
        const val MAX_MATCHES_PER_QUERY = 3
        const val MAX_DURATION_DIFFERENCE_MS = 8_000L
        const val RESOLUTION_BUDGET_MS = 14_000L
        const val FLAC_PREFERENCE_BUDGET_MS = 2_000L

        val LATIN_ACCENTS = Regex("""(\p{IsLatin})\p{M}+""")
        val APOSTROPHES = Regex("['’‘ʼ]")
        val WORD_SEPARATORS = Regex("""[^\p{L}\p{M}\p{N}]+""")
        val ARTIST_SEPARATOR = Regex("""\s*(?:[,;•]|\s+(?:&|feat\.?|ft\.?|featuring)\s+)\s*""", RegexOption.IGNORE_CASE)
        val TOPIC_SUFFIX = Regex("""\s+[-–—]\s+Topic\s*$""", RegexOption.IGNORE_CASE)
        val TITLE_SEPARATOR = Regex("""\s+[-–—]\s+""")
        val BRACKETED_CREDIT = Regex(
            """\s*[\[(]\s*(?:feat\.?|ft\.?|featuring)\s+([^\(\)\[\]]+)[)\]]""",
            RegexOption.IGNORE_CASE,
        )
        val INLINE_CREDIT = Regex(
            """\s+(?:feat\.?|ft\.?|featuring)\s+([^\(\)\[\]]+?)(?=\s+[-–—]\s+|[\[(]|$)""",
            RegexOption.IGNORE_CASE,
        )
        val DISPLAY_DECORATION = Regex(
            """\s*(?:[\[(]\s*(?:official\s+)?(?:music\s+)?(?:audio|video|lyrics?(?:\s+video)?)\s*[)\]]|\s+[-–—]\s+(?:official\s+)?(?:music\s+)?(?:audio|video|lyrics?(?:\s+video)?)\s*$)""",
            RegexOption.IGNORE_CASE,
        )
    }
}
