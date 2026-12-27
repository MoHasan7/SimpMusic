/*
 * SimpMusic - https://github.com/maxrave-dev/SimpMusic
 * Copyright (C) 2023-present maxrave-dev and contributors
 *
 * Licensed under the GNU General Public License v3.0 with additional terms
 * under section 7 (see the LICENSE file). In short:
 * - Do not use this code in closed-source or non-GPL software. Any software
 *   that includes it and is distributed must be released, with its full
 *   source code, under the GPL v3.
 * - Keep this notice intact and show "Based on SimpMusic by maxrave-dev"
 *   in the app's About or Credits screen.
 * - Give modified versions a different name, application ID and icon, and do
 *   not use the SimpMusic name or logo.
 * - Do not use this code to train, fine-tune or evaluate AI models.
 *
 * Violations will be reported, including DMCA takedown notices to the
 * hosting service or app store.
 */

package com.maxrave.simpmusic.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.maxrave.domain.data.model.recognition.RecognizedSong
import com.maxrave.simpmusic.ui.icon.Close
import com.maxrave.simpmusic.ui.icon.SimpIcons
import com.maxrave.simpmusic.ui.screen.home.analytics.monthShortName
import com.maxrave.simpmusic.ui.theme.ArtworkShape
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import simpmusic.composeapp.generated.resources.Res
import simpmusic.composeapp.generated.resources.recognize_history_empty
import kotlin.time.Clock
import kotlin.time.Instant

/** The songs recognized before, newest first. A tap looks one up, the way "Find in SimpMusic" does. */
@Composable
fun RecognitionHistoryList(
    songs: List<RecognizedSong>,
    colors: SurfaceDarkColors,
    onFind: (String) -> Unit,
    onRemove: (RecognizedSong) -> Unit,
    modifier: Modifier = Modifier,
    // SimpMusic Fix: after Play on a row (the sheet closes).
    onPlayed: () -> Unit = {},
) {
    // SimpMusic Fix: songs identified on their own in lives are here too, tagged with the stream.
    val streamTags by com.maxrave.simpmusic.fix.recognize.RecognizedSave.tags.collectAsState()
    LaunchedEffect(Unit) { com.maxrave.simpmusic.fix.recognize.RecognizedSave.init() }
    if (songs.isEmpty()) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(Res.string.recognize_history_empty),
                style = typo().bodyMedium,
                color = colors.subtitle,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(28.dp),
            )
        }
        return
    }
    LazyColumn(modifier = modifier.fillMaxSize()) {
        items(songs, key = { it.title + "\n" + it.artist }) { song ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable { onFind("${song.title} ${song.artist}".trim()) }
                        .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    model = song.coverArt,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(40.dp).clip(ArtworkShape).background(colors.handle),
                )
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(text = song.title, style = typo().titleSmall, color = colors.content, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        text = listOf(song.artist, recognizedAtLabel(song.recognizedAt)).filter { it.isNotEmpty() }.joinToString(" • "),
                        style = typo().bodySmall,
                        color = colors.subtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val stream = streamTags[com.maxrave.simpmusic.fix.recognize.RecognizedSave.tagKey(song.title, song.artist)]
                    if (!stream.isNullOrBlank()) {
                        Text(
                            text = "● " + com.maxrave.simpmusic.fix.recognize.FixText.fromStream(stream),
                            style = typo().bodySmall,
                            color = androidx.compose.ui.graphics.Color(0xFFE5484D).copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                com.maxrave.simpmusic.fix.recognize.RecognizedSaveButtons(
                    query = com.maxrave.simpmusic.fix.recognize.RecognizedQuery(song.title, song.artist, song.coverArt),
                    tint = colors.subtitle,
                    showPlay = true,
                    iconSize = 19.dp,
                    buttonSize = 34.dp,
                    onSearch = onFind,
                    onPlayed = onPlayed,
                )
                IconButton(onClick = { onRemove(song) }) {
                    Icon(imageVector = SimpIcons.Close, contentDescription = null, tint = colors.subtitle, modifier = Modifier.size(20.dp))
                }
            }
        }
        item(key = "end") { EndOfModalBottomSheet() }
    }
}

/** The time for a song recognized today, the date for an older one. */
@Composable
private fun recognizedAtLabel(epochMillis: Long): String {
    val zone = remember { TimeZone.currentSystemDefault() }
    val at = Instant.fromEpochMilliseconds(epochMillis).toLocalDateTime(zone)
    val today = Clock.System.now().toLocalDateTime(zone).date
    return if (at.date == today) {
        "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"
    } else {
        "${monthShortName(at.month)} ${at.day}"
    }
}
