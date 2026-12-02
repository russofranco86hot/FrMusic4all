/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.screens.radio

import kotlinx.coroutines.flow.MutableStateFlow

/** Lets the app's top bar open the radio world map shown by [RadioScreen]. */
object RadioMapRequest {
    val show = MutableStateFlow(false)
}
