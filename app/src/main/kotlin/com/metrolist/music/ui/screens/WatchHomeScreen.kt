/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.ui.screens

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.ArtistItem
import com.metrolist.innertube.models.EpisodeItem
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.PodcastItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.YTItem
import com.metrolist.music.LocalDatabase
import com.metrolist.music.LocalNavController
import com.metrolist.music.LocalPlayerConnection
import com.metrolist.music.R
import com.metrolist.music.db.entities.Album
import com.metrolist.music.db.entities.Artist
import com.metrolist.music.db.entities.LocalItem
import com.metrolist.music.db.entities.Playlist
import com.metrolist.music.db.entities.Song
import com.metrolist.music.extensions.toMediaItem
import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.playback.queues.ListQueue
import com.metrolist.music.playback.queues.YouTubeAlbumRadio
import com.metrolist.music.playback.queues.YouTubeQueue
import com.metrolist.music.viewmodels.HomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

@Composable
fun WatchHomeScreen(
    onNavigateToPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = hiltViewModel(),
) {
    val navController = LocalNavController.current
    val database = LocalDatabase.current
    val playerConnection = LocalPlayerConnection.current

    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val quickPicks by viewModel.quickPicks.collectAsStateWithLifecycle()
    val recentlyPlayedVm by viewModel.recentlyPlayed.collectAsStateWithLifecycle()
    val keepListening by viewModel.keepListening.collectAsStateWithLifecycle()
    val communityPlaylists by viewModel.communityPlaylists.collectAsStateWithLifecycle()
    val forgottenFavorites by viewModel.forgottenFavorites.collectAsStateWithLifecycle()
    val similarRecommendations by viewModel.similarRecommendations.collectAsStateWithLifecycle()
    val homePage by viewModel.homePage.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.loadHomeData()
    }

    val topSongs by produceState<List<Song>>(initialValue = emptyList()) {
        withContext(Dispatchers.IO) {
            value = runCatching {
                val mostPlayed = database.mostPlayedSongs(
                    fromTimeStamp = LocalDateTime.of(1970, 1, 1, 0, 0),
                    limit = 8,
                ).first()
                if (mostPlayed.isNotEmpty()) mostPlayed
                else database.likedSongsByCreateDateAsc().first().take(8)
            }.getOrDefault(emptyList())
        }
    }

    val recentSongs by produceState<List<Song>>(initialValue = emptyList()) {
        withContext(Dispatchers.IO) {
            value = runCatching {
                database.events().first()
                    .distinctBy { it.song.id }
                    .take(8)
                    .map { it.song }
            }.getOrDefault(emptyList())
        }
    }

    fun onYTItemClick(item: YTItem) {
        when (item) {
            is SongItem -> {
                playerConnection?.playQueue(YouTubeQueue.radio(item.toMediaMetadata()))
            }
            is AlbumItem -> {
                playerConnection?.playQueue(YouTubeAlbumRadio(item.playlistId))
            }
            is PlaylistItem -> {
                val ep = item.playEndpoint
                if (ep != null) {
                    playerConnection?.playQueue(YouTubeQueue(ep))
                } else {
                    navController.navigate("online_playlist/${item.id}")
                }
            }
            is ArtistItem -> {
                val ep = item.radioEndpoint ?: item.shuffleEndpoint
                if (ep != null) {
                    playerConnection?.playQueue(YouTubeQueue(ep))
                } else {
                    navController.navigate("artist/${item.id}")
                }
            }
            is PodcastItem -> {
                item.playEndpoint?.let { playerConnection?.playQueue(YouTubeQueue(it)) }
            }
            is EpisodeItem -> {
                playerConnection?.playQueue(
                    ListQueue(
                        title = item.title,
                        items = listOf(item.toMediaMetadata().toMediaItem()),
                    )
                )
            }
        }
    }

    fun onLocalItemClick(item: LocalItem) {
        when (item) {
            is Song -> {
                playerConnection?.playQueue(YouTubeQueue.radio(item.toMediaMetadata()))
            }
            is Album -> {
                navController.navigate("album/${item.id}")
            }
            is Artist -> {
                navController.navigate("artist/${item.id}")
            }
            is Playlist -> {
                navController.navigate("local_playlist/${item.id}")
            }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentPadding = PaddingValues(top = 34.dp, bottom = 52.dp, start = 10.dp, end = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // App Title + Refresh button on watch
        item(key = "watch_header") {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 2.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.small_icon),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "FrMusic4all",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                Spacer(Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1A1A1A))
                        .clickable(enabled = !isLoading) { viewModel.refresh() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.5.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.refresh),
                            contentDescription = "Refresh",
                            tint = Color.LightGray,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }

        // Quick navigation shortcuts (Buscar & Offline)
        item(key = "watch_shortcuts") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WatchShortcutChip(
                    iconRes = R.drawable.search,
                    iconTint = MaterialTheme.colorScheme.primary,
                    label = "Buscar",
                    modifier = Modifier.weight(1f),
                    onClick = { navController.navigate(Screens.Search.route) },
                )
                WatchShortcutChip(
                    iconRes = R.drawable.offline,
                    iconTint = Color(0xFF4CAF50),
                    label = "Offline",
                    modifier = Modifier.weight(1f),
                    onClick = { navController.navigate("cache") },
                )
            }
        }

        // Quick media shortcuts (Radio & TV)
        item(key = "watch_media_shortcuts") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WatchShortcutChip(
                    iconRes = R.drawable.radio,
                    iconTint = Color(0xFFFF9800),
                    label = "Radio",
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigateToPage(2) },
                )
                WatchShortcutChip(
                    iconRes = R.drawable.ic_tv,
                    iconTint = Color(0xFF00BCD4),
                    label = "TV",
                    modifier = Modifier.weight(1f),
                    onClick = { onNavigateToPage(1) },
                )
            }
        }

        // Loading banner when home sections are still loading
        if (isLoading && homePage == null && keepListening.isNullOrEmpty() && quickPicks.isNullOrEmpty()) {
            item(key = "watch_home_loading") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Cargando inicio…",
                        fontSize = 10.sp,
                        color = Color.LightGray,
                    )
                }
            }
        }

        // 0. Recientes (Recently Played - shown near top like phone Home)
        val combinedRecent = (recentlyPlayedVm.orEmpty() + recentSongs).distinctBy { it.id }
        if (combinedRecent.isNotEmpty()) {
            item(key = "watch_recent_top_title") {
                WatchSectionTitle(stringResource(R.string.recently_played))
            }
            item(key = "watch_recent_top_row") {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    itemsIndexed(combinedRecent.take(12), key = { _, song -> "rec_top_${song.id}" }) { index, song ->
                        WatchCompactCard(
                            title = song.title,
                            thumbnailUrl = song.thumbnailUrl,
                            isCircular = false,
                            onClick = {
                                playerConnection?.playQueue(
                                    ListQueue(
                                        title = "Recientes",
                                        items = combinedRecent.map { it.toMediaItem() },
                                        startIndex = index,
                                    )
                                )
                            },
                        )
                    }
                }
            }
        }

        // 1. Sigue escuchando (Keep Listening)
        val keepListeningItems = keepListening?.distinctBy { it.id }.orEmpty()
        if (keepListeningItems.isNotEmpty()) {
            item(key = "watch_keep_listening_title") {
                WatchSectionTitle(stringResource(R.string.keep_listening))
            }
            item(key = "watch_keep_listening_row") {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(keepListeningItems.take(12), key = { "kl_${it.id}" }) { localItem ->
                        val isArtist = localItem is Artist
                        WatchCompactCard(
                            title = localItem.title,
                            thumbnailUrl = localItem.thumbnailUrl,
                            isCircular = isArtist,
                            onClick = { onLocalItemClick(localItem) },
                        )
                    }
                }
            }
        }

        // 2. Elección rápida (Quick Picks)
        val quickPickSongs = quickPicks?.distinctBy { it.id }.orEmpty()
        if (quickPickSongs.isNotEmpty()) {
            item(key = "watch_quick_picks_title") {
                WatchSectionTitle(stringResource(R.string.quick_picks))
            }
            itemsIndexed(quickPickSongs.take(6), key = { _, song -> "qp_${song.id}" }) { index, song ->
                WatchCompactSongRow(
                    song = song,
                    onClick = {
                        playerConnection?.playQueue(
                            ListQueue(
                                title = "Elección rápida",
                                items = quickPickSongs.map { it.toMediaItem() },
                                startIndex = index,
                            )
                        )
                    },
                )
            }
        }

        // 3. Secciones de Inicio de YouTube Music (Mezcla, Mixes, Recomendados, etc.)
        val ytSections = homePage?.sections.orEmpty()
        ytSections.forEachIndexed { secIndex, section ->
            if (section.items.isNotEmpty()) {
                item(key = "watch_yt_sec_title_$secIndex") {
                    WatchSectionTitle(section.title)
                }
                item(key = "watch_yt_sec_row_$secIndex") {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(
                            section.items.distinctBy { it.id }.take(12),
                            key = { "yt_${secIndex}_${it.id}" }
                        ) { ytItem ->
                            WatchCompactCard(
                                title = ytItem.title,
                                thumbnailUrl = ytItem.thumbnail,
                                isCircular = ytItem is ArtistItem,
                                onClick = { onYTItemClick(ytItem) },
                            )
                        }
                    }
                }
            }
        }

        // 4. De la comunidad (From the Community)
        val communityItems = communityPlaylists.orEmpty()
        if (communityItems.isNotEmpty()) {
            item(key = "watch_community_title") {
                WatchSectionTitle(stringResource(R.string.from_the_community))
            }
            item(key = "watch_community_row") {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(communityItems.take(10), key = { "comm_${it.playlist.id}" }) { comm ->
                        WatchCompactCard(
                            title = comm.playlist.title,
                            thumbnailUrl = comm.playlist.thumbnail,
                            isCircular = false,
                            onClick = { onYTItemClick(comm.playlist) },
                        )
                    }
                }
            }
        }

        // 5. Similar a... (Similar Recommendations)
        val similarList = similarRecommendations.orEmpty()
        similarList.forEachIndexed { recIdx, rec ->
            if (rec.items.isNotEmpty()) {
                item(key = "watch_sim_title_$recIdx") {
                    WatchSectionTitle("${stringResource(R.string.similar_to)} ${rec.title.title}")
                }
                item(key = "watch_sim_row_$recIdx") {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(
                            rec.items.distinctBy { it.id }.take(10),
                            key = { "sim_${recIdx}_${it.id}" }
                        ) { ytItem ->
                            WatchCompactCard(
                                title = ytItem.title,
                                thumbnailUrl = ytItem.thumbnail,
                                isCircular = ytItem is ArtistItem,
                                onClick = { onYTItemClick(ytItem) },
                            )
                        }
                    }
                }
            }
        }

        // 6. Favoritos olvidados (Forgotten Favorites)
        val forgotten = forgottenFavorites?.distinctBy { it.id }.orEmpty()
        if (forgotten.isNotEmpty()) {
            item(key = "watch_forgotten_title") {
                WatchSectionTitle(stringResource(R.string.forgotten_favorites))
            }
            item(key = "watch_forgotten_row") {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    itemsIndexed(forgotten.take(10), key = { _, song -> "forg_${song.id}" }) { index, song ->
                        WatchCompactCard(
                            title = song.title,
                            thumbnailUrl = song.thumbnailUrl,
                            isCircular = false,
                            onClick = {
                                playerConnection?.playQueue(
                                    ListQueue(
                                        title = "Favoritos olvidados",
                                        items = forgotten.map { it.toMediaItem() },
                                        startIndex = index,
                                    )
                                )
                            },
                        )
                    }
                }
            }
        }

        // 7. Más escuchados (local fallback / always available offline)
        if (topSongs.isNotEmpty()) {
            item(key = "watch_songs_title") {
                WatchSectionTitle(stringResource(R.string.most_played_songs))
            }
            itemsIndexed(topSongs.take(6), key = { _, song -> "top_${song.id}" }) { index, song ->
                WatchCompactSongRow(
                    song = song,
                    onClick = {
                        playerConnection?.playQueue(
                            ListQueue(
                                title = "Más escuchados",
                                items = topSongs.map { it.toMediaItem() },
                                startIndex = index,
                            )
                        )
                    },
                )
            }
        }

        // 8. Reproducido recientemente (local fallback)
        if (recentSongs.isNotEmpty()) {
            item(key = "watch_recent_title") {
                WatchSectionTitle(stringResource(R.string.recently_played))
            }
            itemsIndexed(recentSongs.take(6), key = { _, song -> "recent_${song.id}" }) { index, song ->
                WatchCompactSongRow(
                    song = song,
                    onClick = {
                        playerConnection?.playQueue(
                            ListQueue(
                                title = "Recientes",
                                items = recentSongs.map { it.toMediaItem() },
                                startIndex = index,
                            )
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun WatchShortcutChip(
    iconRes: Int,
    iconTint: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF1A1A1A),
        modifier = modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = iconTint,
                modifier = Modifier.size(13.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun WatchSectionTitle(title: String) {
    Text(
        text = title,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, start = 4.dp, end = 4.dp),
    )
}

@Composable
private fun WatchCompactCard(
    title: String,
    thumbnailUrl: String?,
    isCircular: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFF141414),
        modifier = Modifier
            .width(68.dp)
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AsyncImage(
                model = thumbnailUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(58.dp)
                    .clip(if (isCircular) CircleShape else RoundedCornerShape(8.dp)),
            )
            Spacer(Modifier.height(3.dp))
            Text(
                text = title,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun WatchCompactSongRow(
    song: Song,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFF141414),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AsyncImage(
                model = song.thumbnailUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(6.dp)),
            )
            Spacer(Modifier.width(7.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song.title,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = song.artists.joinToString { it.name },
                    fontSize = 8.sp,
                    color = Color.LightGray.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
