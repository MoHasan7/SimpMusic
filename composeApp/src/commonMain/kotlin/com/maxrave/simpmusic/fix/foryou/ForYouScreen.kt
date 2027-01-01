/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * The "For you / پیشنهادها" hub (Home › For you chip, Settings › SimpMusic Fix › For you).
 */

package com.maxrave.simpmusic.fix.foryou

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import coil3.compose.AsyncImage
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.component.RippleIconButton
import com.maxrave.simpmusic.ui.icon.ArrowBackIosNew
import com.maxrave.simpmusic.ui.icon.QueueMusic
import com.maxrave.simpmusic.ui.icon.Refresh
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.theme.typo
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForYouScreen(
    paddingValues: PaddingValues,
    navController: NavController,
    viewModel: ForYouViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = {
                Column {
                    Text(FixText.t("For you", "پیشنهادها"), style = typo().titleMedium)
                    Text(
                        FixText.t("From your listening on this device, YouTube Music, Spotify and public charts", "از شنیده‌های همین دستگاه، یوتیوب موزیک، اسپاتیفای و جدول‌های عمومی"),
                        style = typo().bodySmall,
                        color = muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
            navigationIcon = {
                Box(Modifier.padding(horizontal = 5.dp)) {
                    RippleIconButton(SimpIcons.ArrowBackIosNew, Modifier.size(32.dp), true, tint = onSurface) {
                        navController.navigateUp()
                    }
                }
            },
            actions = {
                if (state.loading) {
                    CircularProgressIndicator(Modifier.size(22.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                }
                RippleIconButton(SimpIcons.Refresh, Modifier.size(36.dp), true, tint = onSurface) { viewModel.refresh() }
            },
        )
        LazyColumn(
            contentPadding = PaddingValues(bottom = paddingValues.calculateBottomPadding() + 96.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (state.stats.isNotEmpty()) {
                item("stats") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            if (state.localTracking) FixText.t("Your listening (stays on this device)", "شنیده‌های تو (فقط روی همین دستگاه)") else FixText.t("Your most played (stays on this device)", "پرپخش‌های تو (فقط روی همین دستگاه)"),
                            style = typo().labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(6.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(state.stats) { s ->
                                Column(
                                    Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text(s.label, style = typo().labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(s.value, style = typo().bodySmall, color = muted)
                                }
                            }
                        }
                    }
                }
            }
            if (!state.loading && !state.localTracking) {
                item("tracking") {
                    Text(
                        FixText.t(
                            "Local tracking is off, so reasons use play counts. Turn it on in Settings › Listening history for time per genre and artist.",
                            "ثبت محلی شنیده‌ها خاموش است، پس دلیل‌ها از تعداد پخش می‌آیند. برای زمان هر ژانر و خواننده آن را در تنظیمات › تاریخچهٔ شنیدن روشن کن.",
                        ),
                        style = typo().bodySmall,
                        color = muted,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            }
            items(state.sections, key = { it.id }) { section ->
                SectionBlock(section, onPlay = { viewModel.play(section, it) }, onQueue = { viewModel.playNext(it) })
            }
            if (!state.loading && state.sections.isEmpty()) {
                item("empty") {
                    Text(
                        FixText.t("Nothing yet. Play some songs and come back.", "هنوز چیزی نیست. چند آهنگ گوش بده و برگرد."),
                        style = typo().bodyMedium,
                        color = muted,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            item("footer") {
                Text(
                    buildString {
                        append(
                            FixText.t(
                                "Stats are read from this device only. Sources: YouTube Music related/radio",
                                "آمار فقط از همین دستگاه خوانده می‌شود. منبع‌ها: پیشنهادهای یوتیوب موزیک",
                            ),
                        )
                        append(if (state.spotifySignedIn) FixText.t(", Spotify radio", "، رادیوی اسپاتیفای") else FixText.t(" (sign in to Spotify in Settings for Spotify picks)", " (برای پیشنهاد اسپاتیفای در تنظیمات وارد اسپاتیفای شو)"))
                        append(FixText.t(", Apple Music public chart.", "، جدول عمومی اپل موزیک."))
                        if (state.aiKeySet) {
                            append(FixText.t(" AI reading of your taste: Library › Your taste (uses your own AI key).", " برداشت هوش مصنوعی از سلیقه‌ات: کتابخانه › سلیقهٔ تو (با کلید خودت)."))
                        }
                    },
                    style = typo().bodySmall,
                    color = muted,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}

@Composable
private fun SectionBlock(
    section: ForYouSection,
    onPlay: (String) -> Unit,
    onQueue: (String) -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(section.title, style = typo().titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(8.dp))
            SourceBadge(section.source)
            if (section.loading) {
                Spacer(Modifier.width(8.dp))
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }
        }
        Text(section.reason, style = typo().bodySmall, color = muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        section.error?.takeIf { section.items.isEmpty() }?.let {
            Text(it, style = typo().bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        if (section.items.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(section.items, key = { it.videoId }) { c ->
                    Column(
                        Modifier
                            .width(132.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onPlay(c.videoId) },
                    ) {
                        Box {
                            AsyncImage(
                                model = c.thumbnail,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(132.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            )
                            Box(
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(6.dp)
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f))
                                    .clickable { onQueue(c.videoId) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(SimpIcons.QueueMusic, contentDescription = FixText.t("Play next", "پخش بعدی"), modifier = Modifier.size(18.dp))
                            }
                        }
                        Text(c.title, style = typo().labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp, start = 2.dp, end = 2.dp))
                        Text(c.artists.joinToString(", "), style = typo().bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 2.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceBadge(source: ForYouSource) {
    val (label, color) =
        when (source) {
            ForYouSource.YOUTUBE -> "YouTube Music" to androidx.compose.ui.graphics.Color(0xFFE53935)
            ForYouSource.SPOTIFY -> "Spotify" to androidx.compose.ui.graphics.Color(0xFF1DB954)
            ForYouSource.CHARTS -> "Apple Music" to androidx.compose.ui.graphics.Color(0xFFFA2D48)
        }
    Text(
        label,
        style = typo().labelSmall,
        color = color,
        modifier =
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(color.copy(alpha = 0.14f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
