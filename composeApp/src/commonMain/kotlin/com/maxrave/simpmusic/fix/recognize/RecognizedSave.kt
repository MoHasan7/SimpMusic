/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Saving a song Shazam recognized (in a live stream, through the microphone or from SimpMusic's
 * own audio): the Shazam result is looked up on YouTube Music with several queries ("title artist",
 * "title", title + featured artist; songs first, then videos), titles cleaned and accents folded
 * (RecognizedMatch). A confident match is used straight away; otherwise the caller shows the
 * picker ("Pick the song to save") with the nearest results, and the pick is kept per Shazam key
 * (and per title/artist). A failed search is reported as such (its reason), never as "not found".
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

/** One YouTube Music result offered in the picker. */
data class MatchCandidate(
    val match: SavedMatch,
    val kind: CandidateKind,
    val artistText: String,
    val confident: Boolean,
    val live: Boolean = false,
)

/** What a lookup found: a confident [match], else the nearest [candidates]; [failure] when every search failed. */
data class MatchLookup(
    val match: SavedMatch?,
    val candidates: List<MatchCandidate>,
    val failure: String?,
)

object RecognizedSave : KoinComponent {
    private const val CACHE_PREF = "fix_recognized_matches"
    private const val TAGS_PREF = "fix_recognized_stream_tags"
    private const val BACKFILL_PREF = "fix_recognized_backfill_v1"
    private const val MAX_CACHE = 400
    private const val MAX_TAGS = 300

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
    private val inflight = HashMap<String, Deferred<MatchLookup>>()
    private val searchGate = Semaphore(2)
    private val saveLock = Mutex()

    /** Keys only (unchanged since fix-31 so saved picks and stream tags still match); comparisons use RecognizedMatch.norm. */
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

    /** A saved match the user doesn't have to look at: confident, or one they picked. */
    private fun usable(m: SavedMatch?): SavedMatch? = m?.takeIf { !it.needsConfirm }

    fun cachedIn(
        map: Map<String, SavedMatch>,
        q: RecognizedQuery,
    ): SavedMatch? = usable(q.shazamKey?.let { map[it] }) ?: usable(map[q.nameKey])

    fun cached(q: RecognizedQuery): SavedMatch? = cachedIn(_cache.value, q)

    /** Session-only: the last lookup per song (so the picker opens at once the second time). */
    private val lookups = HashMap<String, Pair<Long, MatchLookup>>()
    private val lookupsLock = Mutex()
    private const val LOOKUP_TTL_MS = 30 * 60_000L

    /** The confident (or picked) YouTube Music track for [q], or null when the user has to choose (see [lookup]). */
    suspend fun resolve(q: RecognizedQuery): SavedMatch? = cached(q) ?: lookup(q).match

    /**
     * Finds [q] on YouTube Music: several queries ("title artist", "title", title + featured artist;
     * songs first, videos when that gives nothing sure). [MatchLookup.match] is set only when one
     * result is a confident match; otherwise [MatchLookup.candidates] holds the nearest results for
     * the picker. [MatchLookup.failure] is set when every search failed (network).
     */
    suspend fun lookup(
        q: RecognizedQuery,
        fresh: Boolean = false,
    ): MatchLookup {
        ensureLoaded()
        cached(q)?.let { return MatchLookup(match = it, candidates = emptyList(), failure = null) }
        if (!fresh) {
            lookupsLock.withLock { lookups[q.nameKey] }?.let { (at, l) ->
                if (now() - at < LOOKUP_TTL_MS && l.failure == null) return l
            }
        }
        val job =
            inflightLock.withLock {
                inflight.getOrPut(q.nameKey) { scope.async { searchGate.withPermit { search(q) } } }
            }
        val l =
            try {
                job.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(RECOGNIZE_TAG, "lookup ${q.label} threw ${e::class.simpleName}: ${e.message}")
                MatchLookup(null, emptyList(), "${e::class.simpleName}: ${e.message}")
            } finally {
                inflightLock.withLock { if (inflight[q.nameKey] === job) inflight.remove(q.nameKey) }
            }
        lookupsLock.withLock { lookups[q.nameKey] = now() to l }
        l.match?.let { remember(q, it) }
        return l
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

    /** The user picked this track for [q] (in the picker): used from now on for this Shazam result. */
    fun confirm(
        q: RecognizedQuery,
        m: SavedMatch,
    ) {
        Logger.i(RECOGNIZE_TAG, "match picked by the user: ${q.label} -> ${m.videoId} \"${m.track.title}\" - ${m.artistText}")
        remember(q, m.copy(confirmed = true, at = now()))
    }

    fun cleanTitle(title: String): String = RecognizedMatch.cleanTitle(title)

    private sealed interface SearchOut {
        data class Ok(
            val items: List<Pair<Track, RecognizedMatch.Cand>>,
            val raw: Int,
        ) : SearchOut

        data class Failed(
            val reason: String,
        ) : SearchOut
    }

    private fun Track.cand(
        album: String?,
        fromVideos: Boolean,
        rank: Int,
    ) = RecognizedMatch.Cand(
        title = title,
        artists = artists.toListName(),
        album = album,
        videoType = videoType?.takeIf { it.isNotBlank() },
        durationSec = durationSeconds,
        fromVideos = fromVideos,
        rank = rank,
    )

    private suspend fun searchSongs(query: String): SearchOut {
        val res =
            try {
                searchRepository.getSearchDataSong(query).firstOrNull()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(RECOGNIZE_TAG, "songs search \"$query\" threw ${e::class.simpleName}: ${e.message}")
                return SearchOut.Failed("${e::class.simpleName}: ${e.message}")
            } ?: return SearchOut.Failed("the search returned nothing (no response)")
        if (res is com.maxrave.domain.utils.Resource.Error) return SearchOut.Failed(res.message ?: "error")
        val list = res.data.orEmpty()
        return SearchOut.Ok(
            list.take(12).mapIndexedNotNull { i, s ->
                if (s.title.isNullOrBlank()) null else s.toTrack().let { t -> t to t.cand(s.album?.name, false, i) }
            },
            list.size,
        )
    }

    private suspend fun searchVideos(query: String): SearchOut {
        val res =
            try {
                searchRepository.getSearchDataVideo(query).firstOrNull()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(RECOGNIZE_TAG, "videos search \"$query\" threw ${e::class.simpleName}: ${e.message}")
                return SearchOut.Failed("${e::class.simpleName}: ${e.message}")
            } ?: return SearchOut.Failed("the search returned nothing (no response)")
        if (res is com.maxrave.domain.utils.Resource.Error) return SearchOut.Failed(res.message ?: "error")
        val list = res.data.orEmpty()
        return SearchOut.Ok(
            list.take(10).mapIndexedNotNull { i, v ->
                if (v.title.isBlank()) null else v.toTrack().let { t -> t to t.cand(null, true, i) }
            },
            list.size,
        )
    }

    fun queriesFor(q: RecognizedQuery): List<String> = RecognizedMatch.queriesFor(q.title, q.artist)

    private suspend fun search(q: RecognizedQuery): MatchLookup {
        val queries = queriesFor(q)
        val want = RecognizedMatch.Want(q.title, q.artist, q.live, q.durationMs?.let { it / 1000 })
        val all = LinkedHashMap<String, MatchCandidate>()
        val failures = mutableListOf<String>()
        var anyOk = false
        var rawTotal = 0
        val tried = mutableListOf<String>()

        fun take(
            label: String,
            out: SearchOut,
        ) {
            when (out) {
                is SearchOut.Failed -> {
                    failures += out.reason
                    tried += "$label: FAILED (${out.reason.take(160)})"
                }
                is SearchOut.Ok -> {
                    anyOk = true
                    rawTotal += out.raw
                    var kept = 0
                    out.items.forEach { (track, c) ->
                        val sc = RecognizedMatch.score(want, c) ?: return@forEach
                        kept++
                        val m = SavedMatch(track = track, score = sc.score, confident = sc.confident, at = now())
                        val cand = MatchCandidate(m, sc.kind, sc.artists.joinToString(", ").ifBlank { m.artistText }, sc.confident, sc.live)
                        val old = all[track.videoId]
                        if (old == null || old.match.score < sc.score) all[track.videoId] = cand
                    }
                    val first =
                        out.items.take(3).joinToString(", ") { (_, c) ->
                            "\"${c.title}\" - ${c.artists.joinToString("/")} ${c.videoType ?: "?"} ${c.durationSec ?: "?"}s"
                        }
                    tried += "$label: ${out.raw} raw results, $kept close${if (first.isNotEmpty()) " [first: $first]" else ""}"
                }
            }
        }

        fun best(): MatchCandidate? = all.values.filter { it.confident }.maxByOrNull { it.match.score }

        // 1) songs, "title artist"
        take("songs \"${queries.first()}\"", searchSongs(queries.first()))
        // 2) the other song queries and the videos fallback, side by side
        if (best() == null) {
            val vq = queries.first()
            val outs =
                kotlinx.coroutines.coroutineScope {
                    val songs = queries.drop(1).map { qq -> async { "songs \"$qq\"" to searchSongs(qq) } }
                    val videos = async { "videos \"$vq\"" to searchVideos(vq) }
                    songs.map { it.await() } + videos.await()
                }
            outs.forEach { (l, o) -> take(l, o) }
        }
        val ranked =
            all.values
                .sortedWith(compareByDescending<MatchCandidate> { it.confident }.thenByDescending { it.match.score })
                .take(8)
        val match = best()?.match
        val failure = if (!anyOk) failures.firstOrNull() ?: "no response" else null
        val country = runCatching { dataStore.location.first() }.getOrNull() ?: "?"
        Logger.i(
            RECOGNIZE_TAG,
            "lookup ${q.label} (clean \"${cleanTitle(q.title)}\", live=${q.live}, content country $country): ${tried.joinToString(" | ")}; " +
                "$rawTotal raw results, ${all.size} candidates; " +
                when {
                    match != null -> "confident -> ${match.videoId} \"${match.track.title}\" - ${match.artistText}"
                    failure != null -> "SEARCH FAILED: $failure"
                    all.isEmpty() -> "no close result, picker (empty) + Search instead"
                    else -> "no confident match, picker"
                } +
                "; top: " +
                ranked.take(5).joinToString("; ") { c ->
                    "${c.match.videoId} \"${c.match.track.title}\" - ${c.artistText} ${c.kind} ${c.match.track.videoType ?: "?"} score=${(c.match.score * 100).toInt()}"
                },
        )
        return MatchLookup(match = match, candidates = ranked, failure = failure)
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
