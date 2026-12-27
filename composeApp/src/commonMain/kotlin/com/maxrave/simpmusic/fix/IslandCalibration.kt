/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Settings › Dynamic Island › Calibrate: while this is open the island shows over the app with a
 * red ring where it thinks the camera hole is; the sliders move and size it until the ring sits on
 * the lens. (Calibration ring + offset sliders: idea from DevSaif16/Notchify.)
 */

package com.maxrave.simpmusic.fix

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_CORNER_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_SIZE_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_X_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_CAL_Y_KEY
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_CAMERA
import com.maxrave.simpmusic.fix.island.ISLAND_POSITION_KEY
import com.maxrave.simpmusic.fix.island.IslandSupport
import com.maxrave.simpmusic.ui.theme.typo
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun IslandCalibrationDialog(
    dataStore: DataStoreManager,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var x by remember { mutableFloatStateOf(0f) }
    var y by remember { mutableFloatStateOf(0f) }
    var size by remember { mutableFloatStateOf(0f) }
    var corner by remember { mutableFloatStateOf(100f) }
    val hole = remember { IslandSupport.describeHole() }

    LaunchedEffect(Unit) {
        x = (dataStore.getString(ISLAND_CAL_X_KEY).first()?.toIntOrNull() ?: 0) / 10f
        y = (dataStore.getString(ISLAND_CAL_Y_KEY).first()?.toIntOrNull() ?: 0) / 10f
        size = (dataStore.getString(ISLAND_CAL_SIZE_KEY).first()?.toIntOrNull() ?: 0) / 10f
        corner = dataStore.getString(ISLAND_CAL_CORNER_KEY).first()?.toFloatOrNull() ?: 100f
    }
    DisposableEffect(Unit) {
        IslandSupport.setCalibrating(true)
        onDispose { IslandSupport.setCalibrating(false) }
    }

    fun save() {
        scope.launch {
            dataStore.putString(ISLAND_CAL_X_KEY, (x * 10).roundToInt().toString())
            dataStore.putString(ISLAND_CAL_Y_KEY, (y * 10).roundToInt().toString())
            dataStore.putString(ISLAND_CAL_SIZE_KEY, (size * 10).roundToInt().toString())
            dataStore.putString(ISLAND_CAL_CORNER_KEY, corner.roundToInt().toString())
            Logger.i("Fix/Island", "calibration saved: x=$x dp, y=$y dp, size=$size dp, corner=${corner.roundToInt()}%")
        }
    }

    @Composable
    fun row(
        label: String,
        value: Float,
        range: ClosedFloatingPointRange<Float>,
        unit: String,
        onChange: (Float) -> Unit,
    ) {
        Text("$label: ${((value * 10).roundToInt() / 10f)} $unit", style = typo().bodySmall)
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            onValueChangeFinished = { save() },
            modifier = Modifier.fillMaxWidth(),
        )
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Calibrate the island", style = typo().labelSmall) },
        text = {
            Column {
                Text(
                    "Move the sliders until the red ring sits exactly on your camera lens. The island uses Android's own report first; this only fine-tunes it.",
                    style = typo().bodySmall,
                )
                if (hole.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(hole, style = typo().bodySmall)
                }
                Spacer(Modifier.height(10.dp))
                row("Left / right", x, -12f..12f, "dp") { x = it }
                row("Up / down", y, -12f..12f, "dp") { y = it }
                row("Hole size", size, -10f..10f, "dp") { size = it }
                row("Corner", corner, 20f..100f, "% round") { corner = it }
                Row(Modifier.padding(top = 4.dp)) {
                    TextButton(onClick = {
                        // OnePlus 8: the hole OxygenOS reports is used as is, around the camera, fully round.
                        x = 0f
                        y = 0f
                        size = 0f
                        corner = 100f
                        save()
                        scope.launch { dataStore.putString(ISLAND_POSITION_KEY, ISLAND_POSITION_CAMERA) }
                        Logger.i("Fix/Island", "OnePlus 8 preset applied")
                    }) { Text("OnePlus 8 preset", style = typo().bodySmall) }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = {
                        x = 0f
                        y = 0f
                        size = 0f
                        corner = 100f
                        save()
                    }) { Text("Reset", style = typo().bodySmall) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                save()
                onClose()
            }) { Text("Done", style = typo().bodySmall) }
        },
    )
}
