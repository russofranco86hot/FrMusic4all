/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.tv

import kotlinx.serialization.Serializable

@Serializable
data class TvChannel(
    val id: String,
    val name: String,
    val category: TvCategory,
    val description: String,
    val youtubeHandle: String? = null,
    val channelId: String? = null,
    val directStreamUrl: String? = null,
    val fallbackVideoId: String? = null,
    val logoUrl: String = "",
    val isFavorite: Boolean = false,
    val isCustom: Boolean = false,
) {
    /** Logo if known, otherwise the thumbnail of the fallback live video. */
    val artworkUrl: String
        get() = logoUrl.ifBlank {
            fallbackVideoId?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }.orEmpty()
        }
}

@Serializable
enum class TvCategory(val displayName: String) {
    STREAMING("Streaming"),
    NEWS("Noticias & Aire"),
    MUSIC("Música"),
    ALL("Todos"),
}
