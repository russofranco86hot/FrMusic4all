/**
 * FrMusic4all (C) 2026
 * Licensed under GPL-3.0
 */

package com.metrolist.music.playback

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

data class ConnectedAudioDevice(
    val id: Int,
    val name: String,
    val typeDescription: String,
    val isWatch: Boolean,
    val isEcho: Boolean = false,
    val isBluetooth: Boolean = true,
    val isCurrentOutput: Boolean = false,
    val isConnected: Boolean = true,
    val macAddress: String? = null,
)

/**
 * Manages Bluetooth A2DP audio output routing, Amazon Echo detection (by MAC OUI + name),
 * nearby Echo discovery, and programmatic 1-tap A2DP connection without leaving the app.
 */
object BluetoothDeviceManager {
    private val _connectedDevices = MutableStateFlow<List<ConnectedAudioDevice>>(emptyList())
    val connectedDevices: StateFlow<List<ConnectedAudioDevice>> = _connectedDevices.asStateFlow()

    private val _isScanningBluetooth = MutableStateFlow(false)
    val isScanningBluetooth: StateFlow<Boolean> = _isScanningBluetooth.asStateFlow()

    var onCurrentOutputChanged: ((ConnectedAudioDevice) -> Unit)? = null
    private var lastReportedOutputDevice: String? = null

    private var appContext: Context? = null
    private var audioManager: AudioManager? = null
    private var a2dpProxy: BluetoothA2dp? = null
    private var callbackRegistered = false
    private var receiverRegistered = false
    private var pendingConnectAddress: String? = null
    private var pendingConnectCallback: ((Boolean, String) -> Unit)? = null

    private val discoveredNearbyDevices = LinkedHashMap<String, BluetoothDevice>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Official IEEE MAC OUI prefixes registered to Amazon Technologies Inc. (Echo / Alexa hardware).
     * Allows identifying Echo speakers even if the user renamed the device (e.g., "Sala", "Cocina").
     */
    private val AMAZON_ECHO_MAC_OUIS = setOf(
        "00:FC:8B", "0C:47:C9", "18:74:2E", "34:D2:70", "38:F7:3D",
        "40:B4:CD", "44:65:0D", "4C:EF:C0", "50:DC:E7", "50:F5:DA",
        "68:37:E9", "68:54:FD", "6C:56:97", "74:75:48", "74:C2:46",
        "78:E1:03", "84:D6:D0", "88:71:E5", "A0:02:DC", "AC:63:BE",
        "B4:7C:9C", "C8:3D:D4", "CC:9E:A2", "F0:27:2D", "F0:81:73",
        "F0:D2:F1", "FC:65:DE", "FC:A1:83", "FCA183", "FC65DE"
    )

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }
    }

    private val bluetoothReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (device != null && hasBluetoothConnectPermission(context)) {
                        val addr = device.address ?: return
                        val name = try { device.name.orEmpty() } catch (_: SecurityException) { "" }
                        val isEcho = isAmazonEchoDevice(name, addr)
                        val isAudioSink = try {
                            device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
                        } catch (_: SecurityException) { false }

                        if (isEcho || (isAudioSink && name.isNotBlank())) {
                            discoveredNearbyDevices[addr] = device
                            refreshDevices()
                        }
                    }
                }

                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> {
                    _isScanningBluetooth.value = true
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    _isScanningBluetooth.value = false
                    refreshDevices()
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    val bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    if (device != null && device.address == pendingConnectAddress) {
                        if (bondState == BluetoothDevice.BOND_BONDED) {
                            Timber.d("BluetoothDeviceManager: bonded with ${device.address}, connecting A2DP now")
                            invokeA2dpConnect(device)
                        } else if (bondState == BluetoothDevice.BOND_NONE) {
                            val cb = pendingConnectCallback
                            pendingConnectAddress = null
                            pendingConnectCallback = null
                            cb?.invoke(false, "Emparejamiento Bluetooth cancelado")
                        }
                    }
                    refreshDevices()
                }

                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                    val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }

                    if (state == BluetoothProfile.STATE_CONNECTED && device != null) {
                        routeAudioToBluetoothA2dp()
                        refreshDevices()
                        if (device.address == pendingConnectAddress) {
                            val cb = pendingConnectCallback
                            val devName = try { device.name ?: "Amazon Echo" } catch (_: SecurityException) { "Amazon Echo" }
                            pendingConnectAddress = null
                            pendingConnectCallback = null
                            cb?.invoke(true, devName)
                        }
                    }
                }
            }
        }
    }

    fun isAmazonEchoMac(macAddress: String?): Boolean {
        if (macAddress.isNullOrBlank() || macAddress.length < 8) return false
        val prefix = macAddress.uppercase().take(8)
        return AMAZON_ECHO_MAC_OUIS.contains(prefix)
    }

    fun isAmazonEchoDevice(name: String?, macAddress: String? = null): Boolean {
        if (isAmazonEchoMac(macAddress)) return true
        val n = name.orEmpty()
        if (n.isBlank()) return false
        return n.contains("Echo", ignoreCase = true) ||
                n.contains("Alexa", ignoreCase = true) ||
                n.contains("Amazon", ignoreCase = true) ||
                n.contains("Echo Dot", ignoreCase = true) ||
                n.contains("Echo Show", ignoreCase = true) ||
                n.contains("Echo Pop", ignoreCase = true) ||
                n.contains("Echo Studio", ignoreCase = true) ||
                n.contains("Echo Spot", ignoreCase = true)
    }

    private fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun hasBluetoothScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager = am

        if (!callbackRegistered && am != null) {
            am.registerAudioDeviceCallback(audioDeviceCallback, null)
            callbackRegistered = true
        }

        if (!receiverRegistered) {
            try {
                val filter = IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_FOUND)
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                    addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                    addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    appCtx.registerReceiver(bluetoothReceiver, filter)
                }
                receiverRegistered = true
            } catch (e: Exception) {
                Timber.w(e, "BluetoothDeviceManager: failed to register BroadcastReceiver")
            }
        }

        // Initialize BluetoothA2dp Profile Proxy
        initA2dpProxy(appCtx)
        refreshDevices()
    }

    private fun initA2dpProxy(context: Context) {
        if (a2dpProxy != null) return
        try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: BluetoothAdapter.getDefaultAdapter() ?: return
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = proxy as? BluetoothA2dp
                        refreshDevices()
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = null
                    }
                }
            }, BluetoothProfile.A2DP)
        } catch (e: Exception) {
            Timber.w(e, "BluetoothDeviceManager: failed to obtain A2DP profile proxy")
        }
    }

    /**
     * Triggers an active Bluetooth scan to discover nearby Amazon Echo speakers in pairing/standby mode.
     */
    @SuppressLint("MissingPermission")
    fun startEchoDiscovery(context: Context? = null) {
        val ctx = context?.applicationContext ?: appContext ?: return
        if (appContext == null) init(ctx)

        if (!hasBluetoothScanPermission(ctx) || !hasBluetoothConnectPermission(ctx)) {
            refreshDevices()
            return
        }

        try {
            val btManager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = btManager?.adapter ?: BluetoothAdapter.getDefaultAdapter() ?: return
            if (!adapter.isEnabled) return

            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
            }
            adapter.startDiscovery()
            _isScanningBluetooth.value = true

            // Stop discovery automatically after 10 seconds to save battery
            mainHandler.postDelayed({
                try {
                    if (adapter.isDiscovering) adapter.cancelDiscovery()
                } catch (_: Exception) {}
                _isScanningBluetooth.value = false
            }, 10_000L)
        } catch (e: Exception) {
            Timber.w(e, "BluetoothDeviceManager: startEchoDiscovery failed")
            _isScanningBluetooth.value = false
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshDevices() {
        val am = audioManager ?: return
        val ctx = appContext
        val deviceList = mutableListOf<ConnectedAudioDevice>()

        try {
            // 1. Currently connected AudioManager outputs (Active A2DP / BLE speakers)
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            for (device in outputs) {
                val isBt = when (device.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
                    else -> false
                }

                if (!isBt) continue

                val rawName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    device.productName?.toString().orEmpty()
                } else {
                    "Dispositivo Bluetooth"
                }

                val addr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    try { device.address } catch (_: Exception) { null }
                } else null

                val displayName = rawName.ifBlank { "Dispositivo de audio Bluetooth" }
                val isWatch = displayName.contains("Watch", ignoreCase = true) ||
                        displayName.contains("Gear", ignoreCase = true) ||
                        displayName.contains("Reloj", ignoreCase = true) ||
                        displayName.contains("Pixel Watch", ignoreCase = true) ||
                        displayName.contains("Galaxy Watch", ignoreCase = true)

                val isEcho = isAmazonEchoDevice(displayName, addr)

                val typeDesc = when {
                    isWatch -> "Smartwatch / Reloj Wear OS (Conectado)"
                    isEcho -> "Amazon Echo • Conectado por Bluetooth A2DP"
                    device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Parlante Bluetooth (Conectado)"
                    else -> "Audio Bluetooth (Conectado)"
                }

                deviceList.add(
                    ConnectedAudioDevice(
                        id = device.id,
                        name = displayName,
                        typeDescription = typeDesc,
                        isWatch = isWatch,
                        isEcho = isEcho,
                        isBluetooth = true,
                        isCurrentOutput = device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                                device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER,
                        isConnected = true,
                        macAddress = addr,
                    )
                )
            }

            // 2. Inspect bonded (paired) Bluetooth devices for Amazon Echo or Smartwatches in standby
            if (ctx == null || hasBluetoothConnectPermission(ctx)) {
                try {
                    val btAdapter = BluetoothAdapter.getDefaultAdapter()
                    val bonded = btAdapter?.bondedDevices.orEmpty()
                    for (btDev in bonded) {
                        val name = btDev.name.orEmpty()
                        val addr = btDev.address
                        if (name.isBlank() && !isAmazonEchoMac(addr)) continue

                        val isEcho = isAmazonEchoDevice(name, addr)
                        val isWatch = name.contains("Watch", ignoreCase = true) ||
                                name.contains("Gear", ignoreCase = true) ||
                                name.contains("Reloj", ignoreCase = true)
                        val isAudioSink = btDev.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO

                        if (!isEcho && !isWatch && !isAudioSink) continue

                        val displayName = name.ifBlank { "Amazon Echo ($addr)" }
                        val alreadyConnected = deviceList.any {
                            (it.macAddress != null && it.macAddress.equals(addr, ignoreCase = true)) ||
                            it.name.equals(displayName, ignoreCase = true)
                        }

                        if (!alreadyConnected) {
                            deviceList.add(
                                ConnectedAudioDevice(
                                    id = addr.hashCode(),
                                    name = displayName,
                                    typeDescription = when {
                                        isEcho -> "Amazon Echo (Emparejado • Toca para conectar A2DP)"
                                        isWatch -> "Smartwatch (En reposo • Toca para conectar)"
                                        else -> "Parlante Bluetooth (En reposo • Toca para conectar)"
                                    },
                                    isWatch = isWatch,
                                    isEcho = isEcho,
                                    isBluetooth = true,
                                    isCurrentOutput = false,
                                    isConnected = false,
                                    macAddress = addr,
                                )
                            )
                        }
                    }

                    // 3. Add nearby discovered Echo devices not yet paired
                    for ((addr, btDev) in discoveredNearbyDevices) {
                        val name = try { btDev.name.orEmpty() } catch (_: Exception) { "" }
                        val isEcho = isAmazonEchoDevice(name, addr)
                        if (!isEcho && name.isBlank()) continue
                        val displayName = name.ifBlank { "Amazon Echo ($addr)" }

                        val exists = deviceList.any {
                            (it.macAddress != null && it.macAddress.equals(addr, ignoreCase = true)) ||
                            it.name.equals(displayName, ignoreCase = true)
                        }
                        if (!exists) {
                            deviceList.add(
                                ConnectedAudioDevice(
                                    id = addr.hashCode(),
                                    name = displayName,
                                    typeDescription = if (isEcho) "Amazon Echo cercano (Toca para vincular y transmitir)" else "Altavoz cercano ($addr)",
                                    isWatch = false,
                                    isEcho = isEcho,
                                    isBluetooth = true,
                                    isCurrentOutput = false,
                                    isConnected = false,
                                    macAddress = addr,
                                )
                            )
                        }
                    }
                } catch (e: SecurityException) {
                    Timber.w(e, "BluetoothDeviceManager: missing BLUETOOTH_CONNECT permission")
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "BluetoothDeviceManager: error enumerating audio devices")
        }

        // Sort so Echo devices and currently connected devices appear at the top
        _connectedDevices.value = deviceList.sortedWith(
            compareByDescending<ConnectedAudioDevice> { it.isCurrentOutput }
                .thenByDescending { it.isEcho }
                .thenByDescending { it.isConnected }
        )

        val currentOutput = deviceList.firstOrNull { it.isCurrentOutput }
        if (currentOutput != null && currentOutput.name != lastReportedOutputDevice) {
            lastReportedOutputDevice = currentOutput.name
            onCurrentOutputChanged?.invoke(currentOutput)
        }
    }

    /**
     * Finds a paired or nearby Bluetooth Echo device matching the given name (or any available Echo if only one exists).
     */
    fun findMatchingEchoBluetoothDevice(hintName: String? = null): ConnectedAudioDevice? {
        val current = _connectedDevices.value
        val echoes = current.filter { it.isEcho }
        if (echoes.isEmpty()) return null
        if (hintName.isNullOrBlank()) return echoes.firstOrNull()

        val cleanHint = hintName.lowercase().replace("amazon", "").replace("echo", "").trim()
        val exactOrPartial = echoes.firstOrNull { dev ->
            dev.name.equals(hintName, ignoreCase = true) ||
            (cleanHint.isNotBlank() && dev.name.lowercase().contains(cleanHint))
        }
        return exactOrPartial ?: echoes.firstOrNull()
    }

    /**
     * Programmatically connects to a Bluetooth A2DP sink (such as an Amazon Echo) and routes audio to it.
     *
     * Flow:
     * 1. Resolves BluetoothDevice by MAC address or bonded devices list.
     * 2. If already connected via A2DP, sets it as the active device and routes audio immediately.
     * 3. If not yet bonded (paired), initiates createBond() and auto-connects A2DP upon BOND_BONDED.
     * 4. If bonded in standby, invokes BluetoothA2dp.connect(device) via reflection to wake and connect the Echo.
     */
    @SuppressLint("MissingPermission", "DiscouragedPrivateApi")
    fun connectToEchoA2dp(
        context: Context,
        device: ConnectedAudioDevice,
        onResult: ((Boolean, String) -> Unit)? = null,
    ) {
        val appCtx = context.applicationContext
        if (appContext == null) init(appCtx)

        if (!hasBluetoothConnectPermission(appCtx)) {
            onResult?.invoke(false, "Permiso Bluetooth requerido")
            openMediaOutputPanel(context)
            return
        }

        val btAdapter = BluetoothAdapter.getDefaultAdapter()
        if (btAdapter == null || !btAdapter.isEnabled) {
            onResult?.invoke(false, "Activa el Bluetooth para conectar con tu Amazon Echo")
            return
        }

        // If already connected, just route audio and succeed
        if (device.isConnected) {
            routeAudioToBluetoothA2dp()
            refreshDevices()
            onResult?.invoke(true, device.name)
            return
        }

        val mac = device.macAddress
        val btDevice: BluetoothDevice? = try {
            when {
                !mac.isNullOrBlank() && BluetoothAdapter.checkBluetoothAddress(mac) ->
                    btAdapter.getRemoteDevice(mac)
                else ->
                    btAdapter.bondedDevices?.firstOrNull { it.name.equals(device.name, ignoreCase = true) }
            }
        } catch (e: Exception) {
            null
        }

        if (btDevice == null) {
            openMediaOutputPanel(context)
            onResult?.invoke(false, "Selecciona ${device.name} en el panel de salida")
            return
        }

        try {
            if (btAdapter.isDiscovering) {
                btAdapter.cancelDiscovery()
            }
        } catch (_: Exception) {}

        pendingConnectAddress = btDevice.address
        pendingConnectCallback = onResult

        // If unpaired, bond first; BroadcastReceiver will trigger invokeA2dpConnect upon BOND_BONDED
        if (btDevice.bondState == BluetoothDevice.BOND_NONE) {
            val started = try { btDevice.createBond() } catch (_: Exception) { false }
            if (started) {
                return
            }
        }

        // Device is bonded: connect A2DP profile proxy
        if (a2dpProxy != null) {
            val initiated = invokeA2dpConnect(btDevice)
            if (!initiated) {
                openMediaOutputPanel(context)
                onResult?.invoke(false, "Di «Alexa, conecta mi teléfono» o selecciónalo en Bluetooth")
            }
        } else {
            btAdapter.getProfileProxy(appCtx, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dpProxy = proxy as? BluetoothA2dp
                        val initiated = invokeA2dpConnect(btDevice)
                        if (!initiated) {
                            openMediaOutputPanel(context)
                            onResult?.invoke(false, "Di «Alexa, conecta mi teléfono»")
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) a2dpProxy = null
                }
            }, BluetoothProfile.A2DP)
        }
    }

    @SuppressLint("MissingPermission", "DiscouragedPrivateApi")
    private fun invokeA2dpConnect(btDevice: BluetoothDevice): Boolean {
        val proxy = a2dpProxy ?: return false
        return try {
            // Check if already connected in A2DP profile
            if (proxy.getConnectionState(btDevice) == BluetoothProfile.STATE_CONNECTED) {
                setActiveA2dpDevice(proxy, btDevice)
                routeAudioToBluetoothA2dp()
                refreshDevices()
                val cb = pendingConnectCallback
                pendingConnectAddress = null
                pendingConnectCallback = null
                cb?.invoke(true, btDevice.name ?: "Amazon Echo")
                return true
            }

            // Invoke hidden BluetoothA2dp.connect(BluetoothDevice) method via reflection
            val connectMethod = BluetoothA2dp::class.java.getDeclaredMethod(
                "connect",
                BluetoothDevice::class.java
            ).apply { isAccessible = true }

            val result = connectMethod.invoke(proxy, btDevice) as? Boolean ?: false
            if (result) {
                setActiveA2dpDevice(proxy, btDevice)
                // Timeout check after 5 seconds if ACTION_CONNECTION_STATE_CHANGED hasn't fired
                mainHandler.postDelayed({
                    if (pendingConnectAddress == btDevice.address) {
                        refreshDevices()
                        val isNowConnected = _connectedDevices.value.any {
                            it.isConnected && (it.macAddress == btDevice.address || it.name == btDevice.name)
                        }
                        val cb = pendingConnectCallback
                        pendingConnectAddress = null
                        pendingConnectCallback = null
                        if (isNowConnected) {
                            routeAudioToBluetoothA2dp()
                            cb?.invoke(true, btDevice.name ?: "Amazon Echo")
                        } else {
                            cb?.invoke(false, "El Echo está en reposo. Di «Alexa, conecta mi teléfono» por única vez.")
                        }
                    }
                }, 5000L)
            }
            result
        } catch (e: Exception) {
            Timber.w(e, "BluetoothDeviceManager: reflection connect(BluetoothDevice) failed")
            false
        }
    }

    @SuppressLint("DiscouragedPrivateApi")
    private fun setActiveA2dpDevice(proxy: BluetoothA2dp, btDevice: BluetoothDevice) {
        try {
            val setActiveMethod = BluetoothA2dp::class.java.getDeclaredMethod(
                "setActiveDevice",
                BluetoothDevice::class.java
            ).apply { isAccessible = true }
            setActiveMethod.invoke(proxy, btDevice)
        } catch (e: Exception) {
            Timber.d("BluetoothDeviceManager: setActiveDevice not required or restricted: ${e.message}")
        }
    }

    /**
     * Ensures Android AudioManager routes media playback to the active Bluetooth A2DP sink.
     */
    private fun routeAudioToBluetoothA2dp() {
        val am = audioManager ?: return
        try {
            am.mode = AudioManager.MODE_NORMAL
            am.isSpeakerphoneOn = false
            @Suppress("DEPRECATION")
            am.isBluetoothA2dpOn = true
        } catch (e: Exception) {
            Timber.w(e, "BluetoothDeviceManager: error routing audio to A2DP")
        }
    }

    /**
     * Opens the native Android System Media Output Panel (Android 11+) or Bluetooth settings.
     */
    fun openMediaOutputPanel(context: Context): Boolean {
        val intent = Intent("com.android.settings.panel.action.MEDIA_OUTPUT").apply {
            putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Timber.w(e, "Media Output Panel not available, falling back to Bluetooth settings")
            try {
                context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
                true
            } catch (e2: Exception) {
                Timber.e(e2, "Failed to open Bluetooth settings")
                false
            }
        }
    }
}
