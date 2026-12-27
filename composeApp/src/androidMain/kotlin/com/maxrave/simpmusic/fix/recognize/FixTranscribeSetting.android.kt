/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix.recognize

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.ui.component.SettingItem
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
actual fun FixTranscribeSetting() {
    val context = LocalContext.current
    val dataStore = koinInject<DataStoreManager>()
    val scope = rememberCoroutineScope()
    val on by remember(dataStore) { dataStore.getString(RECOGNIZE_TRANSCRIBE_KEY).map { it == "TRUE" } }.collectAsStateWithLifecycle(false)
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose { }
    }
    val micGranted =
        remember(resumes, on) { ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Logger.i(RECOGNIZE_TAG, "transcribed lyrics: microphone permission ${if (granted) "granted" else "denied"}")
            scope.launch { dataStore.putString(RECOGNIZE_TRANSCRIBE_KEY, if (granted) "TRUE" else "FALSE") }
        }
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    SettingItem(
        title = FixText.t("Transcribed lyrics for lives", "متن رونویسی‌شده برای پخش زنده"),
        subtitle =
            when {
                !supported ->
                    FixText.t(
                        "Needs Android 13 or newer (Android can only listen to the app's own audio from 13 on)",
                        "به اندروید ۱۳ یا جدیدتر نیاز دارد",
                    )
                on && !micGranted ->
                    FixText.t(
                        "Needs the microphone permission (Android asks it for any speech recognition; only the app's own audio is used). Tap the switch to allow",
                        "به مجوز میکروفون نیاز دارد (اندروید برای هر تشخیص گفتاری آن را می‌خواهد؛ فقط صدای خود برنامه استفاده می‌شود)",
                    )
                else ->
                    FixText.t(
                        "When no lyrics are found for a song identified in a live stream, Android's speech recognition writes down what it hears (on-device when possible), marked \"Transcribed\". Sung words are hard for it, so expect mistakes",
                        "وقتی برای آهنگی که در پخش زنده شناسایی شده متنی پیدا نشود، تشخیص گفتار اندروید آنچه را می‌شنود می‌نویسد (در صورت امکان روی خود گوشی) با برچسب «رونویسی‌شده». تشخیص آواز برایش سخت است، پس اشتباه دارد",
                    )
            },
        isEnable = supported,
        switch = (
            (on && micGranted) to { want: Boolean ->
                if (want && !micGranted) {
                    launcher.launch(Manifest.permission.RECORD_AUDIO)
                } else {
                    scope.launch {
                        dataStore.putString(RECOGNIZE_TRANSCRIBE_KEY, if (want) "TRUE" else "FALSE")
                        Logger.i(RECOGNIZE_TAG, "transcribed lyrics turned ${if (want) "on" else "off"}")
                    }
                }
                Unit
            }
        ),
    )
}
