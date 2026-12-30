/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The decisions of the likes sync, kept free of Android, Koin and the network so CI can check them
 * (fix/ci/LikesLogicCheck.kt). AccountLikes does the I/O around them.
 */

package com.maxrave.simpmusic.fix.likes

import kotlinx.serialization.Serializable

/** A heart change waiting to reach YouTube. Last op per id wins. */
@Serializable
data class LikeOp(
    val videoId: String,
    val like: Boolean,
    val at: Long,
    val tries: Int = 0,
    /** Not before this time (epoch ms): spacing after a failure. */
    val nextAt: Long = 0,
)

@Serializable
data class LikesState(
    /** Ids liked on the account at the last complete sync (Liked music, plus Liked videos when included). */
    val accountLiked: Set<String> = emptySet(),
    /** Local hearts this sync turned on from the account (only these may be turned off by it). */
    val mirrored: Set<String> = emptySet(),
    /** song id <-> video id, both directions. From `next` (counterpart) or a title match. */
    val counterpart: Map<String, String> = emptyMap(),
    /** "title|artist" key -> id, for liked ids, so a song can find its liked music video without a request. */
    val titleKeys: Map<String, String> = emptyMap(),
    val queue: List<LikeOp> = emptyList(),
    val lastFullSync: Long = 0,
    val lastQuickSync: Long = 0,
    /** Short summary of the last sync for Settings ("245 liked · +3 · −1"). */
    val lastResult: String? = null,
    val lastResultAt: Long = 0,
    val lastError: String? = null,
    /** Unlikes found by a full sync but held because there were too many at once. */
    val heldRemovals: List<String> = emptyList(),
    /** YouTube answered 401/403: sending stops until the user signs in again. */
    val signInNeeded: Boolean = false,
    /** Liked videos (LL) answered with nothing usable last time (see AccountLikes.readLikedVideos). */
    val llUnavailable: Boolean = false,
)

enum class HeartAction { NONE, MIRROR_ON, MIRROR_OFF }

object LikesLogic {
    const val MAX_TRIES = 8
    const val MAX_AUTO_REMOVALS = 25
    const val QUICK_SYNC_MS = 30 * 60_000L
    const val FULL_SYNC_MS = 6 * 3_600_000L
    const val SEND_GAP_MS = 1_500L
    const val MAX_TITLE_KEYS = 6_000

    /** Replaces any queued op for the same ids, keeps the rest in order. */
    fun enqueue(
        queue: List<LikeOp>,
        ops: List<LikeOp>,
    ): List<LikeOp> {
        val ids = ops.map { it.videoId }.toSet()
        return queue.filterNot { it.videoId in ids } + ops
    }

    /**
     * What a heart press in the app sends. Like: the playing id (+ its counterpart with "Like both
     * versions"). Unlike: the playing id AND the counterpart when that is what is liked on the
     * account, otherwise the heart would come straight back on the next play or sync.
     */
    fun opsForLocalChange(
        videoId: String,
        liked: Boolean,
        counterpartId: String?,
        counterpartLikedOnAccount: Boolean,
        bothVersions: Boolean,
        now: Long,
    ): List<LikeOp> =
        buildList {
            add(LikeOp(videoId, liked, now))
            if (counterpartId != null && counterpartId != videoId) {
                if (liked && bothVersions) add(LikeOp(counterpartId, true, now))
                if (!liked && counterpartLikedOnAccount) add(LikeOp(counterpartId, false, now))
            }
        }

    /** 30 s, 1 min, 2 min, ... capped at 6 h. */
    fun backoffMs(tries: Int): Long = (30_000L shl tries.coerceIn(0, 20)).coerceAtMost(FULL_SYNC_MS)

    /** After a failed send: count the try, space the next one, drop the op after [MAX_TRIES]. */
    fun afterFailure(
        queue: List<LikeOp>,
        op: LikeOp,
        now: Long,
    ): List<LikeOp> =
        queue
            .map { if (it == op) it.copy(tries = it.tries + 1, nextAt = now + backoffMs(it.tries + 1)) else it }
            .filter { it.tries < MAX_TRIES }

    /** The op to send now, if any: the oldest whose spacing has passed. */
    fun nextDue(
        queue: List<LikeOp>,
        now: Long,
    ): LikeOp? = queue.firstOrNull { it.nextAt <= now }

    /** On play: should the local heart follow the account? */
    fun onPlay(
        likedOnAccount: Boolean,
        localHeart: Boolean,
        mirrored: Boolean,
        pending: Boolean,
    ): HeartAction =
        when {
            pending -> HeartAction.NONE // a local change is on its way; the account will follow it
            likedOnAccount && !localHeart -> HeartAction.MIRROR_ON
            // Only a heart the sync turned on may be turned off by it; local favourites stay.
            !likedOnAccount && localHeart && mirrored -> HeartAction.MIRROR_OFF
            else -> HeartAction.NONE
        }

    /**
     * Hearts a COMPLETE full sync may turn off: liked at the last sync, gone now, turned on by the
     * sync (mirrored), not waiting in the queue, and not still liked through their counterpart.
     */
    fun removalCandidates(
        previousAccountLiked: Set<String>,
        fetched: Set<String>,
        mirrored: Set<String>,
        pending: Set<String>,
        counterpart: Map<String, String>,
    ): List<String> =
        (previousAccountLiked - fetched)
            .filter { it !in pending && it in mirrored }
            .filter { id -> counterpart[id]?.let { it !in fetched } ?: true }
            .sorted()

    /** True when [candidates] is too many to remove without asking (a broken or partial answer looks like this). */
    fun holdRemovals(candidates: List<String>): Boolean = candidates.size > MAX_AUTO_REMOVALS

    /** Songs, music videos and uploads YouTube Music typed; everything else in Liked videos is skipped. */
    fun isMusic(videoType: String?): Boolean =
        videoType == "MUSIC_VIDEO_TYPE_ATV" || videoType == "MUSIC_VIDEO_TYPE_OMV" || videoType == "MUSIC_VIDEO_TYPE_UGC"

    private val bracketed = Regex("""\s*[(\[【][^)\]】]*[)\]】]""")
    private val dashSuffix =
        Regex(
            """\s+[-–—|]\s+(official|video|audio|lyric|lyrics|letra|visualizer|videoclip|clip|music video|mv|hd|4k|live)\b.*$""",
            RegexOption.IGNORE_CASE,
        )
    private val featPart = Regex("""\s+(feat\.?|ft\.?|featuring|con|with)\s+.*$""", RegexOption.IGNORE_CASE)

    /**
     * "title|artist" for matching a song with its music video when YouTube does not name the
     * counterpart: brackets ("(Official Video)", "[Lyric Video]", "(Video Oficial)"), " - Official ..."
     * tails and "feat. ..." dropped; channel suffixes "VEVO" / " - Topic" dropped; accents, case and
     * punctuation folded. Null when either part is empty after cleaning.
     */
    fun titleKey(
        title: String?,
        artist: String?,
    ): String? {
        val t =
            fold(
                (title ?: "")
                    .replace(bracketed, "")
                    .replace(dashSuffix, "")
                    .replace(featPart, ""),
            )
        val a =
            fold(
                (artist ?: "")
                    .split(",", "&", " x ", " X ", " y ", " and ", "•")
                    .first()
                    .replace(Regex("""\s*-\s*topic$""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""vevo$""", RegexOption.IGNORE_CASE), "")
                    .replace(featPart, ""),
            )
        if (t.isEmpty() || a.isEmpty()) return null
        return "$t|$a"
    }

    private fun fold(s: String): String =
        s
            .lowercase()
            .map { c -> ACCENTS[c] ?: c }
            .filter { it.isLetterOrDigit() }
            .joinToString("")

    private val ACCENTS: Map<Char, Char> =
        mapOf(
            'á' to 'a', 'à' to 'a', 'â' to 'a', 'ä' to 'a', 'ã' to 'a', 'å' to 'a',
            'é' to 'e', 'è' to 'e', 'ê' to 'e', 'ë' to 'e',
            'í' to 'i', 'ì' to 'i', 'î' to 'i', 'ï' to 'i',
            'ó' to 'o', 'ò' to 'o', 'ô' to 'o', 'ö' to 'o', 'õ' to 'o',
            'ú' to 'u', 'ù' to 'u', 'û' to 'u', 'ü' to 'u',
            'ñ' to 'n', 'ç' to 'c',
        )

    /** One-line summary for Settings. */
    fun summary(
        liked: Int,
        added: Int,
        removed: Int,
        held: Int,
        fa: Boolean,
    ): String {
        val parts = mutableListOf(if (fa) "$liked پسندیده" else "$liked liked")
        if (added > 0) parts += "+$added"
        if (removed > 0) parts += "−$removed"
        if (held > 0) parts += if (fa) "$held حذف نگه داشته شد" else "$held unlikes held"
        return parts.joinToString(" · ")
    }
}
