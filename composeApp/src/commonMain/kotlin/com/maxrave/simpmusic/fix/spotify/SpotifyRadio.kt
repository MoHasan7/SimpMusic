/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Next songs" from Spotify's radio instead of YouTube Music's, when Settings › SimpMusic Fix ›
 * Recommendations is set to Spotify. The seed song is found on Spotify, Spotify's radio for it is
 * read (the same spclient endpoints Spotify's apps use; see librespot's spclient.rs, which Square by
 * Lelonio vendors), and each of its songs is mapped back to YouTube Music. Any failure returns null,
 * which leaves the queue to YouTube Music as before.
 */

package com.maxrave.simpmusic.fix.spotify

import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.LyricsCanvasRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.repository.SpotifyFixTokens
import com.maxrave.domain.utils.FixRadioHook
import com.maxrave.domain.utils.toListName
import com.maxrave.domain.utils.toTrack
import com.maxrave.domain.utils.trackMatchScore
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.abs

/** The DataStore key of Settings › SimpMusic Fix › Recommendations ("YOUTUBE" / "SPOTIFY"). */
const val RECO_PREF_KEY = "fix_recommendations_source"
const val RECO_SPOTIFY = "SPOTIFY"
const val RECO_YOUTUBE = "YOUTUBE"

object SpotifyRadio : KoinComponent {
    private const val TAG = "Fix/Radio"
    private const val SPCLIENT = "https://spclient.wg.spotify.com"
    private const val API = "https://api.spotify.com/v1"
    private const val USER_AGENT = "Spotify/9.0.34.593 iOS/18.4 (iPhone15,3)"
    private const val MAX_TRACKS = 20
    private const val DURATION_TOLERANCE_S = 5
    private const val MIN_SCORE = 0.6f

    private val dataStore: DataStoreManager by inject()
    private val lyricsCanvasRepository: LyricsCanvasRepository by inject()
    private val searchRepository: SearchRepository by inject()
    private val songRepository: SongRepository by inject()
    private val client by lazy { HttpClient(getEngine()) }
    private val json = Json { ignoreUnknownKeys = true }

    /** Spotify track id -> the YouTube Music track it maps to (null: no acceptable match). */
    private val matches = HashMap<String, Track?>()
    private val lock = Mutex()

    fun install() {
        FixRadioHook.provider = { videoId -> radioFor(videoId) }
    }

    internal class SpotifyTrack(
        val id: String,
        val name: String,
        val artists: List<String>,
        val durationMs: Long,
    )

    private suspend fun radioFor(videoId: String): List<Track>? {
        if (dataStore.getString(RECO_PREF_KEY).first() != RECO_SPOTIFY) return null
        if (dataStore.spdc.first().isEmpty()) {
            Logger.i(TAG, "Recommendations set to Spotify but not signed in to Spotify; using YouTube Music")
            return null
        }
        return runCatching { build(videoId) }
            .onFailure { Logger.e(TAG, "Spotify radio failed, using YouTube Music: ${it::class.simpleName}: ${it.message}") }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    /**
     * For the "For you" hub: Spotify's radio for [videoId], mapped to YouTube Music, whatever the
     * Recommendations setting says. Null when not signed in to Spotify or on any failure. Uses only the
     * endpoints the radio above already uses (search, radio-apollo, inspiredby-mix, tracks).
     */
    suspend fun recommendationsFor(videoId: String): List<Track>? {
        if (dataStore.spdc.first().isEmpty()) return null
        return runCatching { build(videoId) }
            .onFailure { Logger.e(TAG, "For you: Spotify radio failed: ${it::class.simpleName}: ${it.message}") }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    private suspend fun build(videoId: String): List<Track>? {
        val seed = songRepository.getSongById(videoId).firstOrNull()
        if (seed == null) {
            Logger.w(TAG, "seed $videoId is not stored yet; using YouTube Music")
            return null
        }
        val tokens =
            lyricsCanvasRepository.getFreshSpotifyTokens(dataStore).getOrElse {
                Logger.e(TAG, "token step failed: ${it.message}")
                return null
            }
        val seedArtists = seed.artistName.orEmpty()
        val seedTrack = findSeed(tokens, seed.title, seedArtists, seed.durationSeconds) ?: return null
        Logger.i(TAG, "seed \"${seed.title}\" -> spotify:track:${seedTrack.id}")
        val ids = radioTrackIds(tokens, seedTrack.id).filter { it != seedTrack.id }.distinct().take(MAX_TRACKS)
        if (ids.isEmpty()) {
            Logger.w(TAG, "Spotify radio returned no tracks")
            return null
        }
        val spotifyTracks = trackDetails(tokens, ids)
        Logger.i(TAG, "Spotify radio: ${ids.size} ids, ${spotifyTracks.size} with details")
        val mapped =
            coroutineScope {
                spotifyTracks.chunked(3).flatMap { batch ->
                    batch.map { t -> async { mapToYouTube(t) } }.awaitAll()
                }
            }.filterNotNull().filter { it.videoId != videoId }.distinctBy { it.videoId }
        Logger.i(TAG, "mapped ${mapped.size} of ${spotifyTracks.size} Spotify songs to YouTube Music")
        return mapped
    }

    internal suspend fun spotifyGet(
        url: String,
        tokens: SpotifyFixTokens,
        params: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val response: HttpResponse =
            client.get(url) {
                header(HttpHeaders.Authorization, "Bearer ${tokens.personal}")
                header("Client-Token", tokens.client)
                header(HttpHeaders.Accept, "application/json")
                header(HttpHeaders.UserAgent, USER_AGENT)
                params.forEach { (k, v) -> parameter(k, v) }
            }
        val body = response.bodyAsText()
        val path = url.substringAfter(".com").substringBefore("?").take(60)
        Logger.i(TAG, "GET $path -> HTTP ${response.status.value}, ${body.length} chars")
        return response.status.value to body
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

    private fun parseTrack(obj: JsonObject): SpotifyTrack? {
        val id = obj.str("id") ?: return null
        val name = obj.str("name") ?: return null
        val artists =
            (obj["artists"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.str("name") }
                .orEmpty()
        val duration = obj["duration_ms"]?.jsonPrimitive?.longOrNull ?: 0L
        return SpotifyTrack(id, name, artists, duration)
    }

    private suspend fun findSeed(
        tokens: SpotifyFixTokens,
        title: String,
        artists: List<String>,
        durationSeconds: Int,
    ): SpotifyTrack? {
        val query = "$title ${artists.firstOrNull().orEmpty()}".trim()
        val (status, body) = spotifyGet("$API/search", tokens, mapOf("q" to query, "type" to "track", "limit" to "10"))
        if (status != 200) {
            Logger.w(TAG, "Spotify search answered HTTP $status")
            return null
        }
        val items =
            json
                .parseToJsonElement(body)
                .jsonObject["tracks"]
                ?.jsonObject
                ?.get("items")
                ?.jsonArray
                ?.mapNotNull { (it as? JsonObject)?.let(::parseTrack) }
                .orEmpty()
        Logger.i(TAG, "Spotify search for the seed: ${items.size} results")
        return items
            .map { it to trackMatchScore(title, artists, it.name, it.artists) }
            .filter { (t, score) ->
                score >= MIN_SCORE && (durationSeconds <= 0 || abs(t.durationMs / 1000 - durationSeconds) <= DURATION_TOLERANCE_S)
            }.maxByOrNull { it.second }
            ?.first
            .also { if (it == null) Logger.w(TAG, "no Spotify track matches the seed closely enough") }
    }

    private val TRACK_URI = Regex("spotify:track:([A-Za-z0-9]{22})")
    private val PLAYLIST_URI = Regex("spotify:playlist:[A-Za-z0-9]{22}")

    private suspend fun radioTrackIds(
        tokens: SpotifyFixTokens,
        seedId: String,
    ): List<String> {
        // 1. The track's own station.
        val (status, body) =
            spotifyGet(
                "$SPCLIENT/radio-apollo/v3/stations/spotify:track:$seedId",
                tokens,
                mapOf("autoplay" to "true", "count" to "50"),
            )
        if (status == 200) {
            val ids = TRACK_URI.findAll(body).map { it.groupValues[1] }.toList()
            if (ids.isNotEmpty()) return ids
        }
        // 2. The "inspired by" mix for the track, then that playlist's station.
        val (mixStatus, mixBody) =
            spotifyGet("$SPCLIENT/inspiredby-mix/v2/seed_to_playlist/spotify:track:$seedId", tokens, mapOf("response-format" to "json"))
        if (mixStatus != 200) return emptyList()
        val playlist = PLAYLIST_URI.find(mixBody)?.value ?: return emptyList()
        val (stStatus, stBody) =
            spotifyGet("$SPCLIENT/radio-apollo/v3/tracks/$playlist", tokens, mapOf("autoplay" to "true", "count" to "50"))
        if (stStatus != 200) return emptyList()
        return TRACK_URI.findAll(stBody).map { it.groupValues[1] }.toList()
    }

    private suspend fun trackDetails(
        tokens: SpotifyFixTokens,
        ids: List<String>,
    ): List<SpotifyTrack> {
        val (status, body) = spotifyGet("$API/tracks", tokens, mapOf("ids" to ids.joinToString(",")))
        if (status != 200) return emptyList()
        return json
            .parseToJsonElement(body)
            .jsonObject["tracks"]
            ?.jsonArray
            ?.mapNotNull { (it as? JsonObject)?.let(::parseTrack) }
            .orEmpty()
    }

    private suspend fun mapToYouTube(t: SpotifyTrack): Track? {
        lock.withLock { if (matches.containsKey(t.id)) return matches[t.id] }
        val query = "${t.name} ${t.artists.firstOrNull().orEmpty()}".trim()
        val songs =
            runCatching { searchRepository.getSearchDataSong(query).first().data }
                .onFailure { Logger.w(TAG, "YouTube Music search failed: ${it.message}") }
                .getOrNull()
                .orEmpty()
        val best =
            songs
                .take(8)
                .mapNotNull { s ->
                    val title = s.title ?: return@mapNotNull null
                    val artists = s.artists.toListName()
                    val score = trackMatchScore(t.name, t.artists, title, artists)
                    val seconds = s.durationSeconds ?: return@mapNotNull null
                    if (score < MIN_SCORE || abs(seconds - t.durationMs / 1000) > DURATION_TOLERANCE_S) return@mapNotNull null
                    s to score
                }.maxByOrNull { it.second }
                ?.first
                ?.toTrack()
        lock.withLock { matches[t.id] = best }
        if (best == null) Logger.d(TAG, "no YouTube Music match for \"${t.name}\"")
        return best
    }
}
