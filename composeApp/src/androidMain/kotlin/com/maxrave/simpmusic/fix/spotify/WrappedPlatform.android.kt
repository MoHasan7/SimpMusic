/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 *
 * Spotify's Rive backgrounds, the story's own music and Roboto Flex for the stories' type.
 * Ported from Square by Lelonio (https://github.com/Lelonio/Square, GPL-3.0,
 * app/src/main/java/dev/lelonio/square/ui/home/WrappedStories.kt: WrappedBackground, RiveCache,
 * StoryAudio, wrappedFont). Rive is played with rive-android (app.rive:rive-android, MIT).
 * Roboto Flex is Google's open variable font (SIL Open Font License 1.1), fetched once from
 * github.com/google/fonts and kept in the app's own storage.
 */

package com.maxrave.simpmusic.fix.spotify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.viewinterop.AndroidView
import app.rive.runtime.kotlin.RiveAnimationView
import app.rive.runtime.kotlin.core.Alignment
import app.rive.runtime.kotlin.core.FileAsset
import app.rive.runtime.kotlin.core.FileAssetLoader
import app.rive.runtime.kotlin.core.Fit
import app.rive.runtime.kotlin.core.Rive
import com.maxrave.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform.getKoin
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

private const val TAG = SpotifyWrappedApi.TAG

/** The volume Spotify plays a story's music at. */
private const val STORY_VOLUME = 0.5f

private const val ROBOTO_FLEX_URL =
    "https://github.com/google/fonts/raw/main/ofl/robotoflex/" +
        "RobotoFlex%5BGRAD%2CXOPQ%2CXTRA%2CYOPQ%2CYTAS%2CYTDE%2CYTFI%2CYTLC%2CYTUC%2Copsz%2Cslnt%2Cwdth%2Cwght%5D.ttf"

internal class RiveBytes(
    val file: ByteArray,
    val images: Map<String, ByteArray>,
)

actual object WrappedPlatform {
    actual val riveAvailable: Boolean = true

    private val kept = ConcurrentHashMap<String, RiveBytes>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val lock = Mutex()
    private val fontLock = Mutex()

    @Volatile
    private var fontFile: File? = null
    private val fonts = ConcurrentHashMap<Pair<Int, Int>, FontFamily>()

    internal suspend fun get(animation: SpotifyWrappedApi.Animation): RiveBytes? {
        kept[animation.url]?.let { return it }
        if (animation.url in failed) return null
        return lock.withLock {
            kept[animation.url] ?: withContext(Dispatchers.IO) {
                runCatching {
                    val file = download(animation.url)
                    val images = animation.images.mapValues { (_, url) -> download(url) }
                    RiveBytes(file, images)
                }.onFailure {
                    failed += animation.url
                    Logger.w(TAG, "Rive background not fetched (${animation.url.substringAfterLast('/')}): ${it.message}")
                }.getOrNull()
            }?.also { kept[animation.url] = it }
        }
    }

    actual suspend fun prefetch(animation: SpotifyWrappedApi.Animation): Boolean = get(animation) != null

    actual suspend fun loadStoryFont(): Boolean {
        if (fontFile != null) return true
        return fontLock.withLock {
            if (fontFile != null) return@withLock true
            withContext(Dispatchers.IO) {
                runCatching {
                    val context = getKoin().get<Context>()
                    val target = File(context.filesDir, "fix/RobotoFlex.ttf")
                    if (!target.exists() || target.length() < 100_000) {
                        target.parentFile?.mkdirs()
                        val bytes = download(ROBOTO_FLEX_URL)
                        val temp = File(target.parentFile, "RobotoFlex.ttf.part")
                        temp.writeBytes(bytes)
                        temp.renameTo(target)
                        Logger.i(TAG, "Roboto Flex fetched (${bytes.size} bytes)")
                    }
                    fontFile = target
                    true
                }.onFailure { Logger.w(TAG, "Roboto Flex not fetched, using the default font: ${it.message}") }
                    .getOrDefault(false)
            }
        }
    }

    @OptIn(ExperimentalTextApi::class)
    actual fun storyFont(
        weight: Int,
        width: Int,
    ): FontFamily? {
        val file = fontFile ?: return null
        val w = weight.coerceIn(100, 1000)
        val wd = width.coerceIn(25, 151)
        return fonts.getOrPut(w to wd) {
            FontFamily(
                Font(
                    file,
                    weight = FontWeight(w),
                    variationSettings =
                        FontVariation.Settings(
                            FontVariation.weight(w),
                            FontVariation.width(wd.toFloat()),
                        ),
                ),
            )
        }
    }

    private fun download(url: String): ByteArray {
        var address = url
        repeat(5) {
            val connection = URL(address).openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            val code = connection.responseCode
            if (code in 300..399) {
                address = connection.getHeaderField("Location") ?: error("redirect without Location")
                connection.disconnect()
                return@repeat
            }
            if (code != 200) error("HTTP $code")
            return connection.inputStream.use { it.readBytes() }
        }
        error("too many redirects")
    }
}

@Composable
actual fun WrappedRiveBackground(
    animation: SpotifyWrappedApi.Animation,
    modifier: Modifier,
    onFailed: () -> Unit,
) {
    val context = LocalContext.current
    var loaded by remember(animation) { mutableStateOf<RiveBytes?>(null) }
    LaunchedEffect(animation) {
        val bytes = WrappedPlatform.get(animation)
        if (bytes == null) onFailed() else loaded = bytes
    }
    val shown = remember(animation) { Animatable(0f) }
    LaunchedEffect(loaded) { if (loaded != null) shown.animateTo(1f, tween(500)) }
    val bytes = loaded ?: return
    AndroidView(
        factory = {
            runCatching { Rive.init(context.applicationContext) }
            RiveAnimationView(it, null)
        },
        update = { view ->
            if (view.tag === bytes) return@AndroidView
            view.tag = bytes
            runCatching {
                val loader =
                    object : FileAssetLoader() {
                        override fun loadContents(
                            asset: FileAsset,
                            inBandBytes: ByteArray,
                        ): Boolean {
                            val image = bytes.images[asset.name] ?: return false
                            return asset.decode(image)
                        }
                    }
                val file =
                    app.rive.runtime.kotlin.core.File(
                        bytes.file,
                        Rive.defaultRendererType,
                        loader,
                    )
                view.setRiveFile(file, fit = Fit.COVER, alignment = Alignment.CENTER, autoplay = true)
            }.onFailure {
                Logger.w(TAG, "Rive background not played (${animation.url.substringAfterLast('/')}): ${it.message}")
                onFailed()
            }
        },
        modifier = modifier.graphicsLayer { alpha = shown.value },
    )
}

@Composable
actual fun WrappedStoryAudio(
    url: String?,
    muted: Boolean,
) {
    val context = LocalContext.current
    val player = remember { arrayOfNulls<MediaPlayer>(1) }
    val mutedNow = remember { booleanArrayOf(muted) }
    val audio = remember { context.getSystemService(AudioManager::class.java) }
    val attributes =
        remember {
            AudioAttributes
                .Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        }
    val focus =
        remember {
            AudioFocusRequest
                // GAIN, not GAIN_TRANSIENT: a transient request made the player arm a resume, which
                // started the music by itself when the stories closed (or the app was closed).
                .Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()
        }
    DisposableEffect(Unit) {
        audio?.requestAudioFocus(focus)
        onDispose {
            runCatching { player[0]?.release() }
            player[0] = null
            audio?.abandonAudioFocusRequest(focus)
        }
    }
    LaunchedEffect(muted) {
        mutedNow[0] = muted
        val v = if (muted) 0f else STORY_VOLUME
        runCatching { player[0]?.setVolume(v, v) }
    }
    LaunchedEffect(url) {
        val old = player[0]
        if (old != null) {
            // Out over a third of a second, rather than cut.
            runCatching {
                for (step in 9 downTo 0) {
                    val v = if (mutedNow[0]) 0f else STORY_VOLUME * step / 10f
                    old.setVolume(v, v)
                    delay(35)
                }
            }
            runCatching { old.release() }
            player[0] = null
        }
        if (url == null) return@LaunchedEffect
        val next = MediaPlayer()
        player[0] = next
        runCatching {
            next.setAudioAttributes(attributes)
            next.setDataSource(url)
            next.isLooping = true
            next.setVolume(0f, 0f)
            next.setOnPreparedListener { p ->
                if (player[0] !== p) return@setOnPreparedListener
                p.start()
            }
            next.setOnErrorListener { _, what, extra ->
                Logger.w(TAG, "story audio error $what/$extra")
                true
            }
            next.prepareAsync()
        }.onFailure { Logger.w(TAG, "story audio not played: ${it.message}") }
        // In over half a second.
        for (step in 1..10) {
            delay(50)
            if (player[0] !== next) return@LaunchedEffect
            val v = if (mutedNow[0]) 0f else STORY_VOLUME * step / 10f
            runCatching { next.setVolume(v, v) }
        }
    }
}
