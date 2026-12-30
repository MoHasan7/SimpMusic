/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Linked sessions: the lines that describe a paired device (when it was linked, when it was last
 * active and from which local address, which sign-ins went over the link). Used by the phone's
 * Library sync sheet (the computer it is linked to) and the computer's Library sync dialog (each phone).
 * See docs/linking-security.md.
 */

package com.maxrave.simpmusic.fix.linked

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.maxrave.domain.data.model.librarysync.SyncPeer
import com.maxrave.domain.data.model.loginsync.LoginSyncService
import com.maxrave.simpmusic.expect.ui.syncedAgo
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.theme.typo

object LinkedText {
    fun service(s: LoginSyncService): String = s.label

    fun services(list: List<LoginSyncService>): String =
        list.joinToString(if (FixText.fa) "، " else ", ") { service(it) }

    val session get() = FixText.t("Linked session", "نشست متصل")
    val signOutComputer get() = FixText.t("Sign out this computer", "خروج این کامپیوتر")
    val signOutTitle get() = FixText.t("Sign out this computer?", "این کامپیوتر خارج شود؟")

    fun signOutBody(name: String) =
        FixText.t(
            "$name will delete the sign-ins this phone sent it (YouTube, Spotify, Last.fm) and forget this phone. " +
                "Library sync with it stops; you can link again with a new QR code.\n\n" +
                "Note: the YouTube sign-in on the computer is a copy of this phone's Google session, not a separate one. " +
                "This removes the copy from SimpMusic on that computer; Google itself still sees one session. " +
                "If the computer may be lost or stolen, also sign out of Google on all devices (Google Account › Security), " +
                "then sign in again on this phone.\n\n" +
                "If the computer is off or on another network, the sign-out waits and runs as soon as both are on the same network with SimpMusic open.",
            "$name ورودهایی را که این گوشی به آن فرستاده (یوتیوب، اسپاتیفای، Last.fm) پاک می‌کند و این گوشی را فراموش می‌کند. " +
                "همگام‌سازی با آن متوقف می‌شود؛ با یک کد QR جدید دوباره می‌توانید وصل کنید.\n\n" +
                "توجه: ورود یوتیوب روی کامپیوتر یک کپی از نشست گوگل همین گوشی است، نه یک نشست جدا. " +
                "این کار کپی را از SimpMusic روی آن کامپیوتر پاک می‌کند؛ خود گوگل همچنان یک نشست می‌بیند. " +
                "اگر ممکن است کامپیوتر گم یا دزدیده شده باشد، از «خروج از همه دستگاه‌ها» در حساب گوگل (امنیت) هم استفاده کنید " +
                "و بعد دوباره روی همین گوشی وارد شوید.\n\n" +
                "اگر کامپیوتر خاموش یا روی شبکه دیگری است، خروج منتظر می‌ماند و به‌محض اینکه هر دو روی یک شبکه باشند و SimpMusic باز باشد انجام می‌شود.",
        )

    val signOutConfirm get() = FixText.t("Sign out", "خروج")
    val working get() = FixText.t("Signing the computer out…", "در حال خارج کردن کامپیوتر…")
    val done get() = FixText.t("Done: the computer removed this phone's sign-ins and the link.", "انجام شد: کامپیوتر ورودهای این گوشی و اتصال را حذف کرد.")

    fun pending(name: String) =
        FixText.t(
            "Sign-out is waiting for $name. It runs as soon as the computer is on the same network with SimpMusic open.",
            "خروج منتظر $name است. به‌محض اینکه کامپیوتر روی همین شبکه باشد و SimpMusic باز باشد انجام می‌شود.",
        )

    val cancelPending get() = FixText.t("Cancel sign-out", "لغو خروج")

    fun failed(detail: String) = FixText.t("Couldn't sign the computer out: $detail", "خارج کردن کامپیوتر ممکن نشد: $detail")

    fun remoteSignedOut(
        phone: String,
        wiped: List<LoginSyncService>,
    ) = if (wiped.isEmpty()) {
        FixText.t(
            "$phone ended this computer's linked session and was removed. No sign-ins from it were left here.",
            "$phone نشست متصل این کامپیوتر را پایان داد و حذف شد. ورودی از آن اینجا باقی نمانده بود.",
        )
    } else {
        FixText.t(
            "$phone ended this computer's linked session: signed out of ${services(wiped)} here and removed the link.",
            "$phone نشست متصل این کامپیوتر را پایان داد: از ${services(wiped)} در اینجا خارج شد و اتصال حذف شد.",
        )
    }
}

/** The facts about one linked device, one per line. */
@Composable
fun LinkedSessionLines(
    peer: SyncPeer,
    label: Color,
    value: Color,
) {
    Column {
        Text(text = LinkedText.session, style = typo().bodySmall, color = label)
        peer.pairedAt?.let {
            Text(text = FixText.t("Linked ${syncedAgo(it)}", "متصل‌شده ${syncedAgo(it)}"), style = typo().bodyMedium, color = value)
        }
        val seen = peer.lastSeenAt
        Text(
            text =
                if (seen == null) {
                    FixText.t("Last active: not yet", "آخرین فعالیت: هنوز نه")
                } else {
                    val host = peer.lastSeenHost?.let { FixText.t(" · from $it (local network)", " · از $it (شبکه محلی)") }.orEmpty()
                    FixText.t("Last active ${syncedAgo(seen)}$host", "آخرین فعالیت ${syncedAgo(seen)}$host")
                },
            style = typo().bodyMedium,
            color = value,
        )
        Text(
            text =
                if (peer.logins.isEmpty()) {
                    FixText.t("No sign-ins shared over this link", "هیچ ورودی از این اتصال به اشتراک گذاشته نشده")
                } else {
                    val at = peer.loginsAt?.let { " · ${syncedAgo(it)}" }.orEmpty()
                    FixText.t("Sign-ins shared: ${LinkedText.services(peer.logins)}$at", "ورودهای مشترک: ${LinkedText.services(peer.logins)}$at")
                },
            style = typo().bodyMedium,
            color = value,
        )
    }
}
