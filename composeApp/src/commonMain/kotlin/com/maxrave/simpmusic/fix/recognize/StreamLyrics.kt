/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Lyrics for a song identified inside a live stream: the same sources in the same order the user
 * set in Settings › Lyrics sources (the ones that need the song's own YouTube id - SimpMusic's
 * database and YouTube captions - are skipped, since the stream is not that song). The first
 * synced answer wins; plain lyrics are kept while the rest are asked.
 */

package com.maxrave.simpmusic.fix.recognize

import com.maxrave.domain.data.model.lyrics.LyricsSource
import com.maxrave.domain.data.model.metadata.Lyrics
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.repository.LyricsCanvasRepository
import com.maxrave.domain.utils.Resource
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.lyrics.FixLyricsSources
import com.maxrave.simpmusic.fix.lyrics.LyricsPromoFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.mp.KoinPlatform

object StreamLyrics {
    class Found(
        val lyrics: Lyrics,
        val source: String,
    ) {
        val synced: Boolean get() = lyrics.syncType == "LINE_SYNCED" || lyrics.syncType == "RICH_SYNCED"
    }

    suspend fun fetch(
        title: String,
        artist: String,
        durationSec: Int?,
    ): Found? {
        val koin = KoinPlatform.getKoin()
        val repo = koin.get<LyricsCanvasRepository>()
        val dataStore = koin.get<DataStoreManager>()
        var best: Found? = null
        val near = ArrayList<Triple<Found, com.maxrave.simpmusic.fix.lyrics.LyricsMatch.Verdict, Int>>()
        val order = dataStore.lyricsSources.first()
        for (setting in order) {
            if (!setting.enabled) continue
            val source = setting.source
            if (source == LyricsSource.SIMPMUSIC || source == LyricsSource.YOUTUBE) continue
            val raw: Lyrics? =
                try {
                    withTimeoutOrNull(12_000) {
                        withContext(Dispatchers.IO) {
                            when (source) {
                                LyricsSource.LYRICS_PLUS, LyricsSource.LOSSLESS, LyricsSource.LYRICS_OVH ->
                                    FixLyricsSources.fetch(source, title, artist, durationSec)

                                LyricsSource.SPOTIFY ->
                                    repo
                                        .getSpotifyLyrics(dataStore, "$title $artist", durationSec, title, listOf(artist))
                                        .firstOrNull { it is Resource.Success }
                                        ?.data

                                LyricsSource.LRCLIB ->
                                    repo.getLrclibLyricsData(artist, title, durationSec).firstOrNull { it is Resource.Success }?.data

                                LyricsSource.BETTER_LYRICS ->
                                    repo.getBetterLyrics(artist, title, durationSec).firstOrNull { it is Resource.Success }?.data

                                else -> repo.getLyricsFrom(source, title, artist, durationSec).firstOrNull { it is Resource.Success }?.data
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Logger.w(RECOGNIZE_TAG, "lyrics ${source.id}: ${e::class.simpleName}")
                    null
                }
            val lyrics = raw?.let { LyricsPromoFilter.clean(it, source.id) }?.takeIf { !it.lines.isNullOrEmpty() }
            Logger.i(
                RECOGNIZE_TAG,
                "lyrics ${source.id} for \"$title\" - $artist (${durationSec ?: "?"} s): " +
                    (lyrics?.let { "${it.lines?.size} lines, ${it.syncType}" } ?: "nothing"),
            )
            lyrics ?: continue
            // SimpMusic Fix: the same check as the player's lyrics (LyricsMatch): strict matches are used
            // as before, a near one (< 5 % of the length) only when no source had a strict one.
            val named = lyrics.matchedTrack
            val verdict =
                com.maxrave.simpmusic.fix.lyrics.LyricsMatch.judge(
                    title,
                    listOf(artist),
                    durationSec,
                    named?.title,
                    named?.artist,
                    named?.durationSeconds,
                )
            Logger.i(RECOGNIZE_TAG, "lyrics ${source.id} match: ${verdict.tier} - ${verdict.reason}")
            when (verdict.tier) {
                com.maxrave.simpmusic.fix.lyrics.LyricsMatch.Tier.REJECT -> continue
                com.maxrave.simpmusic.fix.lyrics.LyricsMatch.Tier.FALLBACK -> {
                    near += Triple(Found(lyrics, source.id), verdict, near.size)
                    continue
                }
                else -> Unit
            }
            val found = Found(lyrics, source.id)
            if (best == null || (found.synced && !best.synced)) best = found
            if (found.synced) break
        }
        return best ?: com.maxrave.simpmusic.fix.lyrics.LyricsMatch.bestFallback(near, { it.second }, { it.third })?.first
    }
}
