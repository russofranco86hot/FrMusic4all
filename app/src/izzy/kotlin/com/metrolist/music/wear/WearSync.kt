/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.wear

import android.content.Context

/** No Google Play services in this flavor: watch sync is a no-op. */
object WearSync {
    @Suppress("UNUSED_PARAMETER")
    fun push(context: Context, favoritesJson: String, updatedAt: Long) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun pull(context: Context) = Unit
}
