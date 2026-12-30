/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Continuity on screen: the "continue where you left off" card, and the Devices dialog (now playing
 * on the other device, remote control, Play here / Play there). Hosted once in App().
 */

package com.maxrave.simpmusic.fix.continuity

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.icon.Pause
import com.maxrave.simpmusic.ui.icon.PlayArrow
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.icon.SkipNext
import com.maxrave.simpmusic.ui.icon.SkipPrevious
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun mmss(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

private fun ago(ms: Long): String {
    val m = ms / 60_000
    return when {
        m < 1 -> FixText.t("just now", "همین الان")
        m < 60 -> FixText.t("$m min ago", "$m دقیقه پیش")
        m < 48 * 60 -> FixText.t("${m / 60} h ago", "${m / 60} ساعت پیش")
        else -> FixText.t("${m / 1440} days ago", "${m / 1440} روز پیش")
    }
}

/** Once in App(): keeps the phone link alive while visible, shows the continue card and the Devices dialog. */
@Composable
fun FixContinuityHost() {
    LifecycleResumeEffect(Unit) {
        Continuity.uiVisible.value = true
        Continuity.PhoneLink.poke()
        onPauseOrDispose { Continuity.uiVisible.value = false }
    }
    LaunchedEffect(Unit) { Continuity.checkAccountHistory() }
    val show by Continuity.showDevices.collectAsStateWithLifecycle()
    ContinueCard()
    if (show) DevicesDialog(onClose = { Continuity.showDevices.value = false })
}

@Composable
private fun ContinueCard() {
    val peers by Continuity.peers.collectAsStateWithLifecycle()
    val history by Continuity.historyOffer.collectAsStateWithLifecycle()
    val dismissed by Continuity.dismissed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var tick by remember { mutableLongStateOf(0L) }
    var brief by remember { mutableStateOf<Triple<Boolean, String?, Long>?>(null) }
    LaunchedEffect(Unit) {
        Continuity.dismissedKey()
        while (true) {
            brief = runCatching { Continuity.localBrief() }.getOrNull()
            tick = Continuity.nowMs()
            delay(3_000)
        }
    }
    val b = brief ?: return
    val now = tick
    val peer = peers.firstOrNull()
    val s = peer?.state
    val live = peer?.live(now) == true
    // A song playing there right now is offered once per song; a stopped one once per place.
    val key = s?.let { if (live && it.playing) "live|${peer.name}|${it.current?.videoId}" else ContinueRule.offerKey(it) }
    val offerPeer =
        peer != null && s != null &&
            ContinueRule.shouldOffer(s, peer.stateAt, now, b.first, b.second, b.third, dismissed) && key != dismissed
    val offerHistory = !offerPeer && history != null && !b.first
    if (!offerPeer && !offerHistory) return
    val bottom = with(LocalDensity.current) { 150.dp.roundToPx() }
    Popup(alignment = Alignment.BottomCenter, offset = IntOffset(0, -bottom)) {
        Column(
            modifier =
                Modifier
                    .widthIn(max = 420.dp)
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(14.dp),
        ) {
            if (offerPeer && s != null && peer != null) {
                val cur = s.current!!
                val head =
                    if (live && s.playing) {
                        FixText.t("Playing on ${peer.name}", "در حال پخش روی ${peer.name}")
                    } else {
                        FixText.t("Continue from ${peer.name}", "ادامه از ${peer.name}") + " · " + ago(now - peer.stateAt)
                    }
                Text(head, style = typo().labelMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(2.dp))
                Text(cur.title, style = typo().titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    cur.artists.joinToString(", ") + " · " + mmss(if (live) s.positionAt(now + peer.clockOffsetMs) else s.positionMs),
                    style = typo().bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { scope.launch { Continuity.dismissOffer(key) } }) { Text(FixText.t("Not now", "فعلاً نه")) }
                    if (live) TextButton(onClick = { Continuity.showDevices.value = true }) { Text(FixText.t("Remote", "کنترل از دور")) }
                    TextButton(onClick = { Continuity.playHere(peer.id) }) {
                        Text(if (live && s.playing) FixText.t("Play here", "پخش اینجا") else FixText.t("Continue", "ادامه"), fontWeight = FontWeight.Bold)
                    }
                }
            } else if (history != null) {
                Text(FixText.t("Continue from your YouTube history", "ادامه از تاریخچه یوتیوب"), style = typo().labelMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(2.dp))
                Text(history!!.track.title, style = typo().titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    history!!.track.artists.orEmpty().joinToString(", ") { it.name } + " · " + FixText.t("from the start (other network)", "از ابتدا (شبکه دیگر)"),
                    style = typo().bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { scope.launch { Continuity.dismissHistoryOffer() } }) { Text(FixText.t("Not now", "فعلاً نه")) }
                    TextButton(onClick = { Continuity.playHistoryOffer() }) { Text(FixText.t("Play", "پخش"), fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

/** The other device(s): now playing, remote control, transfer. */
@Composable
fun DevicesDialog(onClose: () -> Unit) {
    val peers by Continuity.peers.collectAsStateWithLifecycle()
    var tick by remember { mutableLongStateOf(Continuity.nowMs()) }
    LaunchedEffect(Unit) {
        Continuity.PhoneLink.poke()
        while (true) {
            delay(1_000)
            tick = Continuity.nowMs()
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(FixText.t("Devices", "دستگاه‌ها"), style = typo().titleMedium) },
        text = {
            Column(Modifier.heightIn(max = 520.dp)) {
                if (peers.isEmpty()) {
                    Text(
                        FixText.t(
                            "No paired device yet. Pair once with the QR code (computer: Settings › Library sync; phone: scan it), keep both on the same Wi-Fi and open SimpMusic on both.",
                            "هنوز دستگاه جفت‌شده‌ای نیست. یک بار با کد QR جفت کنید (رایانه: تنظیمات › همگام‌سازی کتابخانه؛ گوشی: اسکن)، هر دو را روی یک وای‌فای نگه دارید و SimpMusic را روی هر دو باز کنید.",
                        ),
                        style = typo().bodySmall,
                    )
                }
                peers.forEach { PeerPanel(it, tick) }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(FixText.t("Close", "بستن")) } },
    )
}

@Composable
private fun PeerPanel(
    peer: PeerView,
    now: Long,
) {
    val live = peer.live(now)
    val s = peer.state
    Text(peer.name, style = typo().titleSmall, fontWeight = FontWeight.Bold)
    Text(
        when {
            live && s?.playing == true -> FixText.t("Playing now", "در حال پخش")
            live -> FixText.t("Connected · paused", "وصل · متوقف")
            peer.problem != null -> peer.problem!!
            peer.lastContactAt > 0 -> FixText.t("Last seen ", "آخرین بار ") + ago(now - peer.lastContactAt)
            else -> FixText.t("Not connected", "وصل نیست")
        },
        style = typo().bodySmall,
        color = if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (!live && !Continuity.isComputer) {
        Text(
            FixText.t(
                "Remote control works on the same Wi-Fi while SimpMusic is open on this phone. The computer can control this phone only while SimpMusic is open or playing here.",
                "کنترل از دور روی همان وای‌فای و وقتی SimpMusic روی این گوشی باز است کار می‌کند. رایانه فقط وقتی SimpMusic اینجا باز است یا پخش می‌کند می‌تواند گوشی را کنترل کند.",
            ),
            style = typo().bodySmall,
        )
    }
    val cur = s?.current
    Spacer(Modifier.height(8.dp))
    if (cur == null) {
        Text(FixText.t("Nothing played there yet", "هنوز چیزی آنجا پخش نشده"), style = typo().bodySmall)
        return
    }
    Text(cur.title, style = typo().bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text(cur.artists.joinToString(", "), style = typo().bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    val pos = if (live) s.positionAt(now + peer.clockOffsetMs) else s.positionMs
    val dur = s.durationMs.takeIf { it > 0 } ?: ((cur.durationSec ?: 0) * 1000L)
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(0f) }
    if (dur > 0) {
        Slider(
            value = if (dragging) dragValue else (pos.toFloat() / dur).coerceIn(0f, 1f),
            enabled = live,
            onValueChange = {
                dragging = true
                dragValue = it
            },
            onValueChangeFinished = {
                dragging = false
                Continuity.control(peer.id, Cmd.SEEK, positionMs = (dragValue * dur).toLong())
            },
        )
        Text("${mmss(if (dragging) (dragValue * dur).toLong() else pos)} / ${mmss(dur)}", style = typo().bodySmall)
    }
    if (live) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Continuity.control(peer.id, Cmd.PREV) }) { Icon(SimpIcons.SkipPrevious, FixText.t("Previous", "قبلی")) }
            IconButton(onClick = { Continuity.control(peer.id, if (s.playing) Cmd.PAUSE else Cmd.PLAY) }) {
                Icon(if (s.playing) SimpIcons.Pause else SimpIcons.PlayArrow, FixText.t("Play/pause", "پخش/توقف"), Modifier.size(36.dp))
            }
            IconButton(onClick = { Continuity.control(peer.id, Cmd.NEXT) }) { Icon(SimpIcons.SkipNext, FixText.t("Next", "بعدی")) }
        }
        var vol by remember(peer.id) { mutableFloatStateOf(s.volume) }
        Text(FixText.t("Volume", "صدا") + " ${(vol * 100).toInt()}%", style = typo().bodySmall)
        Slider(value = vol, onValueChange = { vol = it }, onValueChangeFinished = { Continuity.control(peer.id, Cmd.VOLUME, volume = vol) })
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        if (live) TextButton(onClick = { Continuity.playThere(peer.id) }) { Text(FixText.t("Play there", "پخش آنجا")) }
        TextButton(onClick = { Continuity.playHere(peer.id) }) { Text(FixText.t("Play here", "پخش اینجا"), fontWeight = FontWeight.Bold) }
    }
    if (s.queue.isNotEmpty()) {
        Text(FixText.t("Queue there", "صف آنجا") + (s.queueName?.let { " · $it" } ?: ""), style = typo().labelMedium)
        LazyColumn(Modifier.heightIn(max = 220.dp)) {
            itemsIndexed(s.queue) { i, t ->
                val isCurrent = i == s.queueIndex
                Text(
                    (if (isCurrent) "▶ " else "") + t.title + " — " + t.artists.joinToString(", "),
                    style = typo().bodySmall,
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = live && !isCurrent) {
                                // The row's index in the other device's full queue: the window starts queueIndex rows before.
                                Continuity.controlPick(peer.id, s, i)
                            }.padding(vertical = 6.dp),
                )
            }
        }
    }
}
