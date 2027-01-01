/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * "Disk full" banner: a save that failed for lack of space is kept in memory and retried (core patch 14,
 * DiskFullSafeDataStore), and any other "disk full" error is caught before it can crash the app
 * (desktop CrashDialog). This shows the user what happened and which folder's drive to free.
 */

package com.maxrave.simpmusic.fix

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import com.maxrave.domain.utils.FixDiskHook
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.flow.MutableStateFlow

data class DiskFull(
    val where: String,
    val message: String,
    val at: Long,
)

object FixDiskState {
    val state = MutableStateFlow<DiskFull?>(null)

    /** The folder whose drive is full (set by the platform at start; the data folder on desktop). */
    @kotlin.concurrent.Volatile
    var folder: String = ""

    fun report(
        where: String,
        error: Throwable,
    ) {
        Logger.e("Fix/Disk", "disk full ($where): ${error::class.simpleName}: ${error.message}")
        state.value = DiskFull(where, error.message.orEmpty(), kotlin.time.Clock.System.now().toEpochMilliseconds())
    }

    fun recovered(where: String) {
        Logger.i("Fix/Disk", "saved again ($where)")
        if (state.value?.where == where) state.value = null
    }

    /** Wires the data layer's hook to this state. */
    fun install() {
        FixDiskHook.onDiskFull = { where, e -> report(where, e) }
        FixDiskHook.onRecovered = { where -> recovered(where) }
    }
}

@Composable
fun FixDiskBanner() {
    val full by FixDiskState.state.collectAsState()
    val f = full ?: return
    Popup(alignment = Alignment.TopCenter, offset = IntOffset(0, 24)) {
        Column(
            Modifier
                .widthIn(max = 560.dp)
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFFB3261E))
                .clickable { FixDiskState.state.value = null }
                .padding(14.dp),
        ) {
            Row {
                Text(FixText.t("Disk full", "دیسک پر است"), style = typo().titleSmall, color = Color.White)
            }
            val folder = FixDiskState.folder.ifBlank { "?" }
            Text(
                FixText.t(
                    "Couldn't save (${f.where}) because the drive is full. SimpMusic Fix keeps working, keeps the change in memory and saves it again every minute. Free some space on the drive of: $folder  (or pick another drive: Settings › SimpMusic Fix › Data folder). Tap to hide.",
                    "ذخیره (${f.where}) انجام نشد چون درایو پر است. برنامه کار می‌کند، تغییر را در حافظه نگه می‌دارد و هر دقیقه دوباره ذخیره می‌کند. کمی جا روی درایوِ این پوشه باز کن: $folder  (یا درایو دیگری انتخاب کن: تنظیمات › SimpMusic Fix › پوشهٔ داده‌ها). برای بستن بزن.",
                ),
                style = typo().bodySmall,
                color = Color.White,
            )
        }
    }
}
