/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import com.metrolist.music.models.MediaMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AlexaEchoDevice(
    val deviceId: String,
    val name: String,
    val deviceType: String = "",
    val deviceFamily: String = "ECHO",
    val customerId: String = "",
    val isMultiRoomGroup: Boolean = false,
    val clusterMembers: List<String> = emptyList(),
    val isAudioPlayerSupported: Boolean = true,
    val isOnline: Boolean = true,
    val isActive: Boolean = false,
)

data class AlexaPlaybackState(
    val state: String = "IDLE", // IDLE, PLAYING, PAUSED, STOPPED
    val streamUrl: String? = null,
    val title: String = "",
    val artist: String = "",
    val currentOffsetMs: Long = 0L,
    val durationMs: Long = 0L,
    val activeDeviceId: String? = null,
)

/**
 * Manages network-based Amazon Echo and Multi-Room Speaker Group (e.g. "ecoshows") discovery
 * and playback control via:
 * 1. Direct Amazon Alexa Cloud API (`devices-v2/device`, `behaviors/preview`, `np/command`)
 *    fetching exact user-designated Echo names and Whole Home Audio (WHA) Multi-Room groups.
 * 2. Alexa Custom Skill (AudioPlayer) backend + WebSocket real-time sync.
 */
object AlexaCastManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val PREFS_NAME = "alexa_cast_prefs"
    private const val KEY_BACKEND_URL = "backend_url"
    private const val KEY_LWA_ACCESS_TOKEN = "lwa_access_token"
    private const val KEY_AMAZON_PROFILE_ID = "amazon_profile_id"
    private const val KEY_AMAZON_COOKIES = "amazon_alexa_cookies_v2"
    private const val KEY_AMAZON_CSRF = "amazon_alexa_csrf_v2"
    private const val KEY_ALEXA_HOST = "amazon_alexa_host_v2"
    private const val KEY_CACHED_DEVICES_JSON = "amazon_alexa_devices_json_v2"

    const val ALEXA_APP_USER_AGENT =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 PitanguiBridge/2.2.556530.0-[HARDWARE=iPhone14_7][SOFTWARE=16.6]"

    private const val USER_AGENT = ALEXA_APP_USER_AGENT

    private val ALEXA_API_HOSTS = listOf(
        "https://alexa.amazon.com",
        "https://pitangui.amazon.com",
        "https://layla.amazon.com",
        "https://alexa.amazon.es",
        "https://alexa.amazon.com.mx",
        "https://alexa.amazon.com.br",
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null

    private val _echoDevices = MutableStateFlow<List<AlexaEchoDevice>>(emptyList())
    val echoDevices: StateFlow<List<AlexaEchoDevice>> = _echoDevices.asStateFlow()

    private val _playbackState = MutableStateFlow(AlexaPlaybackState())
    val playbackState: StateFlow<AlexaPlaybackState> = _playbackState.asStateFlow()

    private val _isCasting = MutableStateFlow(false)
    val isCasting: StateFlow<Boolean> = _isCasting.asStateFlow()

    private val _isRemotePlaying = MutableStateFlow(false)
    val isRemotePlaying: StateFlow<Boolean> = _isRemotePlaying.asStateFlow()

    private val _activeDevice = MutableStateFlow<AlexaEchoDevice?>(null)
    val activeDevice: StateFlow<AlexaEchoDevice?> = _activeDevice.asStateFlow()

    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    var onRemoteNextRequested: (() -> Unit)? = null
    var onRemotePrevRequested: (() -> Unit)? = null

    fun isConfigured(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadCachedDevicesIfNeeded(context)
        val cookies = getStoredCookies(context)
        val hasCookies = hasRealAuthCookie(cookies)
        val hasBackend = !prefs.getString(KEY_BACKEND_URL, null).isNullOrBlank()
        _isLoggedIn.value = (hasCookies && _echoDevices.value.isNotEmpty()) || hasBackend
        return _isLoggedIn.value
    }

    private fun hasRealAuthCookie(cookieHeader: String): Boolean {
        if (cookieHeader.isBlank()) return false
        return cookieHeader.contains("at-main=") ||
            cookieHeader.contains("sess-at-main=") ||
            cookieHeader.contains("at-acb") ||
            cookieHeader.contains("sess-at-acb")
    }

    private fun deduplicateCookies(vararg cookieStrings: String): String {
        val map = LinkedHashMap<String, String>()
        for (raw in cookieStrings) {
            if (raw.isBlank()) continue
            for (part in raw.split(";")) {
                val trimmed = part.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx > 0) {
                    val key = trimmed.substring(0, eqIdx).trim()
                    val value = trimmed.substring(eqIdx + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty() && value != "\"\"") {
                        map[key] = value
                    }
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun getCookiesForHost(context: Context, host: String): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_AMAZON_COOKIES, "").orEmpty()
        return try {
            val cm = CookieManager.getInstance()
            val cHost = cm.getCookie(host).orEmpty()
            val cAmazon = cm.getCookie("https://www.amazon.com").orEmpty()
            val cAlexa = cm.getCookie("https://alexa.amazon.com").orEmpty()
            deduplicateCookies(stored, cAmazon, cAlexa, cHost)
        } catch (_: Exception) {
            deduplicateCookies(stored)
        }
    }

    private fun loadCachedDevicesIfNeeded(context: Context) {
        if (_echoDevices.value.isNotEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawJson = prefs.getString(KEY_CACHED_DEVICES_JSON, null) ?: return
        try {
            val json = JSONObject(rawJson)
            val arr = json.optJSONArray("devices") ?: return
            val parsed = parseDirectAlexaDevicesJson(arr)
            if (parsed.isNotEmpty()) {
                _echoDevices.value = parsed
            }
        } catch (_: Exception) {}
    }

    /**
     * Called directly by `AlexaWebViewLoginDialog` when the WebView loads `/api/devices-v2/device`
     * so we immediately capture and persist the user's real Echo devices and Multi-Room groups.
     */
    fun onWebViewDevicesJsonReceived(
        context: Context,
        rawJson: String,
        host: String,
        cookieHeader: String,
    ): Boolean {
        return try {
            val cleanJson = rawJson.trim()
            if (!cleanJson.startsWith("{")) return false
            val json = JSONObject(cleanJson)
            val devicesArr = json.optJSONArray("devices") ?: return false
            val parsed = parseDirectAlexaDevicesJson(devicesArr)
            if (parsed.isEmpty()) return false

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().apply {
                putString(KEY_CACHED_DEVICES_JSON, cleanJson)
                putString(KEY_ALEXA_HOST, host)
                apply()
            }
            saveAmazonCookies(context, cookieHeader, host)
            val activeId = _activeDevice.value?.deviceId
            _echoDevices.value = parsed.map { it.copy(isActive = it.deviceId == activeId) }
            _isLoggedIn.value = true
            Timber.i("AlexaCastManager: loaded ${parsed.size} Echo devices/groups directly from WebView")
            true
        } catch (e: Exception) {
            Timber.w(e, "AlexaCastManager: failed parsing WebView devices JSON")
            false
        }
    }

    fun getBackendUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_BACKEND_URL, "")?.trimEnd('/') ?: ""
    }

    fun getStoredCookies(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_AMAZON_COOKIES, "").orEmpty()

        return try {
            val cm = CookieManager.getInstance()
            val c1 = cm.getCookie("https://alexa.amazon.com").orEmpty()
            val c2 = cm.getCookie("https://www.amazon.com").orEmpty()
            val c3 = cm.getCookie("https://pitangui.amazon.com").orEmpty()
            val c4 = cm.getCookie("https://layla.amazon.com").orEmpty()
            val combined = deduplicateCookies(stored, c2, c1, c3, c4)
            if (hasRealAuthCookie(combined)) {
                prefs.edit().putString(KEY_AMAZON_COOKIES, combined).apply()
                combined
            } else {
                ""
            }
        } catch (_: Exception) {
            if (hasRealAuthCookie(stored)) stored else ""
        }
    }

    fun saveAmazonCookies(context: Context, cookieHeader: String, preferredHost: String? = null) {
        val cleanCookies = deduplicateCookies(cookieHeader)
        val csrf = extractCsrfFromCookie(cleanCookies)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString(KEY_AMAZON_COOKIES, cleanCookies)
            if (!csrf.isNullOrBlank()) putString(KEY_AMAZON_CSRF, csrf)
            if (!preferredHost.isNullOrBlank()) putString(KEY_ALEXA_HOST, preferredHost)
            apply()
        }
        _isLoggedIn.value = hasRealAuthCookie(cleanCookies)
    }

    fun logout(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        _isLoggedIn.value = false
        _echoDevices.value = emptyList()
        _activeDevice.value = null
        _isCasting.value = false
        try {
            CookieManager.getInstance().removeAllCookies(null)
        } catch (_: Exception) {}
    }

    private fun extractCsrfFromCookie(cookieHeader: String): String? {
        val regex = Regex("(?:^|;\\s*)csrf=([^;\\s]+)")
        return regex.find(cookieHeader)?.groupValues?.getOrNull(1)
    }

    fun setBackendConfig(
        context: Context,
        backendUrl: String,
        lwaAccessToken: String? = null,
        amazonProfileId: String? = null,
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString(KEY_BACKEND_URL, backendUrl.trimEnd('/'))
            if (lwaAccessToken != null) putString(KEY_LWA_ACCESS_TOKEN, lwaAccessToken)
            if (amazonProfileId != null) putString(KEY_AMAZON_PROFILE_ID, amazonProfileId)
            apply()
        }
        connectWebSocket(context)
    }

    /**
     * Launches Login with Amazon (LWA) OAuth2 authorization in the browser.
     */
    fun startLoginWithAmazon(context: Context, clientId: String, redirectUri: String) {
        val encodedRedirect = URLEncoder.encode(redirectUri, "UTF-8")
        val encodedScope = URLEncoder.encode("profile", "UTF-8")
        val authUrl = "https://www.amazon.com/ap/oa" +
                "?client_id=$clientId" +
                "&scope=$encodedScope" +
                "&response_type=token" +
                "&redirect_uri=$encodedRedirect"

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.startActivity(intent)
    }

    /**
     * Connects to the Node.js WebSocket bridge (/ws/alexa) for real-time state & progress bar sync.
     */
    fun connectWebSocket(context: Context) {
        val baseUrl = getBackendUrl(context)
        if (baseUrl.isBlank()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val profileId = prefs.getString(KEY_AMAZON_PROFILE_ID, "default_user") ?: "default_user"

        val wsUrl = baseUrl
            .replaceFirst("^https://".toRegex(), "wss://")
            .replaceFirst("^http://".toRegex(), "ws://") +
                "/ws/alexa?profileId=${URLEncoder.encode(profileId, "UTF-8")}"

        webSocket?.cancel()
        val request = Request.Builder().url(wsUrl).build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    val type = json.optString("type")

                    json.optJSONObject("playbackState")?.let { pb ->
                        val stateStr = pb.optString("state", "IDLE")
                        _playbackState.value = AlexaPlaybackState(
                            state = stateStr,
                            streamUrl = pb.optString("streamUrl").takeIf { it.isNotBlank() },
                            title = pb.optString("title"),
                            artist = pb.optString("artist"),
                            currentOffsetMs = pb.optLong("currentOffsetMs", pb.optLong("offsetInMilliseconds", 0L)),
                            durationMs = pb.optLong("durationMs", 0L),
                            activeDeviceId = pb.optString("activeDeviceId").takeIf { it.isNotBlank() },
                        )
                        _isCasting.value = (stateStr == "PLAYING" || stateStr == "PAUSED")
                    }

                    json.optJSONArray("devices")?.let { arr ->
                        _echoDevices.value = parseDevicesArray(arr)
                    }

                    when (type) {
                        "REMOTE_NEXT_REQUESTED", "PLAYBACK_NEARLY_FINISHED" -> {
                            onRemoteNextRequested?.invoke()
                        }
                        "REMOTE_PREV_REQUESTED" -> {
                            onRemotePrevRequested?.invoke()
                        }
                    }
                } catch (e: Exception) {
                    Timber.e(e, "AlexaCastManager: error parsing WebSocket message")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Timber.w(t, "AlexaCastManager: WebSocket disconnected")
            }
        })
    }

    /**
     * Fetches the user's real designated Amazon Echo devices AND Multi-Room Speaker Groups
     * (such as "ecoshows", deviceFamily == "WHA") over the network.
     */
    fun fetchDevices(context: Context) {
        loadCachedDevicesIfNeeded(context)
        val cookies = getStoredCookies(context)
        val baseUrl = getBackendUrl(context)
        if (cookies.isBlank() && baseUrl.isBlank()) {
            _isLoggedIn.value = false
            return
        }

        scope.launch {
            _isScanning.value = true
            try {
                // 1. Direct Amazon Alexa Cloud API (`devices-v2/device`)
                if (cookies.isNotBlank()) {
                    val directDevices = fetchDirectAlexaDevices(context, cookies)
                    if (directDevices.isNotEmpty()) {
                        val activeId = _activeDevice.value?.deviceId
                        _echoDevices.value = directDevices.map {
                            it.copy(isActive = it.deviceId == activeId)
                        }
                        _isLoggedIn.value = true
                        Timber.i("AlexaCastManager: fetched ${directDevices.size} devices/groups from Amazon Alexa Cloud")
                        return@launch
                    } else if (_echoDevices.value.isEmpty() && baseUrl.isBlank()) {
                        _isLoggedIn.value = false
                    }
                }

                // 2. Fallback to Custom Skill Backend if configured
                if (baseUrl.isNotBlank()) {
                    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val token = prefs.getString(KEY_LWA_ACCESS_TOKEN, "") ?: ""
                    val profileId = prefs.getString(KEY_AMAZON_PROFILE_ID, "default_user") ?: "default_user"

                    val req = Request.Builder()
                        .url("$baseUrl/api/alexa/devices")
                        .apply {
                            if (token.isNotBlank()) header("Authorization", "Bearer $token")
                            header("X-Amazon-Profile-Id", profileId)
                        }
                        .get()
                        .build()

                    httpClient.newCall(req).execute().use { res ->
                        if (res.isSuccessful) {
                            val body = res.body?.string().orEmpty()
                            val json = JSONObject(body)
                            json.optJSONArray("devices")?.let { arr ->
                                _echoDevices.value = parseDevicesArray(arr)
                                if (_echoDevices.value.isNotEmpty()) {
                                    _isLoggedIn.value = true
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "AlexaCastManager: failed to fetch Alexa devices")
            } finally {
                _isScanning.value = false
            }
        }
    }

    private fun fetchDirectAlexaDevices(context: Context, cookieHeader: String): List<AlexaEchoDevice> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedHost = prefs.getString(KEY_ALEXA_HOST, null)
        val hostsToTry = buildList {
            if (!savedHost.isNullOrBlank()) add(savedHost)
            ALEXA_API_HOSTS.forEach { if (!contains(it)) add(it) }
        }

        for (host in hostsToTry) {
            try {
                val hostCookies = getCookiesForHost(context, host).ifBlank { cookieHeader }
                val req = Request.Builder()
                    .url("$host/api/devices-v2/device?cached=true")
                    .header("Cookie", hostCookies)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json; charset=utf-8")
                    .header("Accept-Language", "es-US,es;q=0.9,en-US;q=0.8")
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { res ->
                    // Save csrf cookie if sent in Set-Cookie response headers
                    val setCookies = res.headers("Set-Cookie")
                    for (sc in setCookies) {
                        val csrf = extractCsrfFromCookie(sc)
                        if (!csrf.isNullOrBlank()) {
                            prefs.edit().putString(KEY_AMAZON_CSRF, csrf).apply()
                        }
                    }

                    if (res.isSuccessful) {
                        val body = res.body?.string().orEmpty().trim()
                        if (body.startsWith("{")) {
                            val json = JSONObject(body)
                            val devicesArr = json.optJSONArray("devices")
                            if (devicesArr != null && devicesArr.length() > 0) {
                                val parsed = parseDirectAlexaDevicesJson(devicesArr)
                                if (parsed.isNotEmpty()) {
                                    prefs.edit().apply {
                                        putString(KEY_ALEXA_HOST, host)
                                        putString(KEY_CACHED_DEVICES_JSON, body)
                                        apply()
                                    }
                                    return parsed
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "AlexaCastManager: failed querying $host/api/devices-v2/device")
            }
        }
        return emptyList()
    }

    private fun parseDirectAlexaDevicesJson(arr: JSONArray): List<AlexaEchoDevice> {
        val result = mutableListOf<AlexaEchoDevice>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val serial = obj.optString("serialNumber")
            val accountName = obj.optString("accountName").trim()
            val deviceType = obj.optString("deviceType")
            val family = obj.optString("deviceFamily", "ECHO")
            val customerId = obj.optString("deviceOwnerCustomerId")
            val online = obj.optBoolean("online", true)

            if (serial.isBlank() || accountName.isBlank()) continue

            // Skip virtual mobile phone app entries ("This Device", "VOX", Alexa mobile apps)
            if (family.equals("VOX", ignoreCase = true) ||
                family.equals("MSHOP", ignoreCase = true) ||
                accountName.contains("This Device", ignoreCase = true) ||
                accountName.contains("Alexa App", ignoreCase = true)
            ) {
                continue
            }

            // Parse clusterMembers for Multi-Room Music speaker groups (deviceFamily == "WHA", e.g. "ecoshows")
            val clusterMembersList = mutableListOf<String>()
            val clusterArr = obj.optJSONArray("clusterMembers")
            if (clusterArr != null) {
                for (j in 0 until clusterArr.length()) {
                    val memberSerial = clusterArr.optString(j)
                    if (memberSerial.isNotBlank()) clusterMembersList.add(memberSerial)
                }
            }

            val isMultiRoom = family.equals("WHA", ignoreCase = true) ||
                    clusterMembersList.isNotEmpty() ||
                    SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(accountName)

            // Check capabilities for audio playback
            val capsArr = obj.optJSONArray("capabilities")
            var hasAudio = isMultiRoom ||
                    family.equals("ECHO", ignoreCase = true) ||
                    family.equals("KNIGHT", ignoreCase = true) || // Echo Show!
                    family.equals("ROOK", ignoreCase = true) ||   // Echo Spot / Dot!
                    family.equals("BOSE", ignoreCase = true) ||
                    family.equals("SONOS", ignoreCase = true)

            if (!hasAudio && capsArr != null) {
                for (k in 0 until capsArr.length()) {
                    val cap = capsArr.optString(k)
                    if (cap == "AUDIO_PLAYER" || cap == "MUSIC_SKILL" || cap == "SALMON") {
                        hasAudio = true
                        break
                    }
                }
            }

            if (!hasAudio) continue

            result.add(
                AlexaEchoDevice(
                    deviceId = serial,
                    name = accountName,
                    deviceType = deviceType,
                    deviceFamily = family,
                    customerId = customerId,
                    isMultiRoomGroup = isMultiRoom,
                    clusterMembers = clusterMembersList,
                    isAudioPlayerSupported = true,
                    isOnline = online,
                    isActive = false,
                )
            )
        }

        // Sort so Multi-Room speaker groups (e.g. "ecoshows") appear first, then Echoes alphabetically
        return result.sortedWith(
            compareByDescending<AlexaEchoDevice> { it.isMultiRoomGroup }
                .thenByDescending { it.isOnline }
                .thenBy { it.name.lowercase() }
        )
    }

    /**
     * Resolves an Echo or Multi-Room group by name (fetching from Amazon Alexa Cloud if needed)
     * and casts the given media (including live Radio stations) over the network.
     */
    fun castByEchoName(
        context: Context,
        echoNameHint: String?,
        media: MediaMetadata?,
        streamUrl: String? = null,
        offsetMs: Long = 0L,
        onLocalPause: (() -> Unit)? = null,
        onNeedLogin: (() -> Unit)? = null,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        scope.launch {
            loadCachedDevicesIfNeeded(context)
            var currentList = _echoDevices.value
            if (currentList.isEmpty()) {
                val cookies = getStoredCookies(context)
                if (cookies.isNotBlank()) {
                    currentList = fetchDirectAlexaDevices(context, cookies)
                    if (currentList.isNotEmpty()) {
                        _echoDevices.value = currentList
                        _isLoggedIn.value = true
                    }
                }
            }

            val hint = echoNameHint?.trim().orEmpty()
            val matched = if (hint.isNotBlank()) {
                currentList.firstOrNull {
                    it.name.equals(hint, ignoreCase = true) ||
                    it.name.lowercase().contains(hint.lowercase()) ||
                    hint.lowercase().contains(it.name.lowercase())
                }
            } else null

            val target = matched
                ?: _activeDevice.value
                ?: currentList.firstOrNull { !it.isMultiRoomGroup && it.isOnline }
                ?: currentList.firstOrNull()

            if (target == null) {
                _isLoggedIn.value = false
                withContext(Dispatchers.Main) {
                    if (onNeedLogin != null) {
                        onNeedLogin.invoke()
                    } else {
                        onResult?.invoke(false, "Inicia sesión en Amazon Alexa para transmitir Radio en vivo a tu Echo")
                    }
                }
                return@launch
            }

            castToEchoOrGroup(
                context = context,
                targetDevice = target,
                media = media,
                streamUrl = streamUrl,
                offsetMs = offsetMs,
                onLocalPause = onLocalPause,
                onResult = onResult,
            )
        }
    }

    /**
     * Casts/plays the current media over the network (Wi-Fi / Cloud — NEVER Bluetooth!)
     * to the selected Amazon Echo or Multi-Room Speaker Group (e.g. "ecoshows").
     */
    fun castToEchoOrGroup(
        context: Context,
        targetDevice: AlexaEchoDevice,
        media: MediaMetadata?,
        streamUrl: String? = null,
        offsetMs: Long = 0L,
        onLocalPause: (() -> Unit)? = null,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        scope.launch {
            val isRadio = media?.id?.startsWith("radio:") == true ||
                    media?.id?.startsWith("tv:") == true

            // If casting Radio, clear any active Spotify Connect session without sending a racing pause command
            if (isRadio && SpotifyConnectManager.isConnected.value) {
                SpotifyConnectManager.clearConnectionSilently()
            }

            // 1. If playing music (non-radio) and Spotify Connect has this device/group available,
            //    try Spotify Connect first for lossless/direct sync
            if (!isRadio && SpotifyConnectManager.isLoggedIn.value) {
                val matchingSpotifyDevice = SpotifyConnectManager.availableDevices.value.firstOrNull { sp ->
                    sp.name.equals(targetDevice.name, ignoreCase = true) ||
                    sp.name.lowercase().contains(targetDevice.name.lowercase()) ||
                    targetDevice.name.lowercase().contains(sp.name.lowercase())
                }
                if (matchingSpotifyDevice != null) {
                    SpotifyConnectManager.connectToDevice(
                        device = matchingSpotifyDevice,
                        currentMedia = media,
                        onLocalPause = onLocalPause,
                        onSuccess = { name ->
                            markDeviceActive(targetDevice)
                            onResult?.invoke(true, "Reproduciendo en $name")
                        },
                        onError = { _ ->
                            // Fall through to direct Amazon Alexa Cloud command
                            scope.launch {
                                executeDirectAlexaCloudPlay(context, targetDevice, media, streamUrl, offsetMs, onLocalPause, onResult)
                            }
                        }
                    )
                    return@launch
                }
            }

            // 2. Execute direct Amazon Alexa Cloud Network Playback
            executeDirectAlexaCloudPlay(context, targetDevice, media, streamUrl, offsetMs, onLocalPause, onResult)
        }
    }

    private suspend fun executeDirectAlexaCloudPlay(
        context: Context,
        targetDevice: AlexaEchoDevice,
        media: MediaMetadata?,
        streamUrl: String?,
        offsetMs: Long,
        onLocalPause: (() -> Unit)?,
        onResult: ((Boolean, String) -> Unit)?,
    ) {
        val cookies = getStoredCookies(context)
        if (cookies.isNotBlank()) {
            val ok = sendDirectAlexaPlayCommand(context, cookies, targetDevice, media, streamUrl)
            withContext(Dispatchers.Main) {
                if (ok) {
                    markDeviceActive(targetDevice)
                    onLocalPause?.invoke()
                    val label = if (targetDevice.isMultiRoomGroup) {
                        "grupo Multi-Room «${targetDevice.name}»"
                    } else {
                        targetDevice.name
                    }
                    onResult?.invoke(true, "Reproduciendo por red en $label")
                } else {
                    onResult?.invoke(false, "No se pudo iniciar la reproducción en ${targetDevice.name}")
                }
            }
            return
        }

        // 3. Fallback to Custom Skill Backend if configured
        if (!streamUrl.isNullOrBlank() && getBackendUrl(context).isNotBlank()) {
            playStreamOnEcho(
                context = context,
                streamUrl = streamUrl,
                media = media,
                deviceId = targetDevice.deviceId,
                offsetMs = offsetMs,
            ) { ok, msg ->
                if (ok) {
                    markDeviceActive(targetDevice)
                    onLocalPause?.invoke()
                }
                onResult?.invoke(ok, msg)
            }
            return
        }

        withContext(Dispatchers.Main) {
            onResult?.invoke(false, "Inicia sesión en Amazon Alexa para transmitir por red Wi-Fi")
        }
    }

    private fun markDeviceActive(device: AlexaEchoDevice) {
        _activeDevice.value = device.copy(isActive = true)
        _isCasting.value = true
        _isRemotePlaying.value = true
        _echoDevices.value = _echoDevices.value.map {
            it.copy(isActive = it.deviceId == device.deviceId)
        }
    }

    private data class TuneInResolvedStation(
        val guideId: String?,
        val canonicalTitle: String,
        val voiceQuery: String,
    )

    private data class TuneInCandidate(
        val guideId: String,
        val text: String,
        val subtext: String,
        var score: Int,
    )

    @Volatile
    private var cachedBuenosAiresStations: List<TuneInCandidate>? = null

    private fun getBuenosAiresDirectoryStations(): List<TuneInCandidate> {
        cachedBuenosAiresStations?.let { return it }
        return try {
            val req = Request.Builder()
                .url("https://opml.radiotime.com/Browse.ashx?id=r100533&render=json")
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return emptyList()
                val root = JSONObject(res.body?.string().orEmpty())
                val body = root.optJSONArray("body") ?: return emptyList()
                val list = mutableListOf<TuneInCandidate>()
                for (i in 0 until body.length()) {
                    val section = body.optJSONObject(i) ?: continue
                    val children = section.optJSONArray("children")
                    if (children != null) {
                        for (j in 0 until children.length()) {
                            val item = children.optJSONObject(j) ?: continue
                            val gId = item.optString("guide_id")
                            if (gId.startsWith("s")) {
                                list.add(
                                    TuneInCandidate(
                                        guideId = gId,
                                        text = item.optString("text").trim(),
                                        subtext = item.optString("subtext").trim(),
                                        score = 0,
                                    )
                                )
                            }
                        }
                    } else {
                        val gId = section.optString("guide_id")
                        if (gId.startsWith("s")) {
                            list.add(
                                TuneInCandidate(
                                    guideId = gId,
                                    text = section.optString("text").trim(),
                                    subtext = section.optString("subtext").trim(),
                                    score = 0,
                                )
                            )
                        }
                    }
                }
                if (list.isNotEmpty()) {
                    cachedBuenosAiresStations = list
                }
                list
            }
        } catch (e: Exception) {
            Timber.w(e, "AlexaCastManager: failed to load Buenos Aires TuneIn directory")
            emptyList()
        }
    }

    private fun stripAccents(input: String): String =
        java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")

    private fun extractStreamTokens(url: String): Set<String> {
        if (url.isBlank()) return emptySet()
        val lower = url.lowercase()
        val genericTokens = setOf(
            "http", "https", "www", "com", "net", "org", "ar", "br", "cl", "uy", "mx", "es", "us",
            "stream", "streaming", "live", "radio", "radios", "audio", "hls", "main", "m3u8", "mp3",
            "aac", "ogg", "pls", "listen", "play", "player", "playerservices", "streamtheworld",
            "api", "livestream", "redirect", "icecast", "shoutcast", "cdn", "cdnrad", "edge", "apps",
            "playlist", "tunein", "radiotime", "opml", "tune", "ashx", "dist", "tgt", "maxservers",
            "partnertok", "gdpr", "telecentro", "gtlc", "instream", "shockmedia", "gostreaming",
        )
        return lower
            .substringBefore("?")
            .split(Regex("[^a-z0-9]+"))
            .map { it.removeSuffix("aac").removeSuffix("mp3").removeSuffix("hls") }
            .filter { it.length >= 3 && it !in genericTokens && !it.all { ch -> ch.isDigit() } }
            .toSet()
    }

    /**
     * Resolves the exact TuneIn station `guide_id` (e.g. "s320726" for D-Sports Radio 103.1,
     * "s9031" for La UNO 103.1, "s25151" for Radio Mitre 790) by querying TuneIn's RadioTime
     * directory, scoring core station name tokens (rejecting stations that only share a frequency),
     * and verifying the candidate's actual audio stream URL via `Tune.ashx`.
     */
    private fun resolveTuneInStation(
        media: MediaMetadata?,
        streamUrl: String?,
    ): TuneInResolvedStation {
        val rawTitle = media?.title?.trim().orEmpty()
        val locationHint = media?.album?.title?.trim().orEmpty() // e.g. "Buenos Aires, Argentina" or "Argentina"
        val effectiveStreamUrl = (streamUrl ?: media?.id?.removePrefix("radio:")).orEmpty().trim()

        if (rawTitle.isBlank()) {
            return TuneInResolvedStation(null, "música", "música")
        }

        // Preserve text inside parentheses and after hyphens (do NOT strip station names or frequencies!)
        val cleanedTitle = rawTitle
            .replace(Regex("^[^\\p{L}\\p{N}]+"), "")
            .replace(Regex("\\[[^]]*]"), " ")
            .replace(Regex("\\b(\\d+\\s*kbps|mp3|aac\\+?|hls|ogg|online|en vivo|live\\s*stream)\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[()\\-|/]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { rawTitle }

        val normTitle = stripAccents(cleanedTitle).lowercase()
        val normLocation = stripAccents(locationHint).lowercase()
        val normStream = effectiveStreamUrl.lowercase()
        val frequency = Regex("\\b(\\d{2,3}\\.\\d|\\d{3,4})\\b").find(cleanedTitle)?.value
        val isArgentina = normLocation.contains("argentina") || normTitle.contains("argentina") || normStream.contains(".ar")

        // Check well-known flagship stations first for instant, 100% deterministic resolution
        when {
            normTitle.contains("dsports") || normTitle.contains("d sports") || normTitle.contains("d-sports") ||
                normTitle.contains("directv sports") || normStream.contains("dsportsradio") -> {
                return TuneInResolvedStation(
                    guideId = "s320726",
                    canonicalTitle = "D-Sports Radio 103.1",
                    voiceQuery = "D-Sports Radio 103.1",
                )
            }
            (normTitle.contains("la uno") || normTitle.contains("radio uno")) &&
                (frequency == "103.1" || normStream.contains("/uno")) -> {
                return TuneInResolvedStation(
                    guideId = "s9031",
                    canonicalTitle = "La UNO 103.1",
                    voiceQuery = "La UNO 103.1 Buenos Aires",
                )
            }
            normStream.contains("radiomitre") || (normTitle.contains("mitre") && (frequency == "790" || !normTitle.contains("cordoba"))) -> {
                return TuneInResolvedStation(
                    guideId = "s25151",
                    canonicalTitle = "Radio Mitre 790",
                    voiceQuery = "Radio Mitre Buenos Aires",
                )
            }
            normStream.contains("/la100") || (normTitle.contains("la 100") && (frequency == "99.9" || isArgentina)) -> {
                return TuneInResolvedStation(
                    guideId = "s6984",
                    canonicalTitle = "La 100 99.9",
                    voiceQuery = "La 100 Buenos Aires",
                )
            }
            normStream.contains("aspen1023") || (normTitle.contains("aspen") && (frequency == "102.3" || isArgentina)) -> {
                return TuneInResolvedStation(
                    guideId = "s25905",
                    canonicalTitle = "Aspen 102.3",
                    voiceQuery = "Aspen 102.3 Buenos Aires",
                )
            }
            normStream.contains("latinatvhls") || (normTitle.contains("latina") && (frequency == "101.1" || isArgentina)) -> {
                return TuneInResolvedStation(
                    guideId = "s338395",
                    canonicalTitle = "Radio Latina 101.1",
                    voiceQuery = "Radio Latina 101.1 Buenos Aires",
                )
            }
            normTitle.contains("rock and pop") || normTitle.contains("rock & pop") -> {
                return TuneInResolvedStation(
                    guideId = "s2560",
                    canonicalTitle = "FM Rock and Pop 95.9",
                    voiceQuery = "FM Rock and Pop 95.9 Buenos Aires",
                )
            }
            normTitle.contains("continental") && (frequency == "590" || isArgentina) -> {
                return TuneInResolvedStation(
                    guideId = "s25844",
                    canonicalTitle = "Radio Continental 590",
                    voiceQuery = "Radio Continental 590 Buenos Aires",
                )
            }
            normTitle.contains("rivadavia") && (frequency == "630" || !normTitle.contains("rosario")) -> {
                return TuneInResolvedStation(
                    guideId = "s104261",
                    canonicalTitle = "Radio Rivadavia 630",
                    voiceQuery = "Radio Rivadavia 630 Buenos Aires",
                )
            }
            normTitle.contains("del plata") && (frequency == "1030" || isArgentina) -> {
                return TuneInResolvedStation(
                    guideId = "s25853",
                    canonicalTitle = "Radio del Plata 1030",
                    voiceQuery = "Radio del Plata 1030 Buenos Aires",
                )
            }
            normTitle.contains("disney") && (frequency == "94.3" || isArgentina) -> {
                return TuneInResolvedStation(
                    guideId = "s13659",
                    canonicalTitle = "Radio Disney Argentina 94.3",
                    voiceQuery = "Radio Disney Argentina 94.3",
                )
            }
            (normTitle.contains("los 40") || normTitle.contains("los40")) && (frequency == "105.5" || isArgentina) -> {
                return TuneInResolvedStation(
                    guideId = "s24998",
                    canonicalTitle = "Los 40 Argentina 105.5",
                    voiceQuery = "Los 40 Argentina 105.5",
                )
            }
            normTitle.contains("metro") && frequency == "95.1" -> {
                return TuneInResolvedStation(
                    guideId = "s25987",
                    canonicalTitle = "METRO POWER HITS 95.1",
                    voiceQuery = "Metro 95.1 Buenos Aires",
                )
            }
            normTitle.contains("nacional rock") || (normTitle.contains("nacional") && frequency == "93.7") -> {
                return TuneInResolvedStation(
                    guideId = "s112745",
                    canonicalTitle = "93.7 Nacional Rock",
                    voiceQuery = "93.7 Nacional Rock Buenos Aires",
                )
            }
            normTitle.contains("nacional clasica") || (normTitle.contains("nacional") && frequency == "96.7") -> {
                return TuneInResolvedStation(
                    guideId = "s16192",
                    canonicalTitle = "Nacional Clásica FM 96.7",
                    voiceQuery = "Nacional Clásica FM 96.7",
                )
            }
            normTitle.contains("nacional folklorica") || (normTitle.contains("nacional") && frequency == "98.7") -> {
                return TuneInResolvedStation(
                    guideId = "s50428",
                    canonicalTitle = "Nacional Folklórica FM 98.7",
                    voiceQuery = "Nacional Folklórica FM 98.7",
                )
            }
            normTitle.contains("radio nacional") && (frequency == "870" || (!normTitle.contains("cordoba") && isArgentina)) -> {
                return TuneInResolvedStation(
                    guideId = "s44800",
                    canonicalTitle = "Radio Nacional Argentina 870",
                    voiceQuery = "Radio Nacional Argentina 870",
                )
            }
            normTitle.contains("cadena 3") -> {
                return TuneInResolvedStation(
                    guideId = "s13665",
                    canonicalTitle = "Cadena 3 FM",
                    voiceQuery = "Cadena 3 Argentina",
                )
            }
            normTitle.contains("cooperativa") && frequency == "770" -> {
                return TuneInResolvedStation(
                    guideId = "s101604",
                    canonicalTitle = "Radio Cooperativa 770",
                    voiceQuery = "Radio Cooperativa 770 Buenos Aires",
                )
            }
            (normTitle.contains("la 990") || normTitle.contains("splendid")) && (frequency == "990" || isArgentina) -> {
                return TuneInResolvedStation(
                    guideId = "s13681",
                    canonicalTitle = "La 990",
                    voiceQuery = "La 990 Buenos Aires",
                )
            }
            normTitle.contains("somos radio") || (normTitle.contains("somos") && frequency == "530") -> {
                return TuneInResolvedStation(
                    guideId = "s344412",
                    canonicalTitle = "Somos Radio AM530",
                    voiceQuery = "Somos Radio AM 530",
                )
            }
            normTitle.contains("la patriada") -> {
                return TuneInResolvedStation(
                    guideId = "s278304",
                    canonicalTitle = "Fm La Patriada",
                    voiceQuery = "FM La Patriada Buenos Aires",
                )
            }
            normTitle.contains("la nacion") && frequency == "104.9" -> {
                return TuneInResolvedStation(
                    guideId = "s336437",
                    canonicalTitle = "LA NACION MÁS MÚSICA 104.9",
                    voiceQuery = "La Nación Más Música 104.9",
                )
            }
            normTitle.contains("del pueblo") && frequency == "830" -> {
                return TuneInResolvedStation(
                    guideId = "s48904",
                    canonicalTitle = "Radio Del Pueblo 830",
                    voiceQuery = "Radio Del Pueblo 830",
                )
            }
            normTitle.contains("belgrano") && frequency == "650" -> {
                return TuneInResolvedStation(
                    guideId = "s120961",
                    canonicalTitle = "Radio Belgrano AM 650",
                    voiceQuery = "Radio Belgrano AM 650",
                )
            }
            normTitle.contains("cultura") && frequency == "97.9" -> {
                return TuneInResolvedStation(
                    guideId = "s13664",
                    canonicalTitle = "Radio Cultura 97.9",
                    voiceQuery = "Radio Cultura 97.9 Buenos Aires",
                )
            }
        }

        // Extract core name (station name without generic words "FM", "AM", frequency, or country)
        val stopWords = setOf("radio", "fm", "am", "mhz", "khz", "argentina", "estacion", "emisora", "de", "del", "la", "el", "los", "las")
        val coreName = cleanedTitle
            .replace(Regex("\\b(fm|am|mhz|khz|argentina)\\b", RegexOption.IGNORE_CASE), " ")
            .let { if (frequency != null) it.replace(frequency, " ") else it }
            .replace(Regex("\\s+"), " ")
            .trim()

        val coreTokens = stripAccents(coreName)
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 && it !in stopWords && it != frequency }
            .distinct()

        val countryName = locationHint.substringAfterLast(",").trim()
        // Notice: Do NOT pass raw FM frequencies alongside "Argentina" into Search.ashx as the primary query
        // because TuneIn's global Search.ashx treats frequencies as US FM dial searches!
        val queriesToTry = buildList {
            if (coreName.isNotBlank()) {
                add(coreName)
                if (countryName.isNotBlank() && !coreName.contains(countryName, ignoreCase = true)) {
                    add("$coreName $countryName")
                }
            }
            add(cleanedTitle)
        }.distinct().take(3)

        val candidatesById = LinkedHashMap<String, TuneInCandidate>()
        val provincialCities = listOf("cordoba", "rosario", "mendoza", "mar del plata", "salta", "santa fe", "tucuman", "villa maria", "neuquen", "bariloche", "parana")
        val requestedCities = provincialCities.filter { normTitle.contains(it) || normLocation.contains(it) }

        fun evaluateCandidate(guideId: String, text: String, subtext: String, isFromLocalDirectory: Boolean) {
            if (!guideId.startsWith("s") || text.isBlank()) return
            val normCandText = stripAccents(text).lowercase()
            val normCandSub = stripAccents(subtext).lowercase()
            val combinedCand = "$normCandText $normCandSub"

            val matchedTokens = coreTokens.count { token ->
                Regex("\\b${Regex.escape(token)}\\b").containsMatchIn(normCandText) ||
                    (token.length >= 4 && normCandText.contains(token))
            }

            // Require ALL core tokens when coreTokens has 1 or 2 words (e.g. "urbana" + "play" must BOTH match,
            // never accept "Play Radio" just because "play" matched!)
            val minRequiredTokens = when {
                coreTokens.isEmpty() -> 0
                coreTokens.size <= 2 -> coreTokens.size
                else -> coreTokens.size - 1
            }
            if (coreTokens.isNotEmpty() && matchedTokens < minRequiredTokens) {
                return
            }

            var score = matchedTokens * 180
            if (coreTokens.isNotEmpty() && matchedTokens == coreTokens.size) {
                score += 240
            }
            if (frequency != null && normCandText.contains(frequency)) {
                score += 180
            }
            if (isFromLocalDirectory) {
                score += 200
            }
            if (requestedCities.isNotEmpty()) {
                if (requestedCities.any { combinedCand.contains(it) }) score += 150
            } else {
                if (provincialCities.any { normCandText.contains("($it)") || normCandText.endsWith(" $it") }) {
                    score -= 60
                }
            }
            if (normCandText.contains("buenos aires") || normCandSub.contains("buenos aires") || normCandText.contains("argentina")) {
                score += 80
            }

            val existing = candidatesById[guideId]
            if (existing == null || score > existing.score) {
                candidatesById[guideId] = TuneInCandidate(guideId, text, subtext, score)
            }
        }

        // First, if the station is in Argentina, check TuneIn's official Buenos Aires directory (r100533)
        if (isArgentina) {
            for (localStation in getBuenosAiresDirectoryStations()) {
                evaluateCandidate(localStation.guideId, localStation.text, localStation.subtext, isFromLocalDirectory = true)
            }
        }

        for (q in queriesToTry) {
            try {
                val url = buildString {
                    append("https://opml.radiotime.com/Search.ashx?query=")
                    append(URLEncoder.encode(q, "UTF-8"))
                    if (isArgentina) append("&latlon=-34.6037,-58.3816")
                    append("&render=json")
                }
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()

                httpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use
                    val bodyStr = res.body?.string().orEmpty()
                    val root = JSONObject(bodyStr)
                    val arr = root.optJSONArray("body") ?: return@use
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val itemType = obj.optString("item")
                        val audioType = obj.optString("type")
                        val guideId = obj.optString("guide_id")
                        if (!guideId.startsWith("s") || (itemType != "station" && audioType != "audio")) continue

                        val text = obj.optString("text").trim()
                        val subtext = obj.optString("subtext").trim()
                        evaluateCandidate(guideId, text, subtext, isFromLocalDirectory = false)
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "AlexaCastManager: TuneIn search failed for '$q'")
            }
        }

        val topCandidates = candidatesById.values.sortedByDescending { it.score }.take(5)
        val appStreamTokens = extractStreamTokens(effectiveStreamUrl)

        // Verify top candidates' actual country/location and frequency via Describe.ashx
        // so we NEVER cast a station from Albania, Switzerland, Ecuador, Brazil, Spain, or the US
        // when the user selected an Argentine station!
        if (topCandidates.isNotEmpty()) {
            try {
                val idsParam = topCandidates.joinToString(",") { it.guideId }
                val descReq = Request.Builder()
                    .url("https://opml.radiotime.com/Describe.ashx?id=${URLEncoder.encode(idsParam, "UTF-8")}&render=json")
                    .header("User-Agent", USER_AGENT)
                    .get()
                    .build()
                httpClient.newCall(descReq).execute().use { res ->
                    if (res.isSuccessful) {
                        val descJson = JSONObject(res.body?.string().orEmpty())
                        val descArr = descJson.optJSONArray("body")
                        if (descArr != null) {
                            val argentineLocationKeywords = listOf(
                                "argentina", "buenos aires", "cordoba", "rosario", "mendoza", "mar del plata",
                                "la plata", "salta", "santa fe", "tucuman", "neuquen", "bariloche", "parana",
                                "corrientes", "misiones", "chaco", "entre rios", "san juan", "san luis",
                                "jujuy", "chubut", "rio negro", "santa cruz", "tierra del fuego", "formosa",
                                "catamarca", "la rioja", "la pampa", "santiago del estero", "villa maria",
                            )
                            for (i in 0 until descArr.length()) {
                                val stObj = descArr.optJSONObject(i) ?: continue
                                val gId = stObj.optString("guide_id")
                                val cand = topCandidates.firstOrNull { it.guideId == gId } ?: continue
                                val loc = stripAccents(stObj.optString("location")).lowercase()
                                val candFreq = stObj.optString("frequency").trim()

                                if (isArgentina) {
                                    val isLocArgentina = argentineLocationKeywords.any { loc.contains(it) }
                                    if (isLocArgentina) {
                                        cand.score += 300
                                    } else if (loc.isNotBlank()) {
                                        // Candidate is explicitly located in another country (e.g. Albania, Switzerland, Ecuador, US)
                                        Timber.d("AlexaCastManager: rejecting foreign TuneIn candidate ${cand.guideId} (${cand.text}) at location='$loc'")
                                        cand.score -= 1200
                                    }
                                } else if (countryName.isNotBlank()) {
                                    val normCountry = stripAccents(countryName).lowercase()
                                    if (loc.contains(normCountry)) {
                                        cand.score += 250
                                    } else if (loc.isNotBlank()) {
                                        cand.score -= 800
                                    }
                                }

                                if (frequency != null && candFreq.isNotBlank()) {
                                    if (candFreq == frequency) {
                                        cand.score += 250
                                    } else {
                                        // Different frequency on the dial -> penalize heavily
                                        cand.score -= 400
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "AlexaCastManager: Describe.ashx verification failed")
            }
        }

        // Verify top candidates' actual stream URLs via Tune.ashx if we have stream tokens
        if (topCandidates.isNotEmpty() && appStreamTokens.isNotEmpty()) {
            for (cand in topCandidates.filter { it.score > -500 }) {
                try {
                    val tuneReq = Request.Builder()
                        .url("https://opml.radiotime.com/Tune.ashx?id=${URLEncoder.encode(cand.guideId, "UTF-8")}&render=json")
                        .header("User-Agent", USER_AGENT)
                        .get()
                        .build()
                    httpClient.newCall(tuneReq).execute().use { res ->
                        if (res.isSuccessful) {
                            val tuneJson = JSONObject(res.body?.string().orEmpty())
                            val tuneArr = tuneJson.optJSONArray("body")
                            if (tuneArr != null) {
                                for (j in 0 until tuneArr.length()) {
                                    val streamObj = tuneArr.optJSONObject(j) ?: continue
                                    val candUrl = streamObj.optString("url")
                                    val candTokens = extractStreamTokens(candUrl)
                                    val shared = appStreamTokens.intersect(candTokens)
                                    if (shared.isNotEmpty()) {
                                        cand.score += 1500
                                        Timber.d("AlexaCastManager: verified exact stream match for ${cand.guideId} (${cand.text}) via tokens=$shared")
                                        break
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        val best = topCandidates.maxByOrNull { it.score }
        if (best != null && best.score >= 350) {
            val cleanVoiceTitle = best.text
                .replace(Regex("\\s*\\|.*$"), "")
                .trim()
                .ifBlank { best.text }
            Timber.d("AlexaCastManager: resolved TuneIn station '${media?.title}' -> guideId=${best.guideId}, title='${best.text}' (score=${best.score})")
            return TuneInResolvedStation(
                guideId = best.guideId,
                canonicalTitle = cleanVoiceTitle,
                voiceQuery = if (countryName.isNotBlank() && !cleanVoiceTitle.contains(countryName, ignoreCase = true)) {
                    "$cleanVoiceTitle $countryName"
                } else {
                    cleanVoiceTitle
                },
            )
        }

        val fallbackQuery = cleanedTitle.ifBlank { rawTitle }
        Timber.d("AlexaCastManager: station '${media?.title}' is not in TuneIn directory, using direct Alexa voice query '$fallbackQuery'")
        return TuneInResolvedStation(
            guideId = null,
            canonicalTitle = cleanedTitle,
            voiceQuery = fallbackQuery,
        )
    }

    /**
     * Dispatches a network playback command to Amazon Alexa.
     * Supports both individual Echo devices and Multi-Room speaker groups (e.g. "ecoshows", WHA),
     * and verifies/enforces active playback so the Echo never stays stopped on a TuneIn card.
     */
    private fun sendDirectAlexaPlayCommand(
        context: Context,
        cookieHeader: String,
        targetDevice: AlexaEchoDevice,
        media: MediaMetadata?,
        streamUrl: String? = null,
    ): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val host = prefs.getString(KEY_ALEXA_HOST, null) ?: "https://alexa.amazon.com"
        val hostCookies = getCookiesForHost(context, host).ifBlank { cookieHeader }
        val csrf = ensureCsrfToken(context, host, hostCookies)

        // For a Multi-Room group (WHA, e.g. "ecoshows"), pick a member Echo as the command node
        // and specify "en <groupName>" so Alexa coordinates simultaneous Multi-Room playback
        val allDevices = _echoDevices.value
        val commandNodeDevice = if (targetDevice.isMultiRoomGroup) {
            allDevices.firstOrNull { !it.isMultiRoomGroup && targetDevice.clusterMembers.contains(it.deviceId) && it.isOnline }
                ?: allDevices.firstOrNull { !it.isMultiRoomGroup && it.isOnline }
                ?: targetDevice
        } else {
            targetDevice
        }

        val customerId = targetDevice.customerId.ifBlank { commandNodeDevice.customerId }
        val isRadio = media?.id?.startsWith("radio:") == true
        val rawTitle = media?.title?.trim().orEmpty()
        val artist = media?.artists?.firstOrNull()?.name?.trim().orEmpty()

        val resolvedTuneIn = if (isRadio) {
            resolveTuneInStation(media, streamUrl)
        } else {
            null
        }

        // Map to an officially supported Amazon Alexa NLU locale (Alexa rejects "es-AR")
        val lang = Locale.getDefault().language.lowercase()
        val alexaLocale = when (lang) {
            "es" -> "es-US"
            "pt" -> "pt-BR"
            else -> "en-US"
        }

        val voiceCommandText = buildString {
            if (isRadio && resolvedTuneIn != null) {
                if (!resolvedTuneIn.guideId.isNullOrBlank()) {
                    append("reproduce ${resolvedTuneIn.voiceQuery} en TuneIn")
                } else {
                    // Station is not in TuneIn directory (e.g. Urbana Play, Radio La Red, Radio 10):
                    // do NOT force "en TuneIn" (which makes TuneIn pick a random station); let Alexa
                    // route to the station's native Alexa Skill or radio skill!
                    append("reproduce ${resolvedTuneIn.voiceQuery}")
                }
            } else {
                val musicPhrase = when {
                    rawTitle.isBlank() -> "música"
                    artist.isNotBlank() -> "$rawTitle $artist"
                    else -> rawTitle
                }
                append("reproduce $musicPhrase")
            }
            if (targetDevice.isMultiRoomGroup) {
                append(" en ${targetDevice.name}")
            }
        }

        val textCommandBody = buildTextCommandPreviewBody(
            commandNodeDevice = commandNodeDevice,
            customerId = customerId,
            alexaLocale = alexaLocale,
            voiceCommandText = voiceCommandText,
        )

        // 1. If we resolved an exact TuneIn station guideId (e.g. s320726, s9031, s25151),
        //    dispatch Amazon Alexa's direct TuneIn queue-and-play endpoint first!
        if (isRadio && !resolvedTuneIn?.guideId.isNullOrBlank()) {
            val guideId = resolvedTuneIn!!.guideId!!
            val targetForTuneIn = if (targetDevice.isMultiRoomGroup) targetDevice else commandNodeDevice
            val queuePlayOk = sendTuneInQueueAndPlay(
                host = host,
                hostCookies = hostCookies,
                csrf = csrf,
                device = targetForTuneIn,
                customerId = customerId,
                guideId = guideId,
            )
            if (queuePlayOk) {
                ensureEchoPlaybackStarted(
                    host = host,
                    hostCookies = hostCookies,
                    csrf = csrf,
                    commandNodeDevice = commandNodeDevice,
                    fallbackTextCommandBody = textCommandBody,
                )
                return true
            }
        }

        // 2. Dispatch Alexa.TextCommand ("reproduce <station> en TuneIn")
        val textOk = executeBehaviorsPreview(host, hostCookies, csrf, textCommandBody, voiceCommandText)
        if (textOk) {
            ensureEchoPlaybackStarted(
                host = host,
                hostCookies = hostCookies,
                csrf = csrf,
                commandNodeDevice = commandNodeDevice,
                fallbackTextCommandBody = null,
            )
            return true
        }

        return false
    }

    private fun buildTextCommandPreviewBody(
        commandNodeDevice: AlexaEchoDevice,
        customerId: String,
        alexaLocale: String,
        voiceCommandText: String,
    ): JSONObject {
        val textOpPayload = JSONObject().apply {
            put("deviceType", commandNodeDevice.deviceType)
            put("deviceSerialNumber", commandNodeDevice.deviceId)
            if (customerId.isNotBlank()) put("customerId", customerId)
            put("locale", alexaLocale)
            put("text", voiceCommandText)
        }
        val textNode = JSONObject().apply {
            put("@type", "com.amazon.alexa.behaviors.model.OpaquePayloadOperationNode")
            put("type", "Alexa.TextCommand")
            put("skillId", "amzn1.ask.1p.tellalexa")
            put("operationPayload", textOpPayload)
        }
        val textSerialNode = JSONObject().apply {
            put("@type", "com.amazon.alexa.behaviors.model.SerialNode")
            put("nodesToExecute", JSONArray().put(textNode))
        }
        val textSeqObj = JSONObject().apply {
            put("@type", "com.amazon.alexa.behaviors.model.Sequence")
            put("startNode", textSerialNode)
        }
        return JSONObject().apply {
            put("behaviorId", "PREVIEW")
            put("sequenceJson", textSeqObj.toString())
            put("status", "ENABLED")
        }
    }

    private fun sendTuneInQueueAndPlay(
        host: String,
        hostCookies: String,
        csrf: String?,
        device: AlexaEchoDevice,
        customerId: String,
        guideId: String,
    ): Boolean {
        return try {
            val url = buildString {
                append("$host/api/tunein/queue-and-play")
                append("?deviceSerialNumber=${URLEncoder.encode(device.deviceId, "UTF-8")}")
                append("&deviceType=${URLEncoder.encode(device.deviceType, "UTF-8")}")
                append("&guideId=${URLEncoder.encode(guideId, "UTF-8")}")
                append("&contentType=station&callSign=")
                if (customerId.isNotBlank()) {
                    append("&mediaOwnerCustomerId=${URLEncoder.encode(customerId, "UTF-8")}")
                }
            }
            val req = Request.Builder()
                .url(url)
                .header("Cookie", hostCookies)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json; charset=utf-8")
                .apply {
                    if (!csrf.isNullOrBlank()) header("csrf", csrf)
                }
                .post("{}".toRequestBody("application/json; charset=UTF-8".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { res ->
                Timber.d("AlexaCastManager: tunein/queue-and-play ($guideId) -> HTTP ${res.code}")
                res.isSuccessful
            }
        } catch (e: Exception) {
            Timber.e(e, "AlexaCastManager: tunein/queue-and-play failed for $guideId")
            false
        }
    }

    private fun executeBehaviorsPreview(
        host: String,
        hostCookies: String,
        csrf: String?,
        previewBody: JSONObject,
        logLabel: String,
    ): Boolean {
        return try {
            val req = Request.Builder()
                .url("$host/api/behaviors/preview")
                .header("Cookie", hostCookies)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json; charset=utf-8")
                .apply {
                    if (!csrf.isNullOrBlank()) header("csrf", csrf)
                }
                .post(previewBody.toString().toRequestBody("application/json; charset=UTF-8".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { res ->
                Timber.d("AlexaCastManager: behaviors/preview -> HTTP ${res.code} for '$logLabel'")
                res.isSuccessful
            }
        } catch (e: Exception) {
            Timber.e(e, "AlexaCastManager: error sending behaviors/preview")
            false
        }
    }

    /**
     * Checks the Echo's Now Playing state after launching a radio station or track.
     * If the Echo Show loaded the TuneIn card in a PAUSED or STOPPED state, sends an explicit
     * `PlayCommand` so audio starts streaming immediately.
     */
    private fun ensureEchoPlaybackStarted(
        host: String,
        hostCookies: String,
        csrf: String?,
        commandNodeDevice: AlexaEchoDevice,
        fallbackTextCommandBody: JSONObject?,
    ) {
        scope.launch {
            var usedFallback = false
            for (delayMs in listOf(1800L, 2400L)) {
                kotlinx.coroutines.delay(delayMs)
                if (!_isCasting.value || !_isRemotePlaying.value) return@launch
                try {
                    val npUrl = "$host/api/np/player?deviceSerialNumber=${URLEncoder.encode(commandNodeDevice.deviceId, "UTF-8")}&deviceType=${URLEncoder.encode(commandNodeDevice.deviceType, "UTF-8")}&screenWidth=2560"
                    val npReq = Request.Builder()
                        .url(npUrl)
                        .header("Cookie", hostCookies)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json; charset=utf-8")
                        .apply { if (!csrf.isNullOrBlank()) header("csrf", csrf) }
                        .get()
                        .build()

                    val state = httpClient.newCall(npReq).execute().use { res ->
                        if (!res.isSuccessful) return@use null
                        val json = JSONObject(res.body?.string().orEmpty())
                        json.optJSONObject("playerInfo")?.optString("state")?.uppercase()
                    }
                    Timber.d("AlexaCastManager: np/player state after ${delayMs}ms = $state")

                    if (state == "PLAYING" || state == "BUFFERING") {
                        return@launch
                    }

                    if ((state == null || state == "IDLE") && fallbackTextCommandBody != null && !usedFallback) {
                        usedFallback = true
                        Timber.d("AlexaCastManager: queue-and-play left device IDLE; firing Alexa.TextCommand fallback")
                        executeBehaviorsPreview(host, hostCookies, csrf, fallbackTextCommandBody, "fallback TextCommand")
                        continue
                    }

                    if (state == "PAUSED" || state == "STOPPED" || state == "IDLE") {
                        val cmdUrl = "$host/api/np/command?deviceSerialNumber=${URLEncoder.encode(commandNodeDevice.deviceId, "UTF-8")}&deviceType=${URLEncoder.encode(commandNodeDevice.deviceType, "UTF-8")}"
                        val cmdBody = JSONObject().apply { put("type", "PlayCommand") }
                        val cmdReq = Request.Builder()
                            .url(cmdUrl)
                            .header("Cookie", hostCookies)
                            .header("User-Agent", USER_AGENT)
                            .apply { if (!csrf.isNullOrBlank()) header("csrf", csrf) }
                            .post(cmdBody.toString().toRequestBody("application/json".toMediaType()))
                            .build()
                        httpClient.newCall(cmdReq).execute().close()
                        Timber.d("AlexaCastManager: sent PlayCommand to resume paused TuneIn session")
                    }
                } catch (e: Exception) {
                    Timber.w(e, "AlexaCastManager: ensureEchoPlaybackStarted check failed")
                }
            }
        }
    }

    private fun ensureCsrfToken(context: Context, host: String, cookieHeader: String): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = extractCsrfFromCookie(cookieHeader) ?: prefs.getString(KEY_AMAZON_CSRF, null)
        if (!existing.isNullOrBlank()) return existing

        val probePaths = listOf(
            "/api/language",
            "/api/bootstrap?version=0",
            "/api/users/me",
        )
        for (path in probePaths) {
            try {
                val req = Request.Builder()
                    .url("$host$path")
                    .header("Cookie", cookieHeader)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json; charset=utf-8")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    for (sc in res.headers("Set-Cookie")) {
                        val c = extractCsrfFromCookie(sc)
                        if (!c.isNullOrBlank()) {
                            prefs.edit().putString(KEY_AMAZON_CSRF, c).apply()
                            return c
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return null
    }

    /**
     * Sends an HTTPS stream to the Node.js Alexa backend to dispatch AudioPlayer.Play on the target Echo.
     */
    fun playStreamOnEcho(
        context: Context,
        streamUrl: String,
        media: MediaMetadata?,
        deviceId: String? = null,
        offsetMs: Long = 0L,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        val baseUrl = getBackendUrl(context)
        if (baseUrl.isBlank()) {
            onResult?.invoke(false, "Backend Alexa no configurado")
            return
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_LWA_ACCESS_TOKEN, "") ?: ""
        val profileId = prefs.getString(KEY_AMAZON_PROFILE_ID, "default_user") ?: "default_user"

        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("streamUrl", streamUrl)
                    put("title", media?.title ?: "FrMusic4all")
                    put("artist", media?.artists?.joinToString(", ") { it.name } ?: "")
                    put("artworkUrl", media?.thumbnailUrl ?: "")
                    put("offsetInMilliseconds", offsetMs)
                    put("durationMs", (media?.duration ?: 0) * 1000L)
                    if (!deviceId.isNullOrBlank()) put("deviceId", deviceId)
                }

                val req = Request.Builder()
                    .url("$baseUrl/api/alexa/play")
                    .apply {
                        if (token.isNotBlank()) header("Authorization", "Bearer $token")
                        header("X-Amazon-Profile-Id", profileId)
                    }
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).execute().use { res ->
                    val ok = res.isSuccessful
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            _isCasting.value = true
                            _isRemotePlaying.value = true
                            onResult?.invoke(true, "Enviado a Amazon Echo")
                        } else {
                            onResult?.invoke(false, "Error del servidor Alexa (${res.code})")
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "AlexaCastManager: playStreamOnEcho error")
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, e.message ?: "Error de red")
                }
            }
        }
    }

    fun play(context: Context) {
        _isRemotePlaying.value = true
        sendControlCommand(context, "PLAY")
    }

    fun pause(context: Context) {
        _isRemotePlaying.value = false
        sendControlCommand(context, "PAUSE")
    }

    fun togglePlayPause(context: Context) {
        if (_isRemotePlaying.value) {
            pause(context)
        } else {
            play(context)
        }
    }

    fun sendControlCommand(
        context: Context,
        action: String, // PLAY, PAUSE, NEXT, PREVIOUS, SEEK
        positionMs: Long? = null,
    ) {
        val cookies = getStoredCookies(context)
        val target = _activeDevice.value
        if (cookies.isNotBlank() && target != null) {
            scope.launch {
                try {
                    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val host = prefs.getString(KEY_ALEXA_HOST, null) ?: "https://alexa.amazon.com"
                    val hostCookies = getCookiesForHost(context, host).ifBlank { cookies }
                    val csrf = ensureCsrfToken(context, host, hostCookies)

                    val npType = when (action.uppercase()) {
                        "PLAY" -> "PlayCommand"
                        "PAUSE" -> "PauseCommand"
                        "NEXT" -> "NextCommand"
                        "PREVIOUS" -> "PreviousCommand"
                        else -> "PauseCommand"
                    }
                    val body = JSONObject().apply { put("type", npType) }
                    val allDevices = _echoDevices.value
                    val commandTarget = if (target.isMultiRoomGroup) {
                        allDevices.firstOrNull { !it.isMultiRoomGroup && target.clusterMembers.contains(it.deviceId) && it.isOnline }
                            ?: target
                    } else {
                        target
                    }
                    val url = "$host/api/np/command?deviceSerialNumber=${URLEncoder.encode(commandTarget.deviceId, "UTF-8")}&deviceType=${URLEncoder.encode(commandTarget.deviceType, "UTF-8")}"

                    val req = Request.Builder()
                        .url(url)
                        .header("Cookie", hostCookies)
                        .header("User-Agent", USER_AGENT)
                        .apply { if (!csrf.isNullOrBlank()) header("csrf", csrf) }
                        .post(body.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                    httpClient.newCall(req).execute().close()
                } catch (e: Exception) {
                    Timber.e(e, "AlexaCastManager: direct np/command $action failed")
                }
            }
            return
        }

        val baseUrl = getBackendUrl(context)
        if (baseUrl.isBlank()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(KEY_LWA_ACCESS_TOKEN, "") ?: ""
        val profileId = prefs.getString(KEY_AMAZON_PROFILE_ID, "default_user") ?: "default_user"

        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("action", action)
                    if (positionMs != null) put("positionMs", positionMs)
                }

                val req = Request.Builder()
                    .url("$baseUrl/api/alexa/control")
                    .apply {
                        if (token.isNotBlank()) header("Authorization", "Bearer $token")
                        header("X-Amazon-Profile-Id", profileId)
                    }
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).execute().close()
            } catch (e: Exception) {
                Timber.e(e, "AlexaCastManager: control command $action failed")
            }
        }
    }

    fun disconnect(context: Context) {
        if (_isCasting.value) {
            sendControlCommand(context, "PAUSE")
        }
        _isCasting.value = false
        _isRemotePlaying.value = false
        _activeDevice.value = null
        _echoDevices.value = _echoDevices.value.map { it.copy(isActive = false) }
        webSocket?.close(1000, "User disconnected")
        webSocket = null
    }

    private fun parseDevicesArray(arr: JSONArray): List<AlexaEchoDevice> {
        val list = mutableListOf<AlexaEchoDevice>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("deviceId")
            if (id.isBlank()) continue
            val name = obj.optString("name", "Amazon Echo")
            val isGroup = obj.optBoolean("isMultiRoomGroup", false) ||
                    SpotifyZeroConfDiscovery.isLikelySpeakerGroupName(name)
            list.add(
                AlexaEchoDevice(
                    deviceId = id,
                    name = name,
                    isMultiRoomGroup = isGroup,
                    isAudioPlayerSupported = obj.optBoolean("isAudioPlayerSupported", true),
                    isActive = obj.optBoolean("isActive", false),
                )
            )
        }
        return list
    }
}
