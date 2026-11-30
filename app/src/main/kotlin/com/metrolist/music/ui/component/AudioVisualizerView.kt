/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.music.playback.audio.AudioVisualizerAndCaptureProcessor
import kotlinx.coroutines.launch

@Composable
fun AudioVisualizerView(
    modifier: Modifier = Modifier
        .fillMaxWidth()
        .height(36.dp),
    barColor: Color = MaterialTheme.colorScheme.primary,
    barSpacing: Dp = 3.dp,
    isPlaying: Boolean = true,
) {
    DisposableEffect(Unit) {
        AudioVisualizerAndCaptureProcessor.isVisualizerActive = true
        onDispose {
            AudioVisualizerAndCaptureProcessor.isVisualizerActive = false
        }
    }

    val magnitudes by AudioVisualizerAndCaptureProcessor.magnitudes.collectAsState()
    val animatedBars = remember(magnitudes.size) {
        List(magnitudes.size) { Animatable(0f) }
    }

    LaunchedEffect(magnitudes, isPlaying) {
        if (!isPlaying) {
            animatedBars.forEach { it.snapTo(0f) }
            return@LaunchedEffect
        }
        magnitudes.forEachIndexed { index, value ->
            if (index < animatedBars.size) {
                launch {
                    animatedBars[index].animateTo(
                        targetValue = value.coerceIn(0.05f, 1f),
                        animationSpec = tween(durationMillis = 60, easing = FastOutSlowInEasing)
                    )
                }
            }
        }
    }

    Canvas(modifier = modifier) {
        val totalBars = animatedBars.size
        val maxHeight = size.height
        if (totalBars == 0 || maxHeight <= 0f || size.width <= 0f) return@Canvas

        val spacingPx = barSpacing.toPx()
        val totalSpacing = spacingPx * (totalBars - 1)
        val availableWidth = size.width - totalSpacing
        val barWidth = (availableWidth / totalBars).coerceAtLeast(1f)
        val minBarHeight = minOf(2.dp.toPx(), maxHeight)

        for (i in 0 until totalBars) {
            val barHeight = (animatedBars[i].value * maxHeight).coerceIn(minBarHeight, maxHeight)
            val left = i * (barWidth + spacingPx)
            val top = (maxHeight - barHeight) / 2f // Center vertically

            drawRoundRect(
                color = barColor,
                topLeft = Offset(left, top),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}
