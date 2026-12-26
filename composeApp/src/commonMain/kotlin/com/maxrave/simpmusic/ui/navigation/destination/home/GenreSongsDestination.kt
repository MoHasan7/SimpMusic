/*
 * SimpMusic Fix - a personal build of SimpMusic (GPL-3.0).
 */

package com.maxrave.simpmusic.ui.navigation.destination.home

import kotlinx.serialization.Serializable

/** SimpMusic Fix: the user's songs filtered by a genre hashtag; null [genreId] shows every tag. */
@Serializable
data class GenreSongsDestination(
    val genreId: String? = null,
)
