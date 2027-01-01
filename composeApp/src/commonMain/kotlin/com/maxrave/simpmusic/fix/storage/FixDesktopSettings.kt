/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Settings › SimpMusic Fix rows that only the Windows app shows: data folder, player bar position,
 * desktop island.
 */

package com.maxrave.simpmusic.fix.storage

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.logger.Logger
import com.maxrave.simpmusic.fix.pill.DesktopPillSpot
import com.maxrave.simpmusic.fix.recognize.FixText
import com.maxrave.simpmusic.ui.component.SettingItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
fun FixDesktopSettings(
    dataStore: DataStoreManager,
    scope: CoroutineScope,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    val info = remember(refresh) { runCatching { FixDesktopHooks.dataFolderInfo?.invoke() }.getOrNull() }
    if (info != null) {
        SettingItem(
            title = FixText.t("Storage › Data folder", "فضای ذخیره › پوشهٔ داده‌ها"),
            subtitle =
                (message?.let { "$it\n" } ?: "") +
                    FixText.t(
                        "Settings, library, sign-ins, caches, logs, downloads and temp files: $info. Tap to pick another folder (moved at the next start: copied, checked, then removed from the old place)",
                        "تنظیمات، کتابخانه، ورودها، کش، گزارش‌ها، دانلودها و فایل‌های موقت: $info. برای انتخاب پوشهٔ دیگر بزن (در اجرای بعدی منتقل می‌شود: کپی، بررسی، بعد پاک از جای قبلی)",
                    ),
            onClick = {
                message = runCatching { FixDesktopHooks.chooseDataFolder?.invoke() }.getOrElse { it.message }
                refresh++
            },
        )
        SettingItem(
            title = FixText.t("Storage › Use the default data folder", "فضای ذخیره › پوشهٔ پیش‌فرض"),
            subtitle = FixText.t("Next to the app (<app folder>\\data) when the app isn't on C:, else your user profile", "کنار برنامه (<پوشهٔ برنامه>\\data) اگر برنامه روی C: نباشد، وگرنه پوشهٔ کاربر"),
            onClick = {
                message = runCatching { FixDesktopHooks.defaultDataFolder?.invoke() }.getOrElse { it.message }
                refresh++
            },
        )
        if (message != null) {
            SettingItem(
                title = FixText.t("Restart now to move the data", "الان راه‌اندازی مجدد کن تا داده‌ها منتقل شوند"),
                subtitle = FixText.t("SimpMusic Fix closes and opens again in a few seconds", "برنامه بسته می‌شود و چند ثانیه بعد دوباره باز می‌شود"),
                onClick = { FixDesktopHooks.restart?.invoke() },
            )
        }
    }
    SettingItem(
        title = FixText.t("Player bar › Reset position", "نوار پخش › بازنشانی جا"),
        subtitle = FixText.t("Put the floating player back in the centre. Drag it to move it (snaps to centre, left or right); right-click it for the same choices", "پخش‌کنندهٔ شناور را به وسط برگردان. برای جابه‌جایی بکشش (به وسط، چپ یا راست می‌چسبد)؛ با کلیک راست همین گزینه‌ها را داری"),
        onClick = { scope.launch { DesktopPillSpot.reset(dataStore) } },
    )
    val islandOn by remember(dataStore) { dataStore.getString("fix_desktop_island").map { it != "FALSE" } }.collectAsStateWithLifecycle(true)
    val islandLyrics by remember(dataStore) { dataStore.getString("fix_desktop_island_lyrics").map { it != "FALSE" } }.collectAsStateWithLifecycle(true)
    SettingItem(
        title = FixText.t("Desktop island", "جزیرهٔ دسکتاپ"),
        subtitle = FixText.t("A small black pill at the top of the screen, above other apps: cover, song or the live lyric line, play/pause. Hover for controls, drag to move it. Hidden while a full-screen app or game is in front", "قرص سیاه کوچک بالای صفحه، روی برنامه‌های دیگر: کاور، آهنگ یا خط زندهٔ متن، پخش/توقف. برای کنترل‌ها ماوس را رویش ببر، برای جابه‌جایی بکش. وقتی برنامه یا بازی تمام‌صفحه جلوست پنهان می‌شود"),
        switch = (
            islandOn to { on: Boolean ->
                scope.launch {
                    dataStore.putString("fix_desktop_island", if (on) "TRUE" else "FALSE")
                    Logger.i("Fix/DesktopIsland", "turned ${if (on) "on" else "off"}")
                }
                Unit
            }
        ),
    )
    if (islandOn) {
        SettingItem(
            title = FixText.t("Desktop island › Live lyrics", "جزیرهٔ دسکتاپ › متن زنده"),
            subtitle = FixText.t("Show the current synced line in the pill", "خط هم‌زمان فعلی را در قرص نشان بده"),
            switch = (
                islandLyrics to { on: Boolean ->
                    scope.launch { dataStore.putString("fix_desktop_island_lyrics", if (on) "TRUE" else "FALSE") }
                    Unit
                }
            ),
        )
        SettingItem(
            title = FixText.t("Desktop island › Reset position", "جزیرهٔ دسکتاپ › بازنشانی جا"),
            subtitle = FixText.t("Back to the top centre of the main screen", "برگشت به بالای وسط صفحهٔ اصلی"),
            onClick = { FixDesktopHooks.resetIsland?.invoke() },
        )
    }
}
