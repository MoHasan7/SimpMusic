/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Settings › SimpMusic Fix: likes sync with YouTube / YouTube Music, and continuity with the paired
 * device. Shown inside FixSettingsGroup.
 */

package com.maxrave.simpmusic.fix.likes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.continuity.CONTINUITY_HISTORY_KEY
import com.maxrave.simpmusic.fix.continuity.CONTINUITY_KEY
import com.maxrave.simpmusic.fix.continuity.CONTINUITY_TAG
import com.maxrave.simpmusic.fix.continuity.Continuity
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.component.SettingItem
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private fun clock(ms: Long): String {
    if (ms <= 0) return ""
    val mins = (kotlin.time.Clock.System.now().toEpochMilliseconds() - ms) / 60_000
    return when {
        mins < 1 -> FixText.t("just now", "همین الان")
        mins < 60 -> FixText.t("$mins min ago", "$mins دقیقه پیش")
        mins < 48 * 60 -> FixText.t("${mins / 60} h ago", "${mins / 60} ساعت پیش")
        else -> FixText.t("${mins / 1440} days ago", "${mins / 1440} روز پیش")
    }
}

@Composable
fun FixLikesAndDevicesSettings(dataStore: DataStoreManager) {
    val scope = rememberCoroutineScope()
    val t = FixText
    val signedIn by remember(dataStore) { dataStore.loggedIn.map { it == DataStoreManager.TRUE } }.collectAsStateWithLifecycle(false)
    val syncOn by remember(dataStore) { dataStore.getString(LIKES_SYNC_KEY).map { it != "FALSE" } }.collectAsStateWithLifecycle(true)
    val both by remember(dataStore) { dataStore.getString(LIKES_BOTH_VERSIONS_KEY).map { it == "TRUE" } }.collectAsStateWithLifecycle(false)
    val includeLL by remember(dataStore) { dataStore.getString(LIKES_INCLUDE_LL_KEY).map { it == "TRUE" } }.collectAsStateWithLifecycle(false)
    val st by AccountLikes.state.collectAsStateWithLifecycle()
    val syncing by AccountLikes.syncing.collectAsStateWithLifecycle()

    fun put(
        key: String,
        on: Boolean,
        tag: String = LIKES_TAG,
    ) {
        scope.launch {
            dataStore.putString(key, if (on) "TRUE" else "FALSE")
            Logger.i(tag, "$key turned ${if (on) "on" else "off"}")
        }
    }

    SettingItem(
        title = t.t("Sync likes with YouTube", "همگام‌سازی پسندها با یوتیوب"),
        subtitle =
            if (!signedIn) {
                t.t("Sign in to YouTube in SimpMusic first. Then a heart here likes the song on your account, and songs you like in YouTube or YouTube Music get the heart here", "اول در SimpMusic وارد یوتیوب شوید. بعد قلب اینجا آهنگ را در حسابتان می‌پسندد و آهنگ‌هایی که در یوتیوب یا یوتیوب موزیک می‌پسندید اینجا قلب می‌گیرند")
            } else {
                t.t(
                    "Both ways: a heart here = liked on your account (YouTube and YouTube Music); a like there = heart here, also when you liked the music video and this is the song version. Liked music is read every 6 h and when the app opens (at most every 30 min); changes made offline are sent later",
                    "دوطرفه: قلب اینجا = پسند در حساب (یوتیوب و یوتیوب موزیک)؛ پسند آنجا = قلب اینجا، حتی اگر موزیک‌ویدیو را پسندیده باشید و اینجا نسخه آهنگ پخش شود. آهنگ‌های پسندیده هر ۶ ساعت و هنگام باز شدن برنامه (حداکثر هر ۳۰ دقیقه) خوانده می‌شوند؛ تغییرات آفلاین بعداً ارسال می‌شوند",
                )
            },
        isEnable = signedIn,
        switch = (syncOn to { on: Boolean -> put(LIKES_SYNC_KEY, on) }),
    )
    if (signedIn && syncOn) {
        SettingItem(
            title = t.t("Sync likes now", "همگام‌سازی پسندها الان"),
            subtitle =
                when {
                    syncing -> t.t("Reading Liked music…", "در حال خواندن آهنگ‌های پسندیده…")
                    else ->
                        listOfNotNull(
                            st.lastResult?.let { it + " · " + clock(st.lastResultAt) },
                            st.queue.size.takeIf { it > 0 }?.let { t.t("$it waiting to be sent", "$it مورد در انتظار ارسال") },
                            st.lastError,
                        ).joinToString("\n").ifEmpty { t.t("Not synced yet", "هنوز همگام نشده") }
                },
            onClick = { if (!syncing) AccountLikes.syncNow() },
        )
        if (st.signInNeeded) {
            SettingItem(
                title = t.t("Resume sending likes", "ادامه ارسال پسندها"),
                subtitle = t.t("YouTube refused the last like (signed out?). Sign in again, then tap here", "یوتیوب آخرین پسند را نپذیرفت (خارج شده‌اید؟). دوباره وارد شوید و اینجا بزنید"),
                onClick = { AccountLikes.clearSignInNeeded() },
            )
        }
        if (st.heldRemovals.isNotEmpty()) {
            SettingItem(
                title = t.t("Remove ${st.heldRemovals.size} hearts unliked elsewhere?", "${st.heldRemovals.size} قلب که جای دیگر برداشته شده حذف شود؟"),
                subtitle = t.t("A sync found many songs no longer liked on your account at once, so they were kept. Tap to remove their hearts here too", "یک همگام‌سازی تعداد زیادی آهنگ را یک‌جا ناپسند دید، پس نگه داشته شدند. بزنید تا قلبشان اینجا هم برداشته شود"),
                onClick = { AccountLikes.applyHeldRemovals() },
            )
        }
        SettingItem(
            title = t.t("Like both versions", "پسندیدن هر دو نسخه"),
            subtitle = t.t("A heart here also likes the other version (song ↔ music video), so both show as liked in YouTube and YouTube Music. Off: only the version playing", "قلب اینجا نسخه دیگر (آهنگ ↔ موزیک‌ویدیو) را هم می‌پسندد تا هر دو در یوتیوب و یوتیوب موزیک پسندیده باشند. خاموش: فقط نسخه در حال پخش"),
            switch = (both to { on: Boolean -> put(LIKES_BOTH_VERSIONS_KEY, on) }),
        )
        SettingItem(
            title = t.t("Include YouTube liked videos", "شامل ویدیوهای پسندیده یوتیوب"),
            subtitle =
                t.t(
                    "Also read YouTube's \"Liked videos\" (music only: songs, music videos, music uploads). Needed only if YouTube Music's \"Show your liked music from YouTube\" is off",
                    "«ویدیوهای پسندیده» یوتیوب هم خوانده شود (فقط موسیقی). فقط وقتی لازم است که «نمایش موسیقی پسندیده از یوتیوب» در یوتیوب موزیک خاموش باشد",
                ) + if (includeLL && st.llUnavailable) t.t("\nYouTube Music returned nothing for Liked videos; only Liked music is used", "\nیوتیوب موزیک برای ویدیوهای پسندیده چیزی برنگرداند؛ فقط آهنگ‌های پسندیده استفاده می‌شود") else "",
            switch = (includeLL to { on: Boolean -> put(LIKES_INCLUDE_LL_KEY, on) }),
        )
    }

    // ---- continuity
    val contOn by remember(dataStore) { dataStore.getString(CONTINUITY_KEY).map { it != "FALSE" } }.collectAsStateWithLifecycle(true)
    val histOn by remember(dataStore) { dataStore.getString(CONTINUITY_HISTORY_KEY).map { it != "FALSE" } }.collectAsStateWithLifecycle(true)
    val peers by Continuity.peers.collectAsStateWithLifecycle()
    val peer = peers.firstOrNull()
    SettingItem(
        title = t.t("Continue & remote with your other device", "ادامه و کنترل از دور با دستگاه دیگر"),
        subtitle =
            t.t(
                "Phone ↔ computer paired with the QR code (Library sync), same Wi-Fi: see what plays on the other one, control it, \"Play here\" / \"Play there\", and continue where you left off. Messages are encrypted with the pairing key; no Google sign-in is sent",
                "گوشی ↔ رایانه جفت‌شده با کد QR (همگام‌سازی کتابخانه)، روی یک وای‌فای: ببینید آن یکی چه پخش می‌کند، کنترلش کنید، «پخش اینجا» / «پخش آنجا»، و از جایی که ماندید ادامه دهید. پیام‌ها با کلید جفت‌سازی رمز می‌شوند؛ هیچ ورود گوگلی فرستاده نمی‌شود",
            ),
        switch = (contOn to { on: Boolean -> put(CONTINUITY_KEY, on, CONTINUITY_TAG) }),
    )
    if (contOn) {
        SettingItem(
            title = t.t("Devices", "دستگاه‌ها"),
            subtitle =
                when {
                    peer == null -> t.t("No paired device yet", "هنوز دستگاه جفت‌شده‌ای نیست")
                    peer.live(kotlin.time.Clock.System.now().toEpochMilliseconds()) ->
                        peer.name + " · " + (peer.state?.current?.title ?: t.t("connected", "وصل"))
                    else -> peer.name + " · " + (peer.problem ?: t.t("not connected now", "الان وصل نیست"))
                },
            onClick = { Continuity.showDevices.value = true },
        )
        SettingItem(
            title = t.t("Continue from YouTube history on other networks", "ادامه از تاریخچه یوتیوب در شبکه‌های دیگر"),
            subtitle =
                t.t(
                    "When the other device is not on this Wi-Fi, offer the last song in your YouTube Music history (from its start; one read when the app opens). The other device needs \"Send back listening data to Google\" on",
                    "وقتی دستگاه دیگر روی این وای‌فای نیست، آخرین آهنگ تاریخچه یوتیوب موزیک را پیشنهاد می‌دهد (از ابتدا؛ یک بار هنگام باز شدن). در دستگاه دیگر «ارسال داده‌های شنیدن به گوگل» باید روشن باشد",
                ),
            switch = (histOn to { on: Boolean -> put(CONTINUITY_HISTORY_KEY, on, CONTINUITY_TAG) }),
        )
    }
}
