/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The recognizer's words in English and Persian (the app's language decides). Plain strings, so
 * the island (an overlay window outside the app's screens) can use them too.
 */

package com.maxrave.simpmusic.fix.recognize

import androidx.compose.ui.text.intl.Locale

object FixText {
    val fa: Boolean get() = runCatching { Locale.current.language == "fa" }.getOrDefault(false)

    fun t(
        en: String,
        fa: String,
    ): String = if (this.fa) fa else en

    private fun digits(s: String): String =
        if (!fa) s else s.map { c -> if (c in '0'..'9') '۰' + (c - '0') else c }.joinToString("")

    /** 2 h 13 m · 25 m · 40 s */
    fun duration(ms: Long): String {
        val totalMin = ms / 60_000
        val h = totalMin / 60
        val m = totalMin % 60
        return digits(
            when {
                h > 0 -> if (fa) "$h ساعت و $m دقیقه" else "$h h ${m.toString().padStart(2, '0')} m"
                totalMin > 0 -> if (fa) "$m دقیقه" else "$m m"
                else -> if (fa) "${ms / 1000} ثانیه" else "${ms / 1000} s"
            },
        )
    }

    /** 2 h · 45 m (rounded) */
    fun durationShort(ms: Long): String {
        val totalMin = (ms + 30_000) / 60_000
        val h = (totalMin + 30) / 60
        return digits(
            if (totalMin >= 60) {
                if (fa) "$h ساعت" else "$h h"
            } else {
                if (fa) "${totalMin.coerceAtLeast(1)} دقیقه" else "${totalMin.coerceAtLeast(1)} m"
            },
        )
    }

    fun liveEnded(
        d: String,
        measured: Boolean,
    ) = if (measured) {
        t("Live ended · streamed for about $d", "پخش زنده تمام شد · حدود $d پخش شد")
    } else {
        t("Live ended · streamed for $d", "پخش زنده تمام شد · $d پخش شد")
    }

    fun liveEndedListened(d: String) = t("Live ended · you listened for $d", "پخش زنده تمام شد · $d گوش دادید")

    fun liveFor(d: String) = t("Live · $d", "زنده · $d")

    fun liveListening(d: String) = t("Live · listening $d", "زنده · $d در حال گوش دادن")

    fun streamedLive(
        d: String,
        measured: Boolean,
    ) = if (measured) t("Streamed live · ~$d", "پخش زنده شد · ~$d") else t("Streamed live · $d", "پخش زنده شد · $d")

    val nowInStream get() = t("Now in stream", "الان در پخش")
    val identify get() = t("Identify song", "شناسایی آهنگ")
    val identifying get() = t("Identifying…", "در حال شناسایی…")
    val checking get() = t("Checking…", "در حال بررسی…")
    val waitingAudio get() = t("Listening to the stream…", "در حال گوش دادن به پخش…")
    val studio get() = t("Studio", "استودیو")
    val liveVersion get() = t("Live", "زنده")
    val transcribed get() = t("Transcribed", "رونویسی‌شده")
    val transcribedHint get() = t("Heard by speech recognition, may be wrong", "با تشخیص گفتار شنیده شده، ممکن است اشتباه باشد")
    val noLyrics get() = t("No lyrics found for this song", "متنی برای این آهنگ پیدا نشد")
    val plainLyrics get() = t("Lyrics (not synced)", "متن (بدون زمان‌بندی)")
    val searchingLyrics get() = t("Looking for lyrics…", "در حال جستجوی متن…")
    val history get() = t("Songs in this stream", "آهنگ‌های این پخش")
    val noSongYet get() = t("No song identified yet. Tap Identify song", "هنوز آهنگی شناسایی نشده. «شناسایی آهنگ» را بزنید")
    val autoOff get() = t("Automatic identification is off (Settings › SimpMusic Fix)", "شناسایی خودکار خاموش است (تنظیمات › SimpMusic Fix)")
    val shazamUnreachable get() =
        t(
            "Can't reach Shazam from this network (it may be blocked in Iran). Try with a VPN.",
            "به Shazam از این شبکه دسترسی نیست (ممکن است در ایران مسدود باشد). با VPN امتحان کنید.",
        )
    val noNetwork get() = t("No internet connection. Song identification will resume when you're back online.", "اتصال اینترنت نیست. شناسایی آهنگ وقتی آنلاین شوید ادامه پیدا می‌کند.")
    fun rateLimited(min: Int) = t("Shazam is busy (too many requests). Trying again in $min min.", "Shazam شلوغ است (درخواست زیاد). $min دقیقه دیگر دوباره امتحان می‌شود.").let { digits(it) }
    val noMatch get() = t("No match for the last few seconds", "برای چند ثانیه اخیر چیزی پیدا نشد")
    val notEnoughAudio get() = t("Not enough audio yet, keep it playing a few seconds", "هنوز صدای کافی نیست، چند ثانیه بگذارید پخش شود")
    val failed get() = t("Couldn't identify the song", "شناسایی آهنگ ممکن نشد")
    val inStream get() = t("in stream", "در پخش")
    val tapToSearch get() = t("Tap a song to search for it", "برای جستجو روی آهنگ بزنید")

    // Saving recognized songs (the original track on YouTube Music, never the stream)
    val likeSong get() = t("Like song", "پسندیدن آهنگ")
    val unlikeSong get() = t("Remove from Liked songs", "حذف از آهنگ‌های پسندیده")
    val likeCurrentSong get() = t("Like current song", "پسندیدن آهنگ فعلی")
    val unlikeCurrentSong get() = t("Unlike current song", "برداشتن پسند آهنگ فعلی")
    val addToPlaylist get() = t("Add to playlist", "افزودن به پلی‌لیست")
    val playSong get() = t("Play song", "پخش آهنگ")
    fun addedToLiked(title: String) = t("Added to Liked songs: $title", "به آهنگ‌های پسندیده اضافه شد: $title")
    fun removedFromLiked(title: String) = t("Removed from Liked songs: $title", "از آهنگ‌های پسندیده حذف شد: $title")
    val saveFailed get() = t("Couldn't save the song", "ذخیره آهنگ ممکن نشد")
    val alreadyInPlaylist get() = t("Already in this playlist", "از قبل در این پلی‌لیست هست")
    val searchInstead get() = t("Search instead", "جستجو کن")
    val cancel get() = t("Cancel", "لغو")
    val matching get() = t("Finding the song…", "در حال پیدا کردن آهنگ…")
    fun likedShort(title: String) = t("Liked: $title", "پسندیده شد: $title")
    fun unlikedShort(title: String) = t("Unliked: $title", "پسند برداشته شد: $title")
    fun fromStream(name: String) = t("in $name", "در $name")

    // The "Pick the song to save" picker (no confident match on YouTube Music)
    val pickTitle get() = t("Pick the song to save", "آهنگی را که می‌خواهید ذخیره شود انتخاب کنید")
    val pickTitlePlay get() = t("Pick the song to play", "آهنگی را که می‌خواهید پخش شود انتخاب کنید")
    fun pickBody(
        title: String,
        artist: String,
    ) = t(
        "Shazam heard \"$title\" by $artist. These are the closest tracks on YouTube Music:",
        "Shazam آهنگ «$title» از $artist را شناخت. نزدیک‌ترین آهنگ‌ها در YouTube Music:",
    )
    val pickForLike get() = t("The one you pick goes to Liked songs and is remembered for this song.", "آهنگ انتخابی به آهنگ‌های پسندیده اضافه و برای دفعه‌های بعد به خاطر سپرده می‌شود.")
    val pickForPlaylist get() = t("Pick one, then choose the playlist. It's remembered for this song.", "یکی را انتخاب کنید، بعد پلی‌لیست را. انتخاب شما به خاطر سپرده می‌شود.")
    val pickForPlay get() = t("The one you pick plays now and is remembered for this song.", "آهنگ انتخابی پخش و برای دفعه‌های بعد به خاطر سپرده می‌شود.")
    val kindOriginal get() = t("Original", "اصلی")
    val kindCover get() = t("Cover", "کاور")
    val kindLive get() = t("Live", "اجرای زنده")
    fun kindBy(artist: String) = t("By $artist", "از $artist")
    val videoResult get() = t("Video", "ویدیو")
    val noCandidates get() = t("No close match on YouTube Music. Try Search instead.", "مورد نزدیکی در YouTube Music پیدا نشد. از جستجو استفاده کنید.")
    val searchingYt get() = t("Searching YouTube Music…", "در حال جستجو در YouTube Music…")
    fun networkFailed(reason: String) = t("Couldn't reach YouTube Music: $reason", "اتصال به YouTube Music ممکن نشد: $reason")
    val moreOptions get() = t("More options…", "گزینه‌های بیشتر…")
    val tapToLike get() = t("Tap to like", "برای پسندیدن بزنید")
    val noCloseMatch get() = t("No close match", "مورد نزدیکی نیست")
    fun alreadyLiked(title: String) = t("Already in Liked songs: $title", "از قبل در آهنگ‌های پسندیده است: $title")

    // Island card menu
    val hideIsland get() = t("Hide island", "پنهان کردن آیلند")
    val openApp get() = t("Open app", "باز کردن برنامه")
    val islandSettings get() = t("Island settings", "تنظیمات آیلند")
    val close get() = t("Close", "بستن")
}
