/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.component

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.metrolist.music.LocalDatabase
import com.metrolist.music.LocalNavController
import com.metrolist.music.R
import com.metrolist.music.db.entities.RecognitionHistory
import com.metrolist.music.playback.audio.AudioVisualizerAndCaptureProcessor
import com.metrolist.music.recognition.MusicRecognitionService
import com.metrolist.music.utils.SearchRoutes
import com.metrolist.shazamkit.models.RecognitionResult
import com.metrolist.shazamkit.models.RecognitionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

@Composable
fun RadioRecognitionDialog(
    isOpen: Boolean,
    onDismiss: () -> Unit,
) {
    if (!isOpen) return

    val context = LocalContext.current
    val database = LocalDatabase.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val status by MusicRecognitionService.recognitionStatus.collectAsState()
    var isCapturingInternal by remember { mutableStateOf(false) }

    fun startIdentification() {
        scope.launch {
            isCapturingInternal = true
            AudioVisualizerAndCaptureProcessor.startCapture(durationMs = 9000L)
            delay(9200L)
            val captureResult = AudioVisualizerAndCaptureProcessor.stopAndGetCapture()
            isCapturingInternal = false

            val finalStatus = if (captureResult != null && captureResult.first.isNotEmpty()) {
                MusicRecognitionService.recognizeFromDirectAudio(
                    audioData = captureResult.first,
                    sampleRate = captureResult.second
                )
            } else {
                MusicRecognitionService.recognize(context)
            }

            if (finalStatus is RecognitionStatus.Success) {
                val res = finalStatus.result
                withContext(Dispatchers.IO) {
                    database.query {
                        insert(
                            RecognitionHistory(
                                trackId = res.trackId,
                                title = res.title,
                                artist = res.artist,
                                album = res.album,
                                coverArtUrl = res.coverArtUrl,
                                coverArtHqUrl = res.coverArtHqUrl,
                                genre = res.genre,
                                releaseDate = res.releaseDate,
                                label = res.label,
                                shazamUrl = res.shazamUrl,
                                appleMusicUrl = res.appleMusicUrl,
                                spotifyUrl = res.spotifyUrl,
                                isrc = res.isrc,
                                youtubeVideoId = res.youtubeVideoId,
                                recognizedAt = LocalDateTime.now(),
                            )
                        )
                    }
                }
            }
        }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        startIdentification()
    }

    AlertDialog(
        onDismissRequest = {
            AudioVisualizerAndCaptureProcessor.stopAndGetCapture()
            MusicRecognitionService.reset()
            onDismiss()
        },
        title = {
            Text(stringResource(R.string.radio_identify_song))
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (isCapturingInternal || status is RecognitionStatus.Listening || status is RecognitionStatus.Processing) {
                    CircularProgressIndicator(modifier = Modifier.size(48.dp))
                    Text(
                        text = if (isCapturingInternal || status is RecognitionStatus.Listening) {
                            stringResource(R.string.listening)
                        } else {
                            stringResource(R.string.processing)
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                } else if (status is RecognitionStatus.Success) {
                    val result = (status as RecognitionStatus.Success).result
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AsyncImage(
                            model = result.coverArtUrl ?: result.coverArtHqUrl,
                            contentDescription = null,
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = result.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = result.artist,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (!result.album.isNullOrBlank()) {
                                Text(
                                    text = result.album.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val query = "${result.title} ${result.artist}"
                                onDismiss()
                                navController.navigate(SearchRoutes.resultRoute(query))
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.search),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.search_on_youtube_music))
                        }

                        OutlinedButton(
                            onClick = {
                                val spotifyUrl = result.spotifyUrl ?: "https://open.spotify.com/search/${Uri.encode("${result.title} ${result.artist}")}"
                                runCatching {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(spotifyUrl)).apply {
                                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                    }
                                    context.startActivity(intent)
                                }.onFailure {
                                    Toast.makeText(context, "Could not open Spotify", Toast.LENGTH_SHORT).show()
                                }
                                onDismiss()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.search_on_spotify))
                        }
                    }
                } else if (status is RecognitionStatus.NoMatch || status is RecognitionStatus.Error) {
                    val msg = if (status is RecognitionStatus.NoMatch) {
                        (status as RecognitionStatus.NoMatch).message
                    } else {
                        (status as RecognitionStatus.Error).message
                    }
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Button(
                        onClick = { startIdentification() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.retry))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    AudioVisualizerAndCaptureProcessor.stopAndGetCapture()
                    MusicRecognitionService.reset()
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.close))
            }
        }
    )
}
