/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Saving a song Shazam recognized (in a live stream, through the microphone or from SimpMusic's
 * own audio): the Shazam result is matched to the ORIGINAL track on YouTube Music (a "songs"
 * search for "title artist", best fuzzy title/artist match, official audio preferred, sane length,
 * live/cover versions avoided unless Shazam itself says live) and that track - never the live
 * stream - is liked, added to a playlist or played. Matches are kept per Shazam key (and per
 * title/artist) so the search runs once. A weak match is shown (cover + title) before it is used.
 *
 * Also keeps which stream each auto-identified song came from, so the Search sheet's
 * "Recognized songs" can list live identifications next to microphone ones, tagged.
 * Logs: Fix/Recognize.
 */

package com.maxrave.simpmusic.fix.recognize

import com.maxrave.common.Config
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.data.model.recognition.RecognizedSong
import com.maxrave.domain.data.model.searchResult.songs.SongsResult
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.repository.RecognitionHistoryRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.toListName
import com.maxrave.domain.utils.toSongEntity
import com.maxrave.domain.utils.toTrack
import com.maxrave.domain.utils.trackMatchScore
import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.abs

/** A song Shazam recognized, as far as matching it on YouTube Music needs. */
data class RecognizedQuery(
    val title: String,
    val artist: String,
    val cover: String? = null,
    /** Shazam (title/album) says it is a live recording. */
    val live: Boolean = false,
    val durationMs: Long? = null,
    /** Shazam's track key, when known. */
    val key: String? = null,
) {
    val nameKey: String get() = "t:" + RecognizedSave.norm(title) + "\n" + RecognizedSave.norm(artist)
    val shazamKey: String? get() = key?.takeIf { it.isNotBlank() }?.let { "k:$it" }
    val label: String get() = "\"$title\" - $artist"
}

/** The YouTube Music track a recognized song was matched to. */
@Serializable
data class SavedMatch(
    val track: Track,
    val score: Float,
    /** Strong enough to use without asking. */
    val confident: Boolean,
    /** The user saw this match and said it is the right song. */
    val confirmed: Boolean = false,
    val at: Long = 0L,
) {
    val videoId: String get() = track.videoId
    val artistText: String get() = track.artists.toListName().joinToString(", ")
    val cover: String? get() = track.thumbnails?.lastOrNull()?.url
    val needsConfirm: Boolean get() = !confident && !confirmed
}

object RecognizedSave : KoinComponent {
    private const val CACHE_PREF = "fix_recognized_matches"
    private const val TAGS_PREF = "fix_recognized_stream_tags"
    private const val BACKFILL_PREF = "fix_recognized_backfill_v1"
    private const val MAX_CACHE = 400
    private const val MAX_TAGS = 300
    private const val MIN_SCORE = 0.55f
    private const val CONFIDENT_SCORE = 0.9f

    private val dataStore: DataStoreManager by inject()
    private val searchRepository: SearchRepository by inject()
    private val songRepository: SongRepository by inject()
    private val historyRepository: RecognitionHistoryRepository by inject()
    private val handler: MediaPlayerHandler by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheSerializer = MapSerializer(String.serializer(), SavedMatch.serializer())
    private val tagsSerializer = MapSerializer(String.serializer(), String.serializer())

    private val _cache = MutableStateFlow<Map<String, SavedMatch>>(emptyMap())
    val cache: StateFlow<Map<String, SavedMatch>> = _cache.asStateFlow()

    /** "title\nartist" (normalized) -> the stream it was identified in. */
    private val _tags = MutableStateFlow<Map<String, String>>(emptyMap())
    val tags: StateFlow<Map<String, String>> = _tags.asStateFlow()

    private val loadLock = Mutex()
    private var loaded = false
    private val inflightLock = Mutex()
    private val inflight = HashMap<String, Deferred<SavedMatch?>>()
    private val searchGate = Semaphore(2)
    private val saveLock = Mutex()

    fun norm(s: String): String =
        s
            .lowercase()
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    fun tagKey(
        title: String,
        artist: String,
    ): String = norm(title) + "\n" + norm(artist)

    private fun now(): Long =
        kotlin.time.Clock.System
            .now()
            .toEpochMilliseconds()

    fun init() {
        scope.launch { ensureLoaded() }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadLock.withLock {
            if (loaded) return
            runCatching {
                dataStore.getString(CACHE_PREF).first()?.takeIf { it.isNotBlank() }?.let {
                    _cache.value = json.decodeFromString(cacheSerializer, it)
                }
            }.onFailure { Logger.w(RECOGNIZE_TAG, "saved matches not loaded: ${it::class.simpleName}") }
            runCatching {
                dataStore.getString(TAGS_PREF).first()?.takeIf { it.isNotBlank() }?.let {
                    _tags.value = json.decodeFromString(tagsSerializer, it)
                }
            }.onFailure { Logger.w(RECOGNIZE_TAG, "stream tags not loaded: ${it::class.simpleName}") }
            loaded = true
        }
    }

    private fun persistCache() {
        scope.launch {
            saveLock.withLock {
                val m = _cache.value
                val kept = if (m.size <= MAX_CACHE) m else m.entries.sortedByDescending { it.value.at }.take(MAX_CACHE).associate { it.key to it.value }
                runCatching { dataStore.putString(CACHE_PREF, json.encodeToString(cacheSerializer, kept)) }
                    .onFailure { Logger.w(RECOGNIZE_TAG, "saved matches not written: ${it::class.simpleName}") }
            }
        }
    }

    private fun persistTags() {
        scope.launch {
            saveLock.withLock {
                runCatching { dataStore.putString(TAGS_PREF, json.encodeToString(tagsSerializer, _tags.value)) }
                    .onFailure { Logger.w(RECOGNIZE_TAG, "stream tags not written: ${it::class.simpleName}") }
            }
        }
    }

    // ---- Matching ----

    fun cachedIn(
        map: Map<String, SavedMatch>,
        q: RecognizedQuery,
    ): SavedMatch? = q.shazamKey?.let { map[it] } ?: map[q.nameKey]

    fun cached(q: RecognizedQuery): SavedMatch? = cachedIn(_cache.value, q)

    /** The YouTube Music track for [q] (cached, else one search), or null when nothing fits or the search failed. */
    suspend fun resolve(q: RecognizedQuery): SavedMatch? {
        ensureLoaded()
        cached(q)?.let { return it }
        val job =
            inflightLock.withLock {
                inflight.getOrPut(q.nameKey) { scope.async { searchGate.withPermit { search(q) } } }
            }
        val m =
            try {
                job.await()
            } catch (e: Exception) {
                Logger.w(RECOGNIZE_TAG, "match ${q.label}: ${e::class.simpleName}")
                null
            } finally {
                inflightLock.withLock { if (inflight[q.nameKey] === job) inflight.remove(q.nameKey) }
            }
        if (m != null) remember(q, m)
        return m
    }

    private fun remember(
        q: RecognizedQuery,
        m: SavedMatch,
    ) {
        _cache.update { c ->
            var n = c + (q.nameKey to m)
            q.shazamKey?.let { n = n + (it to m) }
            n
        }
        persistCache()
    }

    /** The user looked at a weak match and said it is the right song. */
    fun confirm(
        q: RecognizedQuery,
        m: SavedMatch,
    ) {
        Logger.i(RECOGNIZE_TAG, "match confirmed by the user: ${q.label} -> ${m.videoId} \"${m.track.title}\"")
        remember(q, m.copy(confirmed = true))
    }

    private val LIVE_WORDS =
        Regex("\\b(live|en vivo|en directo|ao vivo|unplugged|in concert|concierto)\\b", RegexOption.IGNORE_CASE)
    private val COVER_WORDS =
        Regex("\\b(cover|karaoke|instrumental|tribute|8d|nightcore|slowed|sped up|reverb|piano version|lofi|lo-fi)\\b", RegexOption.IGNORE_CASE)
    private val ARTIST_SPLIT =
        Regex("\\s*(?:,|&|/|\\+|\\bfeat\\.?|\\bft\\.?|\\bfeaturing\\b|\\bwith\\b|\\bx\\b|\\by\\b|\\band\\b)\\s*", RegexOption.IGNORE_CASE)

    private fun artistsOf(artist: String): List<String> {
        val parts = artist.split(ARTIST_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        return (listOf(artist.trim()) + parts).distinct().filter { it.isNotEmpty() }
    }

    private suspend fun search(q: RecognizedQuery): SavedMatch? {
        val query = "${q.title} ${q.artist}".trim()
        val res =
            runCatching { searchRepository.getSearchDataSong(query).first() }
                .onFailure { Logger.w(RECOGNIZE_TAG, "YouTube Music search failed for ${q.label}: ${it::class.simpleName} ${it.message}") }
                .getOrNull() ?: return null
        val songs: List<SongsResult> = res.data.orEmpty()
        if (songs.isEmpty()) {
            Logger.i(RECOGNIZE_TAG, "no YouTube Music songs for ${q.label}${res.message?.let { " ($it)" } ?: ""}")
            return null
        }
        val wantArtists = artistsOf(q.artist)
        val queryCover = COVER_WORDS.containsMatchIn(q.title)
        val ranked =
            songs.take(10).mapIndexedNotNull { i, s ->
                val title = s.title ?: return@mapIndexedNotNull null
                val candArtists = s.artists.toListName()
                val candLive = LIVE_WORDS.containsMatchIn(title) || (s.album?.name?.let { LIVE_WORDS.containsMatchIn(it) } == true)
                var base = trackMatchScore(q.title, wantArtists, title, candArtists)
                // Shazam's "live" often sits only in the album name: let "(Live)" titles through then.
                if (base == 0f && q.live && candLive) base = trackMatchScore("${q.title} (Live)", wantArtists, title, candArtists)
                if (base == 0f) return@mapIndexedNotNull null
                var score = base
                val notes = mutableListOf<String>()
                if (candLive && !q.live) {
                    score -= 0.5f
                    notes += "live"
                }
                if (q.live && candLive) score += 0.08f
                if (q.live && !candLive) score -= 0.03f
                if (!queryCover && COVER_WORDS.containsMatchIn(title)) {
                    score -= 0.6f
                    notes += "cover"
                }
                when (s.videoType) {
                    "MUSIC_VIDEO_TYPE_ATV" -> score += 0.08f
                    "MUSIC_VIDEO_TYPE_OMV" -> score += 0.02f
                    "MUSIC_VIDEO_TYPE_UGC" -> {
                        score -= 0.15f
                        notes += "ugc"
                    }
                }
                val secs = s.durationSeconds
                if (secs == null || secs <= 0) {
                    score -= 0.05f
                } else if (secs < 45 || secs > 15 * 60) {
                    score -= 0.4f
                    notes += "length ${secs}s"
                } else if (q.durationMs != null && q.durationMs > 0) {
                    val diff = abs(secs - q.durationMs / 1000)
                    when {
                        diff <= 4 -> score += 0.06f
                        diff > 30 -> {
                            score -= 0.2f
                            notes += "length off ${diff}s"
                        }
                    }
                }
                if (i == 0) score += 0.03f
                Triple(s, score, base to notes)
            }
        val log =
            ranked.sortedByDescending { it.second }.take(3).joinToString("; ") { (s, sc, b) ->
                "${s.videoId} \"${s.title}\" - ${s.artists.toListName().joinToString(", ")} ${s.videoType ?: "?"} ${s.durationSeconds ?: "?"}s " +
                    "score=${(sc * 100).toInt()} base=${(b.first * 100).toInt()}${if (b.second.isNotEmpty()) " (${b.second.joinToString()})" else ""}"
            }
        val best = ranked.maxByOrNull { it.second }
        if (best == null || best.second < MIN_SCORE) {
            Logger.i(RECOGNIZE_TAG, "no good YouTube Music match for ${q.label} among ${songs.size}: ${log.ifEmpty { "none comparable" }}")
            return null
        }
        val (s, score, b) = best
        val confident = score >= CONFIDENT_SCORE && b.first >= 0.85f && b.second.isEmpty() &&
            (s.videoType == "MUSIC_VIDEO_TYPE_ATV" || s.videoType == "MUSIC_VIDEO_TYPE_OMV")
        Logger.i(RECOGNIZE_TAG, "matched ${q.label} -> ${s.videoId} (${if (confident) "confident" else "needs a look"}); top: $log")
        return SavedMatch(track = s.toTrack(), score = score, confident = confident, at = now())
    }

    // ---- Actions on the matched track ----

    fun likedFlow(videoId: String): Flow<Boolean> = songRepository.getSongAsFlow(videoId).map { it?.liked == true }

    suspend fun isLiked(videoId: String): Boolean = runCatching { songRepository.getSongById(videoId).firstOrNull()?.liked == true }.getOrDefault(false)

    /** The matched track's row in the library (inserted when missing), never the stream's. */
    suspend fun ensureSong(track: Track): SongEntity? =
        runCatching {
            songRepository.getSongById(track.videoId).firstOrNull() ?: run {
                val safe = if (track.thumbnails.isNullOrEmpty()) track.copy(thumbnails = null) else track
                songRepository.insertSong(safe.toSongEntity()).firstOrNull()
                songRepository.getSongById(track.videoId).firstOrNull()
            }
        }.onFailure { Logger.w(RECOGNIZE_TAG, "song row for ${track.videoId} not saved: ${it::class.simpleName}") }
            .getOrNull()

    suspend fun setLiked(
        m: SavedMatch,
        like: Boolean,
    ): Boolean {
        ensureSong(m.track) ?: return false
        return runCatching {
            songRepository.updateLikeStatus(m.videoId, if (like) 1 else 0)
            Logger.i(RECOGNIZE_TAG, "${if (like) "liked" else "unliked"} recognized song ${m.videoId} \"${m.track.title}\" - ${m.artistText}")
            true
        }.onFailure { Logger.w(RECOGNIZE_TAG, "like ${m.videoId} failed: ${it::class.simpleName}") }
            .getOrDefault(false)
    }

    /** Plays the matched track (with its radio after it), replacing what plays now. */
    suspend fun play(m: SavedMatch) {
        val t = m.track
        Logger.i(RECOGNIZE_TAG, "playing recognized song ${t.videoId} \"${t.title}\"")
        handler.reset()
        handler.setQueueData(
            QueueData.Data(
                listTracks = arrayListOf(t),
                firstPlayedTrack = t,
                playlistId = "RDAMVM${t.videoId}",
                playlistName = t.title,
                playlistType = PlaylistType.RADIO,
                continuation = null,
            ),
        )
        handler.loadMediaItem(t, Config.SONG_CLICK, null)
    }

    // ---- "Recognized songs" history: live identifications too ----

    /** A song identified on its own in a live: into "Recognized songs", tagged with the stream. */
    fun addFromStream(
        title: String,
        artist: String,
        cover: String?,
        streamTitle: String,
        atMs: Long,
    ) {
        scope.launch {
            ensureLoaded()
            runCatching { historyRepository.add(RecognizedSong(title, artist, cover, atMs)) }
                .onFailure { Logger.w(RECOGNIZE_TAG, "recognized history not saved: ${it::class.simpleName}") }
            if (streamTitle.isNotBlank()) {
                _tags.update { t ->
                    val n = t + (tagKey(title, artist) to streamTitle)
                    if (n.size <= MAX_TAGS) n else n.entries.toList().takeLast(MAX_TAGS).associate { it.key to it.value }
                }
                persistTags()
            }
        }
    }

    fun removeTag(
        title: String,
        artist: String,
    ) {
        if (_tags.value.containsKey(tagKey(title, artist))) {
            _tags.update { it - tagKey(title, artist) }
            persistTags()
        }
    }

    fun clearTags() {
        _tags.value = emptyMap()
        persistTags()
    }

    /** Once: songs identified in lives before this build go into "Recognized songs" too. */
    fun backfillOnce(streams: Collection<StreamState>) {
        scope.launch {
            ensureLoaded()
            if (dataStore.getString(BACKFILL_PREF).first() == "TRUE") return@launch
            val existing = runCatching { historyRepository.history.first() }.getOrDefault(emptyList())
            val have = existing.associateBy { tagKey(it.title, it.artist) }
            var n = 0
            val newTags = HashMap<String, String>()
            streams.forEach { st ->
                st.history.forEach { h ->
                    val k = tagKey(h.title, h.artist)
                    val old = have[k]
                    if (old == null || old.recognizedAt < h.atMs) {
                        runCatching { historyRepository.add(RecognizedSong(h.title, h.artist, h.cover, h.atMs)) }
                        n++
                    }
                    if (st.streamTitle.isNotBlank() && !newTags.containsKey(k)) newTags[k] = st.streamTitle
                }
            }
            if (newTags.isNotEmpty()) {
                _tags.update { newTags + it }
                persistTags()
            }
            dataStore.putString(BACKFILL_PREF, "TRUE")
            Logger.i(RECOGNIZE_TAG, "added $n songs identified in lives to Recognized songs (${streams.size} streams)")
        }
    }
}
