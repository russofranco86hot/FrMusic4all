/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrolist.music.LocalNavController
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.radio.RadioRecording
import com.metrolist.music.radio.RadioRecordingManager

@Composable
fun WatchLibraryScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val playerConnection = LocalPlayerConnection.current

    val recordingManager = remember { RadioRecordingManager.getInstance(context) }
    val recordings by recordingManager.recordings.collectAsState()

    var recordingToDelete by remember { mutableStateOf<RadioRecording?>(null) }

    if (recordingToDelete != null) {
        val rec = recordingToDelete!!
        AlertDialog(
            onDismissRequest = { recordingToDelete = null },
            title = { Text(stringResource(R.string.radio_delete_recording_confirm), fontSize = 12.sp) },
            text = { Text(rec.title, fontSize = 11.sp) },
            confirmButton = {
                TextButton(onClick = {
                    recordingManager.deleteRecording(rec)
                    recordingToDelete = null
                }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { recordingToDelete = null }) {
                    Text(stringResource(android.R.string.cancel), fontSize = 11.sp)
                }
            }
        )
    }

    val libraryNavItems = listOf(
        Triple("Descargas (Offline)", R.drawable.offline, "auto_playlist/downloaded"),
        Triple("Favoritos", R.drawable.favorite, "auto_playlist/liked"),
        Triple("Historial", R.drawable.history, "history"),
    )

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentPadding = PaddingValues(top = 28.dp, bottom = 48.dp, start = 10.dp, end = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item(key = "lib_title") {
            Text(
                text = "Mi Biblioteca",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }

        // Quick navigation items
        items(libraryNavItems.size) { index ->
            val (title, iconRes, route) = libraryNavItems[index]
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFF161616),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        runCatching { navController.navigate(route) }
                    },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = if (index == 0) Color(0xFF4CAF50) else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = title,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
            }
        }

        // Radio Recordings Section Header
        item(key = "recordings_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.mic),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Grabaciones de radio" + if (recordings.isNotEmpty()) " (${recordings.size})" else "",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }

        if (recordings.isEmpty()) {
            item(key = "no_recordings") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF141414),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Sin grabaciones aún.\nPuedes grabar radio en vivo desde la pestaña Radio.",
                        fontSize = 10.sp,
                        color = Color.Gray,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        } else {
            items(recordings, key = { it.id }) { rec ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF1A1A1A),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (playerConnection != null) {
                                recordingManager.playRecording(rec, playerConnection)
                                Toast.makeText(context, "Reproduciendo ${rec.title}", Toast.LENGTH_SHORT).show()
                            }
                        },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.play),
                                contentDescription = "Reproducir",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = rec.title,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val m = rec.durationSeconds / 60
                            val s = rec.durationSeconds % 60
                            Text(
                                text = "${rec.stationName} • %02d:%02d".format(m, s),
                                fontSize = 9.sp,
                                color = Color.Gray,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(
                            onClick = { recordingToDelete = rec },
                            modifier = Modifier.size(24.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.delete),
                                contentDescription = "Eliminar",
                                tint = Color.Red.copy(alpha = 0.8f),
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
