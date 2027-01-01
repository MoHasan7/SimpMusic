/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "For you / پیشنهادها": one screen that puts together
 *  - local listening stats (time per genre and artist over the last 30 days and the year, genres shared
 *    by the songs played recently) — read from this device's database only, never sent anywhere;
 *  - YouTube Music's related songs / radio for seeds taken from those stats;
 *  - Spotify's radio for the newest song, when signed in to Spotify in the app (the same endpoints
 *    Settings › Recommendations already uses; reads only);
 *  - Apple Music's public "most played" chart (RSS, no account), matched to YouTube Music.
 * Each section says why it is there. Songs appear once across sections, songs the user already plays
 * a lot are left out, one tap plays a section from that song, the queue button plays it next.
 * Nothing is written to any account.
 */

package com.maxrave.simpmusic.fix.foryou

import androidx.lifecycle.viewModelScope
import com.maxrave.common.Config
import com.maxrave.domain.data.entities.SongEntity
import com.maxrave.domain.data.model.browse.album.Track
import com.maxrave.domain.extension.now
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.PlaylistType
import com.maxrave.domain.mediaservice.handler.QueueData
import com.maxrave.domain.repository.AnalyticsRepository
import com.maxrave.domain.repository.SearchRepository
import com.maxrave.domain.repository.SongRepository
import com.maxrave.domain.utils.FixPlayGuard
import com.maxrave.domain.utils.Resource
import com.maxrave.domain.utils.toListName
import com.maxrave.domain.utils.toTrack
import com.maxrave.domain.utils.trackMatchScore
import com.maxrave.ktorext.getEngine
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.fix.spotify.SpotifyRadio
import com.maxrave.simpmusic.viewModel.base.BaseViewModel
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.atTime
import kotlinx.datetime.minus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

const val FOR_YOU_TAG = "Fix/ForYou"

data class ForYouSection(
    val id: String,
    val title: String,
    /** Why it is here ("Because you listened 3 h of Latin pop this month"). */
    val reason: String,
    val source: ForYouSource,
    val items: List<Candidate> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
)

data class ForYouStat(
    val label: String,
    val value: String,
)

data class ForYouUiState(
    val loading: Boolean = true,
    val localTracking: Boolean = false,
    /** Short lines about the user's listening (top genres/artists with time). */
    val stats: List<ForYouStat> = emptyList(),
    val sections: List<ForYouSection> = emptyList(),
    val spotifySignedIn: Boolean = false,
    val aiKeySet: Boolean = false,
    val updatedAt: Long = 0L,
)

class ForYouViewModel(
    private val songRepository: SongRepository,
    private val analyticsRepository: AnalyticsRepository,
    private val searchRepository: SearchRepository,
    private val dataStoreManager: DataStoreManager,
) : BaseViewModel() {
    private val _state = MutableStateFlow(ForYouUiState())
    val state: StateFlow<ForYouUiState> = _state.asStateFlow()

    /** Raw section results in fixed order, before de-duplication. */
    private val raw = LinkedHashMap<String, ForYouSection>()
    private val tracks = HashMap<String, Track>()
    private var exclude: Set<String> = emptySet()
    private var job: Job? = null
    private val json = Json { ignoreUnknownKeys = true }

    init {
        refresh()
    }

    fun refresh() {
        job?.cancel()
        job =
            viewModelScope.launch {
                raw.clear()
                _state.update { ForYouUiState(loading = true) }
                runCatching { build() }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Logger.e(FOR_YOU_TAG, "build failed: ${it::class.simpleName}: ${it.message}")
                }
                _state.update { it.copy(loading = false, updatedAt = kotlin.time.Clock.System.now().toEpochMilliseconds()) }
            }
    }

    private fun dur(seconds: Long) = FixText.durationShort(seconds * 1000)

    private fun publish() {
        val order = raw.values.toList()
        val deduped = ForYouLogic.dedupe(order.map { s -> ForYouLogic.boostAgreement(s.items, order.filter { it.id != s.id }.map { it.items }) }, exclude)
        _state.update { st ->
            st.copy(sections = order.mapIndexed { i, s -> s.copy(items = deduped[i]) }.filter { it.loading || it.items.isNotEmpty() || it.error != null })
        }
    }

    private fun put(section: ForYouSection) {
        raw[section.id] = section
        publish()
    }

    private fun Track.toCandidate(source: ForYouSource): Candidate {
        tracks[videoId] = this
        return Candidate(videoId, title, artists.toListName(), durationSeconds ?: 0, thumbnails?.lastOrNull()?.url, source)
    }

    private suspend fun listensFor(
        days: Int,
        limit: Int,
    ): List<Pair<Listen, SongEntity>> {
        val end = now()
        val start = end.date.minus(DatePeriod(days = days)).atTime(0, 0)
        val rows =
            analyticsRepository
                .queryTopPlayedSongsInRange(start, end)
                .firstOrNull()
                .orEmpty()
                .take(limit)
        if (rows.isEmpty()) return emptyList()
        val songs = songRepository.getSongsByListVideoId(rows.map { it.videoId }).first().associateBy { it.videoId }
        return rows.mapNotNull { r ->
            val s = songs[r.videoId] ?: return@mapNotNull null
            Listen(s.videoId, s.title, s.artistName.orEmpty(), s.genres.orEmpty().map { it.label }, r.totalListeningTime) to s
        }
    }

    /** Genres for the songs the hub leans on that were never looked up (YouTube Music reads, 3 at a time). */
    private suspend fun fillGenres(songs: List<SongEntity>) {
        val missing = songs.filter { it.genres == null }.take(12)
        if (missing.isEmpty()) return
        val gate = Semaphore(3)
        coroutineScope {
            missing.map { s -> async { gate.withPermit { withTimeoutOrNull(15_000) { runCatching { songRepository.lookUpGenres(s.videoId) } } } } }.awaitAll()
        }
        Logger.i(FOR_YOU_TAG, "looked up genres for ${missing.size} songs")
    }

    private suspend fun build() {
        val tracking = dataStoreManager.localTrackingEnabled.first() == DataStoreManager.TRUE
        val spotify = dataStoreManager.spdc.first().isNotEmpty()
        val aiKey = runCatching { dataStoreManager.aiApiKey.first().isNotBlank() }.getOrDefault(false)
        _state.update { it.copy(localTracking = tracking, spotifySignedIn = spotify, aiKeySet = aiKey) }

        // ---- local stats (this device only)
        var month = if (tracking) listensFor(30, 150) else emptyList()
        var year = if (tracking) listensFor(365, 300) else emptyList()
        val recentSongs: List<SongEntity> =
            if (tracking) {
                val ev = analyticsRepository.getPlaybackEventsByOffset(0, 60).first().map { it.videoId }.distinct().take(25)
                val byId = songRepository.getSongsByListVideoId(ev).first().associateBy { it.videoId }
                ev.mapNotNull { byId[it] }
            } else {
                songRepository.getAllSongs(25).first()
            }
        val mostPlayedNoTracking = if (!tracking) songRepository.getMostPlayedSongs().first().take(60) else emptyList()
        fillGenres((month.map { it.second } + recentSongs + mostPlayedNoTracking).distinctBy { it.videoId })
        if (tracking) {
            month = listensFor(30, 150)
            year = listensFor(365, 300)
        }
        val recent = songRepository.getSongsByListVideoId(recentSongs.map { it.videoId }).first().associateBy { it.videoId }.let { m -> recentSongs.mapNotNull { m[it.videoId] } }
        val approx =
            mostPlayedNoTracking.map { s ->
                Listen(s.videoId, s.title, s.artistName.orEmpty(), s.genres.orEmpty().map { it.label }, s.totalPlayTime * s.durationSeconds.coerceAtLeast(0))
            }
        val monthTaste = ForYouLogic.taste(if (tracking) month.map { it.first } else approx)
        val yearTaste = ForYouLogic.taste(if (tracking) year.map { it.first } else approx)
        val recentListens = recent.map { Listen(it.videoId, it.title, it.artistName.orEmpty(), it.genres.orEmpty().map { g -> g.label }, 0) }
        val shared = ForYouLogic.sharedGenres(recentListens)
        val heavy = (if (tracking) year.map { it.first } else approx).sortedByDescending { it.seconds }.take(15).map { it.videoId }
        exclude = (heavy + listOfNotNull(mediaPlayerHandler.nowPlaying.value?.mediaId?.removePrefix("Video"))).toSet()
        Logger.i(
            FOR_YOU_TAG,
            "stats: tracking=$tracking month=${month.size} year=${year.size} recent=${recent.size} genres=${monthTaste.genres.take(3)} " +
                "artists=${yearTaste.artists.take(3).map { it.first }} shared=${shared.take(2).map { it.genre to it.songs.size }}",
        )
        val stats = ArrayList<ForYouStat>()
        monthTaste.genres.take(3).forEach { (g, s) -> stats += ForYouStat("#$g", dur(s)) }
        yearTaste.artists.take(3).forEach { (a, s) -> stats += ForYouStat(a, dur(s)) }
        _state.update { it.copy(stats = stats) }

        val period = if (tracking) FixText.t("this month", "این ماه") else FixText.t("(estimated from play counts)", "(تخمینی از تعداد پخش)")
        val periodYear = if (tracking) FixText.t("this year", "امسال") else FixText.t("(estimated from play counts)", "(تخمینی از تعداد پخش)")

        // ---- sections, in the order shown
        val plans = ArrayList<Pair<ForYouSection, suspend () -> List<Candidate>>>()
        monthTaste.genres.firstOrNull()?.let { (genre, secs) ->
            val seeds = (if (tracking) month.map { it.first } else approx).filter { l -> l.genres.any { it.equals(genre, true) } }.sortedByDescending { it.seconds }.take(2)
            if (seeds.isNotEmpty()) {
                plans +=
                    ForYouSection(
                        "genre",
                        "#$genre",
                        FixText.t("Because you listened ${dur(secs)} of $genre $period", "چون ${dur(secs)} $genre گوش دادی $period"),
                        ForYouSource.YOUTUBE,
                    ) to suspend { related(seeds.map { it.videoId }) }
            }
        }
        shared.firstOrNull { s -> monthTaste.genres.firstOrNull()?.first?.equals(s.genre, true) != true }?.let { sh ->
            val names = sh.songs.take(2)
            val more = (sh.songs.size - 2).coerceAtLeast(0)
            val who = names.joinToString(FixText.t(" and ", " و ")) { "«$it»" } + if (more > 0) FixText.t(" and $more more", " و $more آهنگ دیگر") else ""
            plans +=
                ForYouSection(
                    "shared",
                    FixText.t("Shared mood: ${sh.genre}", "حال‌وهوای مشترک: ${sh.genre}"),
                    FixText.t("${sh.genre} is shared by $who you played recently", "${sh.genre} بین $who که اخیراً گوش دادی مشترک است"),
                    ForYouSource.YOUTUBE,
                ) to suspend { related(sh.ids.take(2)) }
        }
        yearTaste.artists.firstOrNull()?.let { (artist, secs) ->
            val seed = (if (tracking) year.map { it.first } else approx).filter { l -> l.artists.any { it.equals(artist, true) } }.maxByOrNull { it.seconds }
            if (seed != null) {
                plans +=
                    ForYouSection(
                        "artist",
                        FixText.t("More like $artist", "شبیه $artist"),
                        FixText.t("You spent ${dur(secs)} with $artist $periodYear", "${dur(secs)} با $artist گذراندی $periodYear"),
                        ForYouSource.YOUTUBE,
                    ) to suspend { related(listOf(seed.videoId)) }
            }
        }
        recent.firstOrNull()?.let { r ->
            plans +=
                ForYouSection(
                    "recent",
                    FixText.t("After «${r.title}»", "بعد از «${r.title}»"),
                    FixText.t("YouTube Music radio for the song you played last", "رادیوی یوتیوب موزیک برای آخرین آهنگی که گوش دادی"),
                    ForYouSource.YOUTUBE,
                ) to suspend { related(listOf(r.videoId)) }
            if (spotify) {
                plans +=
                    ForYouSection(
                        "spotify",
                        FixText.t("From Spotify", "از اسپاتیفای"),
                        FixText.t("Spotify's radio for «${r.title}», matched to YouTube Music", "رادیوی اسپاتیفای برای «${r.title}»، پیدا شده در یوتیوب موزیک"),
                        ForYouSource.SPOTIFY,
                    ) to suspend { SpotifyRadio.recommendationsFor(r.videoId).orEmpty().map { it.toCandidate(ForYouSource.SPOTIFY) } }
            }
        }
        plans +=
            ForYouSection(
                "charts",
                FixText.t("Most played on Apple Music (US)", "پرپخش‌های اپل موزیک (آمریکا)"),
                FixText.t("Public chart, no account; matched to YouTube Music", "جدول عمومی، بدون حساب؛ پیدا شده در یوتیوب موزیک"),
                ForYouSource.CHARTS,
            ) to suspend { appleChart() }

        plans.forEach { (s, _) -> raw[s.id] = s }
        publish()
        coroutineScope {
            plans.map { (s, load) ->
                async {
                    val items =
                        runCatching { withTimeoutOrNull(60_000) { load() } }
                            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    val list = items.getOrNull()
                    val err =
                        when {
                            items.isFailure -> FixText.t("Couldn't load: ${items.exceptionOrNull()?.message ?: "error"}", "بارگذاری نشد")
                            list == null -> FixText.t("Timed out", "زمان تمام شد")
                            list.isEmpty() -> FixText.t("Nothing found", "چیزی پیدا نشد")
                            else -> null
                        }
                    Logger.i(FOR_YOU_TAG, "section ${s.id}: ${list?.size ?: 0} songs${err?.let { " ($it)" } ?: ""}")
                    put(s.copy(items = list.orEmpty(), loading = false, error = err))
                }
            }.awaitAll()
        }
    }

    /** YouTube Music's related songs for each seed, interleaved so both seeds show. */
    private suspend fun related(seeds: List<String>): List<Candidate> {
        val lists =
            coroutineScope {
                seeds.distinct().map { id ->
                    async {
                        val r =
                            songRepository
                                .getRelatedData(id)
                                .firstOrNull { it is Resource.Success || it is Resource.Error }
                        if (r is Resource.Error) Logger.w(FOR_YOU_TAG, "related $id failed: ${r.message}")
                        r?.data?.first.orEmpty().filter { it.videoId !in seeds }
                    }
                }.awaitAll()
            }
        val out = ArrayList<Candidate>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) lists.forEach { l -> l.getOrNull(i)?.let { out += it.toCandidate(ForYouSource.YOUTUBE) } }
        return out
    }

    private val http by lazy { HttpClient(getEngine()) }

    /** Apple Music's public most-played songs (RSS JSON, no account), each matched on YouTube Music. */
    private suspend fun appleChart(): List<Candidate> {
        val body =
            http
                .get("https://rss.applemarketingtools.com/api/v2/us/music/most-played/25/songs.json") {
                    header("Accept", "application/json")
                }.bodyAsText()
        val results =
            (json.parseToJsonElement(body).jsonObject["feed"]?.jsonObject?.get("results") as? JsonArray)
                .orEmpty()
                .mapNotNull { e ->
                    val o = e as? JsonObject ?: return@mapNotNull null
                    val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val artist = o["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    name to artist
                }.take(14)
        val gate = Semaphore(3)
        return coroutineScope {
            results.map { (name, artist) -> async { gate.withPermit { matchOnYouTube(name, artist) } } }.awaitAll()
        }.filterNotNull()
    }

    private suspend fun matchOnYouTube(
        name: String,
        artist: String,
    ): Candidate? {
        val artists = artist.split(Regex("""\s*(,|&| and | x )\s*""")).filter { it.isNotBlank() }
        val songs =
            runCatching { searchRepository.getSearchDataSong("$name $artist").first().data }
                .getOrNull()
                .orEmpty()
        val best =
            songs
                .take(6)
                .mapNotNull { s ->
                    val title = s.title ?: return@mapNotNull null
                    val score = trackMatchScore(name, artists, title, s.artists.toListName())
                    if (score < 0.7f) null else s to score
                }.maxByOrNull { it.second }
                ?.first ?: return null
        return best.toTrack().toCandidate(ForYouSource.CHARTS)
    }

    /** Plays [section] from [videoId] (a tap: the user asked for it). */
    fun play(
        section: ForYouSection,
        videoId: String,
    ) {
        val list = section.items.mapNotNull { tracks[it.videoId] }
        val track = tracks[videoId] ?: return
        FixPlayGuard.recordPlay("For you: tapped ${section.id}")
        setQueueData(
            QueueData.Data(
                listTracks = ArrayList(list),
                firstPlayedTrack = track,
                playlistId = null,
                playlistName = FixText.t("For you · ${section.title}", "پیشنهادها · ${section.title}"),
                playlistType = PlaylistType.RADIO,
                continuation = null,
            ),
        )
        loadMediaItem(track, Config.PLAYLIST_CLICK, list.indexOfFirst { it.videoId == videoId }.coerceAtLeast(0))
    }

    /** Puts [videoId] next in the queue. */
    fun playNext(videoId: String) {
        val track = tracks[videoId] ?: return
        viewModelScope.launch {
            runCatching { mediaPlayerHandler.playNext(track) }
                .onSuccess { makeToast(FixText.t("Plays next: ${track.title}", "بعدی پخش می‌شود: ${track.title}")) }
                .onFailure { Logger.e(FOR_YOU_TAG, "play next failed: ${it.message}") }
        }
    }
}
