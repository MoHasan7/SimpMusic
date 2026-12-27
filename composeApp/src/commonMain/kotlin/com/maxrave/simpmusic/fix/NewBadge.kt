/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.fix

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.maxrave.domain.manager.DataStoreManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform.getKoin

/** SimpMusic Fix: "NEW" marks on what this build added, until the user has opened each once. */
object FixNew {
    const val WRAPPED = "spotify_wrapped"
    const val GENRES = "genre_tags"
    const val ISLAND = "dynamic_island"
    const val RECOMMENDATIONS = "recommendations"
    const val RECOGNIZE = "recognize_lives"

    private fun key(id: String) = "fix_new_seen_$id"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Composable
    fun isNew(id: String): Boolean {
        val dataStore = remember { getKoin().get<DataStoreManager>() }
        val unseen by remember(id) { dataStore.getString(key(id)).map { it != DataStoreManager.TRUE } }
            .collectAsStateWithLifecycle(false)
        return unseen
    }

    fun markSeen(id: String) {
        scope.launch { getKoin().get<DataStoreManager>().putString(key(id), DataStoreManager.TRUE) }
    }
}

/** A small pill reading NEW, in the theme's primary colour. */
@Composable
fun NewBadge(modifier: Modifier = Modifier) {
    Text(
        text = "NEW",
        color = MaterialTheme.colorScheme.onPrimary,
        fontSize = 9.sp,
        lineHeight = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.6.sp,
        modifier =
            modifier
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.primary)
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** [NewBadge] while [id] is unseen; nothing after. */
@Composable
fun NewBadgeFor(
    id: String,
    modifier: Modifier = Modifier,
) {
    if (FixNew.isNew(id)) NewBadge(modifier)
}
