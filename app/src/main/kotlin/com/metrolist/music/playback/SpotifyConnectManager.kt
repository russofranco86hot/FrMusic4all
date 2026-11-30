/**
 * FrMusic4all Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.content.Context
import com.metrolist.music.models.MediaMetadata
import com.metrolist.music.utils.SpotifyTokenManager
import com.metrolist.spotify.Spotify
import com.metrolist.spotify.models.SpotifyDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Manages Spotify Connect device discovery and network playback transfer for Amazon Echo,
 * Alexa Multi-Room speaker groups (e.g. "ecoshows"), smart speakers, PCs, and other targets.
 */
object SpotifyConnectManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _isRemotePlaying = MutableStateFlow(false)
    val isRemotePlaying: StateFlow<Boolean> = _isRemotePlaying.asStateFlow()

    private val _connectedDevice = MutableStateFlow<SpotifyDevice?>(null)
    val connectedDevice: StateFlow<SpotifyDevice?> = _connectedDevice.asStateFlow()

    private val _availableDevices = MutableStateFlow<List<SpotifyDevice>>(emptyList())
    val availableDevices: StateFlow<List<SpotifyDevice>> = _availableDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    private var cloudDevicesList = listOf<SpotifyDevice>()
    private var cachedSpotifyUserId: String? = null
    private val authenticatedZeroConfIds = mutableSetOf<String>()

    fun init(context: Context) {
        appContext = context.applicationContext

        // Reactively observe local ZeroConf mDNS devices (Amazon Echo, Alexa groups, etc.)
        scope.launch {
            SpotifyZeroConfDiscovery.discoveredDevices.collect { localMap ->
                mergeAndPublishDevices(cloudDevicesList, localMap.values.toList())

                // Automatically wake newly discovered ZeroConf Echoes via addUser if logged in
                val token = Spotify.accessToken
                val userId = cachedSpotifyUserId
                if (!token.isNullOrBlank() && !userId.isNullOrBlank()) {
                    val unauthed = localMap.values.filter { entry ->
                        val id = entry.device.id
                        id != null && !authenticatedZeroConfIds.contains(id)
                    }
                    if (unauthed.isNotEmpty()) {
                        unauthed.forEach { it.device.id?.let(authenticatedZeroConfIds::add) }
                        SpotifyZeroConfDiscovery.authenticateAllDiscoveredDevices(token, userId)
                        delay(1000)
                        Spotify.getAvailableDevices().onSuccess { devices ->
                            cloudDevicesList = devices
                            mergeAndPublishDevices(
                                cloudDevicesList,
                                SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun normalizeName(name: String): String {
        return name.lowercase()
            .replace("_", " ")
            .replace("-", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun mergeAndPublishDevices(
        cloud: List<SpotifyDevice>,
        localEntries: List<DiscoveredZeroConfDevice>,
    ) {
        val mergedMap = LinkedHashMap<String, SpotifyDevice>()

        // 1. Add cloud devices first (these have official Spotify cloud IDs & real Alexa names / groups)
        for (device in cloud) {
            val isGroup = device.type.equals("CastGroup", ignoreCase = true) ||
                    device.type.equals("AVR", ignoreCase = true) ||
                    SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(device.name)
            val normalizedDevice = if (isGroup) device.copy(type = "CastGroup") else device
            val key = normalizedDevice.id ?: normalizedDevice.name
            mergedMap[key] = normalizedDevice
        }

        val hasRealCloudDevices = cloud.isNotEmpty()

        // 2. Add or enrich with locally discovered devices
        for (entry in localEntries) {
            val localDevice = entry.device
            val matchingCloudKey = mergedMap.entries.firstOrNull { (_, cloudDev) ->
                (localDevice.id != null && cloudDev.id == localDevice.id) ||
                (normalizeName(cloudDev.name) == normalizeName(localDevice.name)) ||
                (!entry.isGenericName && cloudDev.name.isNotBlank() && normalizeName(cloudDev.name).contains(normalizeName(localDevice.name))) ||
                (!entry.isGenericName && localDevice.name.isNotBlank() && normalizeName(localDevice.name).contains(normalizeName(cloudDev.name)))
            }?.key

            if (matchingCloudKey != null) {
                val existing = mergedMap[matchingCloudKey]!!
                val isGroup = existing.type.equals("CastGroup", ignoreCase = true) ||
                        localDevice.type.equals("CastGroup", ignoreCase = true) ||
                        SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(existing.name)
                mergedMap[matchingCloudKey] = existing.copy(
                    type = when {
                        isGroup -> "CastGroup"
                        existing.type.isBlank() -> localDevice.type
                        else -> existing.type
                    }
                )
            } else {
                // If we already have real named devices from Cloud (Spotify or Alexa),
                // skip generic unauthenticated "SpotifyConnect" ZeroConf placeholders
                val hasAlexaCloudDevices = AlexaCastManager.echoDevices.value.isNotEmpty()
                if (entry.isGenericName && (hasRealCloudDevices || hasAlexaCloudDevices)) {
                    continue
                }
                val key = localDevice.id ?: localDevice.name
                mergedMap[key] = localDevice
            }
        }

        // Sort so Multi-Room speaker groups (e.g. "ecoshows") appear first, then alphabetically
        val merged = mergedMap.values.sortedWith(
            compareByDescending<SpotifyDevice> { it.isActive }
                .thenByDescending { it.type.equals("CastGroup", ignoreCase = true) || SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(it.name) }
                .thenBy { it.name.lowercase() }
        )
        _availableDevices.value = merged

        val currentConnected = _connectedDevice.value
        if (_isConnected.value && currentConnected != null) {
            val updated = merged.firstOrNull {
                it.id == currentConnected.id || normalizeName(it.name) == normalizeName(currentConnected.name)
            }
            if (updated != null) {
                _connectedDevice.value = updated.copy(isActive = true)
            }
        }
    }

    fun scanDevices(context: Context? = null) {
        val targetContext = context?.applicationContext ?: appContext
        if (targetContext != null && appContext == null) {
            init(targetContext)
        }

        scope.launch {
            _isScanning.value = true
            try {
                // 1. Start local mDNS ZeroConf discovery for Echo / Alexa devices on Wi-Fi
                targetContext?.let {
                    SpotifyZeroConfDiscovery.startDiscovery(it)
                }

                val authed = SpotifyTokenManager.ensureAuthenticated()
                _isLoggedIn.value = authed
                if (!authed) {
                    mergeAndPublishDevices(
                        emptyList(),
                        SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                    )
                    return@launch
                }

                // Resolve Spotify user ID for ZeroConf addUser handshake
                if (cachedSpotifyUserId.isNullOrBlank()) {
                    cachedSpotifyUserId = Spotify.me().getOrNull()?.id
                }

                // 2. Wake local ZeroConf Echoes via Diffie-Hellman addUser so they register in Spotify Cloud
                val token = Spotify.accessToken
                val userId = cachedSpotifyUserId
                if (!token.isNullOrBlank() && !userId.isNullOrBlank()) {
                    SpotifyZeroConfDiscovery.authenticateAllDiscoveredDevices(token, userId)
                }

                // 3. Fetch cloud-registered devices (real designated names + Multi-Room groups like "ecoshows")
                Spotify.getAvailableDevices().fold(
                    onSuccess = { devices ->
                        cloudDevicesList = devices
                        mergeAndPublishDevices(
                            cloudDevicesList,
                            SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                        )
                        Timber.d("SpotifyConnect: discovered ${devices.size} cloud devices")
                    },
                    onFailure = { err ->
                        Timber.e(err, "SpotifyConnect: failed to get cloud devices")
                        mergeAndPublishDevices(
                            emptyList(),
                            SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                        )
                    }
                )

                // 4. Second cloud poll after ZeroConf addUser handshakes finish waking sleeping Echoes
                delay(1500)
                if (!token.isNullOrBlank() && !userId.isNullOrBlank()) {
                    SpotifyZeroConfDiscovery.authenticateAllDiscoveredDevices(token, userId)
                }
                Spotify.getAvailableDevices().onSuccess { devices ->
                    if (devices.isNotEmpty()) {
                        cloudDevicesList = devices
                        mergeAndPublishDevices(
                            cloudDevicesList,
                            SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                        )
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "SpotifyConnect: error during scan")
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun connectToDevice(
        device: SpotifyDevice,
        currentMedia: MediaMetadata?,
        onLocalPause: (() -> Unit)? = null,
        onSuccess: ((String) -> Unit)? = null,
        onError: ((String) -> Unit)? = null,
    ) {
        val initialDeviceId = device.id ?: return
        scope.launch {
            try {
                val authed = SpotifyTokenManager.ensureAuthenticated()
                if (!authed) {
                    withContext(Dispatchers.Main) {
                        onError?.invoke("Inicia sesión en Amazon Alexa o Spotify para transmitir por red Wi-Fi")
                    }
                    return@launch
                }

                if (cachedSpotifyUserId.isNullOrBlank()) {
                    cachedSpotifyUserId = Spotify.me().getOrNull()?.id
                }

                // 1. Wake up the Echo / speaker group via local ZeroConf addUser over Wi-Fi
                SpotifyZeroConfDiscovery.wakeUpDevice(
                    deviceId = initialDeviceId,
                    deviceName = device.name,
                    accessToken = Spotify.accessToken,
                    userName = cachedSpotifyUserId,
                )

                // 2. Resolve canonical cloud device ID (check cached cloud list first, then at most 2 polls)
                var targetDeviceId = initialDeviceId
                var resolvedDevice = device

                for (attempt in 1..2) {
                    val currentCloud = if (attempt == 1 && cloudDevicesList.isNotEmpty()) {
                        cloudDevicesList
                    } else {
                        Spotify.getAvailableDevices().getOrDefault(emptyList())
                    }
                    if (currentCloud.isNotEmpty()) {
                        cloudDevicesList = currentCloud
                        mergeAndPublishDevices(
                            cloudDevicesList,
                            SpotifyZeroConfDiscovery.discoveredDevices.value.values.toList(),
                        )
                    }
                    val matched = currentCloud.firstOrNull { cloud ->
                        cloud.id == initialDeviceId ||
                        normalizeName(cloud.name) == normalizeName(device.name) ||
                        (device.name.isNotBlank() && normalizeName(cloud.name).contains(normalizeName(device.name))) ||
                        (cloud.name.isNotBlank() && normalizeName(device.name).contains(normalizeName(cloud.name)))
                    }
                    if (matched != null && !matched.id.isNullOrBlank()) {
                        targetDeviceId = matched.id
                        resolvedDevice = matched
                        Timber.d("SpotifyConnect: resolved cloud device_id=${matched.id} (${matched.name}) on attempt $attempt")
                        break
                    }
                    if (attempt == 1) delay(600)
                }

                // 3. Never use Spotify Connect transfer for live Radio or TV streams
                //    (because Spotify Connect would resume an old Spotify song instead of the radio!)
                val isRadioOrLive = currentMedia?.id?.startsWith("radio:") == true ||
                        currentMedia?.id?.startsWith("tv:") == true
                if (isRadioOrLive) {
                    withContext(Dispatchers.Main) {
                        onError?.invoke("RADIO_REQUIRES_ALEXA")
                    }
                    return@launch
                }

                // 4. Resolve track URI if music is currently playing
                var trackUri: String? = null
                if (currentMedia != null) {
                    val registered = SpotifyMetadataRegistry.get(currentMedia.id)
                    if (registered != null) {
                        trackUri = "spotify:track:${registered.id}"
                    } else {
                        val query = "${currentMedia.title} ${currentMedia.artists.firstOrNull()?.name.orEmpty()}".trim()
                        if (query.isNotEmpty()) {
                            val searchResult = Spotify.search(query, listOf("track"), limit = 1).getOrNull()
                            val foundTrack = searchResult?.tracks?.items?.firstOrNull()
                            if (foundTrack != null) {
                                trackUri = "spotify:track:${foundTrack.id}"
                            }
                        }
                    }
                }

                val finalTrackUri = trackUri
                if (currentMedia != null && finalTrackUri == null) {
                    withContext(Dispatchers.Main) {
                        onError?.invoke("TRACK_NOT_IN_SPOTIFY")
                    }
                    return@launch
                }

                Timber.d("SpotifyConnect: transferring playback to device ${resolvedDevice.name} [id=$targetDeviceId]")

                // Always transfer with play = false first so the Echo does NOT resume an old Spotify queue
                val transferResult = Spotify.transferPlayback(targetDeviceId, play = (finalTrackUri == null))

                val result = if (finalTrackUri != null) {
                    delay(250)
                    Timber.d("SpotifyConnect: playing $finalTrackUri on device ${resolvedDevice.name}")
                    Spotify.playTrackOnDevice(targetDeviceId, finalTrackUri)
                } else {
                    transferResult
                }

                result.fold(
                    onSuccess = {
                        _connectedDevice.value = resolvedDevice
                        _isConnected.value = true
                        _isRemotePlaying.value = true
                        withContext(Dispatchers.Main) {
                            onLocalPause?.invoke()
                            onSuccess?.invoke(resolvedDevice.name)
                        }
                        Timber.d("SpotifyConnect: successfully connected to ${resolvedDevice.name}")
                    },
                    onFailure = { err ->
                        Timber.e(err, "SpotifyConnect: transfer failed: ${err.message}")
                        val errorMsg = when {
                            err is Spotify.SpotifyException && err.statusCode == 403 ->
                                "Conecta tu cuenta de Amazon Alexa arriba para transmitir directamente por red Wi-Fi"
                            err is Spotify.SpotifyException && err.statusCode == 404 ->
                                "El Echo aún está despertando en la red. Intenta de nuevo en unos segundos."
                            else ->
                                "No se pudo conectar por red a ${resolvedDevice.name}: ${err.message ?: "error desconocido"}"
                        }
                        withContext(Dispatchers.Main) {
                            onError?.invoke(errorMsg)
                        }
                    }
                )
            } catch (e: Exception) {
                Timber.e(e, "SpotifyConnect: connection error")
                withContext(Dispatchers.Main) {
                    onError?.invoke("Error de conexión por red: ${e.message}")
                }
            }
        }
    }

    fun play() {
        val devId = _connectedDevice.value?.id
        _isRemotePlaying.value = true
        scope.launch {
            Spotify.resumePlayback(devId)
        }
    }

    fun pause() {
        val devId = _connectedDevice.value?.id
        _isRemotePlaying.value = false
        scope.launch {
            Spotify.pausePlayback(devId)
        }
    }

    fun togglePlayPause() {
        if (_isRemotePlaying.value) {
            pause()
        } else {
            play()
        }
    }

    fun clearConnectionSilently() {
        _connectedDevice.value = null
        _isConnected.value = false
        _isRemotePlaying.value = false
    }

    fun disconnect(onResumeLocal: (() -> Unit)? = null) {
        val devId = _connectedDevice.value?.id
        _connectedDevice.value = null
        _isConnected.value = false
        _isRemotePlaying.value = false
        scope.launch {
            try {
                Spotify.pausePlayback(devId)
            } catch (e: Exception) {
                Timber.w(e, "SpotifyConnect: failed to pause remote playback")
            } finally {
                withContext(Dispatchers.Main) {
                    onResumeLocal?.invoke()
                }
            }
        }
    }
}
