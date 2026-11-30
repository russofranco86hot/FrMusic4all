/**
 * FrMusic4all Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Base64
import com.metrolist.spotify.models.SpotifyDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

data class DiscoveredZeroConfDevice(
    val device: SpotifyDevice,
    val ip: String,
    val port: Int,
    val cpath: String,
    val activeUser: String?,
    val publicKey: String? = null,
    val isGenericName: Boolean = false,
)

/**
 * Discovers local Spotify Connect devices on the local Wi-Fi network using mDNS (DNS-SD)
 * and wakes/authenticates Amazon Echo speakers and Multi-Room speaker groups (e.g. "ecoshows")
 * over the network using the Spotify ZeroConf Diffie-Hellman `addUser` handshake.
 */
object SpotifyZeroConfDiscovery {
    private const val SERVICE_TYPE = "_spotify-connect._tcp"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _discoveredDevices = MutableStateFlow<Map<String, DiscoveredZeroConfDevice>>(emptyMap())
    val discoveredDevices: StateFlow<Map<String, DiscoveredZeroConfDevice>> = _discoveredDevices.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var isDiscovering = false
    private val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private var queueWorkerJob: Job? = null

    /**
     * Standard 768-bit Oakley Group 1 prime (RFC 2409) used by Spotify ZeroConf Diffie-Hellman.
     */
    private val DH_PRIME = BigInteger(
        1,
        byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xC9.toByte(), 0x0F.toByte(), 0xDA.toByte(), 0xA2.toByte(), 0x21.toByte(), 0x68.toByte(), 0xC2.toByte(), 0x34.toByte(),
            0xC4.toByte(), 0xC6.toByte(), 0x62.toByte(), 0x8B.toByte(), 0x80.toByte(), 0xDC.toByte(), 0x1C.toByte(), 0xD1.toByte(),
            0x29.toByte(), 0x02.toByte(), 0x4E.toByte(), 0x08.toByte(), 0x8A.toByte(), 0x67.toByte(), 0xCC.toByte(), 0x74.toByte(),
            0x02.toByte(), 0x0B.toByte(), 0xBE.toByte(), 0xA6.toByte(), 0x3B.toByte(), 0x13.toByte(), 0x9B.toByte(), 0x22.toByte(),
            0x51.toByte(), 0x4A.toByte(), 0x08.toByte(), 0x79.toByte(), 0x8E.toByte(), 0x34.toByte(), 0x04.toByte(), 0xDD.toByte(),
            0xEF.toByte(), 0x95.toByte(), 0x19.toByte(), 0xB3.toByte(), 0xCD.toByte(), 0x3A.toByte(), 0x43.toByte(), 0x1B.toByte(),
            0x30.toByte(), 0x2B.toByte(), 0x0A.toByte(), 0x6D.toByte(), 0xF2.toByte(), 0x5F.toByte(), 0x14.toByte(), 0x37.toByte(),
            0x4F.toByte(), 0xE1.toByte(), 0x35.toByte(), 0x6D.toByte(), 0x6D.toByte(), 0x51.toByte(), 0xC2.toByte(), 0x45.toByte(),
            0xE4.toByte(), 0x85.toByte(), 0xB5.toByte(), 0x76.toByte(), 0x62.toByte(), 0x5E.toByte(), 0x7E.toByte(), 0xC6.toByte(),
            0xF4.toByte(), 0x4C.toByte(), 0x42.toByte(), 0xE9.toByte(), 0xA6.toByte(), 0x3A.toByte(), 0x36.toByte(), 0x20.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
        )
    )
    private val DH_GENERATOR = BigInteger.valueOf(2L)

    fun startDiscovery(context: Context) {
        val appContext = context.applicationContext
        nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            Timber.w("SpotifyZeroConf: NsdManager not available")
            return
        }

        // Acquire MulticastLock so the Android Wi-Fi driver does not filter mDNS packets
        try {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("SpotifyZeroConfMulticastLock")?.apply {
                    setReferenceCounted(true)
                }
            }
            if (multicastLock?.isHeld != true) {
                multicastLock?.acquire()
                Timber.d("SpotifyZeroConf: MulticastLock acquired")
            }
        } catch (e: Exception) {
            Timber.w(e, "SpotifyZeroConf: failed to acquire MulticastLock")
        }

        startQueueWorker()

        if (isDiscovering) {
            Timber.d("SpotifyZeroConf: discovery already in progress")
            return
        }

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Timber.d("SpotifyZeroConf: discovery started for $regType")
                isDiscovering = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Timber.d("SpotifyZeroConf: found service: ${service.serviceName} (${service.serviceType})")
                if (service.serviceType.contains("_spotify-connect")) {
                    resolveQueue.trySend(service)
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Timber.d("SpotifyZeroConf: lost service: ${service.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Timber.d("SpotifyZeroConf: discovery stopped for $serviceType")
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.e("SpotifyZeroConf: start discovery failed: $errorCode")
                isDiscovering = false
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.e("SpotifyZeroConf: stop discovery failed: $errorCode")
                isDiscovering = false
            }
        }

        try {
            nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Timber.e(e, "SpotifyZeroConf: error starting service discovery")
            isDiscovering = false
        }
    }

    private fun startQueueWorker() {
        if (queueWorkerJob?.isActive == true) return
        queueWorkerJob = scope.launch {
            for (service in resolveQueue) {
                try {
                    val resolved = resolveServiceSafely(service)
                    if (resolved != null) {
                        inspectResolvedService(resolved)
                    }
                } catch (e: Exception) {
                    Timber.w(e, "SpotifyZeroConf: error resolving service ${service.serviceName}")
                }
                delay(200)
            }
        }
    }

    private suspend fun resolveServiceSafely(service: NsdServiceInfo): NsdServiceInfo? {
        val manager = nsdManager ?: return null
        return kotlinx.coroutines.withTimeoutOrNull(3000) {
            suspendCoroutine { cont ->
                var resumed = false
                try {
                    manager.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onServiceResolved(resolvedInfo: NsdServiceInfo) {
                                if (!resumed) {
                                    resumed = true
                                    cont.resume(resolvedInfo)
                                }
                            }

                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                Timber.w("SpotifyZeroConf: resolve failed for ${serviceInfo.serviceName}: $errorCode")
                                if (!resumed) {
                                    resumed = true
                                    cont.resume(null)
                                }
                            }
                        }
                    )
                } catch (e: Exception) {
                    Timber.w(e, "SpotifyZeroConf: resolveService invocation error")
                    if (!resumed) {
                        resumed = true
                        cont.resume(null)
                    }
                }
            }
        }
    }

    private suspend fun inspectResolvedService(resolvedInfo: NsdServiceInfo) = withContext(Dispatchers.IO) {
        val host = resolvedInfo.host?.hostAddress ?: return@withContext
        val port = resolvedInfo.port
        if (port <= 0) return@withContext

        // Read TXT attributes (case-insensitive for CPath)
        var cpath = "/"
        try {
            val attributes = resolvedInfo.attributes
            val cpathEntry = attributes.entries.firstOrNull { it.key.equals("CPath", ignoreCase = true) }
            val cpathBytes = cpathEntry?.value
            if (cpathBytes != null) {
                cpath = String(cpathBytes, Charsets.UTF_8).trim()
                if (!cpath.startsWith("/")) cpath = "/$cpath"
            }
        } catch (e: Exception) {
            Timber.w(e, "SpotifyZeroConf: error reading TXT attributes")
        }

        val urlStr = "http://$host:$port$cpath?action=getInfo"
        Timber.d("SpotifyZeroConf: querying $urlStr")

        val jsonStr = httpGet(urlStr, timeoutMs = 2500)
        if (jsonStr == null) {
            Timber.w("SpotifyZeroConf: no response from $urlStr")
            return@withContext
        }

        parseAndStoreGetInfo(jsonStr, resolvedInfo.serviceName, host, port, cpath)
    }

    private fun parseAndStoreGetInfo(
        jsonStr: String,
        fallbackServiceName: String,
        host: String,
        port: Int,
        cpath: String,
    ) {
        try {
            val json = JSONObject(jsonStr)
            val deviceId = json.optString("deviceID").takeIf { it.isNotBlank() }
                ?: json.optString("deviceId").takeIf { it.isNotBlank() }
                ?: return
            val rawRemoteName = json.optString("remoteName").takeIf { it.isNotBlank() } ?: fallbackServiceName
            val brand = json.optString("brandDisplayName")
            val model = json.optString("modelDisplayName")
            val rawDeviceType = json.optString("deviceType", "Speaker")
            val activeUser = json.optString("activeUser")
            val publicKey = json.optString("publicKey").takeIf { it.isNotBlank() }
            val groupStatus = json.optString("groupStatus")

            val isGeneric = isGenericSpotifyConnectName(rawRemoteName)
            val displayName = cleanDeviceName(rawRemoteName, model, brand, host)

            val isGroup = rawDeviceType.equals("CastGroup", ignoreCase = true) ||
                    rawDeviceType.equals("AVR", ignoreCase = true) ||
                    groupStatus.contains("GROUP", ignoreCase = true) ||
                    isLikelySpeakerGroupName(displayName)

            val resolvedType = when {
                isGroup -> "CastGroup"
                rawDeviceType.isNotBlank() -> rawDeviceType
                else -> "Speaker"
            }

            val spotifyDevice = SpotifyDevice(
                id = deviceId,
                name = displayName,
                type = resolvedType,
                isActive = false,
                isRestricted = false,
                volumePercent = 50,
                supportsVolume = true,
            )

            val item = DiscoveredZeroConfDevice(
                device = spotifyDevice,
                ip = host,
                port = port,
                cpath = cpath,
                activeUser = activeUser,
                publicKey = publicKey,
                isGenericName = isGeneric,
            )

            val current = _discoveredDevices.value.toMutableMap()
            current[deviceId] = item

            // Also inspect `aliases` array if present (used by Multi-Room / group coordinators)
            val aliases = json.optJSONArray("aliases")
            if (aliases != null) {
                for (i in 0 until aliases.length()) {
                    val aliasObj = aliases.optJSONObject(i) ?: continue
                    val aliasId = aliasObj.optString("id").takeIf { it.isNotBlank() }
                        ?: aliasObj.optString("deviceID").takeIf { it.isNotBlank() }
                        ?: continue
                    val aliasName = aliasObj.optString("name").takeIf { it.isNotBlank() }
                        ?: aliasObj.optString("remoteName").takeIf { it.isNotBlank() }
                        ?: continue
                    val aliasIsGroup = aliasObj.optBoolean("isGroup", false) ||
                            isLikelySpeakerGroupName(aliasName)
                    val aliasGeneric = isGenericSpotifyConnectName(aliasName)
                    val cleanedAlias = cleanDeviceName(aliasName, model, brand, host)

                    val aliasDevice = SpotifyDevice(
                        id = aliasId,
                        name = cleanedAlias,
                        type = if (aliasIsGroup) "CastGroup" else resolvedType,
                        isActive = false,
                        isRestricted = false,
                        volumePercent = 50,
                        supportsVolume = true,
                    )
                    current[aliasId] = DiscoveredZeroConfDevice(
                        device = aliasDevice,
                        ip = host,
                        port = port,
                        cpath = cpath,
                        activeUser = activeUser,
                        publicKey = publicKey,
                        isGenericName = aliasGeneric,
                    )
                }
            }

            _discoveredDevices.value = current
            Timber.i("SpotifyZeroConf: discovered device '$displayName' [id=$deviceId, type=$resolvedType, generic=$isGeneric] at $host:$port")
        } catch (e: Exception) {
            Timber.e(e, "SpotifyZeroConf: failed to parse getInfo JSON: $jsonStr")
        }
    }

    fun isGenericSpotifyConnectName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return true
        val lower = trimmed.lowercase()
        return lower == "spotifyconnect" ||
                lower.startsWith("spotifyconnect ") ||
                lower.startsWith("spotifyconnect#") ||
                lower.startsWith("spotifyconnect(") ||
                lower.startsWith("spotifyconnect_") ||
                lower.startsWith("echo spotifyconnect") ||
                lower.matches(Regex("^echo\\s+show\\s+\\d+[-_]\\d+$")) ||
                lower.matches(Regex("^echo\\s+dot[-_]\\d+$")) ||
                lower.matches(Regex("^echo[-_][a-z0-9]{3,}$"))
    }

    fun isLikelySpeakerGroupName(name: String): Boolean {
        val lower = name.trim().lowercase()
        return lower == "ecoshows" ||
                lower == "echoshows" ||
                lower.contains("multi-room") ||
                lower.contains("multiroom") ||
                lower.contains("toda la casa") ||
                lower.contains("everywhere") ||
                lower.contains("all speakers") ||
                lower.contains("todos los") ||
                lower.startsWith("grupo ") ||
                lower.endsWith(" group")
    }

    fun cleanDeviceName(rawName: String, model: String?, brand: String?, hostIp: String? = null): String {
        val trimmed = rawName.trim()
            .replace("\\032", " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // If the device returned a generic "SpotifyConnect" daemon name, format using model + IP suffix
        if (isGenericSpotifyConnectName(trimmed)) {
            val cleanModel = formatModelName(model)
            val ipSuffix = hostIp?.substringAfterLast('.')?.takeIf { it.isNotBlank() }
            return when {
                cleanModel.isNotBlank() && ipSuffix != null -> "$cleanModel (.$ipSuffix)"
                cleanModel.isNotBlank() -> cleanModel
                ipSuffix != null -> "Amazon Echo (.$ipSuffix)"
                else -> "Amazon Echo"
            }
        }

        // Preserve the user's exact designated name (e.g., "Cocina", "Dormitorio", "ecoshows")
        return trimmed
    }

    private fun formatModelName(model: String?): String {
        if (model.isNullOrBlank()) return ""
        var clean = model.trim()
        if (clean.startsWith("eco_", ignoreCase = true)) {
            clean = "Echo_" + clean.substring(4)
        }
        if (clean.contains("_")) {
            clean = clean.split("_").filter { it.isNotBlank() }.joinToString(" ") { word ->
                when (word.lowercase()) {
                    "gen4" -> "Gen 4"
                    "gen3" -> "Gen 3"
                    "gen2" -> "Gen 2"
                    "gen1" -> "Gen 1"
                    "pop" -> "Pop"
                    "show" -> "Show"
                    "dot" -> "Dot"
                    "plus" -> "Plus"
                    "studio" -> "Studio"
                    "echo" -> "Echo"
                    else -> word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
            }
        }
        return clean
    }

    /**
     * Authenticates and wakes all locally discovered ZeroConf devices over Wi-Fi using
     * Spotify's `POST ?action=addUser` Diffie-Hellman handshake so that Amazon's cloud
     * registers all real Echo names and Multi-Room speaker groups (e.g. "ecoshows")
     * into Spotify's `me/player/devices` endpoint.
     */
    suspend fun authenticateAllDiscoveredDevices(
        accessToken: String,
        userName: String,
    ) = withContext(Dispatchers.IO) {
        val entries = _discoveredDevices.value.values.toList()
        if (entries.isEmpty()) return@withContext

        for (item in entries) {
            try {
                authenticateDeviceZeroConf(item, accessToken, userName)
            } catch (e: Exception) {
                Timber.w(e, "SpotifyZeroConf: addUser failed for ${item.device.name} at ${item.ip}")
            }
        }
    }

    suspend fun wakeUpDevice(
        deviceId: String,
        deviceName: String? = null,
        accessToken: String? = null,
        userName: String? = null,
    ) = withContext(Dispatchers.IO) {
        val entries = _discoveredDevices.value.values.toList()
        val matched = _discoveredDevices.value[deviceId]
            ?: entries.firstOrNull { entry ->
                deviceName != null && (
                    entry.device.name.equals(deviceName, ignoreCase = true) ||
                    entry.device.name.contains(deviceName, ignoreCase = true) ||
                    deviceName.contains(entry.device.name, ignoreCase = true)
                )
            }

        val targets = if (matched != null) listOf(matched) else entries
        for (item in targets) {
            if (!accessToken.isNullOrBlank() && !userName.isNullOrBlank()) {
                authenticateDeviceZeroConf(item, accessToken, userName)
            } else {
                val urlStr = "http://${item.ip}:${item.port}${item.cpath}?action=getInfo"
                httpGet(urlStr, timeoutMs = 1500)
            }
        }
    }

    /**
     * Performs the Spotify ZeroConf Diffie-Hellman `addUser` handshake against an Amazon Echo
     * on the local Wi-Fi network (`POST http://<ip>:<port><cpath>`).
     */
    private fun authenticateDeviceZeroConf(
        item: DiscoveredZeroConfDevice,
        accessToken: String,
        userName: String,
    ): Boolean {
        val remotePubKeyB64 = item.publicKey ?: return false
        val deviceId = item.device.id ?: return false

        val remotePubBytes = try {
            Base64.decode(remotePubKeyB64, Base64.DEFAULT)
        } catch (e: Exception) {
            return false
        }
        val remotePubKey = BigInteger(1, remotePubBytes)

        // 1. Generate 95-byte random private key and compute client public key A = 2^a mod p
        val random = SecureRandom()
        val privateBytes = ByteArray(95)
        random.nextBytes(privateBytes)
        val privateKey = BigInteger(1, privateBytes)
        val clientPubKey = DH_GENERATOR.modPow(privateKey, DH_PRIME)
        val clientPubBytes = toFixedUnsignedBytes(clientPubKey, 96)
        val clientKeyB64 = Base64.encodeToString(clientPubBytes, Base64.NO_WRAP)

        // 2. Compute Diffie-Hellman shared secret S = B^a mod p (96 bytes)
        val sharedSecret = remotePubKey.modPow(privateKey, DH_PRIME)
        val sharedSecretBytes = toFixedUnsignedBytes(sharedSecret, 96)

        // 3. Build encrypted ZeroConf credential blob
        val blobB64 = buildEncryptedZeroConfBlob(
            sharedSecretBytes = sharedSecretBytes,
            deviceId = deviceId,
            userName = userName,
            accessToken = accessToken,
            random = random,
        )

        val urlStr = "http://${item.ip}:${item.port}${item.cpath}"
        val postParams = mapOf(
            "action" to "addUser",
            "userName" to userName,
            "blob" to blobB64,
            "clientKey" to clientKeyB64,
            "deviceId" to "frmusic4all_controller",
            "deviceName" to "FrMusic4all",
            "tokenType" to "accesstoken",
        )

        val response = httpPostForm(urlStr, postParams, timeoutMs = 3000)
        Timber.d("SpotifyZeroConf: addUser response from ${item.ip}:${item.port} -> $response")

        // Re-query getInfo after addUser in case the Echo updated its remoteName / aliases
        val refreshedInfo = httpGet("$urlStr?action=getInfo", timeoutMs = 2000)
        if (refreshedInfo != null) {
            parseAndStoreGetInfo(refreshedInfo, item.device.name, item.ip, item.port, item.cpath)
        }

        return response != null
    }

    private fun buildEncryptedZeroConfBlob(
        sharedSecretBytes: ByteArray,
        deviceId: String,
        userName: String,
        accessToken: String,
        random: SecureRandom,
    ): String {
        // Inner blob plaintext: [0x49, len, userName, 0x50, 0x04 (AUTH_TOKEN), 0x51, varint_len, accessToken]
        val userBytes = userName.toByteArray(Charsets.UTF_8)
        val tokenBytes = accessToken.toByteArray(Charsets.UTF_8)
        val innerPlain = ByteArrayOutputStream().apply {
            write(0x49)
            writeVarInt(this, userBytes.size)
            write(userBytes)
            write(0x50)
            write(0x04) // AUTHENTICATION_SPOTIFY_TOKEN
            write(0x51)
            writeVarInt(this, tokenBytes.size)
            write(tokenBytes)
        }.toByteArray()

        val innerBase64 = Base64.encode(innerPlain, Base64.NO_WRAP)

        // Pad to 16-byte block size (PKCS7)
        val padLen = 16 - (innerBase64.size % 16)
        val padded = ByteArray(innerBase64.size + padLen)
        System.arraycopy(innerBase64, 0, padded, 0, innerBase64.size)
        for (i in innerBase64.size until padded.size) {
            padded[i] = padLen.toByte()
        }

        // Derive 24-byte AES-192 key from PBKDF2WithHmacSHA1(deviceId, userName, 0x100, 160)
        val spec = PBEKeySpec(deviceId.toCharArray(), userName.toByteArray(Charsets.UTF_8), 0x100, 160)
        val pbkdf2Bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        val sha1Key = MessageDigest.getInstance("SHA-1").digest(pbkdf2Bytes)
        val aes192Key = ByteArray(24)
        System.arraycopy(sha1Key, 0, aes192Key, 0, 20)
        aes192Key[20] = 0x00
        aes192Key[21] = 0x00
        aes192Key[22] = 0x00
        aes192Key[23] = 0x14 // 20 in big-endian

        // AES/ECB/NoPadding + block XOR feedback
        val ecbCipher = Cipher.getInstance("AES/ECB/NoPadding")
        ecbCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes192Key, "AES"))
        val innerEncrypted = ecbCipher.doFinal(padded)
        for (i in 0 until innerEncrypted.size - 16) {
            innerEncrypted[i + 16] = (innerEncrypted[i + 16].toInt() xor innerEncrypted[i].toInt()).toByte()
        }

        // Outer encryption using DH shared secret
        val baseKeyFull = MessageDigest.getInstance("SHA-1").digest(sharedSecretBytes)
        val baseKey = baseKeyFull.copyOfRange(0, 16)

        val checksumKey = hmacSha1(baseKey, "checksum".toByteArray(Charsets.UTF_8))
        val encryptionKeyFull = hmacSha1(baseKey, "encryption".toByteArray(Charsets.UTF_8))
        val encryptionKey = encryptionKeyFull.copyOfRange(0, 16)

        val iv = ByteArray(16)
        random.nextBytes(iv)

        val ctrCipher = Cipher.getInstance("AES/CTR/NoPadding")
        ctrCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encryptionKey, "AES"), IvParameterSpec(iv))
        val outerEncrypted = ctrCipher.doFinal(innerEncrypted)

        val checksum = hmacSha1(checksumKey, outerEncrypted)

        val finalBlob = ByteArray(iv.size + outerEncrypted.size + checksum.size)
        System.arraycopy(iv, 0, finalBlob, 0, iv.size)
        System.arraycopy(outerEncrypted, 0, finalBlob, iv.size, outerEncrypted.size)
        System.arraycopy(checksum, 0, finalBlob, iv.size + outerEncrypted.size, checksum.size)

        return Base64.encodeToString(finalBlob, Base64.NO_WRAP)
    }

    private fun writeVarInt(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while ((v and 0xFFFFFF80.toInt()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data)
    }

    private fun toFixedUnsignedBytes(bigInt: BigInteger, length: Int): ByteArray {
        val raw = bigInt.toByteArray()
        return when {
            raw.size == length -> raw
            raw.size > length -> raw.copyOfRange(raw.size - length, raw.size)
            else -> {
                val padded = ByteArray(length)
                System.arraycopy(raw, 0, padded, length - raw.size, raw.size)
                padded
            }
        }
    }

    private fun httpGet(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                useCaches = false
                setRequestProperty("User-Agent", "FrMusic4all/1.2.7")
            }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                    it.readText()
                }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPostForm(urlStr: String, params: Map<String, String>, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            val formBody = params.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", "FrMusic4all/1.2.7")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(formBody)
                writer.flush()
            }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                    it.readText()
                }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun stopDiscovery() {
        try {
            if (isDiscovering && discoveryListener != null) {
                nsdManager?.stopServiceDiscovery(discoveryListener)
            }
        } catch (e: Exception) {
            Timber.w(e, "SpotifyZeroConf: failed to stop service discovery")
        } finally {
            isDiscovering = false
            discoveryListener = null
        }

        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
                Timber.d("SpotifyZeroConf: MulticastLock released")
            }
        } catch (e: Exception) {
            Timber.w(e, "SpotifyZeroConf: error releasing MulticastLock")
        }
    }
}
