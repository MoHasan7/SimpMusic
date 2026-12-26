/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Genres for songs YouTube Music gives none: the matched Spotify track's artist genres, then
 * MusicBrainz's community tags, then Deezer's album genre. Merged, normalised (lowercase, synonyms
 * mapped, deduplicated), at most four, stored on the song's row like YouTube's own. Each stored
 * genre's id says where it came from ("fix:spotify:…"), which the genre page shows.
 */

package com.maxrave.simpmusic.fix.genre

import com.maxrave.domain.data.model.genre.SongGenre
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.LyricsCanvasRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.trackMatchScore
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.spotify.SpotifyRadio
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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

object GenreFallback : KoinComponent {
    private const val MAX_TAGS = 4
    private const val FIX_PREFIX = "fix:"
    private const val MB_USER_AGENT = "SimpMusicFix/1.0 ( https://github.com/MoHasan7/SimpMusic )"

    private val songRepository: SongRepository by inject()
    private val dataStore: DataStoreManager by inject()
    private val lyricsCanvasRepository: LyricsCanvasRepository by inject()
    private val client by lazy { HttpClient(getEngine()) }
    private val json = Json { ignoreUnknownKeys = true }

    /** Songs already asked about in this run of the app (found or not), so each is asked once. */
    private val asked = HashSet<String>()
    private val askedLock = Mutex()
    private val musicBrainzLock = Mutex()
    private var lastMusicBrainz: kotlin.time.TimeSource.Monotonic.ValueTimeMark? = null

    enum class Source(
        val id: String,
        val label: String,
    ) {
        SPOTIFY("spotify", "Spotify"),
        MUSICBRAINZ("musicbrainz", "MusicBrainz"),
        DEEZER("deezer", "Deezer"),
    }

    /** Where a stored genre came from: "YouTube Music" for YouTube's own, else the fallback's name. */
    fun sourceOf(genre: SongGenre): String {
        if (!genre.id.startsWith(FIX_PREFIX)) return "YouTube Music"
        val id = genre.id.removePrefix(FIX_PREFIX).substringBefore(':')
        return Source.entries.firstOrNull { it.id == id }?.label ?: id
    }

    /** Whether [genre] came from YouTube Music (so it has a YouTube genre radio). */
    fun isYouTube(genre: SongGenre): Boolean = !genre.id.startsWith(FIX_PREFIX)

    /**
     * Looks genres up for [videoId] from the fallbacks and stores them. True when some were stored.
     * Asked once per song per run of the app.
     */
    suspend fun fill(videoId: String): Boolean {
        askedLock.withLock { if (!asked.add(videoId)) return false }
        val song = songRepository.getSongById(videoId).firstOrNull()
        if (song == null) {
            Logger.w(GENRE_TAG, "fallback: $videoId has no song row yet")
            askedLock.withLock { asked.remove(videoId) }
            return false
        }
        val title = song.title
        val artists = song.artistName.orEmpty()
        val artist = artists.firstOrNull().orEmpty()
        val found = LinkedHashMap<String, Source>()

        suspend fun step(
            source: Source,
            block: suspend () -> List<String>,
        ) {
            if (found.size >= MAX_TAGS) return
            val tags =
                runCatching { block() }
                    .onFailure { Logger.w(GENRE_TAG, "fallback ${source.label} failed: ${it::class.simpleName}: ${it.message}") }
                    .getOrDefault(emptyList())
            val normalised = tags.mapNotNull(::normalise).distinct()
            Logger.i(GENRE_TAG, "fallback ${source.label} for $videoId: ${normalised.size} tags ${normalised.take(6)}")
            for (tag in normalised) {
                if (found.size >= MAX_TAGS) break
                if (tag !in found) found[tag] = source
            }
        }

        step(Source.SPOTIFY) { spotify(title, artists, song.durationSeconds) }
        if (found.isEmpty()) step(Source.MUSICBRAINZ) { musicBrainz(title, artist) }
        if (found.isEmpty()) step(Source.DEEZER) { deezer(title, artist) }

        if (found.isEmpty()) {
            Logger.i(GENRE_TAG, "fallback: no source had genres for $videoId")
            return false
        }
        val genres =
            found.map { (tag, source) ->
                SongGenre(id = "$FIX_PREFIX${source.id}:${tag.replace(' ', '-')}", label = pretty(tag), hl = "en")
            }
        songRepository.saveFixGenres(videoId, genres)
        Logger.i(GENRE_TAG, "fallback stored ${genres.size} genres for $videoId: ${genres.joinToString { "${it.label} (${sourceOf(it)})" }}")
        return true
    }

    // ---- normalising ---------------------------------------------------------

    private val SYNONYMS =
        mapOf(
            "hip hop" to "hip-hop",
            "hiphop" to "hip-hop",
            "rap & hip-hop" to "hip-hop",
            "rap/hip hop" to "hip-hop",
            "rnb" to "r&b",
            "r and b" to "r&b",
            "rhythm and blues" to "r&b",
            "r&b/soul" to "r&b",
            "electronica" to "electronic",
            "electro" to "electronic",
            "dance & electronic" to "electronic",
            "kpop" to "k-pop",
            "k pop" to "k-pop",
            "jpop" to "j-pop",
            "j pop" to "j-pop",
            "lofi" to "lo-fi",
            "lo fi" to "lo-fi",
            "alternative rock" to "alt rock",
            "alternative" to "alternative",
            "edm" to "edm",
            "films/games" to "soundtrack",
            "film scores" to "soundtrack",
            "latin music" to "latin",
            "persian pop" to "persian pop",
            "iranian pop" to "persian pop",
        )

    /** Tags that say nothing about the music. */
    private val JUNK =
        setOf(
            "seen live", "favorites", "favourite", "favorite", "my favorite", "love", "awesome",
            "male vocalists", "female vocalists", "spotify", "all", "music", "other", "unknown",
        )

    private val YEAR = Regex("^\\d{2,4}s?$")

    internal fun normalise(raw: String): String? {
        var t = raw.trim().lowercase().replace('_', ' ').replace(Regex("\\s+"), " ")
        if (t.isEmpty() || t.length > 32 || t in JUNK || YEAR.matches(t)) return null
        SYNONYMS[t]?.let { t = it }
        if (t.replace("-", " ") in SYNONYMS) t = SYNONYMS.getValue(t.replace("-", " "))
        return t
    }

    private fun pretty(tag: String): String =
        tag.split(' ').joinToString(" ") { word ->
            when (word) {
                "r&b", "edm", "k-pop", "j-pop", "uk", "us" -> word.uppercase().replace("K-POP", "K-pop").replace("J-POP", "J-pop")
                else -> word.replaceFirstChar { it.uppercase() }
            }
        }

    // ---- sources ---------------------------------------------------------------

    private fun JsonElement?.str(key: String): String? = (this as? JsonObject)?.get(key)?.jsonPrimitive?.contentOrNull

    /** (a) The matched Spotify track's artists' genres. Needs the Spotify sign-in. */
    private suspend fun spotify(
        title: String,
        artists: List<String>,
        durationSeconds: Int,
    ): List<String> {
        if (dataStore.spdc.first().isEmpty()) {
            Logger.i(GENRE_TAG, "fallback Spotify skipped: not signed in to Spotify")
            return emptyList()
        }
        val tokens = lyricsCanvasRepository.getFreshSpotifyTokens(dataStore).getOrElse { return emptyList() }
        val query = "$title ${artists.firstOrNull().orEmpty()}".trim()
        val (status, body) =
            SpotifyRadio.spotifyGet(
                "https://api.spotify.com/v1/search",
                tokens,
                mapOf("q" to query, "type" to "track", "limit" to "10"),
            )
        if (status != 200) return emptyList()
        val items =
            json
                .parseToJsonElement(body)
                .jsonObject["tracks"]
                ?.jsonObject
                ?.get("items")
                ?.jsonArray
                .orEmpty()
        val best =
            items
                .mapNotNull { item ->
                    val o = item as? JsonObject ?: return@mapNotNull null
                    val name = o.str("name") ?: return@mapNotNull null
                    val artistObjs = (o["artists"] as? JsonArray).orEmpty()
                    val names = artistObjs.mapNotNull { it.str("name") }
                    val ids = artistObjs.mapNotNull { it.str("id") }
                    val duration = o["duration_ms"]?.jsonPrimitive?.longOrNull ?: 0L
                    val score = trackMatchScore(title, artists, name, names)
                    if (score < 0.6f) return@mapNotNull null
                    if (durationSeconds > 0 && duration > 0 && abs(duration / 1000 - durationSeconds) > 8) return@mapNotNull null
                    Triple(ids, score, name)
                }.maxByOrNull { it.second } ?: return emptyList()
        val ids = best.first.take(5)
        if (ids.isEmpty()) return emptyList()
        val (aStatus, aBody) =
            SpotifyRadio.spotifyGet("https://api.spotify.com/v1/artists", tokens, mapOf("ids" to ids.joinToString(",")))
        if (aStatus != 200) return emptyList()
        return json
            .parseToJsonElement(aBody)
            .jsonObject["artists"]
            ?.jsonArray
            .orEmpty()
            .flatMap { a -> ((a as? JsonObject)?.get("genres") as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull } }
    }

    /** One MusicBrainz request, at most one a second, with a proper User-Agent as MusicBrainz asks. */
    private suspend fun musicBrainzGet(
        path: String,
        params: Map<String, String>,
    ): JsonObject? =
        musicBrainzLock.withLock {
            val since = lastMusicBrainz?.elapsedNow()?.inWholeMilliseconds ?: Long.MAX_VALUE
            if (since < 1_100) delay(1_100 - since)
            lastMusicBrainz = kotlin.time.TimeSource.Monotonic.markNow()
            val response =
                client.get("https://musicbrainz.org/ws/2/$path") {
                    header(HttpHeaders.UserAgent, MB_USER_AGENT)
                    header(HttpHeaders.Accept, "application/json")
                    parameter("fmt", "json")
                    params.forEach { (k, v) -> parameter(k, v) }
                }
            if (response.status.value != 200) {
                Logger.w(GENRE_TAG, "MusicBrainz $path answered HTTP ${response.status.value}")
                null
            } else {
                json.parseToJsonElement(response.bodyAsText()).jsonObject
            }
        }

    private fun JsonObject.tagNames(): List<String> {
        val genres = (this["genres"] as? JsonArray).orEmpty()
        val tags = (this["tags"] as? JsonArray).orEmpty()
        return (genres + tags)
            .mapNotNull { t ->
                val o = t as? JsonObject ?: return@mapNotNull null
                val name = o.str("name") ?: return@mapNotNull null
                name to (o["count"]?.jsonPrimitive?.intOrNull ?: 0)
            }.filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun escape(s: String) = s.replace("\"", "\\\"")

    /** (b) MusicBrainz: the recording's genres and tags, else its artist's. */
    private suspend fun musicBrainz(
        title: String,
        artist: String,
    ): List<String> {
        if (title.isBlank()) return emptyList()
        val query = "recording:\"${escape(title)}\"" + if (artist.isNotBlank()) " AND artist:\"${escape(artist)}\"" else ""
        val search = musicBrainzGet("recording", mapOf("query" to query, "limit" to "5")) ?: return emptyList()
        val recordings = (search["recordings"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val recording = recordings.firstOrNull { (it["score"]?.jsonPrimitive?.intOrNull ?: 0) >= 85 } ?: return emptyList()
        recording.str("id")?.let { id ->
            musicBrainzGet("recording/$id", mapOf("inc" to "genres+tags"))?.tagNames()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val artistId =
            (recording["artist-credit"] as? JsonArray)
                ?.firstOrNull()
                ?.let { (it as? JsonObject)?.get("artist") }
                .str("id") ?: return emptyList()
        return musicBrainzGet("artist/$artistId", mapOf("inc" to "genres+tags"))?.tagNames().orEmpty()
    }

    /** (c) Deezer: the album genre of the best search hit. */
    private suspend fun deezer(
        title: String,
        artist: String,
    ): List<String> {
        if (title.isBlank()) return emptyList()
        val q = "track:\"${escape(title)}\"" + if (artist.isNotBlank()) " artist:\"${escape(artist)}\"" else ""
        val search = json.parseToJsonElement(client.get("https://api.deezer.com/search") { parameter("q", q) }.bodyAsText()).jsonObject
        val hit =
            (search["data"] as? JsonArray)
                .orEmpty()
                .mapNotNull { it as? JsonObject }
                .firstOrNull { o ->
                    trackMatchScore(title, listOf(artist), o.str("title").orEmpty(), listOfNotNull(o["artist"].str("name"))) >= 0.6f
                } ?: return emptyList()
        val albumId = hit["album"].str("id") ?: return emptyList()
        val album = json.parseToJsonElement(client.get("https://api.deezer.com/album/$albumId").bodyAsText()).jsonObject
        return ((album["genres"] as? JsonObject)?.get("data") as? JsonArray)
            .orEmpty()
            .mapNotNull { it.str("name") }
    }
}
