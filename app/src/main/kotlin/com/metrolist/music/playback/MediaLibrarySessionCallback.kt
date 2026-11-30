/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.offline.Download
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.WatchEndpoint
import com.metrolist.innertube.models.filterExplicit
import com.metrolist.innertube.models.filterVideoSongs
import com.metrolist.innertube.utils.completed
import java.time.LocalDateTime
import com.metrolist.music.R
import com.metrolist.spotify.Spotify
import com.metrolist.spotify.SpotifyMapper
import com.metrolist.spotify.models.SpotifyPlaylist
import com.metrolist.spotify.models.SpotifyTrack
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import com.metrolist.music.constants.HideExplicitKey
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.MediaSessionConstants
import com.metrolist.music.constants.SongSortType
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.PlaylistEntity
import com.metrolist.music.db.entities.Song
import com.metrolist.music.extensions.toMediaItem
import com.metrolist.music.extensions.toggleRepeatMode
import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.utils.SpotifyTokenManager
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.ArtistNameAliases
import com.metrolist.music.utils.get
import com.metrolist.music.utils.getArtistSeparator
import com.metrolist.music.utils.joinToArtistString
import com.metrolist.music.utils.reportException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import javax.inject.Inject
import com.metrolist.music.constants.AndroidAutoSearchLocalLimitKey
import com.metrolist.music.constants.AndroidAutoSectionsOrderKey
import com.metrolist.music.constants.AndroidAutoYouTubePlaylistsKey
import com.metrolist.music.constants.AutoRadioQueueKey
import com.metrolist.music.playback.queues.ListQueue
import com.metrolist.music.playback.queues.YouTubeQueue
import com.metrolist.music.radio.RadioBrowserClient
import com.metrolist.music.radio.RadioFavoritesManager
import com.metrolist.music.radio.RadioRecordingManager
import com.metrolist.music.tv.TvChannelsRepository
import com.metrolist.music.tv.TvCategory
import com.metrolist.music.tv.TvChannel
import java.io.File
import com.metrolist.music.ui.screens.settings.AndroidAutoSection
import com.metrolist.music.ui.screens.settings.deserializeSections
import com.metrolist.music.ui.screens.settings.serializeSections
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope

class MediaLibrarySessionCallback
@Inject
constructor(
    @ApplicationContext val context: Context,
    val database: MusicDatabase,
    val downloadUtil: DownloadUtil,
) : MediaLibrarySession.Callback {
    private val scope = CoroutineScope(Dispatchers.Main) + Job()
    lateinit var service: MusicService
    var toggleLike: () -> Unit = {}
    var toggleStartRadio: () -> Unit = {}
    var toggleLibrary: () -> Unit = {}
    var addToTargetPlaylist: () -> Unit = {}

    private val spotifyMapper by lazy { SpotifyYouTubeMapper(database) }

    fun release() {
        scope.cancel()
    }

    companion object {
        private const val TAG = "MediaLibraryCallback"
        private const val SPOTIFY_RESOLVE_TIMEOUT_MS = 30_000L
        private const val SPOTIFY_MAX_PLAYLIST_TRACKS = 100
        private const val YT_PLAYLISTS_TIMEOUT_MS = 8_000L
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val connectionResult = super.onConnect(session, controller)
        return MediaSession.ConnectionResult.accept(
            connectionResult.availableSessionCommands
                .buildUpon()
                .add(MediaSessionConstants.CommandToggleLike)
                .add(MediaSessionConstants.CommandStopApp)
                .add(MediaSessionConstants.CommandToggleStartRadio)
                .add(MediaSessionConstants.CommandToggleLibrary)
                .add(MediaSessionConstants.CommandToggleShuffle)
                .add(MediaSessionConstants.CommandToggleRepeatMode)
                .add(MediaSessionConstants.CommandAddToTargetPlaylist)
                .build(),
            connectionResult.availablePlayerCommands,
        )
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            MediaSessionConstants.ACTION_TOGGLE_LIKE -> toggleLike()
            MediaSessionConstants.ACTION_TOGGLE_START_RADIO -> toggleStartRadio()
            MediaSessionConstants.ACTION_TOGGLE_LIBRARY -> toggleLibrary()
            MediaSessionConstants.ACTION_TOGGLE_SHUFFLE -> session.player.shuffleModeEnabled =
                !session.player.shuffleModeEnabled

            MediaSessionConstants.ACTION_TOGGLE_REPEAT_MODE -> session.player.toggleRepeatMode()
            MediaSessionConstants.ACTION_ADD_TO_TARGET_PLAYLIST -> addToTargetPlaylist()
            MediaSessionConstants.ACTION_STOP_APP -> {
                service.stopPlaybackAndDismissNotification()
            }
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<MediaItemsWithStartPosition> =
        Futures.immediateFuture(
            MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET),
        )

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(
            LibraryResult.ofItem(
                MediaItem
                    .Builder()
                    .setMediaId(MusicService.ROOT)
                    .setMediaMetadata(
                        MediaMetadata
                            .Builder()
                            .setIsPlayable(false)
                            .setIsBrowsable(true)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build(),
                    ).build(),
                params,
            ),
        )

    override fun onSubscribe(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> =
        Futures.immediateFuture(
            if (isBrowsableMediaId(parentId)) {
                LibraryResult.ofVoid(params)
            } else {
                LibraryResult.ofError(SessionError.ERROR_BAD_VALUE, params)
            },
        )

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        scope.future(Dispatchers.IO) {
            try {
                loadLocalChildren(parentId, page, pageSize)?.let { children ->
                    return@future LibraryResult.ofItemList(children, params)
                }

                val children = when (parentId) {
                    MusicService.ROOT -> {
                        val sectionsRaw = context.dataStore.get(
                            AndroidAutoSectionsOrderKey,
                            serializeSections(AndroidAutoSection.values().map { it to true })
                        )
                        val sections = deserializeSections(sectionsRaw)
                        // Ensure the Spotify token is loaded from DataStore before checking auth.
                        // Android Auto can request ROOT children before App's async init finishes,
                        // which would otherwise hide Spotify sections until reconnect.
                        val spotifyLoggedIn = SpotifyTokenManager.ensureAuthenticated()
                        sections
                            .filter { (section, enabled) ->
                                enabled && when (section) {
                                    AndroidAutoSection.SPOTIFY_LIKED,
                                    AndroidAutoSection.SPOTIFY_PLAYLISTS -> spotifyLoggedIn
                                    else -> true
                                }
                            }
                            .ifEmpty { listOf(AndroidAutoSection.LIKED to true) }
                            .map { (section, _) ->
                                when (section) {
                                    AndroidAutoSection.HOME -> browsableMediaItem(
                                        MusicService.HOME,
                                        context.getString(R.string.home),
                                        null,
                                        drawableUri(R.drawable.home_filled),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                                    )
                                    AndroidAutoSection.RADIO -> browsableMediaItem(
                                        MusicService.RADIO,
                                        context.getString(R.string.radio),
                                        null,
                                        drawableUri(R.drawable.radio),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                    )
                                    AndroidAutoSection.STREAMING -> browsableMediaItem(
                                        MusicService.TV,
                                        context.getString(R.string.tv_streaming),
                                        null,
                                        drawableUri(R.drawable.ic_tv),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                                    )
                                    AndroidAutoSection.DOWNLOADED -> browsableMediaItem(
                                        MusicService.DOWNLOADED,
                                        context.getString(R.string.downloaded_songs),
                                        null,
                                        drawableUri(R.drawable.offline),
                                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                    )
                                    AndroidAutoSection.LOCAL -> browsableMediaItem(
                                        MusicService.LOCAL,
                                        context.getString(R.string.local_files),
                                        null,
                                        drawableUri(R.drawable.download),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                                    )
                                    AndroidAutoSection.LIKED -> browsableMediaItem(
                                        "${MusicService.PLAYLIST}/${PlaylistEntity.LIKED_PLAYLIST_ID}",
                                        context.getString(R.string.liked_songs),
                                        null,
                                        drawableUri(R.drawable.favorite),
                                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                    )
                                   AndroidAutoSection.SONGS -> browsableMediaItem(
                                        MusicService.SONG,
                                        context.getString(R.string.songs),
                                        null,
                                        drawableUri(R.drawable.music_note),
                                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                    )
                                    AndroidAutoSection.ARTISTS -> browsableMediaItem(
                                        MusicService.ARTIST,
                                        context.getString(R.string.artists),
                                        null,
                                        drawableUri(R.drawable.artist),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                                    )
                                    AndroidAutoSection.ALBUMS -> browsableMediaItem(
                                        MusicService.ALBUM,
                                        context.getString(R.string.albums),
                                        null,
                                        drawableUri(R.drawable.album),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                                    )
                                    AndroidAutoSection.PLAYLISTS -> browsableMediaItem(
                                        MusicService.PLAYLIST,
                                        context.getString(R.string.playlists),
                                        null,
                                        drawableUri(R.drawable.queue_music),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                                    )
                                    AndroidAutoSection.SPOTIFY_LIKED -> browsableMediaItem(
                                        "${MusicService.SPOTIFY_PLAYLIST}/liked_songs",
                                        context.getString(R.string.spotify_liked_songs),
                                        null,
                                        drawableUri(R.drawable.favorite),
                                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                    )
                                    AndroidAutoSection.SPOTIFY_PLAYLISTS -> browsableMediaItem(
                                        MusicService.SPOTIFY_PLAYLIST,
                                        context.getString(R.string.spotify_playlists),
                                        null,
                                        drawableUri(R.drawable.spotify),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                                    )
                                }
                            }
                    }


                    MusicService.HOME -> {
                        val likedCount = database.likedSongsCount().first()
                        listOf(
                            browsableMediaItem(
                                "${MusicService.HOME}/recently_played",
                                context.getString(R.string.recently_played),
                                null,
                                drawableUri(R.drawable.history),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            ),
                            browsableMediaItem(
                                "${MusicService.HOME}/quick_picks",
                                context.getString(R.string.quick_picks),
                                null,
                                drawableUri(R.drawable.music_note),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                "${MusicService.HOME}/liked",
                                context.getString(R.string.liked_songs),
                                context.resources.getQuantityString(R.plurals.n_song, likedCount, likedCount),
                                drawableUri(R.drawable.favorite),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                "${MusicService.HOME}/similar",
                                context.getString(R.string.similar_content),
                                null,
                                drawableUri(R.drawable.radio),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                "${MusicService.HOME}/tv",
                                context.getString(R.string.tv_streaming),
                                null,
                                drawableUri(R.drawable.ic_tv),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            ),
                        )
                    }

                    MusicService.SONG -> database.songsByCreateDateAsc().first()
                        .map { it.toMediaItem(parentId) }

                    MusicService.ARTIST ->
                        database.artistsByCreateDateAsc().first().map { artist ->
                            browsableMediaItem(
                                "${MusicService.ARTIST}/${artist.id}",
                                artist.artist.name,
                                context.resources.getQuantityString(
                                    R.plurals.n_song,
                                    artist.songCount,
                                    artist.songCount
                                ),
                                artist.artist.thumbnailUrl?.toUri(),
                                MediaMetadata.MEDIA_TYPE_ARTIST,
                            )
                        }

                    MusicService.ALBUM ->
                        database.albumsByCreateDateAsc().first().map { album ->
                            browsableMediaItem(
                                "${MusicService.ALBUM}/${album.id}",
                                album.album.title,
                                album.artists.joinToString {
                                    it.name
                                },
                                album.album.thumbnailUrl?.toUri(),
                                MediaMetadata.MEDIA_TYPE_ALBUM,
                            )
                        }

                    MusicService.PLAYLIST -> {
                        val likedSongCount = database.likedSongsCount().first()
                        val downloadedSongCount = downloadUtil.downloads.value.size
                        val showYoutubePlaylists = context.dataStore.get(AndroidAutoYouTubePlaylistsKey, false)

                        // Build local playlists immediately
                        val localItems = listOf(
                            browsableMediaItem(
                                "${MusicService.PLAYLIST}/${PlaylistEntity.LIKED_PLAYLIST_ID}",
                                context.getString(R.string.liked_songs),
                                context.resources.getQuantityString(R.plurals.n_song, likedSongCount, likedSongCount),
                                drawableUri(R.drawable.favorite),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                            browsableMediaItem(
                                "${MusicService.PLAYLIST}/${PlaylistEntity.DOWNLOADED_PLAYLIST_ID}",
                                context.getString(R.string.downloaded_songs),
                                context.resources.getQuantityString(R.plurals.n_song, downloadedSongCount, downloadedSongCount),
                                drawableUri(R.drawable.download),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            ),
                        ) + database.playlistsByCreateDateAsc().first().map { playlist ->
                            browsableMediaItem(
                                "${MusicService.PLAYLIST}/${playlist.id}",
                                playlist.playlist.name,
                                context.resources.getQuantityString(R.plurals.n_song, playlist.songCount, playlist.songCount),
                                playlist.thumbnails.firstOrNull()?.toUri(),
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            )
                        }

                        val youtubeItems = if (showYoutubePlaylists) fetchYouTubePlaylistItems() else emptyList()
                        localItems + youtubeItems + fetchSpotifyPlaylistItems()
                    }

                    MusicService.SPOTIFY_PLAYLIST -> fetchSpotifyPlaylistItems()

                    MusicService.RADIO -> {
                        val favs = RadioFavoritesManager(context).getFavorites()
                        val categories = listOf(
                            browsableMediaItem(
                                "${MusicService.RADIO}/favorites",
                                context.getString(R.string.radio_favorites),
                                null,
                                drawableUri(R.drawable.favorite),
                                MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            ),
                            browsableMediaItem(
                                "${MusicService.RADIO}/stations_az",
                                "Radios (A-Z)",
                                null,
                                drawableUri(R.drawable.arrow_upward),
                                MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            ),
                            browsableMediaItem(
                                "${MusicService.RADIO}/top",
                                context.getString(R.string.radio_top_stations),
                                null,
                                drawableUri(R.drawable.trending_up),
                                MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            ),
                            browsableMediaItem(
                                "${MusicService.RADIO}/countries",
                                "Países (A-Z)",
                                null,
                                drawableUri(R.drawable.language),
                                MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            ),
                            browsableMediaItem(
                                "${MusicService.RADIO}/countries_top",
                                "Países (Más escuchadas)",
                                null,
                                drawableUri(R.drawable.trending_up),
                                MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                            ),
                            browsableMediaItem(
                                "${MusicService.RADIO}/recordings",
                                context.getString(R.string.radio_recordings),
                                null,
                                drawableUri(R.drawable.mic),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            ),
                        )
                        val favStations = favs.map { station ->
                            station.toMediaItem().buildUpon()
                                .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                .build()
                        }
                        categories + favStations
                    }

                    MusicService.TV -> {
                        val repo = TvChannelsRepository(context)
                        val allChannels = repo.getAllChannels()
                        val customChannels = repo.customChannels.value
                        val folders = mutableListOf<MediaItem>()
                        if (customChannels.isNotEmpty()) {
                            folders.add(
                                browsableMediaItem(
                                    "${MusicService.TV}/iptv",
                                    "🌐 Canales IPTV / M3U (${customChannels.size})",
                                    null,
                                    drawableUri(R.drawable.ic_tv),
                                    MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                                )
                            )
                        }
                        folders.add(
                            browsableMediaItem(
                                "${MusicService.TV}/music",
                                "🎵 Música y Recitales TV",
                                null,
                                drawableUri(R.drawable.music_note),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            )
                        )
                        folders.add(
                            browsableMediaItem(
                                "${MusicService.TV}/news",
                                "📡 Noticias & En Vivo",
                                null,
                                drawableUri(R.drawable.radio),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            )
                        )
                        folders.add(
                            browsableMediaItem(
                                "${MusicService.TV}/all",
                                "📺 Todos los Canales (${allChannels.size})",
                                null,
                                drawableUri(R.drawable.ic_tv),
                                MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            )
                        )
                        val directItems = allChannels.take(15).map { channel ->
                            channelToMediaItem(MusicService.TV, channel)
                        }
                        folders + directItems
                    }

                    MusicService.DOWNLOADED -> {
                        database.downloadedSongsByCreateDateAsc().first()
                            .map { it.toMediaItem(MusicService.DOWNLOADED) }
                    }

                    MusicService.LOCAL -> {
                        database.allSongs().first()
                            .filter { it.song.isLocal }
                            .map { it.toMediaItem(MusicService.LOCAL) }
                    }

                    else ->
                        when {
                            parentId == "${MusicService.RADIO}/favorites" -> {
                                val favs = RadioFavoritesManager(context).getFavorites()
                                favs.map { station ->
                                    station.toMediaItem().buildUpon()
                                        .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                        .build()
                                }
                            }

                            parentId == "${MusicService.RADIO}/stations_az" -> {
                                val top = runCatching { RadioBrowserClient.getTopClicked(80) }.getOrDefault(RadioFavoritesManager.DEFAULT_STATIONS)
                                top.sortedBy { it.name.lowercase() }.map { station ->
                                    station.toMediaItem().buildUpon()
                                        .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                        .build()
                                }
                            }

                            parentId == "${MusicService.RADIO}/top" -> {
                                val top = runCatching { RadioBrowserClient.getTopClicked(50) }.getOrDefault(RadioFavoritesManager.DEFAULT_STATIONS)
                                top.map { station ->
                                    station.toMediaItem().buildUpon()
                                        .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                        .build()
                                }
                            }

                            parentId == "${MusicService.RADIO}/countries" -> {
                                val countries = listOf(
                                    Pair("DE", "Alemania"),
                                    Pair("AR", "Argentina"),
                                    Pair("BR", "Brasil"),
                                    Pair("CA", "Canadá"),
                                    Pair("CL", "Chile"),
                                    Pair("CO", "Colombia"),
                                    Pair("ES", "España"),
                                    Pair("US", "Estados Unidos"),
                                    Pair("FR", "Francia"),
                                    Pair("IT", "Italia"),
                                    Pair("MX", "México"),
                                    Pair("GB", "Reino Unido"),
                                    Pair("UY", "Uruguay"),
                                ).sortedBy { it.second }
                                countries.map { (code, name) ->
                                    browsableMediaItem(
                                        "${MusicService.RADIO}/country/$code",
                                        name,
                                        null,
                                        drawableUri(R.drawable.language),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                    )
                                }
                            }

                            parentId == "${MusicService.RADIO}/countries_top" -> {
                                val topCountries = listOf(
                                    Pair("AR", "Argentina"),
                                    Pair("ES", "España"),
                                    Pair("MX", "México"),
                                    Pair("CO", "Colombia"),
                                    Pair("CL", "Chile"),
                                    Pair("US", "Estados Unidos"),
                                    Pair("BR", "Brasil"),
                                    Pair("UY", "Uruguay"),
                                    Pair("GB", "Reino Unido"),
                                    Pair("IT", "Italia"),
                                    Pair("FR", "Francia"),
                                    Pair("DE", "Alemania"),
                                )
                                topCountries.map { (code, name) ->
                                    browsableMediaItem(
                                        "${MusicService.RADIO}/country/$code",
                                        name,
                                        null,
                                        drawableUri(R.drawable.language),
                                        MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
                                    )
                                }
                            }

                            parentId.startsWith("${MusicService.RADIO}/country/") -> {
                                val code = parentId.removePrefix("${MusicService.RADIO}/country/")
                                val stations = runCatching { RadioBrowserClient.searchStations(countryCode = code, limit = 60) }
                                    .getOrDefault(emptyList())
                                    .sortedBy { it.name.lowercase() }
                                stations.map { station ->
                                    station.toMediaItem().buildUpon()
                                        .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                        .build()
                                }
                            }

                            parentId == "${MusicService.RADIO}/recordings" -> {
                                val recManager = RadioRecordingManager.getInstance(context)
                                recManager.recordings.value.map { rec ->
                                    MediaItem.Builder()
                                        .setMediaId("${MusicService.RADIO}/recording/${rec.id}")
                                        .setUri(File(rec.filePath).toUri())
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(rec.title)
                                                .setArtist(rec.stationName)
                                                .setSubtitle(rec.stationName)
                                                .setIsPlayable(true)
                                                .setIsBrowsable(false)
                                                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        )
                                        .build()
                                }
                            }

                            parentId == "${MusicService.HOME}/recently_played" -> {
                                val events = database.events().first()
                                events.distinctBy { it.song.id }.take(50).map {
                                    it.song.toMediaItem("${MusicService.HOME}/recently_played")
                                }
                            }

                            parentId == "${MusicService.HOME}/quick_picks" -> {
                                val picks = database.quickPicks().first()
                                val songs = if (picks.isNotEmpty()) picks else database.mostPlayedSongs(fromTimeStamp = LocalDateTime.now().minusMonths(6), limit = 50).first()
                                songs.take(50).map {
                                    it.toMediaItem("${MusicService.HOME}/quick_picks")
                                }
                            }

                            parentId == "${MusicService.HOME}/liked" -> {
                                val liked = database.likedSongsByCreateDateAsc().first()
                                liked.map {
                                    it.toMediaItem("${MusicService.HOME}/liked")
                                }
                            }

                            parentId == "${MusicService.HOME}/similar" -> {
                                val recent = database.events().first().firstOrNull()?.song
                                    ?: database.songsByCreateDateAsc().first().firstOrNull()
                                if (recent != null) {
                                    val nextResult = withContext(Dispatchers.IO) {
                                        YouTube.next(WatchEndpoint(videoId = recent.id)).getOrNull()
                                    }
                                    val items = nextResult?.items.orEmpty().filter { it.id != recent.id }.map { it.toMediaItem() }
                                    val all = (listOf(recent.toMediaItem()) + items).map {
                                        it.buildUpon().setMediaId("${MusicService.HOME}/similar/${it.mediaId}").build()
                                    }
                                    all.take(30)
                                } else emptyList()
                            }

                            parentId == "${MusicService.HOME}/tv" -> {
                                val repo = TvChannelsRepository(context)
                                repo.getAllChannels().map { channel ->
                                    channelToMediaItem("${MusicService.HOME}/tv", channel)
                                }
                            }

                            parentId == "${MusicService.TV}/iptv" -> {
                                val repo = TvChannelsRepository(context)
                                repo.customChannels.value.map { channel ->
                                    channelToMediaItem("${MusicService.TV}/iptv", channel)
                                }
                            }

                            parentId == "${MusicService.TV}/music" -> {
                                val repo = TvChannelsRepository(context)
                                repo.getAllChannels().filter { it.category == TvCategory.MUSIC }.map { channel ->
                                    channelToMediaItem("${MusicService.TV}/music", channel)
                                }
                            }

                            parentId == "${MusicService.TV}/news" -> {
                                val repo = TvChannelsRepository(context)
                                repo.getAllChannels().filter { it.category == TvCategory.NEWS }.map { channel ->
                                    channelToMediaItem("${MusicService.TV}/news", channel)
                                }
                            }

                            parentId == "${MusicService.TV}/all" -> {
                                val repo = TvChannelsRepository(context)
                                repo.getAllChannels().map { channel ->
                                    channelToMediaItem("${MusicService.TV}/all", channel)
                                }
                            }
                            parentId.startsWith("${MusicService.ARTIST}/") ->
                                database.artistSongsByCreateDateAsc(parentId.removePrefix("${MusicService.ARTIST}/"))
                                    .first().map {
                                    it.toMediaItem(parentId)
                                }

                            parentId.startsWith("${MusicService.ALBUM}/") ->
                                database.albumSongs(parentId.removePrefix("${MusicService.ALBUM}/"))
                                    .first().map {
                                    it.toMediaItem(parentId)
                                }

                            parentId.startsWith("${MusicService.PLAYLIST}/") -> {
                                val playlistId = parentId.removePrefix("${MusicService.PLAYLIST}/")
                                val songs = when (playlistId) {
                                    PlaylistEntity.LIKED_PLAYLIST_ID -> database.likedSongs(
                                        SongSortType.CREATE_DATE,
                                        true
                                    )

                                    PlaylistEntity.DOWNLOADED_PLAYLIST_ID -> {
                                        val downloads = downloadUtil.downloads.value
                                        database
                                            .allSongs()
                                            .flowOn(Dispatchers.IO)
                                            .map { songs ->
                                                songs.filter {
                                                    downloads[it.id]?.state == Download.STATE_COMPLETED
                                                }
                                            }.map { songs ->
                                                songs
                                                    .map { it to downloads[it.id] }
                                                    .sortedBy { it.second?.updateTimeMs ?: 0L }
                                                    .map { it.first }
                                            }
                                    }

                                    else ->
                                        database.playlistSongs(playlistId).map { list ->
                                            list.map { it.song }
                                        }
                                }.first()

                                // Add shuffle item at the top
                                listOf(
                                    MediaItem.Builder()
                                        .setMediaId("$parentId/${MusicService.SHUFFLE_ACTION}")
                                        .setMediaMetadata(
                                            MediaMetadata.Builder()
                                                .setTitle(context.getString(R.string.shuffle))
                                                .setArtworkUri(drawableUri(R.drawable.shuffle))
                                                .setIsPlayable(true)
                                                .setIsBrowsable(false)
                                                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                                .build()
                                        ).build()
                                ) + songs.map { it.toMediaItem(parentId) }
                            }

                            parentId.startsWith("${MusicService.SPOTIFY_PLAYLIST}/") -> {
                                val playlistId = parentId.removePrefix("${MusicService.SPOTIFY_PLAYLIST}/")
                                fetchSpotifyPlaylistTracks(parentId, playlistId)
                            }

                            parentId.startsWith("${MusicService.YOUTUBE_PLAYLIST}/") -> {
                                val playlistId = parentId.removePrefix("${MusicService.YOUTUBE_PLAYLIST}/")
                                try {
                                    val songs = YouTube.playlist(playlistId).getOrNull()?.songs
                                        ?.take(100)
                                        ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                                        ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                                        ?: emptyList()

                                    // Add shuffle item at the top
                                    listOf(
                                        MediaItem.Builder()
                                            .setMediaId("$parentId/${MusicService.SHUFFLE_ACTION}")
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(context.getString(R.string.shuffle))
                                                    .setArtworkUri(drawableUri(R.drawable.shuffle))
                                                    .setIsPlayable(true)
                                                    .setIsBrowsable(false)
                                                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                                    .build()
                                            ).build()
                                    ) + songs.map { songItem ->
                                        MediaItem.Builder()
                                            .setMediaId("$parentId/${songItem.id}")
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(songItem.title)
                                                    .setSubtitle(songItem.artists.joinToArtistString(getArtistSeparator(context)) {
                                                        ArtistNameAliases.resolve(it.id, it.name)
                                                    })
                                                    .setArtist(songItem.artists.joinToArtistString(getArtistSeparator(context)) {
                                                        ArtistNameAliases.resolve(it.id, it.name)
                                                    })
                                                    .setArtworkUri(songItem.thumbnail.toUri())
                                                    .setIsPlayable(true)
                                                    .setIsBrowsable(false)
                                                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                                    .build()
                                            )
                                            .build()
                                    }
                                } catch (e: Exception) {
                                    reportException(e)
                                    emptyList()
                                }
                            }

                            else -> emptyList()
                        }
                }
                LibraryResult.ofItemList(children.paginate(page, pageSize), params)
            } catch (e: Exception) {
                reportException(e)
                LibraryResult.ofItemList(emptyList(), params)
            }
        }

    private suspend fun loadLocalChildren(
        parentId: String,
        page: Int,
        pageSize: Int,
    ): List<MediaItem>? {
        val request = androidAutoPageRequest(page, pageSize)
        return when {
            parentId == MusicService.ARTIST ->
                database.artistsByCreateDateAsc(request.limit, request.offset).map { artist ->
                    browsableMediaItem(
                        "${MusicService.ARTIST}/${artist.id}",
                        ArtistNameAliases.resolve(artist.id, artist.artist.name),
                        context.resources.getQuantityString(
                            R.plurals.n_song,
                            artist.songCount,
                            artist.songCount,
                        ),
                        artist.artist.thumbnailUrl?.toUri(),
                        MediaMetadata.MEDIA_TYPE_ARTIST,
                    )
                }

            parentId == MusicService.ALBUM ->
                database.albumsByCreateDateAsc(request.limit, request.offset).map { album ->
                    browsableMediaItem(
                        "${MusicService.ALBUM}/${album.id}",
                        album.album.title,
                        album.artists.joinToString {
                            ArtistNameAliases.resolve(it.id, it.name)
                        },
                        album.album.thumbnailUrl?.toUri(),
                        MediaMetadata.MEDIA_TYPE_ALBUM,
                    )
                }

            parentId == MusicService.PLAYLIST ->
                loadPlaylistContainers(request)

            parentId == MusicService.SONG ->
                database.songsByCreateDateAsc(request.limit, request.offset)
                    .map { it.toMediaItem(parentId) }

            parentId.startsWith("${MusicService.ARTIST}/") ->
                database.artistSongsByCreateDateAsc(
                    parentId.removePrefix("${MusicService.ARTIST}/"),
                    request.limit,
                    request.offset,
                ).map { it.toMediaItem(parentId) }

            parentId.startsWith("${MusicService.ALBUM}/") ->
                database.albumSongs(
                    parentId.removePrefix("${MusicService.ALBUM}/"),
                    request.limit,
                    request.offset,
                ).map { it.toMediaItem(parentId) }

            parentId.startsWith("${MusicService.PLAYLIST}/") ->
                loadPlaylistChildren(parentId, request)

            else -> null
        }
    }

    private suspend fun loadPlaylistContainers(request: AndroidAutoPageRequest): List<MediaItem> {
        val builtInItems =
            if (request.offset < 2 && request.limit > 0) {
                val likedSongCount = database.likedSongsCount().first()
                val downloadedSongCount = downloadUtil.downloads.value.size
                listOf(
                    browsableMediaItem(
                        "${MusicService.PLAYLIST}/${PlaylistEntity.LIKED_PLAYLIST_ID}",
                        context.getString(R.string.liked_songs),
                        context.resources.getQuantityString(R.plurals.n_song, likedSongCount, likedSongCount),
                        drawableUri(R.drawable.favorite),
                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    ),
                    browsableMediaItem(
                        "${MusicService.PLAYLIST}/${PlaylistEntity.DOWNLOADED_PLAYLIST_ID}",
                        context.getString(R.string.downloaded_songs),
                        context.resources.getQuantityString(
                            R.plurals.n_song,
                            downloadedSongCount,
                            downloadedSongCount,
                        ),
                        drawableUri(R.drawable.download),
                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    ),
                ).drop(request.offset).take(request.limit)
            } else {
                emptyList()
            }
        val playlistRequest = request.afterLeadingItems(2)
        val playlists =
            if (playlistRequest.limit == 0) {
                emptyList()
            } else {
                database.playlistsByCreateDateAsc(playlistRequest.limit, playlistRequest.offset)
            }
        return builtInItems + playlists.map { playlist ->
            browsableMediaItem(
                "${MusicService.PLAYLIST}/${playlist.id}",
                playlist.playlist.name,
                context.resources.getQuantityString(R.plurals.n_song, playlist.songCount, playlist.songCount),
                playlist.thumbnails.firstOrNull()?.toUri(),
                MediaMetadata.MEDIA_TYPE_PLAYLIST,
            )
        }
    }

    private suspend fun loadPlaylistChildren(
        parentId: String,
        request: AndroidAutoPageRequest,
    ): List<MediaItem> {
        val playlistId = parentId.removePrefix("${MusicService.PLAYLIST}/")
        val includeShuffle = request.offset == 0 && request.limit > 0
        val songRequest = request.afterLeadingItems(1)
        val songs = when {
            songRequest.limit == 0 -> emptyList()
            playlistId == PlaylistEntity.LIKED_PLAYLIST_ID ->
                database.likedSongsByCreateDateDesc(songRequest.limit, songRequest.offset)

            playlistId == PlaylistEntity.DOWNLOADED_PLAYLIST_ID -> {
                val downloads = downloadUtil.downloads.value
                val completedSongIds = downloads.entries
                    .asSequence()
                    .filter { it.value.state == Download.STATE_COMPLETED }
                    .sortedBy { it.value.updateTimeMs }
                    .map { it.key }
                    .toList()
                val existingSongIds = completedSongIds
                    .chunked(MAX_ANDROID_AUTO_PAGE_SIZE)
                    .flatMapTo(mutableSetOf()) { database.existingSongIds(it) }
                val songIds = completedSongIds.asSequence()
                    .filter(existingSongIds::contains)
                    .drop(songRequest.offset)
                    .take(songRequest.limit)
                    .toList()
                val songsById = database.getSongsByIds(songIds).associateBy { it.id }
                songIds.mapNotNull(songsById::get)
            }

            else ->
                database.playlistSongs(playlistId, songRequest.limit, songRequest.offset)
                    .map { it.song }
        }

        return buildList {
            if (includeShuffle) {
                add(
                    MediaItem.Builder()
                        .setMediaId("$parentId/${MusicService.SHUFFLE_ACTION}")
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(context.getString(R.string.shuffle))
                                .setArtworkUri(drawableUri(R.drawable.shuffle))
                                .setIsPlayable(true)
                                .setIsBrowsable(false)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                .build()
                        ).build()
                )
            }
            addAll(songs.map { it.toMediaItem(parentId) })
        }
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        scope.future(Dispatchers.IO) {
            try {
                database.song(mediaId).first()?.toMediaItem()?.let {
                    LibraryResult.ofItem(it, null)
                } ?: LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
            } catch (e: Exception) {
                reportException(e)
                LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
            }
        }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        session.notifySearchResultChanged(browser, query, 1, params)
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return scope.future(Dispatchers.IO) {
            if (query.isEmpty()) {
                return@future LibraryResult.ofItemList(emptyList(), params)
            }

            try {
                val searchResults = mutableListOf<MediaItem>()
                val limit = context.dataStore.get(AndroidAutoSearchLocalLimitKey, 75)

                val allLocalSongs = database.searchSongsExtended(query, limit).first()
                allLocalSongs.forEach { song ->
                    searchResults.add(song.toMediaItem(
                        path = "${MusicService.SEARCH}/$query",
                        isPlayable = true,
                        isBrowsable = false,
                    ))
                }

                try {
                    val onlineResults = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG)
                        .getOrNull()
                        ?.items
                        ?.filterIsInstance<SongItem>()
                        ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                        ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                        ?.filter { onlineSong ->
                            !allLocalSongs.any { localSong ->
                                localSong.id == onlineSong.id ||
                                (localSong.song.title.equals(onlineSong.title, ignoreCase = true) &&
                                 localSong.artists.any { artist ->
                                     onlineSong.artists.any {
                                         it.name.equals(artist.name, ignoreCase = true)
                                     }
                                 })
                            }
                        } ?: emptyList()

                    onlineResults.forEach { songItem ->
                        try {
                            database.query { insert(songItem.toMediaMetadata()) }
                        } catch (e: Exception) {
                        }
                        
                        searchResults.add(
                            MediaItem.Builder()
                                .setMediaId("${MusicService.SEARCH}/$query/${songItem.id}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(songItem.title)
                                        .setSubtitle(songItem.artists.joinToArtistString(getArtistSeparator(context)) {
                                            ArtistNameAliases.resolve(it.id, it.name)
                                        })
                                        .setArtist(songItem.artists.joinToArtistString(getArtistSeparator(context)) {
                                            ArtistNameAliases.resolve(it.id, it.name)
                                        })
                                        .setArtworkUri(songItem.thumbnail.toUri())
                                        .setIsPlayable(true)
                                        .setIsBrowsable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                        .build()
                                )
                                .build()
                        )
                    }
                } catch (e: Exception) {
                    reportException(e)
                }

                // Radio Stations matches
                try {
                    val favStations = RadioFavoritesManager(context).getFavorites()
                    val matchingStations = favStations.filter { it.name.contains(query, ignoreCase = true) }
                    matchingStations.forEach { station ->
                        searchResults.add(
                            MediaItem.Builder()
                                .setMediaId("${MusicService.RADIO}/${station.stationuuid}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(station.name)
                                        .setSubtitle(context.getString(R.string.radio))
                                        .setArtworkUri(station.favicon?.toUri())
                                        .setIsPlayable(true)
                                        .setIsBrowsable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                                        .build()
                                )
                                .build()
                        )
                    }
                } catch (_: Exception) {}

                // TV Streaming Channels matches
                try {
                    val repo = TvChannelsRepository(context)
                    val matchingChannels = repo.getAllChannels().filter {
                        it.name.contains(query, ignoreCase = true) || (it.description?.contains(query, ignoreCase = true) == true)
                    }
                    matchingChannels.forEach { channel ->
                        searchResults.add(
                            MediaItem.Builder()
                                .setMediaId("${MusicService.TV}/${channel.id}")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(channel.name)
                                        .setSubtitle(channel.description ?: context.getString(R.string.tv_streaming))
                                        .setArtworkUri(channel.artworkUrl.toUri())
                                        .setIsPlayable(true)
                                        .setIsBrowsable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                                        .build()
                                )
                                .build()
                        )
                    }
                } catch (_: Exception) {}
                
                LibraryResult.ofItemList(searchResults, params)
                
            } catch (e: Exception) {
                reportException(e)
                LibraryResult.ofItemList(emptyList(), params)
            }
        }
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> =
        scope.future(Dispatchers.IO) {
            val defaultResult = MediaItemsWithStartPosition(emptyList(), startIndex, startPositionMs)
            val voiceQuery = mediaItems.firstOrNull()?.requestMetadata?.searchQuery

            val path = if (!voiceQuery.isNullOrBlank()) {
                listOf(MusicService.SEARCH, voiceQuery, "")
            } else {
                mediaItems.firstOrNull()?.mediaId?.split("/")
            } ?: return@future defaultResult

            when (path.firstOrNull()) {
                MusicService.HOME -> {
                    val subSection = path.getOrNull(1) ?: return@future defaultResult
                    val songId = path.lastOrNull()
                    when (subSection) {
                        "recently_played" -> {
                            val events = database.events().first()
                            val distinctSongs = events.distinctBy { it.song.id }.map { it.song.toMediaItem() }
                            val startIndex = if (songId != null) distinctSongs.indexOfFirst { it.mediaId == songId }.takeIf { it != -1 } ?: 0 else 0
                            if (distinctSongs.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    service.adoptQueue(
                                        ListQueue(
                                            title = context.getString(R.string.recently_played),
                                            items = distinctSongs,
                                            startIndex = startIndex,
                                        ),
                                        title = context.getString(R.string.recently_played),
                                    )
                                }
                                MediaItemsWithStartPosition(distinctSongs, startIndex, startPositionMs)
                            } else defaultResult
                        }
                        "quick_picks" -> {
                            val picks = database.quickPicks().first()
                            val songs = if (picks.isNotEmpty()) picks else database.mostPlayedSongs(fromTimeStamp = LocalDateTime.now().minusMonths(6), limit = 50).first()
                            val mediaItems = songs.map { it.toMediaItem() }
                            val startIndex = if (songId != null) mediaItems.indexOfFirst { it.mediaId == songId }.takeIf { it != -1 } ?: 0 else 0
                            if (mediaItems.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    service.adoptQueue(
                                        ListQueue(
                                            title = context.getString(R.string.quick_picks),
                                            items = mediaItems,
                                            startIndex = startIndex,
                                        ),
                                        title = context.getString(R.string.quick_picks),
                                    )
                                }
                                MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                            } else defaultResult
                        }
                        "liked" -> {
                            val liked = database.likedSongsByCreateDateAsc().first()
                            val mediaItems = liked.map { it.toMediaItem() }
                            val startIndex = if (songId != null) mediaItems.indexOfFirst { it.mediaId == songId }.takeIf { it != -1 } ?: 0 else 0
                            if (mediaItems.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    service.adoptQueue(
                                        ListQueue(
                                            title = context.getString(R.string.liked_songs),
                                            items = mediaItems,
                                            startIndex = startIndex,
                                        ),
                                        title = context.getString(R.string.liked_songs),
                                    )
                                }
                                MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs)
                            } else defaultResult
                        }
                        "similar" -> {
                            val recent = database.events().first().firstOrNull()?.song
                                ?: database.songsByCreateDateAsc().first().firstOrNull()
                            if (recent != null) {
                                val nextResult = withContext(Dispatchers.IO) {
                                    YouTube.next(WatchEndpoint(videoId = recent.id)).getOrNull()
                                }
                                val items = nextResult?.items.orEmpty().filter { it.id != recent.id }.map { it.toMediaItem() }
                                val allItems = listOf(recent.toMediaItem()) + items
                                val startIndex = if (songId != null) allItems.indexOfFirst { it.mediaId == songId }.takeIf { it != -1 } ?: 0 else 0
                                withContext(Dispatchers.Main) {
                                    service.adoptQueue(
                                        ListQueue(
                                            title = context.getString(R.string.similar_content),
                                            items = allItems,
                                            startIndex = startIndex,
                                        ),
                                        title = context.getString(R.string.similar_content),
                                    )
                                }
                                MediaItemsWithStartPosition(allItems, startIndex, startPositionMs)
                            } else defaultResult
                        }
                        "tv" -> {
                            val channelId = path.lastOrNull() ?: return@future defaultResult
                            val repo = TvChannelsRepository(context)
                            val channel = repo.getAllChannels().find { it.id == channelId || it.id.endsWith(channelId) }
                                ?: repo.getAllChannels().find { it.name.equals(channelId, ignoreCase = true) }
                            if (channel != null) {
                                val resolved = repo.resolveStreamUri(channel) ?: channel.directStreamUrl
                                if (resolved != null) {
                                    val streamUrl = if (resolved.startsWith("http")) resolved else "https://www.youtube.com/watch?v=$resolved"
                                    val mediaId = if (resolved.startsWith("tv:")) resolved else "tv:$streamUrl"
                                    val isHls = streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains("/hls/", ignoreCase = true)
                                    val metadata = com.metrolist.music.models.MediaMetadata(
                                        id = mediaId,
                                        title = channel.name,
                                        artists = listOf(com.metrolist.music.models.MediaMetadata.Artist(name = channel.category.displayName, id = null)),
                                        duration = -1,
                                        thumbnailUrl = channel.artworkUrl,
                                    )
                                    val mediaItem = metadata.toMediaItem().buildUpon()
                                        .setUri(streamUrl.toUri())
                                        .apply {
                                            if (isHls) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                                        }
                                        .build()
                                    withContext(Dispatchers.Main) {
                                        service.adoptQueue(
                                            ListQueue(
                                                title = "TV: ${channel.name}",
                                                items = listOf(mediaItem),
                                            )
                                        )
                                    }
                                    MediaItemsWithStartPosition(
                                        listOf(mediaItem),
                                        0,
                                        C.TIME_UNSET
                                    )
                                } else defaultResult
                            } else defaultResult
                        }
                        else -> defaultResult
                    }
                }

                MusicService.SONG -> {
                    val songId = path.getOrNull(1) ?: return@future defaultResult
                    val allSongs = database.songsByCreateDateAsc().first()
                    MediaItemsWithStartPosition(
                        allSongs.map { it.toMediaItem() },
                        allSongs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0,
                        startPositionMs
                    )
                }

                MusicService.ARTIST -> {
                    val songId = path.getOrNull(2) ?: return@future defaultResult
                    val artistId = path.getOrNull(1) ?: return@future defaultResult
                    val songs = database.artistSongsByCreateDateAsc(artistId).first()
                    MediaItemsWithStartPosition(
                        songs.map { it.toMediaItem() },
                        songs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0,
                        startPositionMs
                    )
                }

                MusicService.ALBUM -> {
                    val songId = path.getOrNull(2) ?: return@future defaultResult
                    val albumId = path.getOrNull(1) ?: return@future defaultResult
                    val albumWithSongs = database.albumWithSongs(albumId).first() ?: return@future defaultResult
                    MediaItemsWithStartPosition(
                        albumWithSongs.songs.map { it.toMediaItem() },
                        albumWithSongs.songs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0,
                        startPositionMs
                    )
                }

                MusicService.PLAYLIST -> {
                    val songId = path.getOrNull(2) ?: return@future defaultResult
                    val playlistId = path.getOrNull(1) ?: return@future defaultResult
                    val songs = when (playlistId) {
                        PlaylistEntity.LIKED_PLAYLIST_ID -> database.likedSongs(SongSortType.CREATE_DATE, descending = true)
                        PlaylistEntity.DOWNLOADED_PLAYLIST_ID -> {
                            val downloads = downloadUtil.downloads.value
                            database
                                .allSongs()
                                .flowOn(Dispatchers.IO)
                                .map { songs ->
                                    songs.filter {
                                        downloads[it.id]?.state == Download.STATE_COMPLETED
                                    }
                                }.map { songs ->
                                    songs
                                        .map { it to downloads[it.id] }
                                        .sortedBy { it.second?.updateTimeMs ?: 0L }
                                        .map { it.first }
                                }
                        }
                        else -> database.playlistSongs(playlistId).map { list ->
                            list.map { it.song }
                        }
                    }.first()

                    // Check if this is a shuffle action
                    if (songId == MusicService.SHUFFLE_ACTION) {
                        MediaItemsWithStartPosition(
                            songs.shuffled().map { it.toMediaItem() },
                            0,
                            C.TIME_UNSET
                        )
                    } else {
                        MediaItemsWithStartPosition(
                            songs.map { it.toMediaItem() },
                            songs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0,
                            startPositionMs
                        )
                    }
                }

                MusicService.YOUTUBE_PLAYLIST -> {
                    val songId = path.getOrNull(2) ?: return@future defaultResult
                    val playlistId = path.getOrNull(1) ?: return@future defaultResult

                    val songs = try {
                        YouTube.playlist(playlistId).getOrNull()?.songs?.map {
                            it.toMediaItem()
                        } ?: emptyList()
                    } catch (e: Exception) {
                        reportException(e)
                        return@future defaultResult
                    }

                    // Check if this is a shuffle action
                    if (songId == MusicService.SHUFFLE_ACTION) {
                        MediaItemsWithStartPosition(
                            songs.shuffled(),
                            0,
                            C.TIME_UNSET
                        )
                    } else {
                        MediaItemsWithStartPosition(
                            songs,
                            songs.indexOfFirst { it.mediaId.endsWith(songId) }.takeIf { it != -1 } ?: 0,
                            C.TIME_UNSET
                        )
                    }
                }

                MusicService.SPOTIFY_PLAYLIST -> {
                    val trackId = path.getOrNull(2) ?: return@future defaultResult
                    val playlistId = path.getOrNull(1) ?: return@future defaultResult
                    resolveSpotifyPlaylistForPlayback(playlistId, trackId, startPositionMs)
                        ?: defaultResult
                }

                MusicService.SEARCH -> {
                    val songId = path.getOrNull(2) ?: return@future defaultResult
                    val searchQuery = path.getOrNull(1) ?: return@future defaultResult

                    val isVoiceSearch = songId.isBlank() && searchQuery.isNotBlank()

                    if (isVoiceSearch) {
                        //Search if the voiceQuery is about a local playlist and play only the songs in that playlist
                        val localPlaylists = database.searchPlaylists(searchQuery).first()
                        val exactLocalPlaylist = localPlaylists.firstOrNull {
                            it.playlist.name.equals(searchQuery, ignoreCase = true)
                        }
                        if (exactLocalPlaylist != null) {
                            val playlistSongs = database.playlistSongs(exactLocalPlaylist.playlist.id).first()
                            if (playlistSongs.isNotEmpty()) {
                                return@future MediaItemsWithStartPosition(
                                    playlistSongs.map { it.song.toMediaItem() },
                                    0,
                                    C.TIME_UNSET
                                )
                            }
                        }
                    }

                    val searchResults = mutableListOf<Song>()
                    val limit = context.dataStore.get(AndroidAutoSearchLocalLimitKey, 75)

                    val allLocalSongs = database.searchSongsExtended(searchQuery, limit).first()
                    searchResults.addAll(allLocalSongs)
                    if (!isVoiceSearch && songId.isNotBlank() && searchResults.indexOfFirst { it.id == songId } == -1) {
                        database.song(songId).first()?.let { searchResults.add(it) }
                    }
                    
                    try {
                        val onlineResults = YouTube.search(searchQuery, YouTube.SearchFilter.FILTER_SONG)
                            .getOrNull()
                            ?.items
                            ?.filterIsInstance<SongItem>()
                            ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                            ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                            ?.filter { onlineSong ->
                                !allLocalSongs.any { localSong ->
                                    localSong.id == onlineSong.id ||
                                    (localSong.song.title.equals(onlineSong.title, ignoreCase = true) &&
                                     localSong.artists.any { artist ->
                                         onlineSong.artists.any {
                                             it.name.equals(artist.name, ignoreCase = true)
                                         }
                                     })
                                }
                            } ?: emptyList()

                        onlineResults.forEach { songItem ->
                            try {
                                database.query { insert(songItem.toMediaMetadata()) }
                                database.song(songItem.id).first()?.let { newSong ->
                                    searchResults.add(newSong)
                                }
                            } catch (e: Exception) {
                            }
                        }
                    } catch (e: Exception) {
                        reportException(e)
                    }
                    
                    if (searchResults.isEmpty()) {
                        return@future defaultResult
                    }

                    val selectedSong =
                        if (isVoiceSearch) {    //Check if the voiceQuery is about a specific song
                            val snapshot: List<Song> =
                                synchronized(searchResults) { searchResults.toList() }
                            VoiceSearchMatcher.findBest(searchQuery, snapshot)
                        } else {
                            searchResults.firstOrNull { it.id == songId }
                        }

                    if(context.dataStore.get(AutoRadioQueueKey, true)) {
                        val radioQueue = YouTubeQueue.radio(selectedSong?.toMediaMetadata() ?: return@future defaultResult)
                        val radioStatus = runCatching {
                            withContext(Dispatchers.IO) {
                                radioQueue
                                    .getInitialStatus()
                                    .filterExplicit(context.dataStore.get(HideExplicitKey, false))
                                    .filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                            }
                        }.getOrNull()

                        if (radioStatus != null && radioStatus.items.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                service.adoptQueue(radioQueue, radioStatus.title, radioStatus.items.size) //Used to make the radio queue load more songs when near the end
                            }
                            return@future MediaItemsWithStartPosition(
                                radioStatus.items,
                                radioStatus.items.indexOfFirst { it.mediaId == selectedSong.id }.coerceAtLeast(0),
                                C.TIME_UNSET,
                            )
                        }
                    }

                    val items = listOf(selectedSong?.toMediaItem() ?: return@future defaultResult)
                    withContext(Dispatchers.Main) {
                        service.adoptQueue(
                            ListQueue(
                                title = selectedSong.song.title,
                                items = items,
                            ),
                            title = selectedSong.song.title,
                        )
                    }
                    MediaItemsWithStartPosition(
                        items,
                        0,
                        C.TIME_UNSET
                    )
                }

                MusicService.RADIO -> {
                    val subType = path.getOrNull(1) ?: return@future defaultResult
                    if (subType == "recording" || subType == "recordings") {
                        val recId = path.getOrNull(2) ?: return@future defaultResult
                        val recManager = RadioRecordingManager.getInstance(context)
                        val rec = recManager.recordings.value.find { it.id == recId }
                        if (rec != null) {
                            val mediaItem = MediaItem.Builder()
                                .setMediaId("local:${rec.id}")
                                .setUri(File(rec.filePath).toUri())
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(rec.title)
                                        .setArtist(rec.stationName)
                                        .setSubtitle(rec.stationName)
                                        .setIsPlayable(true)
                                        .setIsBrowsable(false)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                        .build()
                                )
                                .build()
                            MediaItemsWithStartPosition(listOf(mediaItem), 0, C.TIME_UNSET)
                        } else defaultResult
                    } else {
                        val stationId = subType
                        val favs = RadioFavoritesManager(context).getFavorites()
                        var station = favs.find { it.stationuuid == stationId || it.name.equals(stationId, ignoreCase = true) }
                        if (station == null) {
                            val top = runCatching { RadioBrowserClient.getTopClicked(80) }.getOrDefault(emptyList())
                            station = top.find { it.stationuuid == stationId || it.name.equals(stationId, ignoreCase = true) }
                        }
                        if (station == null) {
                            station = RadioFavoritesManager.DEFAULT_STATIONS.find { it.stationuuid == stationId || it.name.equals(stationId, ignoreCase = true) }
                        }
                        if (station == null) {
                            station = runCatching { RadioBrowserClient.getStationByUuid(stationId) }.getOrNull()
                        }
                        if (station == null) {
                            station = runCatching { RadioBrowserClient.searchStations(query = stationId, limit = 1).firstOrNull() }.getOrNull()
                        }
                        if (station != null) {
                            MediaItemsWithStartPosition(
                                listOf(station.toMediaItem()),
                                0,
                                C.TIME_UNSET
                            )
                        } else defaultResult
                    }
                }

                MusicService.TV -> {
                    val channelId = path.lastOrNull() ?: return@future defaultResult
                    val repo = TvChannelsRepository(context)
                    val channel = repo.getAllChannels().find { it.id == channelId || it.id.endsWith(channelId) }
                        ?: repo.getAllChannels().find { it.name.equals(channelId, ignoreCase = true) }
                    if (channel != null) {
                        val resolved = repo.resolveStreamUri(channel) ?: channel.directStreamUrl
                        if (resolved != null) {
                            val streamUrl = if (resolved.startsWith("http")) resolved else "https://www.youtube.com/watch?v=$resolved"
                            val mediaId = if (resolved.startsWith("tv:")) resolved else "tv:$streamUrl"
                            val isHls = streamUrl.contains(".m3u8", ignoreCase = true) || streamUrl.contains("/hls/", ignoreCase = true)
                            val metadata = com.metrolist.music.models.MediaMetadata(
                                id = mediaId,
                                title = channel.name,
                                artists = listOf(com.metrolist.music.models.MediaMetadata.Artist(name = channel.category.displayName, id = null)),
                                duration = -1,
                                thumbnailUrl = channel.artworkUrl,
                            )
                            val mediaItem = metadata.toMediaItem().buildUpon()
                                .setUri(streamUrl.toUri())
                                .apply {
                                    if (isHls) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                                }
                                .build()
                            withContext(Dispatchers.Main) {
                                service.adoptQueue(
                                    ListQueue(
                                        title = "TV: ${channel.name}",
                                        items = listOf(mediaItem),
                                    )
                                )
                            }
                            MediaItemsWithStartPosition(
                                listOf(mediaItem),
                                0,
                                C.TIME_UNSET
                            )
                        } else defaultResult
                    } else defaultResult
                }

                MusicService.DOWNLOADED -> {
                    val downloadedSongs = database.downloadedSongsByCreateDateAsc().first()
                    val songId = path.getOrNull(1)
                    val startIndex = if (songId != null) {
                        downloadedSongs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0
                    } else 0
                    val items = downloadedSongs.map { it.toMediaItem() }
                    if (items.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            service.adoptQueue(
                                ListQueue(
                                    title = context.getString(R.string.downloaded_songs),
                                    items = items,
                                    startIndex = startIndex,
                                ),
                                title = context.getString(R.string.downloaded_songs),
                            )
                        }
                        MediaItemsWithStartPosition(
                            items,
                            startIndex,
                            startPositionMs
                        )
                    } else defaultResult
                }

                MusicService.LOCAL -> {
                    val songId = path.getOrNull(1) ?: return@future defaultResult
                    val localSongs = database.allSongs().first().filter { it.song.isLocal }
                    MediaItemsWithStartPosition(
                        localSongs.map { it.toMediaItem() },
                        localSongs.indexOfFirst { it.id == songId }.takeIf { it != -1 } ?: 0,
                        startPositionMs
                    )
                }

                else -> defaultResult
            }
        }

    private fun drawableUri(
        @DrawableRes id: Int,
    ) = Uri
        .Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(id))
        .appendPath(context.resources.getResourceTypeName(id))
        .appendPath(context.resources.getResourceEntryName(id))
        .build()

    private fun browsableMediaItem(
        id: String,
        title: String,
        subtitle: String?,
        iconUri: Uri?,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
    ) = MediaItem
        .Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setArtworkUri(iconUri)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .setMediaType(mediaType)
                .build(),
        ).build()

    private fun channelToMediaItem(prefix: String, channel: TvChannel): MediaItem =
        MediaItem.Builder()
            .setMediaId("$prefix/${channel.id}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(channel.name)
                    .setSubtitle(channel.description.ifBlank { channel.category.displayName })
                    .setArtworkUri(channel.artworkUrl.takeIf { it.isNotBlank() }?.toUri())
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                    .build()
            )
            .build()

    private fun Song.toMediaItem(path: String, isPlayable: Boolean = true, isBrowsable: Boolean = false): MediaItem {
        return MediaItem
            .Builder()
            .setMediaId("$path/$id")
            .setMediaMetadata(
                 MediaMetadata
                     .Builder()
                     .setTitle(song.title)
                     .setSubtitle(artists.joinToArtistString(getArtistSeparator(context)) {
                         ArtistNameAliases.resolve(it.id, it.name)
                     })
                     .setArtist(artists.joinToArtistString(getArtistSeparator(context)) {
                         ArtistNameAliases.resolve(it.id, it.name)
                     })
                     .setArtworkUri(song.thumbnailUrl?.toUri())
                    .setIsPlayable(isPlayable)
                    .setIsBrowsable(isBrowsable)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            ).build()
    }

    // ── YouTube playlist helpers ─────────────────────────────────────────

    private suspend fun fetchYouTubePlaylistItems(): List<MediaItem> {
        return try {
            withTimeoutOrNull(YT_PLAYLISTS_TIMEOUT_MS) {
                val playlists = YouTube.library("FEmusic_liked_playlists").completed().getOrNull()
                    ?.items
                    ?.filterIsInstance<PlaylistItem>()
                    ?.filterNot { it.id == "SE" }
                    ?: emptyList()
                playlists.map { playlist ->
                    browsableMediaItem(
                        "${MusicService.YOUTUBE_PLAYLIST}/${playlist.id}",
                        playlist.title,
                        playlist.author?.name ?: playlist.songCountText,
                        playlist.thumbnail?.toUri(),
                        MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    )
                }
            } ?: emptyList()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch YouTube playlists for Auto")
            emptyList()
        }
    }

    // ── Spotify playlist helpers ─────────────────────────────────────────

    private suspend fun fetchSpotifyPlaylistItems(): List<MediaItem> {
        if (!SpotifyTokenManager.ensureAuthenticated()) return emptyList()
        return try {
            val playlists = Spotify.myPlaylists(limit = 50).getOrNull()?.items ?: emptyList()
            playlists.map { playlist ->
                browsableMediaItem(
                    "${MusicService.SPOTIFY_PLAYLIST}/${playlist.id}",
                    playlist.name,
                    playlist.owner?.displayName ?: "Spotify",
                    SpotifyMapper.getPlaylistThumbnail(playlist)?.toUri(),
                    MediaMetadata.MEDIA_TYPE_PLAYLIST,
                )
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch Spotify playlists for Auto")
            emptyList()
        }
    }

    private suspend fun fetchSpotifyPlaylistTracks(
        parentId: String,
        playlistId: String,
    ): List<MediaItem> {
        return try {
            // Liked Songs uses a different endpoint than regular playlists
            val tracks = if (playlistId == "liked_songs") {
                val result = Spotify.likedSongs(limit = SPOTIFY_MAX_PLAYLIST_TRACKS)
                    .getOrNull() ?: return emptyList()
                result.items.map { it.track }.filter { !it.isLocal }
            } else {
                val result = Spotify.playlistTracks(playlistId, limit = SPOTIFY_MAX_PLAYLIST_TRACKS)
                    .getOrNull() ?: return emptyList()
                result.items.mapNotNull { it.track?.takeIf { t -> !t.isLocal } }
            }

            val shuffleItem = MediaItem.Builder()
                .setMediaId("$parentId/${MusicService.SHUFFLE_ACTION}")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(context.getString(R.string.shuffle))
                        .setArtworkUri(drawableUri(R.drawable.shuffle))
                        .setIsPlayable(true)
                        .setIsBrowsable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                        .build()
                ).build()

            listOf(shuffleItem) + tracks.map { track ->
                val thumbnail = SpotifyMapper.getTrackThumbnail(track)
                MediaItem.Builder()
                    .setMediaId("$parentId/${track.id}")
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(track.name)
                            .setSubtitle(track.artists.joinToString(", ") { it.name })
                            .setArtist(track.artists.joinToString(", ") { it.name })
                            .setArtworkUri(thumbnail?.toUri())
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    ).build()
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch Spotify playlist tracks for Auto")
            emptyList()
        }
    }

    private suspend fun resolveSpotifyPlaylistForPlayback(
        playlistId: String,
        trackId: String,
        startPositionMs: Long,
    ): MediaItemsWithStartPosition? {
        // Liked Songs uses a different endpoint than regular playlists
        val tracks = try {
            if (playlistId == "liked_songs") {
                Spotify.likedSongs(limit = SPOTIFY_MAX_PLAYLIST_TRACKS)
                    .getOrNull()?.items?.map { it.track }?.filter { !it.isLocal }
            } else {
                Spotify.playlistTracks(playlistId, limit = SPOTIFY_MAX_PLAYLIST_TRACKS)
                    .getOrNull()?.items?.mapNotNull { it.track?.takeIf { t -> !t.isLocal } }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed to fetch Spotify playlist for playback")
            return null
        } ?: return null
        if (tracks.isEmpty()) return null

        val isShuffle = trackId == MusicService.SHUFFLE_ACTION
        val orderedTracks = if (isShuffle) tracks.shuffled() else tracks

        val resolved = withTimeoutOrNull(SPOTIFY_RESOLVE_TIMEOUT_MS) {
            coroutineScope {
                orderedTracks.map { track ->
                    async(Dispatchers.IO) { spotifyMapper.resolveToMediaItem(track)?.let { track.id to it } }
                }.awaitAll().filterNotNull()
            }
        }

        if (resolved.isNullOrEmpty()) {
            Timber.tag(TAG).w("No Spotify tracks resolved for playlist $playlistId")
            return null
        }

        val mediaItems = resolved.map { it.second }
        val targetIndex = if (isShuffle) {
            0
        } else {
            resolved.indexOfFirst { it.first == trackId }.takeIf { it >= 0 } ?: 0
        }

        Timber.tag(TAG).d("Spotify Auto playback: resolved ${mediaItems.size}/${tracks.size} tracks")
        return MediaItemsWithStartPosition(mediaItems, targetIndex, if (isShuffle) C.TIME_UNSET else startPositionMs)
    }
}

internal fun isBrowsableMediaId(mediaId: String): Boolean =
    mediaId == MusicService.ROOT ||
        mediaId == MusicService.HOME ||
        mediaId == "${MusicService.HOME}/recently_played" ||
        mediaId == "${MusicService.HOME}/quick_picks" ||
        mediaId == "${MusicService.HOME}/liked" ||
        mediaId == "${MusicService.HOME}/similar" ||
        mediaId == "${MusicService.HOME}/tv" ||
        mediaId == MusicService.SONG ||
        mediaId == MusicService.ARTIST ||
        mediaId == MusicService.ALBUM ||
        mediaId == MusicService.PLAYLIST ||
        mediaId == MusicService.YOUTUBE_PLAYLIST ||
        mediaId == MusicService.RADIO ||
        mediaId == MusicService.TV ||
        mediaId == "${MusicService.TV}/iptv" ||
        mediaId == "${MusicService.TV}/music" ||
        mediaId == "${MusicService.TV}/news" ||
        mediaId == "${MusicService.TV}/all" ||
        mediaId == MusicService.DOWNLOADED ||
        mediaId == MusicService.LOCAL ||
        mediaId.startsWith("${MusicService.RADIO}/") ||
        mediaId.startsWith("${MusicService.ARTIST}/") ||
        mediaId.startsWith("${MusicService.ALBUM}/") ||
        mediaId.startsWith("${MusicService.PLAYLIST}/") ||
        mediaId.startsWith("${MusicService.YOUTUBE_PLAYLIST}/")

internal fun <T> List<T>.paginate(
    page: Int,
    pageSize: Int,
): List<T> {
    val fromIndex = (page.toLong() * pageSize).coerceAtMost(size.toLong()).toInt()
    val toIndex = (fromIndex.toLong() + pageSize).coerceAtMost(size.toLong()).toInt()
    return subList(fromIndex, toIndex)
}

internal const val MAX_ANDROID_AUTO_PAGE_SIZE = 500

internal data class AndroidAutoPageRequest(
    val offset: Int,
    val limit: Int,
) {
    fun afterLeadingItems(count: Int): AndroidAutoPageRequest {
        val leadingItemsOnPage = (count - offset).coerceIn(0, limit)
        return AndroidAutoPageRequest(
            offset = (offset - count).coerceAtLeast(0),
            limit = limit - leadingItemsOnPage,
        )
    }
}

internal fun androidAutoPageRequest(
    page: Int,
    pageSize: Int,
): AndroidAutoPageRequest {
    val safePage = page.coerceAtLeast(0)
    val safePageSize = pageSize.coerceAtLeast(0)
    val effectivePageSize = safePageSize.coerceAtMost(MAX_ANDROID_AUTO_PAGE_SIZE)
    return AndroidAutoPageRequest(
        offset = (safePage.toLong() * effectivePageSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        limit = effectivePageSize,
    )
}
